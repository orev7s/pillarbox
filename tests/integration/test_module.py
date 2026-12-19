"""Host acceptance tests: Android-facing commands are fakes, module programs are real."""

import json
import os
from pathlib import Path
import shutil
import signal
import subprocess
import tempfile
import time
import unittest


HERE = Path(__file__).resolve().parent
MODULE = HERE.parents[1] / "module"
GAME = "net.example.game"
SECOND = "org.example.second"
LAUNCHER = "com.android.launcher3"
ORIGINAL = "1200x2000"
GAME_SIZE = "1200x1600"


def publish(path, value):
    """Simulate atomic publication by the app (and by our mock window service)."""
    stage = path.with_suffix(".stage")
    stage.write_text(value)
    stage.replace(path)


class ModuleAcceptance(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix="pillarbox-module-", dir="/tmp")
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        self.module = root / "module"
        self.store = root / "store"
        self.standalone = root / "standalone"
        self.device = root / "device"
        self.engine = self.store / "pillarboxd"
        self.device.mkdir()
        fake_bin = root / "bin"
        fake_bin.mkdir()
        for name in ("getprop", "dumpsys", "wm"):
            (fake_bin / name).symlink_to(HERE / "mock-android.sh")
        self.env = {"PATH": f"{fake_bin}:/usr/bin:/bin", "LC_ALL": "C",
                    "HOME": str(root), "FAKE_DEVICE": str(self.device)}
        for filename in ("customize.sh", "service.sh", "uninstall.sh", "bin/pillarboxd"):
            dest = self.module / filename
            dest.parent.mkdir(parents=True, exist_ok=True)
            source = (MODULE / filename).read_text()
            # Only relocate Android paths in disposable copies; do not replace
            # commands, daemon functions, signals, clocks or polling behavior.
            for old, new in (("/system/bin/sh", "/bin/sh"),
                             ("/data/adb/pillarbox-app", str(self.standalone)),
                             ("/data/adb/pillarbox", str(self.store)),
                             ("/data/local/tmp/pillarbox", str(root / "legacy"))):
                source = source.replace(old, new)
            self.assertNotIn("/data/", source, f"unmapped Android path in {filename}")
            dest.write_text(source)
            dest.chmod(0o700)
        publish(self.device / "focus", LAUNCHER)
        publish(self.device / "override", ORIGINAL)
        (self.device / "writes").touch()
        # Keep a dedicated process group for every child, including a daemon
        # detached by nohup. Even a failed assertion cannot leak a background loop.
        self.keeper = subprocess.Popen(["/bin/cat"], stdin=subprocess.PIPE,
                                       stdout=subprocess.DEVNULL, process_group=0)
        self.addCleanup(self.cleanup_group)

    def cleanup_group(self):
        os.killpg(self.keeper.pid, signal.SIGKILL)
        self.keeper.stdin.close()
        self.keeper.wait(timeout=5)

    def call(self, *args, success=True):
        result = subprocess.run(args, env=self.env, cwd=self.module, text=True,
                                capture_output=True, timeout=30,
                                process_group=self.keeper.pid)
        if success:
            self.assertEqual(result.returncode, 0, msg=f"{args}: {result.stdout}{result.stderr}")
        return result

    def configure(self, store=None):
        self.config = json.dumps({"enabled": True, "apps": {GAME: "4:3", SECOND: "1:1"}})
        publish((store or self.store) / "config.json", self.config)

    def boot(self):
        # Model the installer's documented shell API only; invoke actual scripts.
        self.call("sh", "-ec", 'MODPATH=$PWD; ui_print() { :; }; '
                  'set_perm() { chmod "$4" "$1"; }; '
                  'set_perm_recursive() { :; }; abort() { echo "$*" >&2; exit 1; }; '
                  '. ./customize.sh')
        self.call(self.module / "service.sh")
        status = self.call(self.engine, "status").stdout.strip()
        self.assertRegex(status, r"^running [1-9][0-9]*$")
        self.worker_pid = int(status.split()[1])
        self.assertEqual(os.getpgid(self.worker_pid), self.keeper.pid)

    def uninstall(self):
        self.call(self.module / "uninstall.sh")
        # A fixture teardown could otherwise mask a worker still polling after
        # the installer reported success. Zombie processes have no cmdline.
        cmdline = Path(f"/proc/{self.worker_pid}/cmdline")
        try:
            args = cmdline.read_bytes().split(b"\0")
        except FileNotFoundError:
            args = []
        self.assertNotIn(os.fsencode(self.engine), args, "worker survived uninstall")
        self.assertFalse(self.engine.exists())

    def focus(self, name):
        publish(self.device / "focus", name)

    def wait_size(self, expected):
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            if (self.device / "override").read_text().strip() == expected:
                return
            time.sleep(.05)
        log = self.store / "engine.log"
        self.fail(f"expected {expected}, got {(self.device / 'override').read_text().strip()}; "
                  f"writes: {(self.device / 'writes').read_text()}; "
                  f"log: {log.read_text()[-1500:] if log.is_file() else 'absent'}")

    def assert_no_density_writes(self):
        self.assertNotIn("density ", (self.device / "writes").read_text())

    def test_configured_apps_switch_exit_and_uninstall(self):
        self.boot()
        self.assertFalse(json.loads((self.store / "config.json").read_text())["enabled"])
        self.configure()
        self.focus(GAME)
        self.wait_size(GAME_SIZE)
        self.focus(SECOND)
        self.wait_size("1200x1200")
        self.focus(LAUNCHER)
        self.wait_size(ORIGINAL)
        # An uninstall while active must call through the actual daemon stop.
        self.focus(GAME)
        self.wait_size(GAME_SIZE)
        self.uninstall()
        self.wait_size(ORIGINAL)
        self.assertEqual((self.store / "config.json").read_text(), self.config)
        self.assert_no_density_writes()

    def test_failed_restore_retains_state_then_successful_uninstall_recovers(self):
        self.boot()
        self.configure()
        self.focus(GAME)
        self.wait_size(GAME_SIZE)
        # Model a service outage only for the user's original size. The new
        # display setting must remain owned/recoverable, not silently forgotten.
        publish(self.device / "reject", ORIGINAL)
        first = self.call(self.module / "uninstall.sh", success=False)
        self.assertNotEqual(first.returncode, 0, first.stdout + first.stderr)
        self.assertTrue(self.engine.is_file())
        self.assertEqual((self.device / "override").read_text().strip(), GAME_SIZE)
        self.assertEqual((self.store / "config.json").read_text(), self.config)
        (self.device / "reject").unlink()
        # A command can exit successfully before the target setting is visible.
        # Acknowledgement alone must not let uninstall discard recovery state.
        publish(self.device / "acknowledge_only", ORIGINAL)
        second = self.call(self.module / "uninstall.sh", success=False)
        self.assertNotEqual(second.returncode, 0, second.stdout + second.stderr)
        self.assertTrue(self.engine.is_file())
        self.assertEqual((self.device / "override").read_text().strip(), GAME_SIZE)
        (self.device / "acknowledge_only").unlink()
        # Deliver the previously accepted restore, as the real service may do
        # after its setter returns. A retry must not issue a duplicate setter.
        delayed_writes = (self.device / "writes").read_text().splitlines()
        publish(self.device / "override", ORIGINAL)
        self.focus(LAUNCHER)
        self.uninstall()
        self.wait_size(ORIGINAL)
        self.assertEqual((self.device / "writes").read_text().splitlines(), delayed_writes)
        self.assert_no_density_writes()

    def test_manual_resize_survives_uninstall_and_reinstall(self):
        self.boot()
        self.configure()
        self.focus(GAME)
        self.wait_size(GAME_SIZE)
        # This change comes from the user, not the engine. Reinstallation with
        # the same saved config must preserve it and use it as the new baseline.
        manual = "960x1728"
        publish(self.device / "override", manual)
        self.uninstall()
        self.wait_size(manual)
        self.assertEqual((self.store / "config.json").read_text(), self.config)
        self.focus(LAUNCHER)
        self.boot()
        self.focus(GAME)
        self.wait_size("960x1280")
        self.uninstall()
        self.wait_size(manual)
        self.assert_no_density_writes()

    def test_running_standalone_blocks_module_boot_until_restored(self):
        self.standalone.mkdir(mode=0o700)
        standalone_engine = self.standalone / "pillarboxd"
        shutil.copy2(self.module / "bin/pillarboxd", standalone_engine)
        self.configure(self.standalone)
        self.focus(GAME)
        self.call(standalone_engine, "start")
        self.wait_size(GAME_SIZE)
        # Boot racing with a standalone session must not introduce another
        # writer, and must not reset the standalone engine's displayed size.
        blocked = self.call(self.module / "service.sh", success=False)
        self.assertNotEqual(blocked.returncode, 0, blocked.stdout + blocked.stderr)
        self.assertEqual(self.call(self.engine, "status").stdout.strip(), "stopped")
        self.assertRegex(self.call(standalone_engine, "status").stdout.strip(), r"^running ")
        self.assertEqual((self.device / "override").read_text().strip(), GAME_SIZE)
        self.call(standalone_engine, "stop")
        self.wait_size(ORIGINAL)
        self.boot()
        self.configure()
        self.wait_size(GAME_SIZE)
        self.uninstall()
        self.wait_size(ORIGINAL)
        self.assert_no_density_writes()


if __name__ == "__main__":
    unittest.main()
