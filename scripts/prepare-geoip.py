#!/usr/bin/env python3
"""Pin one upstream rule-set commit, then package verified GeoIP assets for all countries.

First online run establishes geoip.lock.json. Subsequent runs use its immutable revision
and checksums; commit that lock together with the source for reproducible distribution.
"""
import hashlib
import json
import pathlib
import re
import subprocess
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[1]
LOCK = ROOT / "geoip.lock.json"
OUT = ROOT / "app/src/main/assets/geoip"

def fetch(url):
    request = urllib.request.Request(url, headers={"User-Agent": "SurgeBridge-build"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read()

def main():
    if LOCK.exists():
        lock = json.loads(LOCK.read_text())
    else:
        response = subprocess.check_output([
            "git", "ls-remote", "https://github.com/SagerNet/sing-geoip.git", "refs/heads/rule-set"
        ], text=True)
        revision = response.split()[0]
        assert re.fullmatch(r"[0-9a-f]{40}", revision), "Invalid upstream revision"
        tree = json.loads(fetch(f"https://api.github.com/repos/SagerNet/sing-geoip/git/trees/{revision}"))
        names = sorted(x["path"] for x in tree["tree"] if re.fullmatch(r"geoip-[a-z]{2}\.srs", x["path"]))
        assert names, "No GeoIP country rule sets found"
        lock = {"repository": "SagerNet/sing-geoip", "revision": revision, "files": dict.fromkeys(names, None)}
    assert re.fullmatch(r"[0-9a-f]{40}", lock["revision"])
    OUT.mkdir(parents=True, exist_ok=True)
    for name, expected in lock["files"].items():
        assert re.fullmatch(r"geoip-[a-z]{2}\.srs", name)
        target = OUT / name
        content = target.read_bytes() if target.exists() else fetch(
            f'https://raw.githubusercontent.com/SagerNet/sing-geoip/{lock["revision"]}/{name}')
        digest = hashlib.sha256(content).hexdigest()
        if expected is not None and expected != digest:
            raise SystemExit(f"Checksum mismatch: {name}")
        assert content[:3] == b"SRS", f"Invalid binary rule-set signature: {name}"
        lock["files"][name] = digest
        target.write_bytes(content)
    LOCK.write_text(json.dumps(lock, indent=2) + "\n")
    (OUT / "source.json").write_text(json.dumps(lock, indent=2) + "\n")
    print(f'Packaged {len(lock["files"])} country sets at {lock["revision"]}')

if __name__ == "__main__":
    main()
