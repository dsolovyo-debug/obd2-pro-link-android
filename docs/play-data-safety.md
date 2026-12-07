# Google Play Console — Data Safety Form Guide (OBD2 Pro Link)

Updated: **2026-12-07** (matches UI **v5.4.0** & updated `privacy.html`).
Use these answers in **Play Console → App content → Data safety** before starting Closed Testing.

---

## 1. Overview Questions

| Question | Answer | Notes |
|---|---|---|
| Does your app collect or share any of the required user data types? | **Yes** | Opt-in anonymous drive summaries, opt-in email reports, optional Ask AI, and Play purchase verification. |
| Is all of the user data collected by your app encrypted in transit? | **Yes** | All traffic to Supabase, Google Gemini API, NHTSA vPIC, and Google Play uses HTTPS/TLS. |
| Do you provide a way for users to request that their data is deleted? | **Yes** | In-app **Settings → Preferences → Delete my shared data** (calls `delete-my-data`) + email contact `dsolovyo@gmail.com`. |
| Account creation required? | **No** | App uses a random per-install UUID (`install_id`); no login or account creation required. |

---

## 2. Data Types to Declare

### A. Personal info → **Email address**
- **Collected:** Yes (optional — only if user opts into Automated Email Health Reports)
- **Shared:** No (sent only to Resend as our email delivery processor, which is a service provider exemption under Play policy)
- **Processed ephemerally:** No (stored in `email_report_prefs` until user unsubscribes or taps Delete my shared data)
- **Required or optional:** **Optional** (user can choose whether to provide it)
- **Purposes:** **App functionality** (monthly digests, 5,000-mile reports, post-drive fault alerts)

### B. Personal info → **Name**
- **Collected:** Yes (optional — greeting name in Automated Email Health Reports)
- **Shared:** No
- **Processed ephemerally:** No
- **Required or optional:** **Optional**
- **Purposes:** **App functionality**

### C. Financial info → **Purchase history**
- **Collected:** Yes (Google Play purchase tokens / product IDs / entitlement state verified server-side for Pro & AI Add-on)
- **Shared:** No
- **Processed ephemerally:** No
- **Required or optional:** **Optional** (only if user purchases Pro or AI Add-on)
- **Purposes:** **App functionality**, **Fraud prevention, security, and compliance**

### D. Device or other IDs → **Device or other IDs**
- **Collected:** Yes (app-generated random UUID `install_id` used to link drive summaries, email preferences, AI rate limits, and Play entitlements)
- **Shared:** No
- **Processed ephemerally:** No
- **Required or optional:** **Optional** for telemetry/email/AI/purchases (not sent off-device unless user uses an online feature)
- **Purposes:** **App functionality**, **Analytics** (only when user opts into anonymous car data), **Fraud prevention, security, and compliance** (rate limiting)

### E. App info and performance → **Diagnostics** (or **Other app performance data** / **User-generated content** for Ask AI)
- **Vehicle diagnostic summaries (opt-in):**
  - Declare under **App info and performance → Diagnostics** (and/or **App activity → Other actions**):
  - **Collected:** Yes (only when user turns on *Share anonymous car data* — off by default; 11-char partial VIN, make/model/year, rounded odometer, per-signal min/max/avg, fault codes).
  - **Shared:** No
  - **Required or optional:** **Optional**
  - **Purposes:** **Analytics**, **App functionality** (vehicle health history & model-level fault detection)
- **Ask AI prompts:**
  - Declare under **App activity → In-app search history** or **Messages / Other user-generated content** if Play prompts for AI inputs:
  - **Collected:** Yes (only when user taps Ask AI)
  - **Processed ephemerally:** **Yes** (question text is forwarded to Google Gemini API to generate an answer and is **never stored** on our servers; only token counts are logged)
  - **Shared:** No (Google Gemini API acts as our service provider)
  - **Required or optional:** **Optional**
  - **Purposes:** **App functionality**

---

## 3. Data Types Explicitly **NOT** Collected (Leave Unchecked)
- **Location** (Approximate or Precise): **No** — Android 8–11 BLE scan permission is never used to collect or transmit GPS.
- **Contacts, Photos/Videos, Audio, Files/Docs, Calendar, SMS/Call Logs, Health & Fitness, Web Browsing:** **No**.
- **Advertising ID / Third-party Ad SDKs:** **No**.

---

## 4. Privacy Policy URL to Paste in Play Console
- `https://dsolovyo-debug.github.io/obd2-pro-link-android/privacy.html`
- Make sure this PR is merged to `main` so GitHub Pages serves the updated `privacy.html` before submitting the Data safety form.
