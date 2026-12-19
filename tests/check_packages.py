"""Verify a built APK and module ZIP without extracting or executing either artifact."""
import argparse
from pathlib import Path
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
MODULE = ROOT / "module"


def check(apk_path, module_path):
    files = {path.relative_to(MODULE).as_posix(): path.read_bytes()
             for path in MODULE.rglob("*") if path.is_file()}
    with ZipFile(apk_path) as apk, ZipFile(module_path) as module:
        asset = "assets/engine/pillarboxd"
        if apk.namelist().count(asset) != 1 or apk.read(asset) != files["bin/pillarboxd"]:
            raise ValueError(f"stale or missing APK asset: {asset}")
        members = [entry.filename for entry in module.infolist() if not entry.is_dir()]
        if sorted(members) != sorted(files):
            raise ValueError(f"module member mismatch: {sorted(set(members) ^ set(files))} or duplicates")
        for name, source in files.items():
            if module.read(name) != source:
                raise ValueError(f"stale module member: {name}")
            if b"\r" in source:
                raise ValueError(f"module text must use LF: {name}")
            if source.startswith(b"#!") and not ((module.getinfo(name).external_attr >> 16) & 0o111):
                raise ValueError(f"script has no execute bit: {name}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("module", type=Path)
    args = parser.parse_args()
    check(args.apk, args.module)
    print("APK engine asset and module ZIP match this checkout.")
