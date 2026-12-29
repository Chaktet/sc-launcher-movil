"""Check both logical versions against their original binaries in each split APK."""
import hashlib
import sys
from pathlib import Path
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[2] / "FCL"
LIBRARIES = (
    ("lwjgl", "3.3.3", "3.4.1", "libshaderc.so"),
    ("jna", "5.17.0", "5.18.0", "libjnidispatch.so"),
)
ABIS = ("arm64-v8a", "armeabi-v7a", "x86_64", "x86")


def original(group, version, path):
    if group == "jna":
        return (ROOT / "src/main" / path).read_bytes()
    with ZipFile(ROOT / "libs" / f"lwjgl-{version}-natives-release.aar") as aar:
        return aar.read(path)


def check(apk):
    with ZipFile(apk) as package:
        abi = next(a for a in ABIS if any(s.startswith(f"lib/{a}/") for s in package.namelist()))
        for group, first, second, lib in LIBRARIES:
            base, extra = (f"assets/app_runtime/{group}/{v}/natives/{abi}/{lib}" for v in (first, second))
            one = original(group, first, base)
            two = original(group, second, extra)
            marker = extra + ".sc-shared"
            linked = marker in package.namelist()
            if linked != (one == two) or linked == (extra in package.namelist()):
                raise ValueError(f"Unexpected native layout for {lib} ({abi})")
            if linked and package.read(marker) != b"SC/1":
                raise ValueError("Invalid native alias")
            if (package.read(base) != one or package.read(base if linked else extra) != two):
                raise ValueError(f"Incorrect native {lib} in {apk}")
            print("verified", abi, lib, "shared" if linked else "separate", hashlib.sha256(two).hexdigest())


if __name__ == "__main__":
    check(Path(sys.argv[1]))
