#!/usr/bin/env python3
"""Bump the version, build a signed release bundle and publish it to the Play internal test track.

Usage:
    python scripts/release.py [--notes "What's new"] [--version-name 0.5] [--draft]
                              [--no-bump] [--no-upload]

Needs:
  * keystore.properties in the project root or ~/.android/ (or the <ENV_PREFIX>STORE_FILE /
    _STORE_PASSWORD / _KEY_ALIAS / _KEY_PASSWORD env vars) for signing.
  * A Google Play service-account JSON key: path in PLAY_SERVICE_ACCOUNT_JSON, else
    play-service-account.json in the project root or ~/.android/.
  * pip install -r scripts/requirements.txt
"""
import argparse
import os
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
GRADLE_FILE = ROOT / "app" / "build.gradle.kts"
BUNDLE = ROOT / "app" / "build" / "outputs" / "bundle" / "release" / "app-release.aab"
HOME_ANDROID = Path.home() / ".android"
ENV_PREFIX = "MWDRIVE_"  # env-var prefix the Gradle signing config reads
TRACK = "internal"


def read_version(text):
    code = int(re.search(r"versionCode\s*=\s*(\d+)", text).group(1))
    name = re.search(r'versionName\s*=\s*"([^"]*)"', text).group(1)
    return code, name


def next_name(name):
    # 0.3 -> 0.4, 1.2.9 -> 1.2.10; anything without a trailing number stays as is
    m = re.search(r"(\d+)(?!.*\d)", name)
    if not m:
        return name
    return name[: m.start()] + str(int(m.group(1)) + 1) + name[m.end():]


def bump(version_name=None):
    text = GRADLE_FILE.read_text(encoding="utf-8")
    code, name = read_version(text)
    new_code, new_name = code + 1, version_name or next_name(name)
    text = re.sub(r"versionCode\s*=\s*\d+", f"versionCode = {new_code}", text, count=1)
    text = re.sub(r'versionName\s*=\s*"[^"]*"', f'versionName = "{new_name}"', text, count=1)
    GRADLE_FILE.write_text(text, encoding="utf-8")
    print(f"Version {name} ({code}) -> {new_name} ({new_code})")
    return new_code, new_name


def package_name():
    return re.search(r'applicationId\s*=\s*"([^"]+)"', GRADLE_FILE.read_text(encoding="utf-8")).group(1)


def check_signing():
    if any((d / "keystore.properties").exists() for d in (ROOT, HOME_ANDROID))             or os.environ.get(ENV_PREFIX + "STORE_FILE"):
        return
    sys.exit("No signing config: create keystore.properties (see keystore.properties.example) "
             f"in the project root or {HOME_ANDROID}, or set the {ENV_PREFIX}* env vars.")


def service_account_file():
    env = os.environ.get("PLAY_SERVICE_ACCOUNT_JSON")
    candidates = [Path(env)] if env else [ROOT / "play-service-account.json",
                                          HOME_ANDROID / "play-service-account.json"]
    for path in candidates:
        if path.exists():
            return path
    sys.exit("Service-account key not found (looked in: "
             + ", ".join(map(str, candidates)) + "). Set PLAY_SERVICE_ACCOUNT_JSON.")


def build():
    gradlew = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
    subprocess.run([str(gradlew), ":app:bundleRelease"], cwd=ROOT, check=True)
    if not BUNDLE.exists():
        sys.exit(f"Build finished but {BUNDLE} is missing.")
    print(f"Built {BUNDLE}")


def upload(code, name, notes, draft, key_file):
    package = package_name()
    import httplib2
    from google.oauth2 import service_account
    from google_auth_httplib2 import AuthorizedHttp
    from googleapiclient.discovery import build as api
    from googleapiclient.http import MediaFileUpload

    creds = service_account.Credentials.from_service_account_file(
        str(key_file), scopes=["https://www.googleapis.com/auth/androidpublisher"])
    # Long timeout: big bundles take a while to upload and for Play to process on commit.
    raw_http = httplib2.Http(timeout=600)
    raw_http.redirect_codes = raw_http.redirect_codes - {308}  # 308 = resumable-upload progress
    http = AuthorizedHttp(creds, http=raw_http)
    edits = api("androidpublisher", "v3", http=http, cache_discovery=False).edits()

    edit_id = edits.insert(packageName=package, body={}).execute()["id"]
    media = MediaFileUpload(str(BUNDLE), mimetype="application/octet-stream",
                            chunksize=8 * 1024 * 1024, resumable=True)
    request = edits.bundles().upload(packageName=package, editId=edit_id, media_body=media)
    size_mb = BUNDLE.stat().st_size / 1e6
    uploaded = None
    while uploaded is None:
        status, uploaded = request.next_chunk(num_retries=5)
        if status:
            print(f"  uploading {status.progress() * size_mb:.0f} / {size_mb:.0f} MB", flush=True)
    print(f"Uploaded bundle, versionCode {uploaded['versionCode']}")

    release = {
        "name": f"{name} ({code})",
        "versionCodes": [str(uploaded["versionCode"])],
        "status": "draft" if draft else "completed",
    }
    if notes:
        release["releaseNotes"] = [{"language": "en-US", "text": notes}]
    edits.tracks().update(packageName=package, editId=edit_id, track=TRACK,
                          body={"track": TRACK, "releases": [release]}).execute()
    edits.commit(packageName=package, editId=edit_id).execute()
    print(f"Released {package} {name} ({code}) to the {TRACK} track"
          + (" as a draft" if draft else ""))


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--notes", help="release notes (en-US)")
    p.add_argument("--version-name", help="explicit versionName instead of incrementing the last number")
    p.add_argument("--draft", action="store_true",
                   help="create a draft release (required while the app itself is still a draft in Play)")
    p.add_argument("--no-bump", action="store_true", help="keep the current version")
    p.add_argument("--no-upload", action="store_true", help="only bump and build")
    args = p.parse_args()

    check_signing()
    key_file = None if args.no_upload else service_account_file()

    if args.no_bump:
        code, name = read_version(GRADLE_FILE.read_text(encoding="utf-8"))
    else:
        code, name = bump(args.version_name)

    build()
    if not args.no_upload:
        upload(code, name, args.notes, args.draft, key_file)


if __name__ == "__main__":
    main()
