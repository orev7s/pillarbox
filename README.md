# PillarBox

PillarBox temporarily changes the logical display size on a rooted Android tablet while a selected app is in front. A 4:3 viewport on a wider landscape panel leaves space on the sides. The panel itself does not change; the number of logical pixels does.

## How it works

1. A shell daemon identifies the foreground app and looks up that exact package in your configuration.
2. For a selected app, it fits the chosen ratio inside the current baseline display size, aligning the dimensions to 8 pixels. For example, a 2560 × 1600 panel at 4:3 uses 2128 × 1600.
3. It applies an Android `wm size` override. This changes the **whole display**, not just that app. It does not change display density or modify game code.
4. When the selected app loses focus, the screen sleeps, or the engine stops, it attempts to restore the previous size override, if any. It must not undo a newer override owned by someone else.

The viewport is an input to each app's own layout and renderer. A specific field of view, HUD, or iPad-equivalent layout is not guaranteed. Switching can briefly resize system UI. Foldables, external displays, OEM power management, and apps that cache their startup metrics may behave differently.

## Getting started

**Moving from v1.0.0 or an RC test build:** v1.1.0 uses a new signing key. Android will not install it over those APKs.

1. Save rules you want to keep and note any custom display size or density before stopping the old version. Stopping or removing v1.0.0 can reset custom display overrides.
2. Stop PillarBox with the matching old installation and confirm the display has returned to normal. If stopping fails, leave the old installation intact and resolve recovery first.
3. If the old optional module is installed, remove it through its manager and reboot. Uninstall the old companion APK.
4. Install the v1.1.0 APK. If you use a module, install only the matching v1.1.0 ZIP and reboot.

The supported target is a rooted Android 11+ tablet. The companion app needs a superuser grant. The optional Magisk/KernelSU module starts the engine at boot; without it, start the engine from the app.

1. Install an APK from a source you trust. If using the optional module, install its matching ZIP in your root manager and reboot.
2. Open PillarBox, grant root, add an app, and select a ratio. Turn the engine on.
3. Switch between that app and the launcher to see the change. Turn the engine off to stop.

**Install location:** module-managed state lives in `/data/adb/pillarbox`. Standalone uses `/data/adb/pillarbox-app` under a protected root-owned parent directory. Do not manually run executables from an old `/data/local/tmp/pillarbox` install as part of migration. Prefer to stop an active engine before staging an update. If an upgrade is already staged, do not run a mismatched old daemon to force a reset; activate the matching release first.

## Configuration

Use the companion UI, or edit `config.json` in the active install directory. For example:

```json
{
  "enabled": true,
  "apps": {
    "com.example.reader": "4:3",
    "com.example.viewer": "16:10"
  }
}
```

### Stop an engine if the app cannot read its config

Before marking the module disabled or scheduling its removal, stop it in the matching app or with the module command below **and confirm it succeeds**. A failed uninstall hook does not cancel removal in Magisk or KernelSU: the manager can delete the installed module even though its recovery state remains.

A malformed config does not need to be deleted to stop the **matching installed engine**. In a root shell, run only the command for the installation that was active:

| Active installation | Stop and restore its owned size change |
| --- | --- |
| Module (including one marked disabled or pending removal) | `/data/adb/pillarbox/pillarboxd stop` |
| Standalone app | `/data/adb/pillarbox-app/pillarboxd stop` |

A module marked disabled or pending removal is not a reason to start a standalone engine for recovery. If the command fails or the matching executable is missing, keep the directory intact and inspect its `engine.log`. Do not delete `applied`, `baseline`, or `config.json`, or issue a blanket display reset: another size or density override may belong to you.

## Development

See [Building and testing](docs/development.md) for Gradle commands, host-only display tests, artifact checks, and the limits of local validation. Development builds neither need nor use the historical release signing credential.

## License

MIT. See [LICENSE](LICENSE).
