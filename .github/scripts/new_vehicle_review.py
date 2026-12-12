"""New-vehicle discovery review (Claude 2026-12-11, v5.8.7).

For each Supabase discovery flag with status 'new':
  1. build a summary of what the car answered (protocol, supported PIDs per computer, modules,
     Mode 06 tests) and what its drives recorded,
  2. look for a community signal set for the model in the OBDb project on GitHub,
  3. open an issue labelled `claude` + `new-vehicle` with an evaluation checklist,
  4. mark the flag 'queued' with the issue number.
Never prints tokens. Only standard library.
"""
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request

GH = "https://api.github.com"
REPO = os.environ["REPO"]
GH_TOKEN = os.environ["GITHUB_TOKEN"]
FLAGS_URL = os.environ["FLAGS_URL"]

PID_NAMES = {
    0x04: "load", 0x05: "coolant", 0x06: "STFT B1", 0x07: "LTFT B1", 0x08: "STFT B2", 0x09: "LTFT B2",
    0x0A: "fuel pressure", 0x0B: "MAP", 0x0C: "rpm", 0x0D: "speed", 0x0E: "timing", 0x0F: "IAT", 0x10: "MAF",
    0x11: "throttle", 0x14: "O2 B1S1 V", 0x15: "O2 B1S2 V", 0x1F: "run time", 0x21: "dist w/ MIL",
    0x22: "fuel rail P (rel)", 0x23: "fuel rail P", 0x24: "O2S1 lambda", 0x2C: "cmd EGR", 0x2E: "cmd EVAP purge",
    0x2F: "fuel level", 0x30: "warm-ups since clear", 0x31: "dist since clear", 0x32: "EVAP vapor P",
    0x33: "baro", 0x34: "O2S1 lambda+current", 0x3C: "cat temp B1S1", 0x3D: "cat temp B2S1", 0x3E: "cat temp B1S2",
    0x42: "module voltage", 0x43: "abs load", 0x44: "cmd lambda", 0x45: "rel throttle", 0x46: "ambient",
    0x47: "throttle B", 0x49: "pedal D", 0x4A: "pedal E", 0x4C: "cmd throttle", 0x4D: "time w/ MIL",
    0x4E: "time since clear", 0x51: "fuel type", 0x52: "ethanol %", 0x59: "fuel rail P abs", 0x5A: "rel pedal",
    0x5B: "hybrid battery life", 0x5C: "oil temp", 0x5E: "fuel rate", 0x61: "driver torque", 0x62: "actual torque",
    0x63: "reference torque", 0xA4: "gear", 0xA6: "odometer",
}


def http(method, url, token=None, body=None, gh=False):
    req = urllib.request.Request(url, method=method)
    if gh:
        req.add_header("Authorization", f"Bearer {GH_TOKEN}")
        req.add_header("Accept", "application/vnd.github+json")
    elif token:
        req.add_header("Authorization", f"Bearer {token}")
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, data, timeout=30) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        return e.code, None


def oidc_token():
    url = os.environ.get("ACTIONS_ID_TOKEN_REQUEST_URL")
    tok = os.environ.get("ACTIONS_ID_TOKEN_REQUEST_TOKEN")
    if not url or not tok:
        sys.exit("No OIDC token available (needs permissions: id-token: write).")
    req = urllib.request.Request(url + "&audience=obd2-vehicle-flags")
    req.add_header("Authorization", f"Bearer {tok}")
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.loads(r.read())["value"]


def decode_bitmaps(bitmaps):
    """{"7E8": {"00": "BE1FA813", "20": ...}} -> {"7E8": [pid, ...]}"""
    out = {}
    for ecu, pages in (bitmaps or {}).items():
        pids = []
        for base_hex, mask_hex in (pages or {}).items():
            try:
                base, mask = int(base_hex, 16), int(mask_hex, 16)
            except (TypeError, ValueError):
                continue
            pids += [base + 1 + i for i in range(32) if mask >> (31 - i) & 1 and (base + 1 + i) % 0x20]
        out[ecu] = sorted(set(pids))
    return out


def obdb_lookup(make, model):
    if not make or not model:
        return None
    name = f"{make.strip().title().replace(' ', '-')}-{model.strip().split(' ')[0].title()}"
    code, info = http("GET", f"{GH}/repos/OBDb/{urllib.parse.quote(name)}", gh=True)
    return info.get("html_url") if code == 200 and info else None


def issue_body(f):
    caps = f.get("capabilities") or {}
    lines = [
        f"**{f.get('model_year') or '?'} {f.get('make') or '?'} {f.get('model') or ''}** — first seen {f.get('first_seen_at', '')[:10]}",
        f"Why flagged: `{f['reason']}` · maker code `{f.get('wmi') or '?'}` · cars of this type: {f.get('vehicles_seen', 1)} · drives uploaded: {f.get('drives', 0)}",
        f"Flag id {f['id']} (`{f['platform_key']}`) in Supabase table `vehicle_discovery_flags`.",
        "",
        "### What the car answered",
        f"- Protocol: `{caps.get('protocol') or 'not reported yet'}`" + (" (29-bit CAN)" if caps.get("bus29") else ""),
    ]
    for ecu, pids in decode_bitmaps(caps.get("pid_bitmaps")).items():
        names = [PID_NAMES.get(p, f"{p:02X}") for p in pids]
        lines.append(f"- Computer `{ecu}`: {len(pids)} standard PIDs — " + ", ".join(names))
    mods = caps.get("modules") or []
    if mods:
        on = [m for m in mods if m.get("online")]
        lines.append(f"- Module scan: {len(on)} of {len(mods)} answered — " +
                     ", ".join(f"{m.get('name')} (`{m.get('hdr')}`)" for m in on))
        probes = [p for m in on for p in (m.get("probes") or [])]
        if probes:
            lines.append(f"- Extra data requests that answered: " +
                         ", ".join(f"`{p.get('hdr')}:{p.get('req')}` ({p.get('len')} bytes)" for p in probes[:40]))
    else:
        lines.append("- Module scan: not run yet (ask the driver to tap **Scan all modules**)")
    m06 = caps.get("mode06") or {}
    if m06:
        lines.append(f"- Mode 06 tests: {', '.join(sorted(m06.keys()))}")
    sig = f.get("signals") or []
    if sig:
        lines += ["", "### Recorded on drives (top 25)"]
        for s in sig[:25]:
            lines.append(f"- `{s['signal']}` n={s['n']} min={s.get('min')} max={s.get('max')}")
    dtcs = sorted({d["code"] for d in (f.get("dtcs") or [])})
    if dtcs:
        lines += ["", f"Trouble codes seen: {', '.join(dtcs)}"]
    obdb = obdb_lookup(f.get("make"), f.get("model"))
    lines += ["", "### Known extra signals",
              f"- OBDb community signal set: {obdb}" if obdb else "- No OBDb signal set found for this make/model name"]
    lines += [
        "", "### Evaluate (Claude)",
        "- [ ] Compare the supported PIDs with what the app polls; add any it skips",
        "- [ ] Check the module scan against the maker map in `VEHICLE_TOPOLOGY_PROFILES`; fix addresses that never answer",
        "- [ ] From the OBDb set / maker docs, pick the extra readings worth adding (transmission temp, odometer, TPMS, battery, oil temp, per-cylinder misfires)",
        "- [ ] Add them as probes first; confirm on a real drive before turning them on for everyone",
        "- [ ] Set the flag to `done` (or `ignored`) with a note",
        "", "_Opened automatically by `new_vehicle_review.yml`. No VIN, owner or location data is included._",
    ]
    return "\n".join(lines)


def ensure_label():
    code, _ = http("GET", f"{GH}/repos/{REPO}/labels/new-vehicle", gh=True)
    if code == 404:
        http("POST", f"{GH}/repos/{REPO}/labels", gh=True,
             body={"name": "new-vehicle", "color": "0e8a16", "description": "A make/model/year seen for the first time"})


def main():
    tok = oidc_token()
    code, data = http("GET", FLAGS_URL + "?status=new", token=tok)
    if code != 200 or data is None:
        sys.exit(f"vehicle-flags returned {code}")
    flags = data.get("flags") or []
    print(f"{len(flags)} new vehicle flag(s)")
    if not flags:
        return
    ensure_label()
    for f in flags:
        title = f"New vehicle: {f.get('model_year') or '?'} {f.get('make') or f.get('wmi') or '?'} {f.get('model') or ''}".strip()
        code, issue = http("POST", f"{GH}/repos/{REPO}/issues", gh=True,
                           body={"title": title, "body": issue_body(f), "labels": ["claude", "new-vehicle"]})
        if code != 201 or not issue:
            print(f"  could not open issue for flag {f['id']} ({code})")
            continue
        http("POST", FLAGS_URL, token=tok, body={"id": f["id"], "status": "queued", "github_issue": issue["number"]})
        print(f"  flag {f['id']} -> issue #{issue['number']}: {title}")


if __name__ == "__main__":
    main()
