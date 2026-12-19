# Module acceptance

From the repository root on Linux, with Python 3.11+, a POSIX shell, awk,
flock and core utilities installed:

    python3 -B -m unittest discover -s tests/integration -v

Runs the actual module customization, boot, daemon CLI and uninstall scripts
together. Each case gets temporary module/state directories and a private
process group. Only the Android shell and data paths are relocated. getprop,
dumpsys and wm are stand-ins backed by files: the tests do not use adb, root,
a connected device or host display settings.

These cases verify the CLI, config, polling loop and cleanup contracts together;
they do not certify Android's shell utilities, display geometry on hardware,
install-manager compatibility, APK/UI behavior, or an OEM's permission policy.
