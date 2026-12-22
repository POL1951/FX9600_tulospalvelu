#!/bin/sh
# Start script for ZebraGate.
#
# Starts a supervisor loop in the background. With reader.autoRestart=true the
# supervisor restarts the Java application whenever it exits (crash, watchdog).
# With reader.autoRestart=false (default, ZebraGate.noRestart exists) it does not.
#
# NOTE: this file must have Unix (LF) line endings.

APP_DIR=/apps
JAR="$APP_DIR/ZebraGate.jar"
PLATFORM_JAR=/mnt/platform/lib/Symbol.RFID.API3.jar
SUP_PID_FILE="$APP_DIR/ZebraGate_supervisor.pid"
SUP_LOG="$APP_DIR/ZebraGate_supervisor.log"
OUT_LOG="$APP_DIR/ZebraGate.out"

echo "Starting application"

# Make sure no old copy is running. An old copy would keep ports 50007/50008
# and fight with the new one over the single LLRP connection to the reader.
sh "$APP_DIR/stop_ZebraGate.sh"

(
    trap '' HUP
    cd "$APP_DIR" || exit 1
    while true
    do
        # Keep the supervisor log small.
        if [ -f "$SUP_LOG" ] && [ "$(wc -c < "$SUP_LOG")" -gt 200000 ]; then
            mv -f "$SUP_LOG" "$SUP_LOG.1"
        fi

        # Keep the console output of the previous run (JVM crash messages end up here).
        if [ -f "$OUT_LOG" ]; then
            mv -f "$OUT_LOG" "$OUT_LOG.prev"
        fi

        echo "$(date '+%Y-%m-%dT%H:%M:%S') starting ZebraGate" >> "$SUP_LOG"
        # The reader's own RFID API jar first: it matches the reader's native library. The copy
        # inside ZebraGate.jar (SDK 2020) is used only if the reader has none.
        java -cp "$PLATFORM_JAR:$JAR" ZebraGate > "$OUT_LOG" 2>&1
        CODE=$?
        # ZebraGate writes this file when reader.autoRestart=false (default): no automatic restart.
        # Start the application again from the reader's web page or by rebooting the reader.
        if [ -f "$APP_DIR/ZebraGate.noRestart" ]; then
            echo "$(date '+%Y-%m-%dT%H:%M:%S') ZebraGate exited with code $CODE, NOT restarting (reader.autoRestart=false)" >> "$SUP_LOG"
            break
        fi
        echo "$(date '+%Y-%m-%dT%H:%M:%S') ZebraGate exited with code $CODE, restarting in 5 s" >> "$SUP_LOG"
        sleep 5
    done
) < /dev/null > /dev/null 2>&1 &

echo $! > "$SUP_PID_FILE"
echo "Started application in background (supervisor pid $!)"
