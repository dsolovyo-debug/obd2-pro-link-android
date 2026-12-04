#!/usr/bin/env python3
"""Pure-GitHub Google Drive -> Repo sync script for obd2-pro-link-android.
Authenticates read-only using GDRIVE_SERVICE_ACCOUNT_JSON (Google Cloud Service Account).
"""
from __future__ import annotations

import io
import json
import os
import pathlib
import re
import sys
from google.oauth2 import service_account
from googleapiclient.discovery import build
from googleapiclient.http import MediaIoBaseDownload

CONFIG = {
  "mode": "folder_map",
  "mappings": [
    {
      "folder_id": "1Aa1G-AnZ4ZHfujdAwGWUrsCe8MWESjDQ",
      "dest_dir": "app/src/main/assets"
    },
    {
      "folder_id": "192UdLRdbZY7x-_eBImn4n5RswvVRTVlJ",
      "dest_dir": "app/src/main/java/com/dmitry/obd2prolink"
    },
    {
      "folder_id": "1ceT9f3G_zee8l4Vo_HASSunBrh_H0dQ3",
      "dest_dir": "."
    }
  ]
}


def _version_key(f):
    """Highest version in the file name wins; Drive modifiedTime only breaks ties (Claude 2026-11-30).
    'Newest modified' alone let an older copy win whenever it was touched in Drive."""
    m = re.search(r"[_-]v(\d+(?:\.\d+)*)", f["name"])
    ver = tuple(int(x) for x in m.group(1).split(".")) if m else ()
    return (ver, f["modifiedTime"])


def _inside(root, target):
    """Refuse a Drive file name that would write outside its destination folder."""
    t = target.resolve()
    if t != root and root not in t.parents:
        raise RuntimeError(f"Unsafe destination path: {target}")
    return t


def get_drive_service():
    raw = os.environ.get("GDRIVE_SERVICE_ACCOUNT_JSON", "").strip()
    if not raw:
        raise RuntimeError("Missing GDRIVE_SERVICE_ACCOUNT_JSON secret in GitHub repository settings.")
    info = json.loads(raw)
    creds = service_account.Credentials.from_service_account_info(
        info, scopes=["https://www.googleapis.com/auth/drive.readonly"]
    )
    return build("drive", "v3", credentials=creds, cache_discovery=False)


def list_folder_files(service, folder_id: str) -> list[dict]:
    items = []
    page_token = None
    q = f"'{folder_id}' in parents and trashed = false and mimeType != 'application/vnd.google-apps.folder'"
    while True:
        resp = service.files().list(
            q=q,
            fields="nextPageToken, files(id, name, modifiedTime, mimeType)",
            pageSize=100,
            pageToken=page_token,
        ).execute()
        items.extend(resp.get("files", []))
        page_token = resp.get("nextPageToken")
        if not page_token:
            break
    return items


def download_file(service, file_id: str, dest: pathlib.Path) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    req = service.files().get_media(fileId=file_id)
    buf = io.BytesIO()
    downloader = MediaIoBaseDownload(buf, req)
    done = False
    while not done:
        _, done = downloader.next_chunk()
    dest.write_bytes(buf.getvalue())


def main() -> int:
    repo_root = pathlib.Path(".").resolve()
    service = get_drive_service()

    if CONFIG["mode"] == "folder_map":
        for m in CONFIG["mappings"]:
            files = list_folder_files(service, m["folder_id"])
            dest_dir = repo_root / m["dest_dir"]
            # Same name twice in one Drive folder (e.g. a corrected re-upload next to a file this
            # connector can't overwrite): keep only the newest, so the result doesn't depend on
            # Drive's listing order (Claude 2026-12-04).
            newest_by_name = {}
            for f in files:
                cur = newest_by_name.get(f["name"])
                if cur is None or f["modifiedTime"] > cur["modifiedTime"]:
                    newest_by_name[f["name"]] = f
            for f in newest_by_name.values():
                if f["mimeType"].startswith("application/vnd.google-apps."):
                    continue
                target = _inside(repo_root, dest_dir / f["name"])
                print(f"Syncing {f['name']} -> {target}")
                download_file(service, f["id"], target)
    elif CONFIG["mode"] == "newest_file":
        pat = re.compile(CONFIG["pattern"], re.IGNORECASE)
        files = [
            f for f in list_folder_files(service, CONFIG["folder_id"])
            if pat.match(f["name"]) and not f["mimeType"].startswith("application/vnd.google-apps.")
        ]
        if not files:
            raise RuntimeError("No matching source file found in Drive folder.")
        newest = max(files, key=_version_key)
        target = repo_root / CONFIG["dest_path"]
        print(f"Syncing newest {newest['name']} -> {target}")
        download_file(service, newest["id"], target)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
