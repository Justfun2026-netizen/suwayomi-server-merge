#!/usr/bin/env python3
# This Source Code Form is subject to the terms of the Mozilla Public
# License, v. 2.0. If a copy of the MPL was not distributed with this
# file, You can obtain one at https://mozilla.org/MPL/2.0/.

import ast
import re
import sys
from pathlib import Path

WRITE_FLAGS = ("O_WRONLY", "O_RDWR", "O_CREAT", "O_TRUNC", "O_APPEND")
MUTATING_CALLS = ("mkdir(", "mkdirat(", "rename(", "renameat(", "renameat2(", "unlink(", "unlinkat(", "rmdir(", "truncate(", "creat(", "chmod(", "fchmodat(", "symlink(", "symlinkat(", "link(", "linkat(")


def main() -> int:
    if len(sys.argv) != 3:
        print("usage: verify-write-trace.py <strace-log> <allowed-root>", file=sys.stderr)
        return 2
    trace = Path(sys.argv[1])
    root = Path(sys.argv[2]).resolve()
    violations: list[str] = []
    kernel_control_writes = 0
    for line in trace.read_text(errors="replace").splitlines():
        if not any(call in line for call in MUTATING_CALLS) and not ("open(" in line or "openat(" in line):
            continue
        if "open(" in line or "openat(" in line:
            if not any(flag in line for flag in WRITE_FLAGS):
                continue
        matches = re.findall(r'"((?:\\.|[^"\\])*)"', line)
        if not matches:
            continue
        try:
            target_text = ast.literal_eval('"' + matches[0] + '"')
        except (SyntaxError, ValueError):
            continue
        target = Path(target_text)
        if not target.is_absolute():
            dirfd = re.search(r"openat\(([^,]+),", line)
            if dirfd and dirfd.group(1) != "AT_FDCWD":
                dirfd_path = re.search(r"\d+<([^>]+)>", dirfd.group(1))
                if not dirfd_path:
                    violations.append("<unresolved-relative-dirfd>")
                    continue
                target = Path(dirfd_path.group(1)) / target
            else:
                target = root / target
        resolved = target.resolve(strict=False)
        if resolved != root and root not in resolved.parents:
            # HotSpot adjusts this per-process kernel control file; it is not
            # a persistent filesystem write or application data location.
            if re.fullmatch(r"/proc/[0-9]+/coredump_filter", str(resolved)):
                kernel_control_writes += 1
            else:
                violations.append(str(resolved))
    if violations:
        print(f"write paths outside the fresh data root: {len(violations)}", file=sys.stderr)
        for path in sorted(set(violations)):
            print(path, file=sys.stderr)
        return 1
    if kernel_control_writes:
        print(f"JVM kernel control writes (not persistent files): {kernel_control_writes}")
    print("persistent file-write trace stayed inside the fresh data root")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
