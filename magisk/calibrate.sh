#!/system/bin/sh
# Measure the output delay of every connected phone with the host mic and fix
# its Snapcast latency. Phones are calibrated by themselves when they first
# connect; run this to redo them, e.g. after a phone switches to a Bluetooth
# speaker. Put the phones near the host. Music pauses ~15 s per phone.
# Run as root: su -c sh /data/adb/modules/snapparty/calibrate.sh
MODDIR=${0%/*}
. $MODDIR/common.sh

su 2000 -g 2000 -G 3003 -c "CLASSPATH=$JAR app_process / SnapCap calibrate" 2>&1
