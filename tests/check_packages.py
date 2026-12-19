"""Verify a built APK and module ZIP without extracting or executing either artifact."""
import argparse
import stat
from pathlib import Path
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
MODULE = ROOT / "module"


def check(apk_path, module_path):
    files = {path.relative_to(MODULE).as_posix(): path.read_bytes()
             for path in MODULE.rglob("*") if path.is_file()}
    with ZipFile(apk_path) as apk, ZipFile(module_path) as module:
        bridge = "dev/orev7s/pillarbox/data/engine-io.sh"
        apk_resources = {
            "assets/engine/pillarboxd": files["bin/pillarboxd"],
            bridge: (ROOT / "app/src/main/resources" / bridge).read_bytes(),
        }
        for name, source in apk_resources.items():
            if apk.namelist().count(name) != 1 or apk.read(name) != source:
                raise ValueError(f"stale or missing APK resource: {name}")
        members = [entry.filename for entry in module.infolist() if not entry.is_dir()]
        if sorted(members) != sorted(files):
            raise ValueError(f"module member mismatch: {sorted(set(members) ^ set(files))} or duplicates")
        for name, source in files.items():
            if module.read(name) != source:
                raise ValueError(f"stale module member: {name}")
            if b"\r" in source:
                raise ValueError(f"module text must use LF: {name}")
            expected = 0o755 if source.startswith(b"#!") else 0o644
            mode = module.getinfo(name).external_attr >> 16
            if not stat.S_ISREG(mode) or stat.S_IMODE(mode) != expected:
                raise ValueError(f"{name}: expected a regular file with mode {expected:04o}, got {mode:o}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("module", type=Path)
    args = parser.parse_args()
    check(args.apk, args.module)
    print("APK engine resources and module ZIP match this checkout.")
