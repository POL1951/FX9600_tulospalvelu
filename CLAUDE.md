# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

ZebraGate 3.x is the **results service (tulospalvelu) version** of ZebraGate. It runs on a Zebra FX9600
RFID reader, reads tags over LLRP with Zebra's RFID API3 SDK, and emulates an FX9500 / Sirit INfinity 610
towards a timing / results system. The Outokumpu Tornio gate version (2.x) lives in C:\FX9600_codex and on
GitHub POL1951/ZebraGate (branch `main`); do not touch those. This version lives in C:\FX9600_result and in
GitHub POL1951/FX9600_tulospalvelu, and is free to change.

Protocol (from a Wireshark capture of the results software against a real FX9500, 2026-12-19):

- Port 50007, commands, one per line (`\r\n`); replies end with `\r\n\r\n`.
  - `tag.db.get_and_purge()` -> `ok\r\n(tag_id=0x<EPC>, first=..., last=..., antenna=1, repeat=N)\r\n...\r\n\r\n`
    (one line per tag seen since the previous purge; empty database -> `ok\r\n\r\n`).
    The results software polls this every 10 s on a NEW short connection each time.
  - `tag.reporting.depart_fields=tag_id time antenna`, `reader.register_event(<id>, event.tag.depart)`,
    `info.time=2026-12-19T17:54:38.199` (client's local time) on a persistent connection. All answered `ok`.
  - Also implemented: `tag.db.get()`, `tag.db.purge()`, arrive_fields, unregister_event, trigger_event(ping),
    `info.time` (query), `modem.diag.current_temperature`. Unknown commands are logged and answered `ok`.
- Port 50008, events: first `event.connection id = N`, then
  `event.tag.depart tag_id=0x..., last=2026-12-19T17:54:36.580, antenna=1` (fields separated by ", ").
  `event.tag.arrive` likewise with `first=`. Nothing is sent until the client registers the event.
- tag_id is always the full EPC, `0x` + upper case hex, any length. No filtering by default.
- Timestamps: local time `yyyy-MM-ddTHH:mm:ss.SSS`, the moment the READER saw the tag (TagData.SeenTime,
  read field by field - SYSTEMTIME.ConvertTimetoString() has been seen to hang). If that timestamp is not
  within 10 s of the FX9600 clock (as UTC or as local time), processing time is used; the STATUS log line
  shows which. `info.time=` does not set the FX9600 clock: the difference is kept (`clockOffsetMs`) and added
  to every timestamp sent, which also hides a wrong time zone on the FX9600.
- Antenna power: `antenna.power.dbm` sets every antenna (nearest step of the reader's power table, logged
  at connect). Not set = the reader's own setting.
- Inventory uses the reader's default reporting. `inventory.reportEveryTag=true` (tag report trigger 1) made
  3.0.3 read nothing on the FX9600 - do not make it the default. Timestamp order: SeenTime UTC
  (as UTC or local), then SeenTime uptime (unit and offset calibrated), then processing time. The first 5
  reads after connect are dumped to the log ("Timestamp diagnostics"); STATUS shows maxDelayMs and maxBatch.
- 3.0.3 on the test reader (hundreds of tags): reader gave no usable timestamps (processing time), reads
  stuck at 100 per batch, ~10000 reads per 85 s, delays up to 10 s. 3.0.4 adds msGetReadTags/msTimestamps/
  msHandle and heap figures to STATUS, `reader.batch` (default 500), `time.source=auto|host`, and gives up
  parsing reader timestamps after 500 failures in a row.
- 3.0.4 on the test reader: reader UTC timestamps ARE correct (SeenTime UTC), but processing lagged 14 s
  (all very slow: ~110 ms per read, heap 6 MB of 95 MB), so the old 10 s skew limit rejected them. 3.0.5:
  skew limit 120 s, PEAK_RSSI no longer requested, `reader.session=0..3` (Gen2 session S1/S2 cuts reads).
  getAntennaRfConfig throws NoSuchFieldError extendedOnTimeMicroseconds: the bundled 2020 SDK jar is older
  than the reader's native library.
- 3.0.6: start_ZebraGate.sh runs `java -cp /mnt/platform/lib/Symbol.RFID.API3.jar:/apps/ZebraGate.jar ZebraGate`
  so the reader's own API jar (matching its native lib) wins over the bundled one. Test reader: 246 MB RAM,
  ~3.5 MB free, no swap; the web UI (httpd) used 35 % CPU while open.
- 3.0.7: `tag.resend.minSec` (default 0 = off): the same tag is reported again only after that many seconds
  from its previous report (events and tag.db.get_and_purge kept separately; suppressed count in STATUS).
  Commands `tag.reporting.resend_time[=s]` (ZebraGate's own) and `tag.reporting.depart_time[=ms]` (FX9500)
  change them until restart.
- 3.0.8: commands of Pentti's "Lukijan asetukset" PC page (C:\Sirit\ReaderConfig\main.cpp):
  reader.login (ok), reader.profile.active (`reader.profile.name`, default zebragate), reader.profile.save(x)
  (rewrites those keys in the config file, commented `#key=` lines too), antennas.port_count,
  antennas.max_set_conducted_power, antennas.mux_sequence (AntennaInfo for inventory),
  antennas.N.conducted_power (0.1 dBm, 0 = antenna.power.dbm / reader's own),
  antennas.N.advanced.computed_conducted_power (actual), setup.tag_volume (Gen2 tag population).
  A change reconnects the reader (settings are applied at connect). Unknown `name=value` settings get
  `error.parser.unknown_variable` (not ok). Event registration is per event connection id (FX9500 way);
  connection ids come from a counter (10..99, see 3.0.15).
- 3.0.8 on the test reader: page works (antenna 1 set to 20.0 dBm), no NoSuchFieldError with the platform jar,
  getReadTags much faster, BUT reader timestamps unusable again (processing time) and reads stopped for good
  after ~4 min while connected/inventory running. Log showed the FX9600 starved: each log line ~1 s, events
  30 s behind (reader timestamps correct but beyond the 120 s skew limit later), the page's 5 s command timeout
  expiring (many "socket write failed"). 3.0.9: `reader.noReadReconnectSec` (default 60) reconnects; events and
  poll commands are no longer logged (`log.events`, `log.commands`); reader timestamps accepted up to 10 s
  ahead / 10 min behind.
- 3.0.10: antenna power below the reader's minimum refused; `led.onRead=true` lights the application LED
  green while reads come in (ReaderManagement.setUserLED, login with `reader.admin.user/password` from the
  local config only, own thread, at most one call a second). reader.profile.save now writes
  `ZebraGate.settings` next to the config (loaded after it, overrides it), because installing a .deb replaces
  /apps/ZebraGate.config.
- 3.0.11: the results software sometimes failed "Sirit-yhteyden avaaminen" (it waits ~0.5 s per reply):
  log writes (~1 s each on the starved FX9600) were done before replying. Logging is now asynchronous
  (`AsyncLogStream`, queue + writer thread, drops lines when full) and commands reply before logging.
- 3.0.11 did not fix it. Capture shows the client waits for its tag.db.get_and_purge() reply while connecting;
  processTags held tagLock through every getReadTags/timestamp call (seconds with many tags). 3.0.12: SDK
  calls and timestamps outside tagLock, lock only per batch update; replies >= 300 ms logged as "slow reply".
- 3.0.12 still failed with ONE tag: ZebraGate log showed the failing attempts open 50008 and then send no
  depart_fields at all (one attempt even registered and still gave up). Cause unknown; 3.0.13 keys
  socketBundles by a serial (not remote port) and logs every command / tag.db poll / id with log.commands=true.
- FOUND (3.0.13 log): failing attempts got ids >= 100 (112, 154, 325, 996...), the one with id 93 worked.
  The results software cannot handle 3-digit connection ids. 3.0.14: ids 1..99, skipping ids of live event
  connections. Do not change this. Id 4 failed too: 3.0.15 uses 10..99 (always two digits).
- 3.0.16: reader syslog showed inventory stopped/started every ~61 s with an empty field (noReadReconnectSec
  60). Pentti: reading must stay on continuously while connected. `reader.noReadReconnectSec` now defaults to 0;
  `reader.noReadProbeSec` (60) instead checks without stopping inventory (getRadioPowerState over LLRP) and
  reconnects only if that fails or the radio is off. A reader that answers but silently reads nothing cannot
  be told apart from an empty field.
- 3.0.17: Pentti wants NO automatic restarts; a lost reader must be shown to the operator.
  `reader.autoRestart` (default false): after the first successful connect, any fault (disconnect event,
  isConnected false, inventory stopped 10 s, failed probe, exception) -> state LOST: SDK disconnected, all
  client sockets closed, new ones refused (results software shows the connection failed), LED red with
  led.onRead. A new 50008 connection while LOST is refused but makes the main loop try the reader once.
  Settings-page changes still reconnect (operator action). At start it retries until the first connect.
  ZebraGate.noRestart file (written at start when autoRestart=false) stops start_ZebraGate.sh restarting the JVM.
- 3.0.18: GPI 1 permits reading, GPO 1 pulses for a new tag (Pentti's request 2026-12-22). `gpi.read.port/state`
  (default 1/high; an FX9600 input is pulled up, so an unwired input reads high = reading), `gpo.tag.port/pulseMs/state`
  (1/1000/high). Input not permitting = `readingPaused`: inventory stopped on purpose, connections stay open, never
  LOST; STATUS `inventory=paused(GPI 1)`. GPI event wakes the main loop, state polled every 2 s, 50 ms debounce; an
  unreadable GPI at connect = reading permitted, later = last state kept. Pulse: tag not in presentTags (and
  tag.resend.minSec, own map); a new tag extends a running pulse. All GPIO SDK calls on the main thread. Pentti
  ran it on the reader 2026-12-22: GPI 1 read at start, GPO 1 lamp works (connector pins: README).
- 3.0.19: departs survive a LAN break (Pentti's test 2026-12-22: short break recovered, a longer one needed a
  restart of the results software and lost the tags). Results client = event connection with depart but not arrive (the
  settings page registers both). Every depart has a running number; a connection keeps its departs until the
  PC's TCP has acknowledged them (tx_queue in /proc/net/tcp*). Nothing is written while the interface has no
  carrier (so the TCP connection stays idle and survives) or after 3 s without an acknowledgement. A connection
  lost in a break leaves `KeptEvents`, which the next results connection from the same IP gets (one each, only departs
  older than its registration), 2 s after registering because info.time= comes first. A normal close (reset, nothing
  waiting) keeps nothing. `event.keep.maxMin` 120, `event.keep.maxEvents` 20000, memory only. ZebraGate cannot
  connect to the PC: if the connection is gone, the results software must reopen it. Tested with sim.tags and iptables
  only.
- 3.0.19 on the reader: with the cable out LLRP to host.ip=192.168.0.88 (the reader's LAN address) died
  (CONNECTION_LOST), so reading stopped (state LOST) and there was nothing to keep. 3.0.20: host.ip=127.0.0.1 by default
  (Zebra's RFIDSample4App does the same), warning for a LAN address. The first operator retry got "Connection
  Already exists" (the reader still held the dead connection): such an attempt is now repeated for about 10 s. Pentti
  ran the cable-out test with 3.0.20 on the reader 2026-12-22: works.
- Depart: a tag departs `tag.depart.timeoutMs` (default 2000, FX9500 ~2 s) after its last read. The main
  loop runs at least every 100 ms.

## Build / run

No Maven/Gradle. FX9600 runs Java 8:

```
jc.bat   # javac --release 8 -cp lib\Symbol.RFID.API3.jar;. ZebraGate.java   (class version must be 52)
ja.bat   # jar cfm ZebraGate.jar manifest.txt ZebraGate*.class Config*.class com lib
j.bat    # java -cp lib\Symbol.RFID.API3.jar;. ZebraGate
```

Run on a PC without a reader: set `sim.tags=0x...,0x...` and `log.dir=.` in a copy of the config and run
`java -jar ZebraGate.jar my.config`; simulated tags come and go, so the results software can be tested.

Package: userAppPackageBuilder with `package_input_3.0.20.txt` (folder `package_input_3.0.20`: jar, config,
start/stop scripts with LF line endings). Test reader 192.168.0.88.

## Architecture

Everything is in `ZebraGate.java` (no packages): `Config` (static settings) and `ZebraGate` with nested classes.

- `main` loads the config, rotating log (`/apps/ZebraGate.log*`), single instance lock, heartbeat watchdog
  (halts the JVM after 180 s without progress; `start_ZebraGate.sh` restarts it), the two `SiritServerThread`s,
  then `runReaderLoop()` (or `runSimLoop()` with `sim.tags`).
- `runReaderLoop` connects, enables reader timestamps (TagStorageSettings), starts inventory, then loops:
  wait <= 100 ms for an SDK read wake-up, `processTags` (getReadTags -> `handleRead` -> `processDeparted`),
  watchdog every 5 s, STATUS every 60 s; reconnects with back-off 1 s -> 30 s on any problem.
- Tag state: `presentTags` (arrive/depart) and `tagDb` (since last purge), both `TagState`, guarded by
  `tagLock`. Command threads touch `tagDb` only through `tagDbReply()` under the lock.
- `handleCommand()` holds the whole command protocol; `SiritCommandThreadHandler` just reads lines and replies.
- `SocketBundle`: one per client; events go through a bounded queue and a sender thread.

The 2.x features tag.ranges, short tag ids, the admin port 50100 and the lukijahallinta PC tool are not
part of 3.x.
