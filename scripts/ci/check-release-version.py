"""Check that a release tag matches the app's declared version."""

import re
import sys
from pathlib import Path


def main(tag, build_file):
    declarations = re.findall(
        r"^[ \t]*versionName\b(.*)$", build_file.read_text(encoding="utf-8"), re.MULTILINE
    )
    if len(declarations) != 1:
        sys.exit(f"Expected one versionName declaration in {build_file}")

    version = re.fullmatch(
        r"""[ \t]+(["'])((?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2})\1[ \t]*""",
        declarations[0],
    )
    if version is None:
        sys.exit(f"Expected a stable SemVer versionName in {build_file}")

    expected_tag = f"v{version[2]}"
    if tag != expected_tag:
        sys.exit(f"Release tag {tag} does not match versionName in {build_file} (expected {expected_tag})")


if __name__ == "__main__":
    main(sys.argv[1], Path(sys.argv[2]))
