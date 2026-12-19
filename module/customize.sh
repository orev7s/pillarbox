#!/system/bin/sh

# Sourced by the manager after extraction. An update is staged until reboot:
# do not overwrite the current daemon or user settings while they are in use.
[ -s "$MODPATH/bin/pillarboxd" ] || abort "! PillarBox: engine is missing from the ZIP"
for script in bin/pillarboxd service.sh uninstall.sh; do
  set_perm "$MODPATH/$script" 0 0 0755 || abort "! PillarBox: cannot prepare $script"
done
ui_print "- PillarBox is staged. If switching from the standalone app,"
ui_print "  stop its engine and restore the display before rebooting."
ui_print "- Reboot to load the module engine."
