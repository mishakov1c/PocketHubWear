#!/usr/bin/env python3
"""Convert *verified and already published* Wear release metadata to a static channel.

Usage: prepare-update-feed.py beta <github-release.json> <verified.apk> >beta.json
The isolated signer/publisher verifies the package signer before invoking this tool.
No credentials or network access are needed by this conversion.
"""
import hashlib
import json
import pathlib
import re
import sys


def main():
    channel, metadata, apk_name = sys.argv[1:]
    if channel not in {"beta", "stable"}:
        raise ValueError("Unknown channel")
    data = json.loads(pathlib.Path(metadata).read_text(encoding="utf-8-sig"))
    tag = data["tag_name"]
    version = r"(?:0|[1-9][0-9]{0,5})"
    base = rf"v{version}\.{version}\.{version}"
    pattern = base + (r"-(?:beta|rc)\.[1-9][0-9]{0,5}" if channel == "beta" else "")
    if not re.fullmatch(pattern, tag) or data["draft"] is not False or data["prerelease"] is not (channel == "beta"):
        raise ValueError("Release does not belong on this channel")
    if not data["published_at"]:
        raise ValueError("Release must be public before feed update")
    name = "PocketHubWear-" + tag[1:] + ".apk"
    url = "https://github.com/mishakov1c/PocketHubWear/releases/download/" + tag + "/" + name
    [asset] = [a for a in data["assets"] if a["name"] == name]
    apk = pathlib.Path(apk_name)
    size = apk.stat().st_size
    if asset["state"] != "uploaded" or asset["browser_download_url"] != url or asset["size"] != size or not 0 < size <= 32 * 1024 * 1024:
        raise ValueError("Release artifact metadata mismatch")
    with apk.open("rb") as fd:
        digest = "sha256:" + hashlib.file_digest(fd, "sha256").hexdigest()
    if asset["digest"] != digest:
        raise ValueError("Published APK digest differs from verified bytes")
    # Copy only fields consumed by the app; never export API links/accounts.
    clean = {k: data[k] for k in ("tag_name", "draft", "prerelease", "published_at")}
    clean["body"] = (data.get("body") or "")[:16000]
    clean["assets"] = [dict(name=name, browser_download_url=url, state="uploaded",
                            content_type="application/vnd.android.package-archive",
                            size=size, digest=digest)]
    print(json.dumps(dict(schema=1, channel=channel, releases=[clean]), ensure_ascii=True, sort_keys=True, indent=2))


if __name__ == "__main__":
    main()
