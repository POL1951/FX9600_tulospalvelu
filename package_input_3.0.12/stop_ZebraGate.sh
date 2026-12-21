#!/bin/sh
# Stop script for ZebraGate.
#
# Stops the supervisor first (so that it does not restart the application) and
# then every Java process that runs ZebraGate.jar. Does not depend on 'ps'
# options, which differ between Linux versions; reads /proc directly instead.
#
# NOTE: this file must have Unix (LF) line endings.

APP_DIR=/apps
SUP_PID_FILE="$APP_DIR/ZebraGate_supervisor.pid"

echo "Stopping application"

# 1. Supervisor, only if the PID in the file really is our start script.
if [ -f "$SUP_PID_FILE" ]; then
    SUP_PID=$(cat "$SUP_PID_FILE")
    if [ -n "$SUP_PID" ] && [ -r "/proc/$SUP_PID/cmdline" ] \
        && tr '\000' ' ' < "/proc/$SUP_PID/cmdline" | grep -q "start_ZebraGate"; then
        kill -9 "$SUP_PID" 2>/dev/null && echo "Stopped supervisor $SUP_PID"
    fi
    rm -f "$SUP_PID_FILE"
fi

# 2. Every java process running ZebraGate.jar.
for d in /proc/[0-9]*
do
    pid=${d#/proc/}
    [ "$pid" = "$$" ] && continue
    if [ -r "$d/cmdline" ] && tr '\000' ' ' < "$d/cmdline" 2>/dev/null | grep -q "ZebraGate\.jar"; then
        kill -9 "$pid" 2>/dev/null && echo "Stopped ZebraGate process $pid"
    fi
done

# 3. The same application under its old name SiritVisi (versions up to 2.1.5). It must never run
#    at the same time: both would use ports 50007/50008 and the single LLRP connection.
for d in /proc/[0-9]*
do
    pid=${d#/proc/}
    [ "$pid" = "$$" ] && continue
    if [ -r "$d/cmdline" ] && tr '\000' ' ' < "$d/cmdline" 2>/dev/null | grep -q -E "start_SiritVis[i]|SiritVis[i]\.jar"; then
        kill -9 "$pid" 2>/dev/null && echo "Stopped old SiritVisi process $pid"
    fi
done
rm -f "$APP_DIR/SiritVisi_supervisor.pid"

echo "Stopped application"
