"""Gives a native installer its release name: t2c-<version>-<platform>.<format>."""

import os
import shutil
from pathlib import Path

platform = os.environ["PLATFORM"]
fmt = os.environ["FORMAT"]
tag = os.environ.get("RELEASE_TAG", "")
packages = list(Path("desktop/build/compose/binaries/main").glob(f"{fmt}/*.{fmt}"))
if len(packages) != 1:
    raise SystemExit(f"Expected one {fmt} installer, found {packages}")
version = tag.removeprefix("v") if tag else "ci"
staging = Path("_desktop-release")
staging.mkdir(exist_ok=True)
target = staging / f"t2c-{version}-{platform}.{fmt}"
shutil.copy2(packages[0], target)
print(target)
