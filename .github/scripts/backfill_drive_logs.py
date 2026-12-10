"""One-time backfill: the owner's drive logs in Google Drive -> Supabase (via the ingest function).

Reads every *.jsonl drive log in the Drive logs folder with the same service account the
Drive->GitHub sync uses (read-only), builds one summary per drive exactly like the app does
(TelemetryUploader.kt), and posts it to the ingest function under a fixed "owner backfill"
install id. Skips demo / not-connected sessions and logs with fewer than 5 telemetry rows.
Safe to re-run: the server upserts on (install_id, client_session).
Claude 2026-12-07.
"""
from __future__ import annotations

import io
import json
import os
import re
import sys
import urllib.request

from google.oauth2 import service_account
from googleapiclient.discovery import build
from googleapiclient.http import MediaIoBaseDownload

LOGS_FOLDER = "1zr6IOBd7hx2CmN-ztKEIhcn71wQaWhJu"
INGEST = "https://clckvuwcxfotwgmcvxfh.supabase.co/functions/v1/ingest"
PUBLISHABLE_KEY = "sb_publishable_XvALcKIGiNFTZ8GINGCB7Q_3q6DJzOv"   # public by design
OWNER_INSTALL_ID = "0b2d0001-0d0f-4a11-8b0c-000000000001"            # fixed id for the owner's backfilled history
CONSENT = "owner-backfill-2026-12-07"
DTC_RE = re.compile(r"^[PCBU][0-9A-F]{4}$")


def drive():
    info = json.loads(os.environ["GDRIVE_SERVICE_ACCOUNT_JSON"])
    creds = service_account.Credentials.from_service_account_info(info, scopes=["https://www.googleapis.com/auth/drive.readonly"])
    return build("drive", "v3", credentials=creds, cache_discovery=False)


def list_logs(svc):
    out, token = [], None
    while True:
        r = svc.files().list(q=f"'{LOGS_FOLDER}' in parents and trashed = false and name contains '.jsonl'",
                             fields="nextPageToken, files(id, name, size)", pageSize=1000, pageToken=token,
                             supportsAllDrives=True, includeItemsFromAllDrives=True).execute()
        out += r.get("files", [])
        token = r.get("nextPageToken")
        if not token:
            return out


def download(svc, fid) -> str:
    buf = io.BytesIO()
    dl = MediaIoBaseDownload(buf, svc.files().get_media(fileId=fid, supportsAllDrives=True))
    done = False
    while not done:
        _, done = dl.next_chunk()
    return buf.getvalue().decode("utf-8", "replace")


def summarize(name: str, text: str):
    meta, rows, dtcs = {}, [], set()
    for line in text.splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            o = json.loads(line)
        except Exception:
            continue
        t = o.get("type")
        if t == "meta" and not meta:
            meta = o
        elif t == "dtcs":
            for c in o.get("dtcs") or []:
                c = str((c.get("code") if isinstance(c, dict) else c) or "").upper()[:5]
                if DTC_RE.match(c):
                    dtcs.add(c)
        elif t in ("telemetry", "row", None) and "ts" in o:
            rows.append(o)
    device = str(meta.get("device", ""))
    if len(rows) < 5 or "disconnected" in device.lower() or "demo" in device.lower():
        return None
    stats = {}
    def put(k, v):
        a = stats.setdefault(k, [0, v, v, 0.0])
        a[0] += 1; a[1] = min(a[1], v); a[2] = max(a[2], v); a[3] += v
    num = lambda v: v if isinstance(v, (int, float)) and not isinstance(v, bool) else None
    last_rpm = last_mph = None
    for r in rows:
        for k, v in r.items():
            if k in ("ts", "type") or num(v) is None:
                continue
            put(k, v)
        # Derived signals for the Scan root-cause card (same rules as the phone app's SessionStats).
        if num(r.get("rpm")) is not None: last_rpm = r["rpm"]
        if num(r.get("mph")) is not None: last_mph = r["mph"]
        stft, ltft, volts = num(r.get("stft")), num(r.get("ltft")), num(r.get("volts"))
        if stft is not None and ltft is not None and last_rpm is not None:
            if 400 < last_rpm < 1050 and (last_mph is None or last_mph < 3): put("trimIdle", stft + ltft)
            elif last_rpm >= 1600: put("trimLoad", stft + ltft)
        if volts is not None and 6.0 <= volts <= 18.0 and last_rpm is not None:
            if last_rpm > 500: put("voltsRun", volts)
            elif last_rpm < 100: put("voltsRest", volts)
    vin = str(meta.get("vin") or "").upper()
    vname = str(meta.get("vehicleName") or (meta.get("vehicle") or {}).get("name") or "")
    parts = vname.split()
    year = int(parts[0]) if parts and parts[0].isdigit() and 1980 <= int(parts[0]) <= 2100 else None
    make = parts[1] if year and len(parts) > 1 else (parts[0] if parts and not year else None)
    model = " ".join(parts[2 if year else 1:])[:64] or None
    ts = [r["ts"] for r in rows if isinstance(r.get("ts"), str)]
    started = min(ts) if ts else meta.get("ts")
    odo = stats.get("odometerMi", [0, None, None])[2]
    session = os.path.splitext(name)[0][:80]
    from datetime import datetime
    def p(t):
        return datetime.fromisoformat(t.replace("Z", "+00:00"))
    dur = int((p(max(ts)) - p(min(ts))).total_seconds()) if len(ts) > 1 else None
    vehicle = {k: v for k, v in {"vin": vin if len(vin) >= 11 else None, "model_year": year, "make": make, "model": model}.items() if v}
    return {
        "install_id": OWNER_INSTALL_ID, "consent_version": CONSENT, "consented_at": "2026-12-07T00:00:00Z",
        "app_version": "backfill", "vehicle": vehicle,
        "session": {"client_session": session, "started_at": started, "duration_s": dur, "odometer_mi": odo,
                    "sample_count": len(rows), "watch_mode": False, "fault_mode": False},
        "signal_stats": {k: {"n": a[0], "min": a[1], "max": a[2], "avg": a[3] / a[0]} for k, a in stats.items() if a[0]},
        "dtcs": [{"code": c, "kind": "stored"} for c in sorted(dtcs)],
    }


def post(payload) -> int:
    req = urllib.request.Request(INGEST, data=json.dumps(payload).encode(), method="POST", headers={
        "Content-Type": "application/json", "apikey": PUBLISHABLE_KEY, "Authorization": f"Bearer {PUBLISHABLE_KEY}"})
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return r.status
    except urllib.error.HTTPError as e:
        print("   ", e.code, e.read()[:200])
        return e.code


def main():
    svc = drive()
    files = sorted(list_logs(svc), key=lambda f: f["name"])
    print(f"{len(files)} log files")
    sent = skipped = failed = 0
    only = [x.strip() for x in os.environ.get("ONLY", "").split(",") if x.strip()]
    if only:
        files = [f for f in files if any(f["name"].startswith(o) for o in only)]
        print(f"ONLY filter: {len(files)} files")
    for f in files:
        s, err = None, None
        for attempt in range(4):   # long rate-limit waits can leave the Drive connection dead; rebuild and retry
            try:
                s = summarize(f["name"], download(svc, f["id"])); err = None; break
            except Exception as e:
                err = e; import time; time.sleep(5 * (attempt + 1)); svc = drive()
        if err is not None:
            print("ERR ", f["name"], err); failed += 1; continue
        if not s:
            skipped += 1; continue
        code, tries = post(s), 0
        while code == 429 and tries < 30:   # server allows 30 drives per hour per install
            import time; time.sleep(300); tries += 1; code = post(s)
        ok = 200 <= code < 300
        sent += ok; failed += (not ok)
        print("OK  " if ok else f"FAIL {code}", f["name"], s["session"]["sample_count"], "rows", len(s["dtcs"]), "codes")
    print(f"sent {sent}, skipped {skipped} (demo / not connected / under 5 rows), failed {failed}")
    sys.exit(1 if failed and not sent else 0)


if __name__ == "__main__":
    main()
