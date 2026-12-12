/**
 * OBD2 Pro Link — Google Drive Live Auto-Logger + Per-Car Health History & Email Reports (v3.4)
 *
 * 1. Saves batched drive telemetry, DTC scans, ECU discovery, and ICON T10 sniff logs
 *    into ODB2 FDD / 02 Logs as lightweight per-session .jsonl files.
 * 2. Automatically maintains one compact Lifetime Health Summary JSON file per VIN inside
 *    02 Logs / _Health_Summaries (<VIN>_health_summary.json):
 *      - Permanent Lifetime Log (kept forever): every 5,000-mile milestone + immediate
 *        "Issue Manifested" / "Issue Resolved" events (or 6-month milestone if no odometer).
 *      - Rolling Recent Checkpoints (auto-pruned to last 5): every 1,000 miles (or monthly).
 * 3. Automated Email Health Reports (v3.3) per registered owner email:
 *      - Monthly Digest: once a month, emails each driver their latest drive & status for all
 *        vehicles registered to their email.
 *      - 5,000-Mile Health Report: automatically emails the full rolling Vehicle Health Report
 *        every time a vehicle crosses a 5,000-mile milestone (paired with the permanent milestone).
 *      - Immediate Post-Drive Alert: emails right after a drive if a new fault code (DTC),
 *        overheating, 12V drop, severe fuel-trim anomaly, or high misfire/HV imbalance occurs.
 *
 * ONE-TIME UPDATE (60 seconds):
 * 1. Open your existing "OBD2 Drive Logger" project at https://script.google.com
 * 2. Replace Code.gs with this entire file and click Save.
 * v3.4: after deploying, run "sendConfirmationsToExistingOwners" once so existing owners confirm.
 * 3. Select "installMonthlyReportTrigger" in the Run dropdown and click Run once (grants MailApp
 *    permission and schedules the automatic monthly digest on the 1st of each month at 9 AM ET).
 * 4. Click Deploy -> Manage deployments -> Edit (pencil) -> Version: New version -> Deploy.
 *    (Keeping the exact same Web App URL — no changes needed in the Android app!)
 */

const LOGS_FOLDER_ID = '1zr6IOBd7hx2CmN-ztKEIhcn71wQaWhJu'; // ODB2 FDD / 02 Logs
const SUMMARY_SUBFOLDER_NAME = '_Health_Summaries';
// Owner-only key for Master Cloud Fleet Lookup. v3.4: kept in Script Properties (Project Settings ->
// Script Properties -> MASTER_ADMIN_KEY), not in code, so this file can live in the public repo.
// If the property is missing, the fleet lookup is disabled.
const MASTER_ADMIN_KEY = PropertiesService.getScriptProperties().getProperty('MASTER_ADMIN_KEY') || '';
const EMAIL_ALERT_COOLDOWN_MS = 6 * 60 * 60 * 1000; // 6 hours per identical alert signature

// v3.4.0 (Claude 2026-12-05) — email confirmation (double opt-in). No addresses are hard-coded.
// Anyone can enter their email in the app. The logger then sends ONE confirmation email with a link;
// reports go to that address only after the link is clicked. This stops strangers from using your
// Gmail to email arbitrary addresses, and from redirecting a car's reports to themselves.
// Every report email carries an unsubscribe link.
const CONFIRM_EMAIL_COOLDOWN_SEC = 30 * 60;   // at most one confirmation email per address per 30 min
const CONFIRM_EMAILS_PER_HOUR = 20;           // global cap on confirmation emails per hour
const MIN_DAILY_QUOTA_RESERVE = 15;           // keep this many daily sends for real reports
const TEST_EMAIL_COOLDOWN_SEC = 10 * 60;      // at most one test email per address every 10 minutes

function normEmail_(email) { return String(email || '').trim().toLowerCase(); }

function signingSecret_() {
  const props = PropertiesService.getScriptProperties();
  let s = props.getProperty('EMAIL_SIGNING_SECRET');
  if (!s) { s = Utilities.getUuid() + Utilities.getUuid(); props.setProperty('EMAIL_SIGNING_SECRET', s); }
  return s;
}

function emailToken_(purpose, email) {
  const sig = Utilities.computeHmacSha256Signature(purpose + ':' + normEmail_(email), signingSecret_());
  return Utilities.base64EncodeWebSafe(sig).replace(/=+$/, '').slice(0, 32);
}

function emailKey_(email) {
  return Utilities.base64EncodeWebSafe(Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_256, normEmail_(email))).replace(/=+$/, '').slice(0, 24);
}

function isVerifiedEmail_(email) {
  const e = normEmail_(email);
  if (!isValidEmail_(e)) return false;
  return !!PropertiesService.getScriptProperties().getProperty('verified_' + emailKey_(e));
}
// Kept under the old name so every existing call site now means "confirmed by its owner".
function isAllowedReportEmail_(email) { return isVerifiedEmail_(email); }

// The app's existing deployment URL (public, already in the app). Links in emails must use /exec, not /dev.
const DEFAULT_WEB_APP_URL = 'https://script.google.com/macros/s/AKfycbz1hGnF56n-N6ebow9QNXd0KwS22C2-o1OJPTUDHN9yHNXzlkL-B2PsaLobKa5nPT0k/exec';

function webAppUrl_() {
  const props = PropertiesService.getScriptProperties();
  return props.getProperty('WEB_APP_URL') || DEFAULT_WEB_APP_URL;
}

function unsubscribeUrl_(email) {
  return webAppUrl_() + '?action=unsubscribe&e=' + encodeURIComponent(normEmail_(email)) + '&t=' + emailToken_('unsub', email);
}

function unsubscribeFooterHtml_(email) {
  return '<p style="font-size:11px;color:#64748b;margin-top:24px">You get this because this address was confirmed in the OBD2 Pro Link app. ' +
    '<a href="' + unsubscribeUrl_(email) + '">Stop these emails</a>.</p>';
}

// Stores what the app asked for, then sends the confirmation link (rate-limited).
function requestEmailConfirmation_(email, ownerName, vehicles, enabled) {
  const e = normEmail_(email);
  if (!isValidEmail_(e)) return { status: 'error', message: 'invalid email' };
  const props = PropertiesService.getScriptProperties();
  props.setProperty('pending_' + emailKey_(e), JSON.stringify({
    email: e, ownerName: ownerName || '', enabled: enabled !== false,
    vehicles: (vehicles || []).slice(0, 25), requestedAt: new Date().toISOString()
  }));
  const cache = CacheService.getScriptCache();
  if (cache.get('confirm_' + emailKey_(e))) return { status: 'pending', message: 'confirmation already sent recently' };
  const hourKey = 'confirm_count_' + Utilities.formatDate(new Date(), 'UTC', 'yyyyMMddHH');
  const sent = Number(cache.get(hourKey) || 0);
  if (sent >= CONFIRM_EMAILS_PER_HOUR || MailApp.getRemainingDailyQuota() <= MIN_DAILY_QUOTA_RESERVE) {
    return { status: 'error', message: 'confirmation emails are rate-limited; try again later' };
  }
  cache.put(hourKey, String(sent + 1), 3600);
  cache.put('confirm_' + emailKey_(e), '1', CONFIRM_EMAIL_COOLDOWN_SEC);
  const link = webAppUrl_() + '?action=verify_email&e=' + encodeURIComponent(e) + '&t=' + emailToken_('verify', e);
  MailApp.sendEmail({
    to: e,
    subject: 'Confirm your email for OBD2 Pro Link vehicle reports',
    htmlBody: '<div style="font-family:Arial,sans-serif;font-size:14px;color:#0f172a">' +
      '<p>Someone entered this address in the OBD2 Pro Link app to receive vehicle health reports.</p>' +
      '<p><a href="' + link + '" style="display:inline-block;padding:10px 16px;background:#0891b2;color:#fff;border-radius:8px;text-decoration:none">Confirm and start reports</a></p>' +
      '<p style="font-size:12px;color:#64748b">If this wasn\'t you, ignore this email and nothing will be sent.</p></div>',
    name: 'OBD2 Pro Link'
  });
  return { status: 'pending', message: 'confirmation sent' };
}

function applyEmailPrefsToVehicles_(email, ownerName, enabled, vehicles) {
  const logsFolder = DriveApp.getFolderById(LOGS_FOLDER_ID);
  const sumFolder = getSummaryFolder_(logsFolder);
  let updated = 0;
  (vehicles || []).forEach(vObj => {
    const vin = String((vObj && vObj.vin) || vObj || '').toUpperCase().trim();
    const vName = String((vObj && vObj.name) || vin).trim();
    if (!vin || vin.length < 11 || vin === 'T10SNIFF') return;
    const res = readSummaryFile_(sumFolder, vin);
    const store = res.store || {
      vin: vin, carKey: carKeyFromVin_(vin, vName), vehicleName: vName,
      permanent: [], rolling: [], lastStatus: 'healthy', lastDtcsKey: ''
    };
    store.ownerEmail = email || '';
    store.ownerName = ownerName || store.ownerName || '';
    store.emailEnabled = enabled !== false;
    if (vName && !store.vehicleName) store.vehicleName = vName;
    store.updatedAt = new Date().toISOString();
    writeSummaryFile_(sumFolder, vin, res.file, store);
    updated++;
  });
  return updated;
}

function htmlPage_(title, msg) {
  return HtmlService.createHtmlOutput('<div style="font-family:Arial,sans-serif;max-width:480px;margin:40px auto;padding:24px">' +
    '<h2>' + escapeHtml_(title) + '</h2><p>' + escapeHtml_(msg) + '</p></div>').setTitle(title);
}

// Handles the links in confirmation and report emails. Called from doGet.
function handleEmailLink_(action, params) {
  const e = normEmail_(params.e);
  const t = String(params.t || '');
  const props = PropertiesService.getScriptProperties();
  if (action === 'verify_email') {
    if (!isValidEmail_(e) || t !== emailToken_('verify', e)) return htmlPage_('Link not valid', 'This confirmation link is invalid or incomplete.');
    props.setProperty('verified_' + emailKey_(e), new Date().toISOString());
    const pendRaw = props.getProperty('pending_' + emailKey_(e));
    let n = 0;
    if (pendRaw) {
      const pend = JSON.parse(pendRaw);
      n = applyEmailPrefsToVehicles_(e, pend.ownerName, pend.enabled, pend.vehicles);
      props.deleteProperty('pending_' + emailKey_(e));
    }
    return htmlPage_('Email confirmed', 'Vehicle health reports will now go to ' + e + (n ? ' for ' + n + ' vehicle(s).' : '.') + ' You can close this page.');
  }
  if (action === 'unsubscribe') {
    if (!isValidEmail_(e) || t !== emailToken_('unsub', e)) return htmlPage_('Link not valid', 'This unsubscribe link is invalid or incomplete.');
    props.deleteProperty('verified_' + emailKey_(e));
    props.deleteProperty('pending_' + emailKey_(e));
    const sumFolder = getSummaryFolder_(DriveApp.getFolderById(LOGS_FOLDER_ID));
    const it = sumFolder.getFiles();
    while (it.hasNext()) {
      const f = it.next();
      if (!/_health_summary\.json$/.test(f.getName())) continue;
      try {
        const st = JSON.parse(f.getBlob().getDataAsString());
        if (normEmail_(st.ownerEmail) === e) { st.ownerEmail = ''; st.emailEnabled = false; f.setContent(JSON.stringify(st, null, 2)); }
      } catch (err) {}
    }
    return htmlPage_('Unsubscribed', e + ' will not receive any more OBD2 Pro Link emails.');
  }
  return null;
}

/** Run once after deploying v3.4: sends a confirmation email to every address already linked to a car. */
function sendConfirmationsToExistingOwners() {
  const sumFolder = getSummaryFolder_(DriveApp.getFolderById(LOGS_FOLDER_ID));
  const byEmail = {};
  const it = sumFolder.getFiles();
  while (it.hasNext()) {
    const f = it.next();
    if (!/_health_summary\.json$/.test(f.getName())) continue;
    try {
      const st = JSON.parse(f.getBlob().getDataAsString());
      const e = normEmail_(st.ownerEmail);
      if (!isValidEmail_(e) || isVerifiedEmail_(e)) continue;
      (byEmail[e] = byEmail[e] || { name: st.ownerName || '', vehicles: [] }).vehicles.push({ vin: st.vin, name: st.vehicleName });
    } catch (err) {}
  }
  Object.keys(byEmail).forEach(e => {
    const r = requestEmailConfirmation_(e, byEmail[e].name, byEmail[e].vehicles, true);
    Logger.log(e + ': ' + r.status + ' (' + r.message + ')');
  });
}

// Never return owner contact details from the public lookup endpoint.
function stripPrivateFields_(obj) {
  const copy = Object.assign({}, obj);
  delete copy.ownerEmail;
  delete copy.ownerName;
  delete copy.emailEnabled;
  return copy;
}

function getSummaryFolder_(logsFolder) {
  const it = logsFolder.getFoldersByName(SUMMARY_SUBFOLDER_NAME);
  if (it.hasNext()) return it.next();
  return logsFolder.createFolder(SUMMARY_SUBFOLDER_NAME);
}

function isValidEmail_(email) {
  const s = String(email || '').trim();
  return s.length >= 5 && s.indexOf('@') > 0 && s.indexOf('.', s.indexOf('@')) > s.indexOf('@') + 1 && s.indexOf(' ') < 0;
}

function escapeHtml_(str) {
  return String(str == null ? '' : str)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

function formatMiles_(n) {
  if (n == null || isNaN(Number(n))) return 'N/A';
  return Math.round(Number(n)).toString().replace(/\B(?=(\d{3})+(?!\d))/g, ',') + ' mi';
}

function statusBadgeHtml_(status) {
  const s = String(status || 'healthy').toLowerCase();
  if (s === 'attention') {
    return '<span style="display:inline-block;padding:3px 10px;border-radius:999px;background:#fee2e2;color:#b91c1c;font-weight:700;font-size:12px;">ATTENTION</span>';
  }
  if (s === 'watch') {
    return '<span style="display:inline-block;padding:3px 10px;border-radius:999px;background:#fef3c7;color:#b45309;font-weight:700;font-size:12px;">WATCH</span>';
  }
  return '<span style="display:inline-block;padding:3px 10px;border-radius:999px;background:#d1fae5;color:#047857;font-weight:700;font-size:12px;">HEALTHY</span>';
}

function carKeyFromVin_(vin, vehicleName) {
  const v = String(vin || '').toUpperCase();
  const n = String(vehicleName || '').toLowerCase();
  if (v.indexOf('KMH') === 0 || n.indexOf('elantra') >= 0) return 'elantra';
  if (v.indexOf('4S3') === 0 || v.indexOf('JF') === 0 || n.indexOf('legacy') >= 0 || n.indexOf('subaru') >= 0) return 'legacy';
  if (v.indexOf('WDD') === 0 || v.indexOf('WDB') === 0 || n.indexOf('e350') >= 0 || n.indexOf('mercedes') >= 0) return 'e350';
  if (v.indexOf('2HKRW') === 0 || v.indexOf('5J6RW') === 0 || v.indexOf('7FARW') === 0 || v.indexOf('JHLRW') === 0 || (n.indexOf('2017') >= 0 && (n.indexOf('cr-v') >= 0 || n.indexOf('crv') >= 0))) return 'crv2017';
  if (v.indexOf('2HK') === 0 || v.indexOf('5J6') === 0 || v.indexOf('JHL') === 0 || n.indexOf('cr-v') >= 0 || n.indexOf('crv') >= 0) return 'crv';
  return 'other';
}

function readSummaryFile_(sumFolder, vin) {
  const fName = vin + '_health_summary.json';
  const it = sumFolder.getFilesByName(fName);
  if (!it.hasNext()) return { file: null, store: null };
  const file = it.next();
  try {
    return { file: file, store: JSON.parse(file.getBlob().getDataAsString('UTF-8')) };
  } catch (e) {
    return { file: file, store: null };
  }
}

function writeSummaryFile_(sumFolder, vin, file, store) {
  const fName = vin + '_health_summary.json';
  const jsonStr = JSON.stringify(store, null, 2);
  if (file) file.setContent(jsonStr);
  else sumFolder.createFile(fName, jsonStr, 'application/json');
}

function readServiceLogForVin_(sumFolder, vin) {
  try {
    const it = sumFolder.getFilesByName(vin + '_service_log.json');
    if (!it.hasNext()) return null;
    return JSON.parse(it.next().getBlob().getDataAsString('UTF-8'));
  } catch (e) {
    return null;
  }
}

function doGet(e) {
  try {
    const params = (e && e.parameter) ? e.parameter : {};
    const action = String(params.action || '').toLowerCase();
    if (action === 'verify_email' || action === 'unsubscribe') return handleEmailLink_(action, params);
    const logsFolder = DriveApp.getFolderById(LOGS_FOLDER_ID);

    if (action === 'health_history') {
      const vin = String(params.vin || '').toUpperCase().trim();
      const carKey = String(params.carKey || '').toLowerCase().trim();
      const sumFolder = getSummaryFolder_(logsFolder);
      let foundFile = null;

      if (vin && vin.length >= 8) {
        const it = sumFolder.getFilesByName(vin + '_health_summary.json');
        if (it.hasNext()) foundFile = it.next();
      }
      if (!foundFile && carKey) {
        const allIt = sumFolder.getFiles();
        let bestTime = 0;
        while (allIt.hasNext()) {
          const f = allIt.next();
          if (f.getName().indexOf('_health_summary.json') < 0) continue;
          try {
            const obj = JSON.parse(f.getBlob().getDataAsString('UTF-8'));
            if (obj && obj.carKey === carKey && f.getLastUpdated().getTime() >= bestTime) {
              bestTime = f.getLastUpdated().getTime();
              foundFile = f;
            }
          } catch (ignore) {}
        }
      }

      if (!foundFile) {
        return ContentService
          .createTextOutput(JSON.stringify({ status: 'not_found', vin: vin, carKey: carKey, permanent: [], rolling: [] }))
          .setMimeType(ContentService.MimeType.JSON);
      }
      const data = stripPrivateFields_(JSON.parse(foundFile.getBlob().getDataAsString('UTF-8')));
      return ContentService
        .createTextOutput(JSON.stringify({ status: 'ok', source: 'Google Drive Cloud Summary', ...data }))
        .setMimeType(ContentService.MimeType.JSON);
    }

    if (action === 'list_vehicles' || action === 'list_health_summaries') {
      const providedKey = String(params.adminKey || '').trim();
      if (!MASTER_ADMIN_KEY || providedKey !== MASTER_ADMIN_KEY) {
        return ContentService
          .createTextOutput(JSON.stringify({ status: 'unauthorized', message: 'Master Admin Key required.' }))
          .setMimeType(ContentService.MimeType.JSON);
      }
      const sumFolder = getSummaryFolder_(logsFolder);
      const list = [];
      const it = sumFolder.getFiles();
      while (it.hasNext()) {
        const f = it.next();
        if (f.getName().indexOf('_health_summary.json') < 0) continue;
        try {
          const d = JSON.parse(f.getBlob().getDataAsString('UTF-8'));
          const latestPerm = (d.permanent && d.permanent[0]) || null;
          const latestRoll = (d.rolling && d.rolling[0]) || null;
          const latestOdo = (d.lastDrive && d.lastDrive.odo != null)
            ? d.lastDrive.odo
            : ((latestRoll && latestRoll.odo != null) ? latestRoll.odo : ((latestPerm && latestPerm.odo != null) ? latestPerm.odo : null));
          list.push({
            vin: d.vin || '',
            carKey: d.carKey || '',
            vehicleName: d.vehicleName || '',
            ownerEmail: d.ownerEmail || '',
            emailEnabled: d.emailEnabled !== false,
            latestOdo: latestOdo,
            lastStatus: d.lastStatus || 'healthy',
            permanentCount: (d.permanent || []).length,
            rollingCount: (d.rolling || []).length,
            updatedAt: d.updatedAt || ''
          });
        } catch (ignore) {}
      }
      return ContentService
        .createTextOutput(JSON.stringify({ status: 'ok', vehicles: list, summaries: list }))
        .setMimeType(ContentService.MimeType.JSON);
    }

    return ContentService
      .createTextOutput(JSON.stringify({ status: 'ok', version: 'v3.4.0', service: 'OBD2 Pro Link Drive Logger', folderId: LOGS_FOLDER_ID }))
      .setMimeType(ContentService.MimeType.JSON);
  } catch (err) {
    return ContentService
      .createTextOutput(JSON.stringify({ status: 'error', message: String(err) }))
      .setMimeType(ContentService.MimeType.JSON);
  }
}

function doPost(e) {
  const lock = LockService.getScriptLock();
  lock.waitLock(15000);
  try {
    const raw = (e && e.postData && e.postData.contents) ? e.postData.contents : '{}';
    const payload = JSON.parse(raw);
    const logsFolder = DriveApp.getFolderById(LOGS_FOLDER_ID);

    // 1. Save per-VIN Service & Wear Tracker backup inside _Health_Summaries
    if (payload.type === 'service_log' && payload.vin && payload.serviceLog) {
      const sumFolder = getSummaryFolder_(logsFolder);
      const safeVin = String(payload.vin).toUpperCase().replace(/[^A-Z0-9_-]/g, '');
      const fName = safeVin + '_service_log.json';
      const jsonStr = JSON.stringify({ vin: safeVin, vehicle: payload.vehicle || safeVin, updatedAt: new Date().toISOString(), ...payload.serviceLog }, null, 2);
      const it = sumFolder.getFilesByName(fName);
      if (it.hasNext()) it.next().setContent(jsonStr);
      else sumFolder.createFile(fName, jsonStr, 'application/json');
      return ContentService.createTextOutput(JSON.stringify({ status: 'ok', version: 'v3.4.0', fileName: fName })).setMimeType(ContentService.MimeType.JSON);
    }

    // 2. Save owner email report preferences across all registered vehicles on this phone
    if (payload.type === 'email_prefs') {
      const sumFolder = getSummaryFolder_(logsFolder);
      const email = String(payload.ownerEmail || '').trim().toLowerCase();
      const ownerName = String(payload.ownerName || '').trim();
      const enabled = payload.emailEnabled !== false;
      const vehicles = Array.isArray(payload.vehicles) ? payload.vehicles : [];
      let updated = 0;
      vehicles.forEach(vObj => {
        const vin = String((vObj && vObj.vin) || vObj || '').toUpperCase().trim();
        const vName = String((vObj && vObj.name) || vin).trim();
        if (!vin || vin.length < 11 || vin === 'T10SNIFF') return;
        const res = readSummaryFile_(sumFolder, vin);
        const store = res.store || {
          vin: vin,
          carKey: carKeyFromVin_(vin, vName),
          vehicleName: vName,
          permanent: [],
          rolling: [],
          lastStatus: 'healthy',
          lastDtcsKey: ''
        };
        if (email && !isVerifiedEmail_(email)) return;   // unconfirmed: handled below via confirmation email
        store.ownerEmail = email ? email : '';
        store.ownerName = ownerName;
        store.emailEnabled = enabled;
        if (vName && !store.vehicleName) store.vehicleName = vName;
        store.updatedAt = new Date().toISOString();
        writeSummaryFile_(sumFolder, vin, res.file, store);
        updated++;
      });
      let confirmation = null;
      if (email && !isVerifiedEmail_(email)) confirmation = requestEmailConfirmation_(email, ownerName, vehicles, enabled);
      return ContentService
        .createTextOutput(JSON.stringify({ status: confirmation ? confirmation.status : 'ok', version: 'v3.4.0', updatedVehicles: updated, confirmation: confirmation }))
        .setMimeType(ContentService.MimeType.JSON);
    }

    // 3. Send an immediate test health report email for verification
    if (payload.type === 'send_test_email') {
      const email = String(payload.ownerEmail || '').trim().toLowerCase();
      const ownerName = String(payload.ownerName || '').trim();
      if (!isVerifiedEmail_(email)) {
        const c = requestEmailConfirmation_(email, ownerName, [], true);
        return ContentService
          .createTextOutput(JSON.stringify({ status: c.status, version: 'v3.4.0', message: 'Address not confirmed yet: ' + c.message }))
          .setMimeType(ContentService.MimeType.JSON);
      }
      const cache = CacheService.getScriptCache();
      const cdKey = 'testmail_' + Utilities.base64EncodeWebSafe(email);
      if (cache.get(cdKey)) {
        return ContentService
          .createTextOutput(JSON.stringify({ status: 'error', message: 'Test email already sent recently; try again in 10 minutes.' }))
          .setMimeType(ContentService.MimeType.JSON);
      }
      cache.put(cdKey, '1', TEST_EMAIL_COOLDOWN_SEC);
      const sumFolder = getSummaryFolder_(logsFolder);
      const owned = collectVehiclesByEmail_(sumFolder)[email] || [];
      sendMonthlyDigestEmail_(email, ownerName, owned, true);
      return ContentService
        .createTextOutput(JSON.stringify({ status: 'ok', version: 'v3.4.0', sentTo: email, vehicleCount: owned.length }))
        .setMimeType(ContentService.MimeType.JSON);
    }

    const sessionId = String(payload.sessionId || Utilities.formatDate(new Date(), 'America/New_York', 'yyyy-MM-dd_HHmmss'))
      .replace(/[^a-zA-Z0-9_-]/g, '_');
    const vehicleSlug = String(payload.vehicle || 'Vehicle')
      .replace(/[^a-zA-Z0-9]+/g, '_')
      .replace(/^_|_$/g, '')
      .slice(0, 32);

    const fileName = `${sessionId}_${vehicleSlug}.jsonl`;

    const lines = [];
    if (payload.meta) {
      lines.push(JSON.stringify({ type: 'meta', ts: new Date().toISOString(), ...payload.meta }));
    }
    if (Array.isArray(payload.rows)) {
      payload.rows.forEach(r => lines.push(JSON.stringify({ type: r.type || 'telemetry', ...r })));
    }
    if (Array.isArray(payload.dtcs) && payload.dtcs.length) {
      lines.push(JSON.stringify({ type: 'dtcs', ts: new Date().toISOString(), dtcs: payload.dtcs }));
    }
    if (Array.isArray(payload.discovery) && payload.discovery.length) {
      lines.push(JSON.stringify({ type: 'discovery', ts: new Date().toISOString(), lines: payload.discovery }));
    }
    if (payload.rawReplies && Object.keys(payload.rawReplies).length) {
      lines.push(JSON.stringify({ type: 'raw_replies', ts: new Date().toISOString(), replies: payload.rawReplies }));
    }

    if (!lines.length) {
      return ContentService.createTextOutput(JSON.stringify({ status: 'empty' })).setMimeType(ContentService.MimeType.JSON);
    }

    const chunk = lines.join('\n') + '\n';
    const existing = logsFolder.getFilesByName(fileName);
    let file;
    if (existing.hasNext()) {
      file = existing.next();
      const current = file.getBlob().getDataAsString('UTF-8');
      file.setContent(current + chunk);
    } else {
      file = logsFolder.createFile(fileName, chunk, 'text/plain');
    }

    // Automatically maintain per-VIN tiered health summary + email triggers (never breaks normal logging)
    try {
      const vin = String(payload.vin || (payload.meta && payload.meta.vin) || '').toUpperCase().trim();
      if (vin && vin.length >= 11 && vin !== 'T10SNIFF') {
        updateHealthSummaryFromBatch_(logsFolder, vin, payload.vehicle || (payload.meta && payload.meta.vehicleName) || vin, payload);
      }
    } catch (sumErr) {
      // Ignore summary/email errors so telemetry upload always succeeds
    }

    return ContentService
      .createTextOutput(JSON.stringify({ status: 'ok', version: 'v3.4.0', fileName: fileName, fileId: file.getId(), linesAdded: lines.length }))
      .setMimeType(ContentService.MimeType.JSON);
  } catch (err) {
    return ContentService
      .createTextOutput(JSON.stringify({ status: 'error', message: String(err) }))
      .setMimeType(ContentService.MimeType.JSON);
  } finally {
    lock.releaseLock();
  }
}

function summarizeBatchVitals_(rows, dtcArr) {
  let odo = null, vMin = null, vMax = null, ltftSum = 0, ltftN = 0, cltMax = null, hvDeltaMax = null, mfMax = 0;
  (rows || []).forEach(r => {
    if (!r || typeof r !== 'object') return;
    if (typeof r.odometerMi === 'number' && r.odometerMi > 0) odo = Math.round(r.odometerMi);
    if (typeof r.volts === 'number' && r.volts >= 6.0 && r.volts <= 18.0) {
      if (vMin === null || r.volts < vMin) vMin = r.volts;
      if (vMax === null || r.volts > vMax) vMax = r.volts;
    }
    if (typeof r.ltft === 'number') { ltftSum += r.ltft; ltftN++; }
    if (typeof r.coolantF === 'number' && (cltMax === null || r.coolantF > cltMax)) cltMax = r.coolantF;
    if (typeof r.hvCellDeltaMv === 'number' && (hvDeltaMax === null || r.hvCellDeltaMv > hvDeltaMax)) hvDeltaMax = r.hvCellDeltaMv;
    if (typeof r.misfireCurTotal === 'number' && r.misfireCurTotal > mfMax) mfMax = r.misfireCurTotal;
  });
  const avgLtft = ltftN > 0 ? Math.round((ltftSum / ltftN) * 10) / 10 : null;
  const dtcs = Array.isArray(dtcArr) ? dtcArr.filter(Boolean) : [];
  let status = 'healthy';
  const reasons = [];
  if (dtcs.length > 0) { status = 'attention'; reasons.push('Active fault code(s): ' + dtcs.join(', ')); }
  if (cltMax !== null && cltMax >= 230) { status = 'attention'; reasons.push('High coolant temperature: ' + Math.round(cltMax) + '°F'); }
  if (status === 'healthy') {
    if (mfMax >= 25) { status = 'watch'; reasons.push('Elevated misfires: ' + mfMax); }
    if (avgLtft !== null && Math.abs(avgLtft) > 8.0) { status = 'watch'; reasons.push('Fuel trim out of range: LTFT ' + (avgLtft > 0 ? '+' : '') + avgLtft + '%'); }
    if (vMin !== null && vMin < 12.1) { status = 'watch'; reasons.push('Low 12V battery voltage: ' + vMin.toFixed(1) + 'V'); }
    if (hvDeltaMax !== null && hvDeltaMax > 40) { status = 'watch'; reasons.push('High-voltage cell imbalance: Δ' + hvDeltaMax + 'mV'); }
  }

  const parts = [];
  if (vMin !== null && vMax !== null) parts.push(`12V ${vMin.toFixed(1)}-${vMax.toFixed(1)}V`);
  if (avgLtft !== null) parts.push(`LTFT ${avgLtft > 0 ? '+' : ''}${avgLtft}%`);
  if (cltMax !== null) parts.push(`Max Clt ${Math.round(cltMax)}F`);
  if (hvDeltaMax !== null) parts.push(`HV Δ${hvDeltaMax}mV`);
  if (mfMax > 0) parts.push(`Misfires ${mfMax}`);
  return { odo, status, dtcs, reasons, metrics: parts.join(' • ') };
}

function applyTieredHistoryRule_(store, vin, vehicleName, tsIso, vitals) {
  const dt = tsIso ? new Date(tsIso) : new Date();
  const ym = Utilities.formatDate(dt, 'America/New_York', 'yyyy-MM');
  const halfYr = dt.getFullYear() + '-H' + (dt.getMonth() < 6 ? '1' : '2');
  const odo = vitals.odo;
  const bucket5k = odo !== null ? Math.floor(odo / 5000) * 5000 : null;
  const bucket1k = odo !== null ? Math.floor(odo / 1000) * 1000 : null;

  const curDtcsKey = vitals.dtcs.slice().sort().join(',');
  const prevDtcsKey = store.lastDtcsKey || '';
  const rankMap = { healthy: 0, watch: 1, attention: 2 };
  const prevRank = rankMap[store.lastStatus] || 0;
  const curRank = rankMap[vitals.status] || 0;

  const mkEntry = (eventType, bucketTag) => ({
    ts: dt.getTime(),
    date: Utilities.formatDate(dt, 'America/New_York', 'yyyy-MM-dd'),
    ym: ym,
    odo: odo,
    bucketTag: bucketTag || '',
    eventType: eventType,
    status: vitals.status,
    dtcs: vitals.dtcs,
    metrics: vitals.metrics
  });

  let changed = false;
  let newManifested = false;
  let new5kTag = null;

  if (store.permanent.length === 0) {
    store.permanent.unshift(mkEntry('initial_baseline', odo !== null ? ('init_' + odo) : ('init_' + ym)));
    changed = true;
  }
  if (store.permanent.length > 0 && (curRank > prevRank || (curDtcsKey && curDtcsKey !== prevDtcsKey && curDtcsKey.length > prevDtcsKey.length))) {
    store.permanent.unshift(mkEntry('manifested', odo !== null ? (odo + ' mi') : ym));
    changed = true;
    newManifested = true;
  } else if (curRank < prevRank || (prevDtcsKey && !curDtcsKey)) {
    store.permanent.unshift(mkEntry('resolved', odo !== null ? (odo + ' mi') : ym));
    changed = true;
  }

  if (bucket5k !== null) {
    const tag5k = '5k_' + bucket5k;
    if (!store.permanent.some(e => e.eventType === 'milestone_5k' && e.bucketTag === tag5k)) {
      store.permanent.unshift(mkEntry('milestone_5k', tag5k));
      changed = true;
      new5kTag = tag5k;
    }
    const tag1k = '1k_' + bucket1k;
    if (bucket1k !== bucket5k && !store.rolling.some(e => e.bucketTag === tag1k)) {
      store.rolling.unshift(mkEntry('rolling_1k', tag1k));
      store.rolling = store.rolling.slice(0, 5);
      changed = true;
    }
  } else {
    const tag6m = '6m_' + halfYr;
    if (!store.permanent.some(e => e.eventType === 'milestone_6m' && e.bucketTag === tag6m)) {
      store.permanent.unshift(mkEntry('milestone_6m', tag6m));
      changed = true;
    }
    const tagMo = 'mo_' + ym;
    if (!store.rolling.some(e => e.bucketTag === tagMo)) {
      store.rolling.unshift(mkEntry('rolling_mo', tagMo));
      store.rolling = store.rolling.slice(0, 5);
      changed = true;
    }
  }

  store.vin = vin;
  store.vehicleName = vehicleName || store.vehicleName || vin;
  store.carKey = carKeyFromVin_(vin, store.vehicleName);
  store.lastStatus = vitals.status;
  store.lastDtcsKey = curDtcsKey;
  store.lastDrive = {
    ts: dt.getTime(),
    date: Utilities.formatDate(dt, 'America/New_York', 'yyyy-MM-dd HH:mm'),
    odo: odo != null ? odo : (store.lastDrive ? store.lastDrive.odo : null),
    status: vitals.status,
    dtcs: vitals.dtcs,
    reasons: vitals.reasons || [],
    metrics: vitals.metrics
  };
  store.updatedAt = new Date().toISOString();
  return { changed, newManifested, new5kTag, bucket5k };
}

function updateHealthSummaryFromBatch_(logsFolder, vin, vehicleName, payload) {
  const sumFolder = getSummaryFolder_(logsFolder);
  const res = readSummaryFile_(sumFolder, vin);
  const store = res.store || {
    vin: vin,
    carKey: carKeyFromVin_(vin, vehicleName),
    vehicleName: vehicleName,
    permanent: [],
    rolling: [],
    lastStatus: 'healthy',
    lastDtcsKey: ''
  };

  // Capture owner email preferences whenever sent along with telemetry
  const incomingEmail = String(payload.ownerEmail || (payload.meta && payload.meta.ownerEmail) || '').trim().toLowerCase();
  const incomingName = String(payload.ownerName || (payload.meta && payload.meta.ownerName) || '').trim();
  const incomingEnabled = (payload.emailEnabled !== undefined)
    ? Boolean(payload.emailEnabled)
    : ((payload.meta && payload.meta.emailEnabled !== undefined) ? Boolean(payload.meta.emailEnabled) : undefined);

  let prefsChanged = false;
  if (isAllowedReportEmail_(incomingEmail) && store.ownerEmail !== incomingEmail) {
    store.ownerEmail = incomingEmail;
    prefsChanged = true;
  }
  if (incomingName && store.ownerName !== incomingName) {
    store.ownerName = incomingName;
    prefsChanged = true;
  }
  if (incomingEnabled !== undefined && store.emailEnabled !== incomingEnabled) {
    store.emailEnabled = incomingEnabled;
    prefsChanged = true;
  }

  const vitals = summarizeBatchVitals_(payload.rows || [], payload.dtcs || []);
  const ruleRes = applyTieredHistoryRule_(store, vin, vehicleName, new Date().toISOString(), vitals);

  // Trigger 1: Immediate Post-Drive Event Alert (with 6h dedup per alert signature)
  let emailed = false;
  const canEmail = isAllowedReportEmail_(store.ownerEmail) && store.emailEnabled !== false;
  if (canEmail && ruleRes.newManifested && (vitals.status === 'attention' || vitals.status === 'watch')) {
    const alertSig = vitals.status + '|' + (vitals.dtcs.slice().sort().join(',')) + '|' + (vitals.reasons || []).join(';');
    const nowMs = Date.now();
    const lastAt = Number(store.lastEventAlertAt || 0);
    if (store.lastEventAlertKey !== alertSig || (nowMs - lastAt) >= EMAIL_ALERT_COOLDOWN_MS) {
      try {
        sendEventAlertEmail_(store, vitals);
        store.lastEventAlertKey = alertSig;
        store.lastEventAlertAt = nowMs;
        emailed = true;
      } catch (mailErr) {}
    }
  }

  // Trigger 2: 5,000-Mile Rolling Vehicle Health Report (strictly every 5,000 miles)
  if (canEmail && ruleRes.new5kTag && store.last5kEmailedBucket !== ruleRes.new5kTag) {
    try {
      const svcLog = readServiceLogForVin_(sumFolder, vin);
      send5kMilestoneEmail_(store, ruleRes.bucket5k, svcLog);
      store.last5kEmailedBucket = ruleRes.new5kTag;
      emailed = true;
    } catch (mailErr) {}
  }

  // Always persist when lastDrive, rules, prefs, or email state updated
  if (ruleRes.changed || prefsChanged || emailed || !res.file || (payload.rows && payload.rows.length > 0)) {
    writeSummaryFile_(sumFolder, vin, res.file, store);
  }
}

function sendEventAlertEmail_(store, vitals) {
  const to = store.ownerEmail;
  const greeting = store.ownerName ? ('Hi ' + escapeHtml_(store.ownerName) + ',') : 'Hi,';
  const vName = escapeHtml_(store.vehicleName || store.vin);
  const sevLabel = vitals.status === 'attention' ? 'Action Needed' : 'Watch Alert';
  const subject = '[OBD2 Pro Link] ' + sevLabel + ': ' + (store.vehicleName || store.vin);

  const reasonsHtml = (vitals.reasons && vitals.reasons.length)
    ? '<ul style="margin:8px 0 0 18px;padding:0;color:#334155;">' + vitals.reasons.map(r => '<li style="margin:4px 0;">' + escapeHtml_(r) + '</li>').join('') + '</ul>'
    : '<p style="margin:8px 0 0;color:#334155;">An abnormal reading was detected during your most recent drive.</p>';

  const html = `
    <div style="font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif;max-width:600px;margin:0 auto;color:#0f172a;">
      <div style="background:#0f172a;color:#fff;padding:18px 22px;border-radius:12px 12px 0 0;">
        <div style="font-size:12px;letter-spacing:.08em;text-transform:uppercase;color:#38bdf8;font-weight:700;">OBD2 Pro Link • Post-Drive Event Alert</div>
        <h2 style="margin:6px 0 0;font-size:20px;">${vName}</h2>
        <div style="font-size:12px;color:#94a3b8;margin-top:2px;">VIN: ${escapeHtml_(store.vin)}</div>
      </div>
      <div style="border:1px solid #e2e8f0;border-top:none;padding:20px 22px;border-radius:0 0 12px 12px;background:#ffffff;">
        <p style="margin:0 0 12px;">${greeting}</p>
        <p style="margin:0 0 14px;">An event was detected right after your latest drive:</p>
        <div style="background:#f8fafc;border:1px solid #e2e8f0;border-radius:10px;padding:14px 16px;margin-bottom:16px;">
          <div style="margin-bottom:8px;">Status: ${statusBadgeHtml_(vitals.status)} &nbsp; • &nbsp; Odometer: <strong>${formatMiles_(store.lastDrive && store.lastDrive.odo)}</strong></div>
          ${reasonsHtml}
          <div style="margin-top:10px;font-size:13px;color:#475569;"><strong>Drive Vitals:</strong> ${escapeHtml_(vitals.metrics || 'No metrics recorded')}</div>
        </div>
        <p style="font-size:12px;color:#64748b;margin:0;">You received this alert because Automated Email Reports are enabled for this vehicle in OBD2 Pro Link. You can turn off alerts anytime in the app's Fleet tab.</p>
      </div>
    </div>`;

  MailApp.sendEmail({
    to: to,
    subject: subject,
    htmlBody: html + unsubscribeFooterHtml_(to),
    body: 'OBD2 Pro Link Alert for ' + (store.vehicleName || store.vin) + ' (' + store.vin + '): ' + (vitals.reasons || []).join('; ') + ' | ' + (vitals.metrics || '')
  });
}

function send5kMilestoneEmail_(store, bucket5k, svcLog) {
  const to = store.ownerEmail;
  const greeting = store.ownerName ? ('Hi ' + escapeHtml_(store.ownerName) + ',') : 'Hi,';
  const vName = escapeHtml_(store.vehicleName || store.vin);
  const milestoneStr = formatMiles_(bucket5k);
  const subject = '[OBD2 Pro Link] ' + milestoneStr + ' Vehicle Health Report — ' + (store.vehicleName || store.vin);

  const permRows = (store.permanent || []).slice(0, 10).map(e => `
    <tr>
      <td style="padding:7px 8px;border-bottom:1px solid #e2e8f0;font-size:12px;">${escapeHtml_(e.date || '')}</td>
      <td style="padding:7px 8px;border-bottom:1px solid #e2e8f0;font-size:12px;">${formatMiles_(e.odo)}</td>
      <td style="padding:7px 8px;border-bottom:1px solid #e2e8f0;font-size:12px;">${escapeHtml_(e.eventType || '')}</td>
      <td style="padding:7px 8px;border-bottom:1px solid #e2e8f0;font-size:12px;">${statusBadgeHtml_(e.status)}</td>
      <td style="padding:7px 8px;border-bottom:1px solid #e2e8f0;font-size:12px;color:#475569;">${escapeHtml_(e.metrics || '')}</td>
    </tr>`).join('');

  let svcHtml = '';
  if (svcLog && svcLog.items && typeof svcLog.items === 'object') {
    const entries = Object.keys(svcLog.items).map(k => {
      const it = svcLog.items[k];
      if (!it || !it.lastOdo) return '';
      const dueOdo = Number(it.lastOdo) + Number(it.intervalMi || 0);
      return `<li style="margin:3px 0;font-size:13px;"><strong>${escapeHtml_(it.label || k)}:</strong> last serviced at ${formatMiles_(it.lastOdo)} (next due around ${formatMiles_(dueOdo)})</li>`;
    }).filter(Boolean);
    if (entries.length) {
      svcHtml = `<h3 style="margin:18px 0 8px;font-size:15px;">Service &amp; Wear Log</h3><ul style="margin:0 0 12px 18px;padding:0;color:#334155;">${entries.join('')}</ul>`;
    }
  }

  const html = `
    <div style="font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif;max-width:640px;margin:0 auto;color:#0f172a;">
      <div style="background:#0f172a;color:#fff;padding:18px 22px;border-radius:12px 12px 0 0;">
        <div style="font-size:12px;letter-spacing:.08em;text-transform:uppercase;color:#38bdf8;font-weight:700;">OBD2 Pro Link • 5,000-Mile Vehicle Health Report</div>
        <h2 style="margin:6px 0 0;font-size:20px;">${vName} — ${milestoneStr} Milestone</h2>
        <div style="font-size:12px;color:#94a3b8;margin-top:2px;">VIN: ${escapeHtml_(store.vin)}</div>
      </div>
      <div style="border:1px solid #e2e8f0;border-top:none;padding:20px 22px;border-radius:0 0 12px 12px;background:#ffffff;">
        <p style="margin:0 0 12px;">${greeting}</p>
        <p style="margin:0 0 14px;">Your vehicle just crossed the <strong>${milestoneStr}</strong> mark. Here is your rolling Vehicle Health Report:</p>
        <div style="background:#f8fafc;border:1px solid #e2e8f0;border-radius:10px;padding:14px 16px;margin-bottom:16px;">
          <div>Current Status: ${statusBadgeHtml_(store.lastStatus)} &nbsp; • &nbsp; Latest Odometer: <strong>${formatMiles_(store.lastDrive && store.lastDrive.odo)}</strong></div>
          <div style="margin-top:8px;font-size:13px;color:#475569;"><strong>Latest Vitals:</strong> ${escapeHtml_((store.lastDrive && store.lastDrive.metrics) || 'No metrics recorded')}</div>
        </div>
        <h3 style="margin:16px 0 8px;font-size:15px;">Lifetime Milestones &amp; Events</h3>
        <table style="width:100%;border-collapse:collapse;">
          <thead>
            <tr style="background:#f1f5f9;text-align:left;font-size:11px;text-transform:uppercase;color:#475569;">
              <th style="padding:7px 8px;">Date</th><th style="padding:7px 8px;">Odometer</th><th style="padding:7px 8px;">Milestone</th><th style="padding:7px 8px;">Status</th><th style="padding:7px 8px;">Vitals</th>
            </tr>
          </thead>
          <tbody>${permRows}</tbody>
        </table>
        ${svcHtml}
        <p style="font-size:12px;color:#64748b;margin:16px 0 0;">Sent automatically every 5,000 miles by OBD2 Pro Link. You can update your email or turn off reports anytime in the app's Fleet tab.</p>
      </div>
    </div>`;

  MailApp.sendEmail({
    to: to,
    subject: subject,
    htmlBody: html + unsubscribeFooterHtml_(to),
    body: 'OBD2 Pro Link ' + milestoneStr + ' Vehicle Health Report for ' + (store.vehicleName || store.vin) + ' (' + store.vin + '). Status: ' + store.lastStatus + '. Latest vitals: ' + ((store.lastDrive && store.lastDrive.metrics) || '')
  });
}

function collectVehiclesByEmail_(sumFolder) {
  const byEmail = {};
  const it = sumFolder.getFiles();
  while (it.hasNext()) {
    const f = it.next();
    if (f.getName().indexOf('_health_summary.json') < 0) continue;
    try {
      const store = JSON.parse(f.getBlob().getDataAsString('UTF-8'));
      if (!store || !isAllowedReportEmail_(store.ownerEmail) || store.emailEnabled === false) continue;
      const key = String(store.ownerEmail).trim().toLowerCase();
      if (!byEmail[key]) byEmail[key] = [];
      byEmail[key].push({ file: f, store: store });
    } catch (ignore) {}
  }
  return byEmail;
}

function sendMonthlyDigestEmail_(email, ownerName, items, isTest) {
  const ymLabel = Utilities.formatDate(new Date(), 'America/New_York', 'MMMM yyyy');
  const greeting = ownerName ? ('Hi ' + escapeHtml_(ownerName) + ',') : 'Hi,';
  const subject = isTest
    ? '[OBD2 Pro Link] Test Email — Automated Vehicle Health Reports Active'
    : ('[OBD2 Pro Link] Monthly Vehicle Summary — ' + ymLabel);

  const cardsHtml = (items && items.length)
    ? items.map(x => {
        const s = x.store;
        const ld = s.lastDrive || {};
        const odo = ld.odo != null ? ld.odo : ((s.rolling && s.rolling[0] && s.rolling[0].odo) || (s.permanent && s.permanent[0] && s.permanent[0].odo) || null);
        const next5k = odo != null ? (Math.floor(odo / 5000) + 1) * 5000 : null;
        const dtcLine = (ld.dtcs && ld.dtcs.length)
          ? `<div style="margin-top:6px;font-size:13px;color:#b91c1c;"><strong>Active Faults:</strong> ${escapeHtml_(ld.dtcs.join(', '))}</div>`
          : '';
        return `
          <div style="background:#f8fafc;border:1px solid #e2e8f0;border-radius:10px;padding:14px 16px;margin-bottom:12px;">
            <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:6px;">
              <strong style="font-size:15px;color:#0f172a;">${escapeHtml_(s.vehicleName || s.vin)}</strong>
              &nbsp; ${statusBadgeHtml_(s.lastStatus)}
            </div>
            <div style="font-size:12px;color:#64748b;margin-bottom:8px;">VIN: ${escapeHtml_(s.vin)}</div>
            <div style="font-size:13px;color:#334155;"><strong>Last Drive:</strong> ${escapeHtml_(ld.date || (s.updatedAt ? s.updatedAt.slice(0, 10) : 'No drives yet'))} &nbsp; • &nbsp; <strong>Odometer:</strong> ${formatMiles_(odo)}</div>
            <div style="font-size:13px;color:#475569;margin-top:4px;"><strong>Vitals:</strong> ${escapeHtml_(ld.metrics || 'Waiting for next telemetry sync')}</div>
            ${dtcLine}
            ${next5k ? `<div style="font-size:12px;color:#64748b;margin-top:6px;">Next full 5,000-mile health report at <strong>${formatMiles_(next5k)}</strong></div>` : ''}
          </div>`;
      }).join('')
    : '<div style="background:#f8fafc;border:1px solid #e2e8f0;border-radius:10px;padding:14px 16px;font-size:13px;color:#475569;">Your email is connected! Once you complete your next OBD2 drive, your registered vehicles will appear here automatically.</div>';

  const html = `
    <div style="font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif;max-width:620px;margin:0 auto;color:#0f172a;">
      <div style="background:#0f172a;color:#fff;padding:18px 22px;border-radius:12px 12px 0 0;">
        <div style="font-size:12px;letter-spacing:.08em;text-transform:uppercase;color:#38bdf8;font-weight:700;">OBD2 Pro Link • ${isTest ? 'Test Report' : 'Monthly Vehicle Summary'}</div>
        <h2 style="margin:6px 0 0;font-size:20px;">${isTest ? 'Email Reports Confirmed' : ('Your Fleet Summary — ' + ymLabel)}</h2>
      </div>
      <div style="border:1px solid #e2e8f0;border-top:none;padding:20px 22px;border-radius:0 0 12px 12px;background:#ffffff;">
        <p style="margin:0 0 14px;">${greeting}</p>
        <p style="margin:0 0 16px;">${isTest ? 'Automated reports are active. You will receive a monthly last-drive summary, a full Vehicle Health Report every 5,000 miles, and immediate post-drive alerts if any fault or health event comes up.' : 'Here is the latest drive and health snapshot for the vehicles registered to your account:'}</p>
        ${cardsHtml}
        <p style="font-size:12px;color:#64748b;margin:16px 0 0;">Manage your email or pause reports anytime in the OBD2 Pro Link app under Fleet &rarr; Automated Email Health Reports.</p>
      </div>
    </div>`;

  MailApp.sendEmail({
    to: email,
    subject: subject,
    htmlBody: html + unsubscribeFooterHtml_(email),
    body: 'OBD2 Pro Link Monthly Vehicle Summary (' + ymLabel + ') — ' + (items ? items.length : 0) + ' vehicle(s) registered.'
  });
}

/**
 * Triggered automatically on the 1st of every month at 9 AM ET (via installMonthlyReportTrigger).
 * Sends one consolidated monthly summary email per registered owner email.
 */
function sendMonthlyVehicleReports() {
  const logsFolder = DriveApp.getFolderById(LOGS_FOLDER_ID);
  const sumFolder = getSummaryFolder_(logsFolder);
  const ym = Utilities.formatDate(new Date(), 'America/New_York', 'yyyy-MM');
  const byEmail = collectVehiclesByEmail_(sumFolder);
  let sentCount = 0;

  Object.keys(byEmail).forEach(email => {
    const items = byEmail[email];
    const pending = items.filter(x => x.store.lastMonthlyEmailedYm !== ym);
    if (!pending.length) return;
    const ownerName = (items.find(x => x.store.ownerName) || { store: {} }).store.ownerName || '';
    try {
      sendMonthlyDigestEmail_(email, ownerName, items, false);
      items.forEach(x => {
        x.store.lastMonthlyEmailedYm = ym;
        writeSummaryFile_(sumFolder, x.store.vin, x.file, x.store);
      });
      sentCount++;
    } catch (err) {
      Logger.log('Monthly report failed for ' + email + ': ' + err);
    }
  });
  Logger.log('Monthly vehicle reports sent to ' + sentCount + ' owner(s) for ' + ym);
}

/**
 * Run ONCE in the Apps Script editor to enable automatic monthly email digests
 * (1st of every month at 9 AM ET) and authorize MailApp.
 */
function installMonthlyReportTrigger() {
  ScriptApp.getProjectTriggers().forEach(t => {
    if (t.getHandlerFunction() === 'sendMonthlyVehicleReports') {
      ScriptApp.deleteTrigger(t);
    }
  });
  ScriptApp.newTrigger('sendMonthlyVehicleReports')
    .timeBased()
    .onMonthDay(1)
    .atHour(9)
    .inTimezone('America/New_York')
    .create();
  Logger.log('Installed monthly trigger for sendMonthlyVehicleReports (1st of month, 9 AM ET).');
}

/**
 * Optional helper: Run once in Apps Script editor to send yourself a sample report right now.
 */
function sendTestEmailToSelf() {
  const me = Session.getActiveUser().getEmail();
  const logsFolder = DriveApp.getFolderById(LOGS_FOLDER_ID);
  const sumFolder = getSummaryFolder_(logsFolder);
  const owned = collectVehiclesByEmail_(sumFolder)[me.toLowerCase()] || [];
  sendMonthlyDigestEmail_(me, '', owned, true);
  Logger.log('Sent test report to ' + me);
}

/**
 * Run once manually from the Apps Script editor to backfill _Health_Summaries
 * from all existing .jsonl logs in ODB2 FDD / 02 Logs.
 */
function backfillAllHealthSummaries() {
  const folder = DriveApp.getFolderById(LOGS_FOLDER_ID);
  const sumFolder = getSummaryFolder_(folder);
  const files = [];
  const it = folder.getFiles();
  while (it.hasNext()) {
    const f = it.next();
    if (f.getName().endsWith('.jsonl') && f.getName().indexOf('T10SNIFF') < 0) {
      files.push(f);
    }
  }
  files.sort((a, b) => a.getDateCreated().getTime() - b.getDateCreated().getTime());

  const storesByVin = {};
  files.forEach(f => {
    try {
      const lines = f.getBlob().getDataAsString('UTF-8').split('\n');
      let vin = '', vehicleName = '', firstTs = f.getDateCreated().toISOString();
      const rows = [], dtcs = [];
      lines.forEach(ln => {
        if (!ln.trim()) return;
        const obj = JSON.parse(ln);
        if (obj.type === 'meta') {
          if (obj.vin) vin = String(obj.vin).toUpperCase().trim();
          if (obj.vehicleName) vehicleName = obj.vehicleName;
          if (obj.ts) firstTs = obj.ts;
        } else if (obj.type === 'telemetry') {
          rows.push(obj);
        } else if (obj.type === 'dtcs' && Array.isArray(obj.dtcs)) {
          obj.dtcs.forEach(c => { if (dtcs.indexOf(c) < 0) dtcs.push(c); });
        }
      });
      if (!vin || vin.length < 11) return;
      if (!storesByVin[vin]) {
        // Preserve any existing ownerEmail/emailEnabled already saved on this VIN
        const prev = readSummaryFile_(sumFolder, vin).store || {};
        storesByVin[vin] = {
          vin: vin,
          carKey: carKeyFromVin_(vin, vehicleName),
          vehicleName: vehicleName || vin,
          ownerEmail: prev.ownerEmail || '',
          ownerName: prev.ownerName || '',
          emailEnabled: prev.emailEnabled !== false,
          last5kEmailedBucket: prev.last5kEmailedBucket || '',
          lastMonthlyEmailedYm: prev.lastMonthlyEmailedYm || '',
          permanent: [],
          rolling: [],
          lastStatus: 'healthy',
          lastDtcsKey: ''
        };
      }
      const vitals = summarizeBatchVitals_(rows, dtcs);
      applyTieredHistoryRule_(storesByVin[vin], vin, vehicleName, firstTs, vitals);
    } catch (e) {}
  });

  Object.keys(storesByVin).forEach(vin => {
    const res = readSummaryFile_(sumFolder, vin);
    writeSummaryFile_(sumFolder, vin, res.file, storesByVin[vin]);
  });
  Logger.log('Backfilled health summaries for ' + Object.keys(storesByVin).length + ' vehicle(s).');
}
