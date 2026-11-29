#!/usr/bin/env python3
# This Source Code Form is subject to the terms of the Mozilla Public
# License, v. 2.0. If a copy of the MPL was not distributed with this
# file, You can obtain one at https://mozilla.org/MPL/2.0/.

import hashlib
import re
import sys
from pathlib import Path
from urllib.request import Request, urlopen


def main() -> int:
    if len(sys.argv) != 3:
        print("usage: verify-webui.py <server-url> <data-root>", file=sys.stderr)
        return 2
    base_url = sys.argv[1].rstrip("/")
    webui_root = Path(sys.argv[2]) / "webUI"
    with urlopen(base_url + "/", timeout=10) as response:
        html = response.read().decode("utf-8")
    candidates = re.findall(r"(?:src|href)=['\"]([^'\"]+\.(?:js|css))(?:\?[^'\"]*)?['\"]", html)
    for asset in candidates:
        relative = asset.split("?", 1)[0].lstrip("/")
        source = (webui_root / relative).resolve()
        if webui_root.resolve() not in source.parents or not source.is_file():
            continue
        request = Request(base_url + "/" + relative, headers={"Accept-Encoding": "identity"})
        with urlopen(request, timeout=20) as response:
            served = response.read()
        expected = source.read_bytes()
        if hashlib.sha256(served).digest() == hashlib.sha256(expected).digest():
            print("fork WebUI asset served from staged package files: SHA-256 matched")
            return 0
    print("no served JS/CSS asset matched the staged fork WebUI files", file=sys.stderr)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
