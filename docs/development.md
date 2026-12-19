# Building and testing PillarBox

## Local builds

Use JDK 17 or 21, Android SDK platform 34 and build-tools 34.0.0, and a compatible Gradle 8.x installation (Gradle 8.13 is the verification target). Set `ANDROID_HOME` or `sdk.dir` in an untracked `local.properties`. From the repository root:

```sh
gradle :app:assembleDebug :app:testDebugUnitTest packageModule
python3 tests/check_packages.py app/build/outputs/apk/debug/app-debug.apk dist/PillarBox-Module-v1.1.0.zip
```

The Windows shortcut is `.\build.ps1` with Gradle on `PATH`; `-SkipBuild` packages only the module. Gradle generates the APK's `assets/engine/pillarboxd` from the module source for each variant. If an older build left an ignored copy at `app/src/main/assets/engine/pillarboxd`, remove that obsolete generated file before rebuilding. Do not copy or edit generated assets by hand.

`packageModule` writes a ZIP from tracked module inputs, with stable entry order and timestamps. No device, root grant, flashing, or release publishing is required to test the packages. This ZIP does not contain an APK. Debug APKs use the Android debug signer and are for isolated local installations.

### Signing and installed users

`:app:assembleRelease` produces an **unsigned** APK. The historical release signer was shared publicly and cannot establish publisher identity. The key was removed from the current source tree but remains exposed in repository history. Published release candidates use a debug signer for disposable test installs only, not as a stable upgrade path. Do not sign an update with the historical credential. Stable v1.1.0 starts a new signing lineage. Existing installations follow the clean-install steps in the [README](../README.md#getting-started); the old APK cannot be updated in place. Use a separately controlled private signer for new distributions, not a key or password committed to the repository.

## Checks without a device

Run on Linux with Python 3, a POSIX shell, standard shell utilities and `flock`:

```sh
python3 tests/test_daemon.py
sh tests/module-lifecycle.sh
python3 -B -m unittest discover -s tests/integration -v
```

The daemon tests use disposable state directories, fictitious packages, and fake `wm` and `dumpsys` commands. They cover ratio geometry in both natural orientations, existing display overrides and unchanged density, rejected resize/retry, package and ratio matching, screen-off restoration, and stale PID handling. The only unrelated process used in the PID test is a disposable sleep child started by that test. Do not run the tests as root.

## Device checks

A no-root emulator can validate APK installation, ordinary activity launch, and denied/unavailable-root UI. It cannot validate Magisk/KernelSU installation, root prompts, a real OEM window manager, or game rendering. For device-level release testing, use a disposable test tablet, note its preexisting display size and density, and verify entering/leaving the selected app, suspend/resume, disable, reboot, uninstall, and preservation of the previous display configuration. Do not use production devices to validate restoration.
