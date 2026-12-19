"""Exercise package verification with ordinary in-memory ZIP fixtures."""
import io
import stat
import unittest
from zipfile import ZipFile, ZipInfo

from check_packages import MODULE, ROOT, check


def archive(entries):
    buffer = io.BytesIO()
    with ZipFile(buffer, "w") as output:
        for name, (data, mode) in entries.items():
            entry = ZipInfo(name)
            entry.create_system = 3  # Match Unix metadata produced by packageModule.
            entry.external_attr = mode << 16
            output.writestr(entry, data)
    buffer.seek(0)
    return buffer


class ModulePermissionsTest(unittest.TestCase):
    def setUp(self):
        self.module = {}
        for path in MODULE.rglob("*"):
            if path.is_file():
                mode = 0o644 if path.name in {"module.prop", "updater-script"} else 0o755
                self.module[path.relative_to(MODULE).as_posix()] = (path.read_bytes(), stat.S_IFREG | mode)
        bridge = "dev/orev7s/pillarbox/data/engine-io.sh"
        self.apk = archive({
            "assets/engine/pillarboxd": self.module["bin/pillarboxd"],
            bridge: ((ROOT / "app/src/main/resources" / bridge).read_bytes(), stat.S_IFREG | 0o644),
        })

    def test_packager_modes(self):
        check(self.apk, archive(self.module))

    def test_wrong_modes_are_rejected(self):
        for name, mode in [("service.sh", stat.S_IFREG | 0o001),
                           ("module.prop", stat.S_IFREG | 0o600),
                           ("bin/pillarboxd", stat.S_IFDIR | 0o755)]:
            with self.subTest(name=name):
                changed = dict(self.module)
                changed[name] = self.module[name][0], mode
                with self.assertRaisesRegex(ValueError, name):
                    check(self.apk, archive(changed))
