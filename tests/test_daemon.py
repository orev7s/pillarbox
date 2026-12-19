"""Black-box subprocess tests for the daemon; no Android device or root required."""
import json
import os
import resource
from pathlib import Path
import signal
import subprocess
import tempfile
import time
import unittest

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "com.example.viewer"
BOOT_A = "11111111-2222-3333-4444-555555555555"
BOOT_B = "aaaaaaa1-bbbb-cccc-dddd-eeeeeeeeeeee"

# These programs only read and write files under the test's own temporary directory.
WM = """#!/bin/sh
set -eu
case "$1" in size|density) ;; *) exit 2;; esac
if [ "$#" -eq 1 ]; then
    printf 'Physical %s: %s\\n' "$1" "$(cat "$FIXTURE/$1.physical")"
    if [ -s "$FIXTURE/$1.override" ]; then
        printf 'Override %s: %s\\n' "$1" "$(cat "$FIXTURE/$1.override")"
    fi
else
    printf '%s %s\\n' "$1" "$2" >> "$FIXTURE/writes"
    if [ -e "$FIXTURE/deny" ]; then exit 1; fi
    if [ "$2" = reset ]; then rm -f "$FIXTURE/$1.override"
    else printf '%s\\n' "$2" > "$FIXTURE/$1.next"; mv "$FIXTURE/$1.next" "$FIXTURE/$1.override"; fi
fi
"""
DUMPSYS = """#!/bin/sh
set -eu
case "$1" in
    activity) printf 'topResumedActivity=ActivityRecord{a1 u0 %s/.Main t20}\\n' "$(cat "$FIXTURE/package")";;
    window) printf 'mCurrentFocus=Window{b2 u0 %s/.Main}\\n' "$(cat "$FIXTURE/package")";;
    power) printf 'mWakefulness=%s\\n' "$(cat "$FIXTURE/power")";;
    *) exit 2;;
esac
"""


class DaemonTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="pillarbox-wm-")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.home = self.root / "module"
        self.home.mkdir()
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.engine = self.home / "pillarboxd"
        source = (ROOT / "module/bin/pillarboxd").read_text()
        source = source.replace("/data/adb/pillarbox-app", str(self.root / "standalone"))
        source = source.replace("/data/adb/pillarbox", str(self.home))
        source = source.replace("/data/local/tmp/pillarbox", str(self.root / "standalone"))
        source = source.replace("/proc/sys/kernel/random/boot_id", str(self.root / "boot-id"))
        self.put("boot-id", BOOT_A + "\n")
        self.executable(self.engine, source.replace("/system/bin/sh", "/bin/sh"))
        self.executable(self.bin / "wm", WM)
        self.executable(self.bin / "dumpsys", DUMPSYS)
        self.executable(self.bin / "sleep", '#!/bin/sh\necho poll >> "$FIXTURE/polls"\nexec /bin/sleep 0.12\n')
        self.env = {"PATH": f"{self.bin}:/usr/bin:/bin", "LC_ALL": "C", "FIXTURE": str(self.root)}
        for name, value in {"size.physical": "2560x1600", "density.physical": "320",
                            "density.override": "280", "power": "Awake", "package": PACKAGE,
                            "writes": ""}.items():
            self.put(name, value)
        self.configure({PACKAGE: "4:3"})

    @staticmethod
    def executable(path, text):
        path.write_text(text)
        path.chmod(0o700)

    def put(self, name, value):
        temp = (self.root / name).with_suffix(".new")
        temp.write_text(value)
        temp.replace(self.root / name)

    def configure(self, apps, enabled=True):
        self.put("module/config.json", json.dumps({"enabled": enabled, "apps": apps}))

    def read(self, name):
        try:
            return (self.root / name).read_text().strip()
        except FileNotFoundError:
            return ""

    def start(self):
        output = (self.root / "runner.log").open("w")
        self.addCleanup(output.close)
        self.worker = subprocess.Popen([str(self.engine), "__run"], env=self.env,
                                       stdout=output, stderr=subprocess.STDOUT, start_new_session=True)

        def cleanup():
            if self.worker.poll() is None:
                os.killpg(self.worker.pid, signal.SIGTERM)
            try:
                self.worker.wait(timeout=2)
            except subprocess.TimeoutExpired:
                os.killpg(self.worker.pid, signal.SIGKILL)
                self.worker.wait()
        self.addCleanup(cleanup)

    def eventually(self, predicate):
        deadline = time.monotonic() + 12
        while time.monotonic() < deadline:
            if predicate():
                return
            if self.worker.poll() is not None:
                break
            time.sleep(.03)
        self.fail(f"expected state not reached; wm={self.read('writes')!r}; "
                  f"engine={self.read('module/engine.log')!r}; runner={self.read('runner.log')!r}")

    def test_landscape_restores_existing_override_without_density_writes(self):
        self.put("size.override", "2400x1500")
        self.start()
        self.eventually(lambda: self.read("size.override") == "2000x1496")
        self.put("package", "com.example.notes")
        self.eventually(lambda: self.read("size.override") == "2400x1500")
        self.assertEqual(self.read("density.override"), "280")
        self.assertNotIn("density ", self.read("writes"))

    def test_portrait_narrows_long_edge_and_restores_on_sleep(self):
        self.put("size.physical", "1600x2560")
        self.start()
        self.eventually(lambda: self.read("size.override") == "1600x2128")
        self.put("power", "Asleep")
        self.eventually(lambda: not self.read("size.override"))
        self.assertNotIn("density ", self.read("writes"))

    def test_retries_rejected_size_without_recording_success(self):
        self.put("deny", "1")
        self.start()
        self.eventually(lambda: "size 2128x1600" in self.read("writes"))
        # A write-ahead recovery journal may exist before wm returns. It
        # must not be confused with a successful verified resize.
        self.assertFalse(self.read("size.override"))
        self.assertNotIn("apply 4:3 ->", self.read("module/engine.log"))
        (self.root / "deny").unlink()
        self.eventually(lambda: self.read("size.override") == "2128x1600"
                        and "apply 4:3 ->" in self.read("module/engine.log"))
        self.assertGreaterEqual(self.read("writes").count("size 2128x1600"), 2)

    def test_matches_literal_package_and_ignores_invalid_ratio(self):
        self.configure({"com.exampleXviewer": "4:3", PACKAGE: "4:0"})
        self.start()
        # End the observation with a positive control: the runner really did poll.
        polls = len(self.read("polls").splitlines())
        self.eventually(lambda: len(self.read("polls").splitlines()) >= polls + 2)
        self.assertFalse(self.read("writes"))
        self.configure({"com.exampleXviewer": "4:3"})
        polls = len(self.read("polls").splitlines())
        self.eventually(lambda: len(self.read("polls").splitlines()) >= polls + 2)
        self.assertFalse(self.read("writes"))
        self.configure({PACKAGE: "4:3"})
        self.eventually(lambda: self.read("size.override") == "2128x1600")

    def test_unusable_and_native_ratios_release_previous_override(self):
        self.start()
        for ratio in ("99:1", "16:10"):
            with self.subTest(ratio=ratio):
                self.configure({PACKAGE: "4:3"})
                self.eventually(lambda: self.read("size.override") == "2128x1600")
                self.configure({PACKAGE: ratio})
                self.eventually(lambda: not self.read("size.override")
                                and not self.read("module/applied"))
                self.assertNotIn("size 2560x1600", self.read("writes"))

    def assert_native_viewport(self, override):
        viewport = "2400x1500"
        self.put("size.override" if override else "size.physical", viewport)
        self.configure({PACKAGE: "16:10"})
        self.start()
        self.eventually(lambda: len(self.read("polls").splitlines()) >= 3)
        self.assertEqual(self.read("writes"), "")

        self.configure({PACKAGE: "4:3"})
        self.eventually(lambda: self.read("size.override") == "2000x1496")
        self.configure({PACKAGE: "16:10"})
        self.eventually(lambda: not self.read("module/applied"))
        expected = viewport if override else "reset"
        self.assertEqual(self.read("writes").splitlines(), ["size 2000x1496", f"size {expected}"])
        self.assertEqual(self.read("size.override"), viewport if override else "")

    def test_exact_unaligned_panel_needs_no_override(self):
        self.assert_native_viewport(override=False)

    def test_exact_unaligned_custom_viewport_is_preserved(self):
        self.assert_native_viewport(override=True)

    def test_failed_first_config_write_never_publishes_a_partial_file(self):
        config = self.home / "config.json"
        config.unlink()

        def limit_write():
            resource.setrlimit(resource.RLIMIT_FSIZE, (8, 8))
            signal.signal(signal.SIGXFSZ, signal.SIG_IGN)

        result = subprocess.run([str(self.engine), "start"], env=self.env, timeout=5,
                                capture_output=True, preexec_fn=limit_write)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(config.exists(), "an incomplete config was published")
        self.assertFalse((self.home / "pid").exists())

    def test_default_config_yields_to_a_concurrent_save(self):
        config = self.home / "config.json"
        config.unlink()
        chosen = '{"enabled":true,"apps":{"com.example.saved":"1:1"}}'
        self.put("concurrent-config", chosen)
        self.executable(self.bin / "ln", '#!/bin/sh\ncat "$FIXTURE/concurrent-config" > "$2"\nexec /bin/ln "$@"\n')
        # Only exercise initialization, without launching a detached worker.
        self.executable(self.bin / "nohup", "#!/bin/sh\nexit 1\n")
        subprocess.run([str(self.engine), "start"], env=self.env, timeout=5, capture_output=True)
        self.assertEqual(config.read_text().strip(), chosen)
        self.assertEqual(list(self.home.glob(".config.*")), [])

    def test_nonfile_config_destination_blocks_start(self):
        (self.home / "config.json").unlink()
        self.executable(self.bin / "ln", '#!/bin/sh\nmkdir "$2"\nexec /bin/ln "$@"\n')
        self.executable(self.bin / "nohup", '#!/bin/sh\ntouch "$FIXTURE/launched"\nexit 1\n')
        result = subprocess.run([str(self.engine), "start"], env=self.env, timeout=5, capture_output=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse((self.root / "launched").exists())

    def test_start_timeout_cannot_apply_after_delayed_recovery(self):
        self.put("module/applied", "1920x1440\n")
        self.put("module/baseline", "0 2560x1600 0 320\n")
        # Hold the initial recovery read past the CLI's confirmation window.
        self.put("hold-read", "1")
        self.executable(self.bin / "wm", WM.replace('if [ "$#" -eq 1 ]; then', '''if [ "$#" -eq 1 ]; then
    if [ -e "$FIXTURE/hold-read" ]; then
        : > "$FIXTURE/read-waiting"
        while [ -e "$FIXTURE/hold-read" ]; do /bin/sleep .03; done
    fi'''))
        starter = subprocess.Popen([str(self.engine), "start"], env=self.env,
                                   stdout=subprocess.PIPE, stderr=subprocess.PIPE, start_new_session=True)
        # nohup keeps the child in the command's process group, even after timeout.
        def cleanup():
            try:
                os.killpg(starter.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            starter.wait(timeout=3)
        self.addCleanup(cleanup)
        starter.communicate(timeout=5)
        self.assertNotEqual(starter.returncode, 0)
        self.assertTrue((self.root / "read-waiting").exists())
        (self.root / "hold-read").unlink()
        deadline = time.monotonic() + 3
        while (self.home / "applied").exists() and time.monotonic() < deadline:
            time.sleep(.02)
        self.assertFalse((self.home / "applied").exists())
        # Use stop as a barrier for any surviving worker; no new profile writes
        # are allowed between recovering its old journal and observing cancel.
        result = subprocess.run([str(self.engine), "stop"], env=self.env,
                                timeout=3, capture_output=True)
        self.assertEqual(result.returncode, 0)
        self.assertNotIn("engine start pid=", self.read("module/engine.log"))
        self.assertFalse(self.read("writes"))

    def test_stop_during_delayed_launch_cannot_revive_timed_out_start(self):
        self.put("hold-launch", "1")
        self.executable(self.bin / "nohup", '''#!/bin/sh
while [ -e "$FIXTURE/hold-launch" ]; do /bin/sleep .02; done
"$@"
touch "$FIXTURE/child-exited"
''')
        starter = subprocess.Popen([str(self.engine), "start"], env=self.env,
                                   stdout=subprocess.PIPE, stderr=subprocess.PIPE, start_new_session=True)
        def cleanup():
            try:
                os.killpg(starter.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            starter.wait(timeout=3)
        self.addCleanup(cleanup)
        starter.communicate(timeout=4)
        self.assertNotEqual(starter.returncode, 0)
        subprocess.run([str(self.engine), "stop"], env=self.env, timeout=4, capture_output=True, check=True)
        (self.root / "hold-launch").unlink()
        deadline = time.monotonic() + 2
        while not (self.root / "child-exited").exists() and time.monotonic() < deadline:
            time.sleep(.02)
        self.assertFalse(self.read("writes"))
        self.assertTrue((self.root / "child-exited").exists())

    def hold_framed_size_write(self):
        # The mock acknowledges immediately. We choose precisely when the
        # accepted size becomes visible, independently of shell polling speed.
        self.put("hold-size", "1")
        self.executable(self.bin / "wm", WM.replace('    if [ "$2" = reset ];', '''    if [ "$2" = 2128x1600 ] && [ -e "$FIXTURE/hold-size" ]; then
        (while [ -e "$FIXTURE/hold-size" ]; do /bin/sleep .02; done
         printf "%s" "$2" > "$FIXTURE/delayed.next"
         mv "$FIXTURE/delayed.next" "$FIXTURE/size.override") 7>&- 8>&- 9>&- </dev/null >/dev/null 2>&1 &
        exit 0
    fi
    if [ "$2" = reset ];'''))

    def test_leaving_before_accepted_size_is_visible_still_restores(self):
        self.hold_framed_size_write()
        self.start()
        self.eventually(lambda: "size 2128x1600" in self.read("writes"))
        self.put("package", "com.example.other")
        polls = len(self.read("polls").splitlines())
        self.eventually(lambda: len(self.read("polls").splitlines()) >= polls + 3)
        self.assertTrue(self.read("module/applied"), "forgot an accepted write")
        (self.root / "hold-size").unlink()
        self.eventually(lambda: "size reset" in self.read("writes") and not self.read("module/applied"))
        self.assertFalse(self.read("size.override"))
        self.assertEqual(self.read("writes").splitlines(), ["size 2128x1600", "size reset"])

    def test_delayed_size_does_not_erase_an_intervening_manual_override(self):
        self.hold_framed_size_write()
        self.start()
        self.eventually(lambda: "size 2128x1600" in self.read("writes"))
        self.put("size.override", "1200x1900")
        polls = len(self.read("polls").splitlines())
        self.eventually(lambda: len(self.read("polls").splitlines()) >= polls + 3)
        self.assertEqual(self.read("writes").splitlines(), ["size 2128x1600"])
        (self.root / "hold-size").unlink()
        self.eventually(lambda: "size 1200x1900" in self.read("writes") and not self.read("module/applied"))
        polls = len(self.read("polls").splitlines())
        self.eventually(lambda: len(self.read("polls").splitlines()) >= polls + 3)
        self.assertEqual(self.read("size.override"), "1200x1900")
        self.assertEqual(self.read("writes").splitlines(), ["size 2128x1600", "size 1200x1900"])

    def test_stop_retries_pending_restore_after_worker_exits(self):
        self.put("size.override", "2560x1600")
        self.hold_framed_size_write()
        self.start()
        self.eventually(lambda: "size 2128x1600" in self.read("writes"))
        result = subprocess.run([str(self.engine), "stop"], env=self.env,
                                timeout=4, capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("state retained", result.stderr)
        self.worker.wait(timeout=3)
        self.assertTrue(self.read("module/applied"))
        self.assertEqual(self.read("size.override"), "2560x1600")
        # No worker left. A separate CLI process must recover without relying on
        # any in-memory state or resetting the pre-existing custom viewport.
        (self.root / "hold-size").unlink()
        deadline = time.monotonic() + 3
        while self.read("size.override") != "2128x1600" and time.monotonic() < deadline:
            time.sleep(.02)
        self.assertEqual(self.read("size.override"), "2128x1600")
        subprocess.run([str(self.engine), "stop"], env=self.env,
                       timeout=4, capture_output=True, check=True)
        self.assertFalse(self.read("module/applied"))
        self.assertEqual(self.read("writes").splitlines(), ["size 2128x1600", "size 2560x1600"])

    def test_verified_reboot_reconciles_unseen_writes_without_clobbering_manual_size(self):
        original = "2000x1500"
        old_frame = "1600x1200"
        target = "1200x1200"
        for scenario, current, previous, wanted_writes in [
            ("not dispatched", original, original, []),
            ("previous frame still owned", old_frame, old_frame, [f"size {original}"]),
            ("new frame persisted", target, old_frame, [f"size {original}"]),
            ("user picked a different size", "1232x1232", old_frame, []),
        ]:
            with self.subTest(scenario=scenario):
                self.put("writes", "")
                self.put("size.override", current)
                self.put("module/baseline", f"1 {original} 0 320\n")
                self.put("module/applied", f"{target} {previous} pending {BOOT_A}\n")
                self.put("boot-id", BOOT_B + "\n")
                result = subprocess.run([str(self.engine), "stop"], env=self.env,
                                        timeout=4, capture_output=True, text=True)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertFalse(self.read("module/applied"))
                self.assertEqual(self.read("writes").splitlines(), wanted_writes)
                self.assertEqual(self.read("size.override"), original if wanted_writes else current)

    def test_delayed_reset_preserves_newer_manual_override_without_duplicate_writes(self):
        self.executable(self.bin / "wm", WM.replace('    if [ "$2" = reset ];', '''    if [ "$2" = reset ] && [ -e "$FIXTURE/hold-reset" ]; then
        (while [ -e "$FIXTURE/hold-reset" ]; do /bin/sleep .02; done
         rm -f "$FIXTURE/size.override") 7>&- 8>&- 9>&- </dev/null >/dev/null 2>&1 &
        exit 0
    fi
    if [ "$2" = reset ];'''))
        self.put("hold-reset", "1")
        self.start()
        self.eventually(lambda: self.read("size.override") == "2128x1600")
        self.put("package", "com.example.other")
        self.eventually(lambda: "size reset" in self.read("writes"))
        polls = len(self.read("polls").splitlines())
        self.eventually(lambda: len(self.read("polls").splitlines()) >= polls + 3)
        self.assertEqual(self.read("writes").splitlines(), ["size 2128x1600", "size reset"])
        self.put("size.override", "1200x1900")
        polls = len(self.read("polls").splitlines())
        self.eventually(lambda: len(self.read("polls").splitlines()) >= polls + 3)
        self.assertTrue(self.read("module/applied"))
        (self.root / "hold-reset").unlink()
        self.eventually(lambda: "size 1200x1900" in self.read("writes") and not self.read("module/applied"))
        self.assertEqual(self.read("size.override"), "1200x1900")
        self.assertEqual(self.read("writes").splitlines(), ["size 2128x1600", "size reset", "size 1200x1900"])

    def test_unseen_restore_retries_only_after_a_known_boot_boundary(self):
        frame = "2128x1600"
        for desired in ("-", "1600x2000"):
            with self.subTest(desired=desired):
                self.put("writes", "")
                self.put("size.override", frame)
                self.put("module/baseline", "0 2560x1600 0 320\n" if desired == "-" else f"1 {desired} 0 320\n")
                self.put("module/applied", f"{desired} {frame} undo {BOOT_A}\n")
                self.put("boot-id", BOOT_A + "\n")
                blocked = subprocess.run([str(self.engine), "stop"], env=self.env, timeout=4, capture_output=True)
                self.assertNotEqual(blocked.returncode, 0)
                self.assertFalse(self.read("writes"))
                self.assertTrue(self.read("module/applied"))
                self.put("boot-id", BOOT_B + "\n")
                subprocess.run([str(self.engine), "stop"], env=self.env, timeout=4, capture_output=True, check=True)
                self.assertFalse(self.read("module/applied"))
                self.assertEqual(self.read("writes"), "size " + ("reset" if desired == "-" else desired))
                self.assertEqual(self.read("size.override"), "" if desired == "-" else desired)

    def test_unreadable_boot_identity_reports_start_failure(self):
        for identity in ("", "not-a-boot-id"):
            with self.subTest(identity=identity):
                self.put("boot-id", identity + "\n")
                if not identity:
                    (self.root / "boot-id").unlink()
                result = subprocess.run([str(self.engine), "start"], env=self.env,
                                        timeout=4, capture_output=True, text=True)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("boot ID", result.stderr)
                self.assertFalse(self.read("writes"))

    def test_stop_never_signals_an_unrelated_live_process(self):
        other = subprocess.Popen(["/bin/sleep", "30"])
        try:
            self.put("module/pid", str(other.pid))
            subprocess.run([str(self.engine), "stop"], env=self.env, timeout=5,
                           stdout=subprocess.PIPE, stderr=subprocess.STDOUT, check=True)
            self.assertIsNone(other.poll())
            self.assertFalse(self.read("writes"))
        finally:
            other.terminate()
            other.wait(timeout=2)


if __name__ == "__main__":
    unittest.main()
