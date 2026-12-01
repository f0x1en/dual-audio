#!/system/bin/sh
# Magisk Action button: switch the party on or off.
# On: snapserver, mDNS announcement, latency calibration, APK link, capture.
# Off: all of it stops. Nothing runs at boot.
MODDIR=${0%/*}
. $MODDIR/common.sh

if capture_running; then
  party_stop
  echo "$(date) party off" >> $LOG
  echo "Party OFF. This phone plays audio normally."
  exit 0
fi

if [ ! -x $T/usr/bin/snapserver ]; then
  echo "snapserver missing. In Termux run: pkg install snapcast-server"
  exit 1
fi
cp $MODDIR/snapcap.jar $JAR && chmod 644 $JAR
server_running || server_start
advertise_running || advertise_start
autocal_running || autocal_start
publish_apk
capture_start
sleep 2
if ! capture_running; then
  echo "Capture failed:"
  cat /data/local/tmp/snapcap.log
  exit 1
fi
echo "$(date) party on" >> $LOG
echo "Party ON."
echo "Open Snapcast on every phone. New phones find this host by themselves."
echo "A phone that used another network before: open its server settings,"
echo "wait for the address to fill in, tap OK. Or type:"
share_ips | sed 's/^/  /'
if [ -n "$(pids 'darkhttpd')" ]; then
  echo
  echo "Friends without the Snapcast app: open in the browser"
  share_ips | awk -v port=$APK_PORT '{print "  http://" $1 ":" port "/snapcast.apk"}'
fi
