import com.mot.rfid.api3.*;

import java.io.*;
import java.net.*;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Static settings from ZebraGate.config (Java .properties file).
 */
final class Config
{
    public String hostIp = "127.0.0.1";
    public int hostPort = 5084;

    // Optional tag filter. Empty / 0 = every tag is accepted (default for the results service).
    // Compared against the EPC in hex without the 0x prefix, upper case.
    public String rawPrefix = "";
    public int rawLengthMin = 0;
    public int rawLengthMax = 0;

    // A tag departs when it has not been read for this long (FX9500: about 2 s).
    public volatile long departTimeoutMs = 2000;

    // The same tag is reported again (event.tag.depart / arrive, tag.db line) only after this many
    // seconds have passed since it was last reported. 0 = off: every pass is reported (FX9500 way).
    public volatile int resendMinSec = 0;

    // Start inventory with tag report trigger 1 (experimental: 3.0.2 read nothing with it on the FX9600).
    public boolean reportEveryTag = false;

    // auto = use the reader's own timestamps if it gives them; host = always the processing time
    // (no TagStorageSettings change, no timestamp parsing: the 2.x way).
    public String timeSource = "auto";

    // Gen2 session 0-3 for every antenna, -1 = reader's own. S1/S2 make a tag that has been read stay
    // quiet for a while, which cuts the read rate a lot when many tags are in the field.
    public int session = -1;

    // Tags asked from the SDK per getReadTags call.
    public int readBatch = 500;

    // Transmit power of every antenna in dBm. NaN = leave the reader's own setting.
    public double antennaPowerDbm = Double.NaN;

    // Largest number of tags kept in the tag database between two tag.db.get_and_purge() calls.
    public int tagDbMaxTags = 20000;

    // Time zone of the timestamps until the client sends info.time. Empty = system default.
    public String timeZone = "";

    // If true, a ping is only answered while the RFID reader is connected and reading.
    public boolean pingRequiresReader = true;

    // Simulation without a reader: comma separated EPCs (0x...). Empty = use the real reader.
    public String simTags = "";

    public String configFile = "/apps/ZebraGate.config";

    // Logging
    public String logDir = "/apps";
    public int logMaxBytes = 1000000;
    public int logFiles = 5;

    static String str(Properties p, String key, String def)
    {
        String v = p.getProperty(key);
        return v == null ? def : v.trim();
    }

    static int integer(Properties p, String key, int def)
    {
        String v = p.getProperty(key);
        if (v == null || v.trim().isEmpty())
        {
            return def;
        }
        try
        {
            return Integer.parseInt(v.trim());
        }
        catch (NumberFormatException e)
        {
            System.out.println("WARNING: could not parse " + key + "='" + v + "' into an integer. Using default value: " + def);
            return def;
        }
    }

    void load(Properties p)
    {
        this.hostIp = str(p, "host.ip", this.hostIp);
        this.hostPort = integer(p, "host.port", this.hostPort);
        this.rawPrefix = str(p, "tag.raw.prefix", "").toUpperCase(Locale.ROOT);
        if (this.rawPrefix.startsWith("0X"))
        {
            this.rawPrefix = this.rawPrefix.substring(2);
        }
        this.rawLengthMin = integer(p, "tag.raw.length.min", 0);
        this.rawLengthMax = integer(p, "tag.raw.length.max", 0);
        this.departTimeoutMs = Math.max(100, integer(p, "tag.depart.timeoutMs", (int) this.departTimeoutMs));
        this.resendMinSec = Math.max(0, integer(p, "tag.resend.minSec", 0));
        this.tagDbMaxTags = Math.max(100, integer(p, "tag.db.maxTags", this.tagDbMaxTags));
        this.timeZone = str(p, "time.zone", "");
        this.reportEveryTag = Boolean.parseBoolean(str(p, "inventory.reportEveryTag", "false"));
        this.timeSource = str(p, "time.source", "auto").toLowerCase(Locale.ROOT);
        this.readBatch = Math.max(10, integer(p, "reader.batch", this.readBatch));
        this.session = integer(p, "reader.session", -1);
        String pw = str(p, "antenna.power.dbm", "");
        if (!pw.isEmpty())
        {
            try
            {
                this.antennaPowerDbm = Double.parseDouble(pw.replace(',', '.'));
            }
            catch (NumberFormatException e)
            {
                System.out.println("WARNING: could not parse antenna.power.dbm='" + pw + "', the reader's own power is used");
            }
        }
        this.pingRequiresReader = Boolean.parseBoolean(str(p, "ping.requiresReader", "true"));
        this.simTags = str(p, "sim.tags", "");
        this.logDir = str(p, "log.dir", this.logDir);
        this.logMaxBytes = integer(p, "log.maxBytes", this.logMaxBytes);
        this.logFiles = integer(p, "log.files", this.logFiles);
    }
}

/**
 * ZebraGate, results service version (3.x).
 *
 * Runs on a Zebra FX9600 and emulates an FX9500 / Sirit INfinity 610 for a timing (results) system:
 *  - port 50007: commands, one per line (tag.db.get_and_purge(), reader.register_event(...), info.time=..., ...)
 *  - port 50008: events (event.connection id = N, event.tag.arrive ..., event.tag.depart ..., ping)
 * The FX9600 itself is read over LLRP with the Zebra RFID API3.
 *
 * Message formats, as seen from a real FX9500 (Wireshark capture 2026-12-19):
 *   tag.db.get_and_purge()  ->  ok\r\n(tag_id=0x..., first=..., last=..., antenna=1, repeat=63)\r\n...\r\n\r\n
 *   event.tag.depart tag_id=0x..., last=2026-12-19T17:54:36.580, antenna=1\r\n\r\n
 * Timestamps are local time yyyy-MM-ddTHH:mm:ss.SSS, taken from the moment the reader saw the tag,
 * shifted by the clock difference given by the client with info.time=....
 */
public class ZebraGate
{
    private static final long HEARTBEAT_TIMEOUT_MS = 180000;
    private static final long INVENTORY_RESTART_MS = 10000;
    private static final long WATCHDOG_INTERVAL_MS = 5000;
    private static final long STATUS_INTERVAL_MS = 60000;
    private static final long RECONNECT_MIN_MS = 1000;
    private static final long RECONNECT_MAX_MS = 30000;
    private static final int MAX_READ_BATCHES = 50;
    private static final int EVENT_QUEUE_CAPACITY = 1000;
    private static final long SOCKET_SEND_TIMEOUT_MS = 10000;

    // The main loop wakes up at least this often, so departs are sent at most this much late.
    private static final long LOOP_INTERVAL_MS = 100;

    // A reader timestamp further than this from the FX9600's own clock is not trusted.
    // Processing can lag far behind with hundreds of tags (14 s seen on the test reader), so this is wide.
    private static final long READER_TIME_MAX_SKEW_MS = 120000;

    static final String VERSION = "3.0.7";

    private static final int COMMAND_PORT = 50007;
    private static final int EVENT_PORT = 50008;

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS");

    static final class RotatingLogStream extends OutputStream
    {
        private final File dir;
        private final String baseName;
        private final long maxBytes;
        private final int files;
        private FileOutputStream out = null;
        private long written = 0;

        RotatingLogStream(File dir, String baseName, long maxBytes, int files) throws IOException
        {
            this.dir = dir;
            this.baseName = baseName;
            this.maxBytes = Math.max(10000, maxBytes);
            this.files = Math.max(1, files);
            open(true);
        }

        private File file(int index)
        {
            return new File(dir, index == 0 ? baseName : baseName + "." + index);
        }

        private void open(boolean append) throws IOException
        {
            File f = file(0);
            this.out = new FileOutputStream(f, append);
            this.written = append ? f.length() : 0;
        }

        private void rotate() throws IOException
        {
            try
            {
                this.out.close();
            }
            catch (IOException e)
            {
                // ignore, we are rotating anyway
            }

            file(this.files - 1).delete();

            for (int i = this.files - 2; i >= 0; i--)
            {
                File src = file(i);
                if (src.exists())
                {
                    src.renameTo(file(i + 1));
                }
            }

            open(false);
        }

        @Override
        public synchronized void write(int b) throws IOException
        {
            write(new byte[] { (byte) b }, 0, 1);
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) throws IOException
        {
            if (this.written + len > this.maxBytes && this.written > 0)
            {
                rotate();
            }
            this.out.write(b, off, len);
            this.written += len;
        }

        @Override
        public synchronized void flush() throws IOException
        {
            this.out.flush();
        }
    }

    // ------------------------------------------------------------------------------------------
    // State
    // ------------------------------------------------------------------------------------------

    private final RFIDConfig rfidConfig = new RFIDConfig();
    private final ConcurrentHashMap<Integer, SocketBundle> socketBundles = new ConcurrentHashMap<>();

    private volatile RFIDReader reader = null;
    private final EventsHandler eventsHandler;
    private final Config config;
    private final ZoneId zone;

    // Present tags for arrive/depart. Guarded by tagLock.
    private final HashMap<String, TagState> presentTags = new HashMap<>();
    // Tag database for tag.db.get_and_purge(), in first-seen order. Guarded by tagLock.
    private LinkedHashMap<String, TagState> tagDb = new LinkedHashMap<>();
    // tag.resend.minSec: when each tag was last reported (FX9600 clock), per channel. Guarded by tagLock.
    private final HashMap<String, Long> lastEventMs = new HashMap<>();
    private final HashMap<String, Long> lastDbMs = new HashMap<>();
    private long lastResendPruneMs = 0;
    private boolean tagDbFullLogged = false;
    private final HashMap<String, Long> invalidTagLogged = new HashMap<>();
    private final Object tagLock = new Object();

    // Client clock minus FX9600 clock in ms, set by info.time=.... Added to every timestamp sent.
    private volatile long clockOffsetMs = 0;

    // How reader timestamps are interpreted; decided from the first reads. Main thread only.
    private String readerTimeMode = "unknown";
    private long readerTimeFallbacks = 0;
    // Raw timestamps of the first reads after each connect are written to the log.
    private int timeDiagLeft = 0;
    // Largest delay from reader timestamp to processing, and largest getReadTags batch, since the last STATUS.
    private long maxDelayMs = 0;
    // Time spent since the last STATUS (main thread only).
    private long nsGetReadTags = 0;
    private long nsTimestamps = 0;
    private long nsHandle = 0;
    private int maxBatch = 0;

    private volatile boolean isInventoryRunning = false;
    private volatile long inventoryStoppedAtMs = 0;
    private volatile boolean reconnectRequested = false;
    private volatile String reconnectReason = "";
    private final LinkedBlockingQueue<Boolean> readWakeup = new LinkedBlockingQueue<>(1);

    private volatile boolean running = true;
    private final AtomicLong heartbeatMs = new AtomicLong(System.currentTimeMillis());
    private volatile String heartbeatWhere = "start";

    private final AtomicLong statReads = new AtomicLong();
    private final AtomicLong statArrives = new AtomicLong();
    private final AtomicLong statDeparts = new AtomicLong();
    private final AtomicLong statSuppressed = new AtomicLong();
    private final AtomicLong statInvalid = new AtomicLong();
    private final AtomicLong statPings = new AtomicLong();
    private final AtomicLong statReconnects = new AtomicLong();
    private final AtomicLong statPingsSuppressed = new AtomicLong();
    private final AtomicLong statDbPolls = new AtomicLong();
    private volatile long lastPingSuppressedLogMs = 0;
    private volatile String readerState = "DISCONNECTED";

    private boolean isReaderHealthy()
    {
        return "CONNECTED".equals(this.readerState) && this.isInventoryRunning;
    }

    public ZebraGate(Config config)
    {
        this.eventsHandler = new EventsHandler();
        this.config = config;
        ZoneId z = ZoneId.systemDefault();
        if (!config.timeZone.isEmpty())
        {
            try
            {
                z = ZoneId.of(config.timeZone);
            }
            catch (Exception e)
            {
                System.out.println("WARNING: unknown time.zone '" + config.timeZone + "', using " + z);
            }
        }
        this.zone = z;
    }

    // ------------------------------------------------------------------------------------------
    // Time
    // ------------------------------------------------------------------------------------------

    /** Log timestamp: the FX9600's own clock, without the client offset. */
    public String getTimeNowStr()
    {
        return LocalDateTime.now(this.zone).format(TIME_FORMAT);
    }

    /** Timestamp sent to the client: an FX9600 clock reading in ms, shifted to the client's clock. */
    String formatClientTime(long epochMs)
    {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs + this.clockOffsetMs), this.zone).format(TIME_FORMAT);
    }

    /**
     * info.time=2026-12-19T17:54:38.199: the client's local time. FX9500 sets its clock to it. A user
     * application may not set the FX9600 clock, so the difference is kept and added to every
     * timestamp. Because the difference is taken between local times, a wrong time zone on the
     * FX9600 is corrected as well. Returns null if the time can not be parsed.
     */
    Long setClientTime(String text)
    {
        try
        {
            String t = text.trim().replace(' ', 'T');
            LocalDateTime client = LocalDateTime.parse(t);
            long clientMs = client.atZone(this.zone).toInstant().toEpochMilli();
            long offset = clientMs - System.currentTimeMillis();
            this.clockOffsetMs = offset;
            return offset;
        }
        catch (Exception e)
        {
            return null;
        }
    }

    static long systemTimeToEpochMs(SYSTEMTIME st, ZoneId z)
    {
        return LocalDateTime.of(st.Year, st.Month, st.Day, st.Hour, st.Minute, st.Second, st.Milliseconds * 1000000)
            .atZone(z).toInstant().toEpochMilli();
    }

    /**
     * When the reader saw the tag, in epoch ms of the FX9600 clock. Uses the reader's own last seen
     * timestamp (millisecond resolution) so that processing delays do not show in the results.
     * The SDK does not say whether the timestamp is UTC or local time, so both are tried against the
     * FX9600 clock. If neither is plausible the processing time is used. SYSTEMTIME is read field by
     * field: ConvertTimetoString() has been seen to hang.
     */
    long readerSeenMs(TagData td, long nowMs)
    {
        if (this.readerTimeDisabled)
        {
            return nowMs;
        }
        long ms = readerSeenMsTry(td, nowMs);
        if (ms == nowMs && this.readerTimeMode.startsWith("processing"))
        {
            // Give up after many reads in a row without a usable reader timestamp: trying costs time.
            if (++this.consecutiveFallbacks >= 500)
            {
                this.readerTimeDisabled = true;
                printMessage("Reader gives no usable timestamps (500 reads in a row), using processing time from now on");
            }
        }
        else
        {
            this.consecutiveFallbacks = 0;
        }
        return ms;
    }

    private boolean readerTimeDisabled = false;
    private int consecutiveFallbacks = 0;

    long readerSeenMsTry(TagData td, long nowMs)
    {
        if (this.timeDiagLeft > 0)
        {
            this.timeDiagLeft--;
            printMessage("Timestamp diagnostics: " + describeTimes(td, nowMs));
        }
        try
        {
            SYSTEMTIME st = null;
            if (td.SeenTime != null && td.SeenTime.getUTCTime() != null)
            {
                st = td.SeenTime.getUTCTime().getLastSeenTimeStamp();
                if (st == null || st.Year < 2000)
                {
                    st = td.SeenTime.getUTCTime().getFirstSeenTimeStamp();
                }
            }
            if (st != null && st.Year >= 2000)
            {
                long utc = systemTimeToEpochMs(st, ZoneOffset.UTC);
                if (Math.abs(utc - nowMs) <= READER_TIME_MAX_SKEW_MS)
                {
                    noteReaderTimeMode("reader timestamp (UTC)");
                    return noteDelay(utc, nowMs);
                }
                long local = systemTimeToEpochMs(st, this.zone);
                if (Math.abs(local - nowMs) <= READER_TIME_MAX_SKEW_MS)
                {
                    noteReaderTimeMode("reader timestamp (local time)");
                    return noteDelay(local, nowMs);
                }
            }
        }
        catch (Throwable t)
        {
            // try the uptime timestamp
        }

        // Reader uptime timestamp: a counter since the reader started. Converted to the FX9600 clock
        // with the smallest observed (processing time - uptime), i.e. the read that arrived fastest.
        try
        {
            if (td.SeenTime != null && td.SeenTime.getUpTime() != null)
            {
                long up = td.SeenTime.getUpTime().getLastSeenTimeStamp();
                if (up <= 0)
                {
                    up = td.SeenTime.getUpTime().getFirstSeenTimeStamp();
                }
                if (up > 0)
                {
                    Long ms = uptimeToEpochMs(up, nowMs);
                    if (ms != null)
                    {
                        noteReaderTimeMode("reader uptime timestamp (" + (this.uptimeScale == 1000 ? "us" : "ms") + ")");
                        return noteDelay(ms, nowMs);
                    }
                }
            }
        }
        catch (Throwable t)
        {
            // fall through to processing time
        }

        this.readerTimeFallbacks++;
        noteReaderTimeMode("processing time (no usable reader timestamp)");
        return nowMs;
    }

    // Uptime calibration. Main thread only.
    private long uptimeFirst = -1;
    private long uptimeFirstHostMs = 0;
    private long uptimeScale = 0;          // 1000 = microseconds, 1 = milliseconds, 0 = not known yet
    private long uptimeOffsetMs = Long.MAX_VALUE;

    private Long uptimeToEpochMs(long up, long nowMs)
    {
        if (this.uptimeFirst < 0)
        {
            this.uptimeFirst = up;
            this.uptimeFirstHostMs = nowMs;
            return null;
        }
        if (this.uptimeScale == 0)
        {
            long hostElapsed = nowMs - this.uptimeFirstHostMs;
            if (hostElapsed < 3000)
            {
                return null;
            }
            double ratio = (double) (up - this.uptimeFirst) / hostElapsed;
            if (ratio > 500 && ratio < 2000)
            {
                this.uptimeScale = 1000;
            }
            else if (ratio > 0.5 && ratio < 2)
            {
                this.uptimeScale = 1;
            }
            else
            {
                printMessage("WARNING: reader uptime timestamp runs at an unknown rate (" + ratio + " per ms), not used");
                this.uptimeFirst = up;
                this.uptimeFirstHostMs = nowMs;
                return null;
            }
            printMessage("Reader uptime timestamp unit: " + (this.uptimeScale == 1000 ? "microseconds" : "milliseconds"));
        }
        long upMs = up / this.uptimeScale;
        this.uptimeOffsetMs = Math.min(this.uptimeOffsetMs, nowMs - upMs);
        return upMs + this.uptimeOffsetMs;
    }

    /** Remembers the largest delay between the reader seeing a tag and ZebraGate processing it. */
    private long noteDelay(long seenMs, long nowMs)
    {
        this.maxDelayMs = Math.max(this.maxDelayMs, nowMs - seenMs);
        return seenMs;
    }

    private static String st(SYSTEMTIME t)
    {
        if (t == null)
        {
            return "null";
        }
        return String.format("%04d-%02d-%02d %02d:%02d:%02d.%03d", t.Year, t.Month, t.Day, t.Hour, t.Minute, t.Second, t.Milliseconds);
    }

    private String describeTimes(TagData td, long nowMs)
    {
        StringBuilder sb = new StringBuilder("tag=" + td.getTagID() + " host=" + nowMs + " (" + getTimeNowStr() + ")");
        try
        {
            sb.append(" seenCount=").append(td.getTagSeenCount());
            if (td.SeenTime == null)
            {
                sb.append(" SeenTime=null");
            }
            else
            {
                UTCTime u = td.SeenTime.getUTCTime();
                sb.append(" utcFirst=").append(u == null ? "null" : st(u.getFirstSeenTimeStamp()));
                sb.append(" utcLast=").append(u == null ? "null" : st(u.getLastSeenTimeStamp()));
                UpTime up = td.SeenTime.getUpTime();
                sb.append(" upFirst=").append(up == null ? "null" : String.valueOf(up.getFirstSeenTimeStamp()));
                sb.append(" upLast=").append(up == null ? "null" : String.valueOf(up.getLastSeenTimeStamp()));
            }
        }
        catch (Throwable t)
        {
            sb.append(" error=").append(t);
        }
        return sb.toString();
    }

    private void noteReaderTimeMode(String mode)
    {
        if (!mode.equals(this.readerTimeMode))
        {
            this.readerTimeMode = mode;
            printMessage("Tag timestamps: " + mode);
        }
    }

    public void printMessage(String msg)
    {
        System.out.println(getTimeNowStr() + " " + msg);
    }

    private void heartbeat(String where)
    {
        this.heartbeatWhere = where;
        this.heartbeatMs.set(System.currentTimeMillis());
    }

    // ------------------------------------------------------------------------------------------
    // SDK listener: runs on SDK threads, only wakes the main thread and tracks state.
    // ------------------------------------------------------------------------------------------

    class EventsHandler implements RfidEventsListener
    {
        public void sendPing()
        {
            if (!rfidConfig.sendPing)
            {
                return;
            }
            if (config.pingRequiresReader && !isReaderHealthy())
            {
                long suppressed = statPingsSuppressed.incrementAndGet();
                long now = System.currentTimeMillis();
                if (now - lastPingSuppressedLogMs > STATUS_INTERVAL_MS)
                {
                    lastPingSuppressedLogMs = now;
                    printMessage("Ping not answered because the reader is not working (reader=" + readerState
                        + ", inventory=" + (isInventoryRunning ? "running" : "stopped") + "). Suppressed so far: " + suppressed);
                }
                return;
            }
            statPings.incrementAndGet();
            // Same text as ZebraGate 2.x sends (accepted by Visy); the results service does not use ping.
            EventsPrint("ping");
        }

        public void eventReadNotify(RfidReadEvents e)
        {
            readWakeup.offer(Boolean.TRUE);
        }

        public void eventStatusNotify(RfidStatusEvents e)
        {
            try
            {
                STATUS_EVENT_TYPE type = e.StatusEventData.getStatusEventType();

                if (type == STATUS_EVENT_TYPE.INVENTORY_START_EVENT)
                {
                    isInventoryRunning = true;
                }
                else if (type == STATUS_EVENT_TYPE.INVENTORY_STOP_EVENT)
                {
                    isInventoryRunning = false;
                    inventoryStoppedAtMs = System.currentTimeMillis();
                }
                else if (type == STATUS_EVENT_TYPE.DISCONNECTION_EVENT)
                {
                    String detail;
                    try
                    {
                        detail = String.valueOf(e.StatusEventData.DisconnectionEventData.getDisconnectionEvent());
                    }
                    catch (Throwable t)
                    {
                        detail = "unknown";
                    }
                    requestReconnect("disconnection event from reader: " + detail);
                }
                else if (type == STATUS_EVENT_TYPE.READER_EXCEPTION_EVENT)
                {
                    String detail;
                    try
                    {
                        detail = e.StatusEventData.ReaderExceptionEventData.getReaderExceptionEventType()
                            + " " + e.StatusEventData.ReaderExceptionEventData.getReaderExceptionEventInfo();
                    }
                    catch (Throwable t)
                    {
                        detail = "unknown";
                    }
                    printMessage("WARNING: reader exception event: " + detail);
                }

                printMessage("Status Notification: " + type + " isInventoryRunning: " + isInventoryRunning);
            }
            catch (Throwable t)
            {
                printMessage("ERROR in eventStatusNotify: " + t);
            }
        }
    }

    private void requestReconnect(String reason)
    {
        if (!this.reconnectRequested)
        {
            this.reconnectReason = reason;
            this.reconnectRequested = true;
            printMessage("Reconnect requested: " + reason);
        }
        this.readWakeup.offer(Boolean.TRUE);
    }

    // ------------------------------------------------------------------------------------------
    // Tags
    // ------------------------------------------------------------------------------------------

    public enum TagField
    {
        TAG_ID, TIME, ANTENNA, REPEAT
    }

    /** One tag: either a present tag (arrive/depart) or a tag database entry. */
    static final class TagState
    {
        final String tagId;      // 0x + EPC in upper case hex
        long firstMs;            // reader time of the first read (FX9600 clock)
        long lastMs;             // reader time of the latest read
        long lastHostMs;         // FX9600 clock when the latest read was processed (for depart timing)
        int antenna;
        long repeat;
        boolean reported;        // arrive of this pass was sent (tag.resend.minSec)

        TagState(String tagId, long seenMs, long hostMs, int antenna, int count)
        {
            this.tagId = tagId;
            this.firstMs = seenMs;
            this.lastMs = seenMs;
            this.lastHostMs = hostMs;
            this.antenna = antenna;
            this.repeat = count;
        }

        void seen(long seenMs, long hostMs, int antenna, int count)
        {
            // Reports can come slightly out of order; keep first as the earliest and last as the latest.
            if (seenMs < this.firstMs)
            {
                this.firstMs = seenMs;
            }
            if (seenMs >= this.lastMs)
            {
                this.lastMs = seenMs;
                this.antenna = antenna;
            }
            this.lastHostMs = Math.max(this.lastHostMs, hostMs);
            this.repeat += count;
        }
    }

    /** "0x" + EPC in upper case. The SDK gives the EPC in hex without 0x. */
    static String normalizeTagId(String raw)
    {
        String t = raw.trim().toUpperCase(Locale.ROOT);
        if (t.startsWith("0X"))
        {
            t = t.substring(2);
        }
        return "0x" + t;
    }

    /** Optional filter from the config file. By default every tag is accepted. */
    boolean acceptTag(String tagId)
    {
        String hex = tagId.substring(2);
        if (hex.isEmpty())
        {
            return false;
        }
        if (config.rawLengthMin > 0 && hex.length() < config.rawLengthMin)
        {
            return false;
        }
        if (config.rawLengthMax > 0 && hex.length() > config.rawLengthMax)
        {
            return false;
        }
        return config.rawPrefix.isEmpty() || hex.startsWith(config.rawPrefix);
    }

    private void logInvalidTag(String tagId)
    {
        statInvalid.incrementAndGet();
        long now = System.currentTimeMillis();
        Long last = invalidTagLogged.get(tagId);
        if (last == null || now - last > STATUS_INTERVAL_MS)
        {
            invalidTagLogged.put(tagId, now);
            printMessage("Ignored tag (filter in config): '" + tagId + "' (logged once a minute per tag)");
        }
    }

    /** One read. Caller holds tagLock. */
    void handleRead(String rawTagId, int antenna, long seenMs, long hostMs, int count)
    {
        if (rawTagId == null)
        {
            return;
        }
        String tagId = normalizeTagId(rawTagId);
        if (!acceptTag(tagId))
        {
            logInvalidTag(tagId);
            return;
        }
        statReads.incrementAndGet();

        // Tag database: everything since the last purge.
        TagState db = this.tagDb.get(tagId);
        if (db != null)
        {
            db.seen(seenMs, hostMs, antenna, count);
        }
        else if (this.tagDb.size() < config.tagDbMaxTags)
        {
            this.tagDb.put(tagId, new TagState(tagId, seenMs, hostMs, antenna, count));
        }
        else if (!this.tagDbFullLogged)
        {
            this.tagDbFullLogged = true;
            printMessage("WARNING: tag database full (" + config.tagDbMaxTags + " tags), new tags are left out until tag.db.get_and_purge()");
        }

        // Arrive / depart.
        TagState present = this.presentTags.get(tagId);
        if (present != null)
        {
            present.seen(seenMs, hostMs, antenna, count);
            return;
        }

        present = new TagState(tagId, seenMs, hostMs, antenna, count);
        this.presentTags.put(tagId, present);
        statArrives.incrementAndGet();
        if (rfidConfig.sendArrive)
        {
            // Arrive and depart of one pass share the resend window: the depart of a reported arrive is
            // still sent.
            if (resendAllowed(this.lastEventMs, tagId, hostMs))
            {
                present.reported = true;
                EventsPrint(tagMessage("event.tag.arrive", present, true));
            }
        }
    }

    /** Sends departs for tags not read within the depart timeout. Caller holds tagLock. */
    void processDeparted(long hostNowMs)
    {
        Iterator<Map.Entry<String, TagState>> it = this.presentTags.entrySet().iterator();
        while (it.hasNext())
        {
            TagState t = it.next().getValue();
            if (hostNowMs - t.lastHostMs >= config.departTimeoutMs)
            {
                it.remove();
                statDeparts.incrementAndGet();
                if (rfidConfig.sendDepart && (t.reported || resendAllowed(this.lastEventMs, t.tagId, hostNowMs)))
                {
                    EventsPrint(tagMessage("event.tag.depart", t, false));
                }
            }
        }
        pruneResend(hostNowMs);
    }

    /**
     * tag.resend.minSec: true if the tag may be reported now, and then remembers the time.
     * Caller holds tagLock.
     */
    boolean resendAllowed(Map<String, Long> last, String tagId, long nowMs)
    {
        long minMs = config.resendMinSec * 1000L;
        if (minMs <= 0)
        {
            return true;
        }
        Long prev = last.get(tagId);
        if (prev != null && nowMs - prev < minMs)
        {
            statSuppressed.incrementAndGet();
            return false;
        }
        last.put(tagId, nowMs);
        return true;
    }

    /** Forgets report times older than the resend window. Caller holds tagLock. */
    private void pruneResend(long nowMs)
    {
        if (nowMs - this.lastResendPruneMs < 10000)
        {
            return;
        }
        this.lastResendPruneMs = nowMs;
        long minMs = config.resendMinSec * 1000L;
        for (Map<String, Long> m : Arrays.asList(this.lastEventMs, this.lastDbMs))
        {
            m.values().removeIf(v -> nowMs - v >= minMs);
        }
    }

    /** event.tag.arrive tag_id=0x..., first=..., antenna=1 (fields as set with tag.reporting.*_fields). */
    String tagMessage(String name, TagState t, boolean arrive)
    {
        List<TagField> fields = arrive ? rfidConfig.arriveFields : rfidConfig.departFields;
        StringBuilder sb = new StringBuilder(name);
        boolean first = true;
        for (TagField f : TagField.values())
        {
            if (!fields.contains(f))
            {
                continue;
            }
            String part;
            switch (f)
            {
                case TAG_ID:
                    part = "tag_id=" + t.tagId;
                    break;
                case TIME:
                    part = arrive ? "first=" + formatClientTime(t.firstMs) : "last=" + formatClientTime(t.lastMs);
                    break;
                case ANTENNA:
                    part = "antenna=" + t.antenna;
                    break;
                case REPEAT:
                    part = "repeat=" + t.repeat;
                    break;
                default:
                    continue;
            }
            sb.append(first ? " " : ", ").append(part);
            first = false;
        }
        return sb.toString();
    }

    /** (tag_id=0x..., first=..., last=..., antenna=1, repeat=63) */
    String dbLine(TagState t)
    {
        return "(tag_id=" + t.tagId + ", first=" + formatClientTime(t.firstMs) + ", last=" + formatClientTime(t.lastMs)
            + ", antenna=" + t.antenna + ", repeat=" + t.repeat + ")";
    }

    /** Reply to tag.db.get() / tag.db.get_and_purge(): ok, then one line per tag. */
    String tagDbReply(boolean purge)
    {
        List<TagState> entries;
        synchronized (this.tagLock)
        {
            entries = new ArrayList<>();
            long now = System.currentTimeMillis();
            for (TagState t : this.tagDb.values())
            {
                // tag.db.get() only looks, so it does not use up the resend window.
                if (!purge || resendAllowed(this.lastDbMs, t.tagId, now))
                {
                    entries.add(t);
                }
            }
            if (purge)
            {
                this.tagDb = new LinkedHashMap<>();
                this.tagDbFullLogged = false;
            }
        }
        StringBuilder sb = new StringBuilder("ok");
        for (TagState t : entries)
        {
            sb.append("\r\n").append(dbLine(t));
        }
        return sb.toString();
    }

    /** Drains the SDK's tag buffer. Main thread only. */
    private void processTags(RFIDReader r)
    {
        synchronized (this.tagLock)
        {
            for (int batch = 0; batch < MAX_READ_BATCHES; batch++)
            {
                long t0 = System.nanoTime();
                TagData[] newTags = r.Actions.getReadTags(config.readBatch);
                this.nsGetReadTags += System.nanoTime() - t0;
                if (newTags == null || newTags.length == 0)
                {
                    break;
                }
                long hostMs = System.currentTimeMillis();
                this.maxBatch = Math.max(this.maxBatch, newTags.length);
                for (TagData td : newTags)
                {
                    if (td == null)
                    {
                        continue;
                    }
                    int count = 1;
                    try
                    {
                        count = Math.max(1, (int) td.getTagSeenCount());
                    }
                    catch (Throwable t)
                    {
                        count = 1;
                    }
                    long t1 = System.nanoTime();
                    long seen = readerSeenMs(td, hostMs);
                    long t2 = System.nanoTime();
                    handleRead(td.getTagID(), td.getAntennaID(), seen, hostMs, count);
                    this.nsTimestamps += t2 - t1;
                    this.nsHandle += System.nanoTime() - t2;
                }
                heartbeat("processTags");
                if (newTags.length < config.readBatch)
                {
                    break;
                }
            }
            processDeparted(System.currentTimeMillis());
        }
    }

    public void EventsPrint(String msg)
    {
        for (SocketBundle sb : this.socketBundles.values())
        {
            if (sb.isEvent() && sb.alive)
            {
                sb.QueueForSend(msg);
            }
        }
        // Without an event client the message is dropped silently: the results service may use
        // only tag.db.get_and_purge(). The STATUS line shows the counts.
    }

    public void SocketCleanUp()
    {
        for (Map.Entry<Integer, SocketBundle> entry : this.socketBundles.entrySet())
        {
            SocketBundle sb = entry.getValue();
            if (sb.isSendStuck())
            {
                sb.Print(" send stuck for over " + (SOCKET_SEND_TIMEOUT_MS / 1000) + " s, closing connection");
                sb.close();
            }
            if (!sb.alive)
            {
                sb.close();
                this.socketBundles.remove(entry.getKey(), sb);
            }
        }
    }

    /** Runtime settings changed by the command channel. */
    public class RFIDConfig
    {
        // FX9500 sends nothing until the client registers events. The results service registers
        // event.tag.depart only.
        public volatile boolean sendArrive = false;
        public volatile boolean sendDepart = false;
        public volatile boolean sendPing = false;

        // Replaced as a whole, so readers always see a consistent list.
        public volatile List<TagField> arriveFields = Collections.unmodifiableList(
            Arrays.asList(TagField.TAG_ID, TagField.TIME, TagField.ANTENNA));
        public volatile List<TagField> departFields = Collections.unmodifiableList(
            Arrays.asList(TagField.TAG_ID, TagField.TIME, TagField.ANTENNA));
    }

    /** "tag_id time antenna" or "tag_id, time" -> fields. Unknown words are ignored. */
    static List<TagField> parseFields(String text)
    {
        List<TagField> list = new ArrayList<>();
        for (String w : text.trim().toLowerCase(Locale.ROOT).split("[\\s,]+"))
        {
            TagField f = null;
            if (w.equals("tag_id"))
            {
                f = TagField.TAG_ID;
            }
            else if (w.equals("time"))
            {
                f = TagField.TIME;
            }
            else if (w.equals("antenna"))
            {
                f = TagField.ANTENNA;
            }
            else if (w.equals("repeat"))
            {
                f = TagField.REPEAT;
            }
            if (f != null && !list.contains(f))
            {
                list.add(f);
            }
        }
        return Collections.unmodifiableList(list);
    }

    static String fieldsText(List<TagField> fields)
    {
        StringBuilder sb = new StringBuilder();
        for (TagField f : fields)
        {
            if (sb.length() > 0)
            {
                sb.append(' ');
            }
            sb.append(f.name().toLowerCase(Locale.ROOT));
        }
        return sb.toString();
    }

    /** Which event a register/unregister/trigger command names: arrive, depart, ping or null. */
    static String eventName(String command)
    {
        // Accept both the FX9500 form (event.tag.depart) and the old ZebraGate form (tag_depart).
        String c = command.toLowerCase(Locale.ROOT).replace('_', '.');
        if (c.contains("tag.arrive"))
        {
            return "arrive";
        }
        if (c.contains("tag.depart"))
        {
            return "depart";
        }
        if (c.contains("ping"))
        {
            return "ping";
        }
        return null;
    }

    static Long parseLongOrNull(String s)
    {
        try
        {
            return Long.parseLong(s.trim());
        }
        catch (NumberFormatException e)
        {
            return null;
        }
    }

    /**
     * Handles one command line from port 50007 and returns the reply without the final \r\n\r\n.
     * Public for the off-line tests.
     */
    public String handleCommand(String line, SocketBundle bundle)
    {
        String cmd = line.trim();
        String lower = cmd.toLowerCase(Locale.ROOT);

        if (cmd.isEmpty())
        {
            return null;
        }

        if (lower.startsWith("tag.db.get_and_purge"))
        {
            statDbPolls.incrementAndGet();
            return tagDbReply(true);
        }
        if (lower.startsWith("tag.db.purge"))
        {
            synchronized (this.tagLock)
            {
                this.tagDb = new LinkedHashMap<>();
                this.tagDbFullLogged = false;
            }
            return "ok";
        }
        if (lower.startsWith("tag.db.get"))
        {
            return tagDbReply(false);
        }

        if (lower.startsWith("reader.register_event") || lower.startsWith("reader.unregister_event"))
        {
            boolean on = lower.startsWith("reader.register_event");
            String ev = eventName(cmd);
            if ("arrive".equals(ev))
            {
                rfidConfig.sendArrive = on;
            }
            else if ("depart".equals(ev))
            {
                rfidConfig.sendDepart = on;
            }
            else if ("ping".equals(ev))
            {
                rfidConfig.sendPing = on;
            }
            else
            {
                printMessage("ignoring unknown event in '" + cmd + "'");
                return "ok";
            }
            printMessage((on ? "registered" : "unregistered") + " event " + ev);
            return "ok";
        }

        if (lower.startsWith("reader.trigger_event"))
        {
            if ("ping".equals(eventName(cmd)))
            {
                eventsHandler.sendPing();
            }
            else
            {
                printMessage("ignoring unknown trigger event: '" + cmd + "'");
            }
            return "ok";
        }

        if (lower.startsWith("tag.reporting.arrive_fields") || lower.startsWith("tag.reporting.depart_fields"))
        {
            boolean arrive = lower.startsWith("tag.reporting.arrive_fields");
            int eq = cmd.indexOf('=');
            if (eq < 0)
            {
                return "ok " + fieldsText(arrive ? rfidConfig.arriveFields : rfidConfig.departFields);
            }
            List<TagField> fields = parseFields(cmd.substring(eq + 1));
            if (arrive)
            {
                rfidConfig.arriveFields = fields;
            }
            else
            {
                rfidConfig.departFields = fields;
            }
            printMessage((arrive ? "arrive" : "depart") + " fields: " + fieldsText(fields));
            return "ok";
        }

        if (lower.startsWith("tag.reporting.depart_time"))
        {
            // FX9500: milliseconds without a read before the tag departs. Not saved to the config file.
            int eq = cmd.indexOf('=');
            if (eq < 0)
            {
                return "ok " + config.departTimeoutMs;
            }
            Long v = parseLongOrNull(cmd.substring(eq + 1));
            if (v == null || v < 100)
            {
                return "error.parser.invalid_value";
            }
            config.departTimeoutMs = v;
            printMessage("depart time set to " + v + " ms by client (until restart)");
            return "ok";
        }

        if (lower.startsWith("tag.reporting.resend_time"))
        {
            // ZebraGate's own: seconds before the same tag is reported again (tag.resend.minSec).
            int eq = cmd.indexOf('=');
            if (eq < 0)
            {
                return "ok " + config.resendMinSec;
            }
            Long v = parseLongOrNull(cmd.substring(eq + 1));
            if (v == null || v < 0 || v > 86400)
            {
                return "error.parser.invalid_value";
            }
            config.resendMinSec = v.intValue();
            printMessage("resend time set to " + v + " s by client (until restart)");
            return "ok";
        }

        if (lower.startsWith("info.time"))
        {
            int eq = cmd.indexOf('=');
            if (eq < 0)
            {
                return "ok " + formatClientTime(System.currentTimeMillis());
            }
            Long offset = setClientTime(cmd.substring(eq + 1));
            if (offset == null)
            {
                printMessage("WARNING: could not parse time in '" + cmd + "'");
                return "ok";
            }
            printMessage("info.time from client: " + cmd.substring(eq + 1).trim() + ", clock offset " + offset + " ms");
            return "ok";
        }

        if (lower.startsWith("modem.diag.current_temperature"))
        {
            // The SDK has no temperature call; FX9500 clients only check that the reader answers.
            return "ok -274";
        }

        if (lower.startsWith("version.sw") || lower.startsWith("info.version"))
        {
            return "ok ZebraGate " + VERSION;
        }

        printMessage("unknown command answered with ok: '" + cmd + "'");
        return "ok";
    }

    public class SiritCommandThreadHandler extends Thread
    {
        private final SocketBundle bundle;

        public SiritCommandThreadHandler(int port, SocketBundle bundle)
        {
            super("SiritCommandThreadHandler");
            this.bundle = bundle;
            this.bundle.name = port + " -> " + bundle.name;
        }

        public void printMessage(String msg)
        {
            System.out.println(getTimeNowStr() + " " + this.bundle.name + " " + msg);
        }

        @Override
        public void run()
        {
            try
            {
                String fromClient;
                while (running && (fromClient = this.bundle.reader.readLine()) != null)
                {
                    String reply = handleCommand(fromClient, this.bundle);
                    if (reply == null)
                    {
                        continue;
                    }
                    // tag.db replies can be long; log only the first line.
                    if (!fromClient.trim().toLowerCase(Locale.ROOT).startsWith("tag.db.get"))
                    {
                        printMessage("'" + fromClient.trim() + "' -> '" + reply + "'");
                    }
                    this.bundle.sendNow(reply);
                }
            }
            catch (SocketException e)
            {
                printMessage("socket reset by remote party");
            }
            catch (Throwable e)
            {
                printMessage("ERROR: " + e);
            }
            finally
            {
                this.bundle.close();
            }
        }
    }

    public class SiritEventThreadHandler extends Thread
    {
        private final SocketBundle bundle;

        public SiritEventThreadHandler(int port, SocketBundle bundle)
        {
            super("SiritEventThreadHandler");
            this.bundle = bundle;
            this.bundle.name = port + " -> " + bundle.name;
        }

        public void printMessage(String msg)
        {
            System.out.println(getTimeNowStr() + " " + this.bundle.name + " " + msg);
        }

        @Override
        public void run()
        {
            try
            {
                // The client learns its connection id from this line and uses it in reader.register_event(id, ...).
                this.bundle.sendNow("event.connection id = " + this.bundle.id);
                String fromClient;
                while (running && (fromClient = this.bundle.reader.readLine()) != null)
                {
                    printMessage("unexpected line on event channel: '" + fromClient + "'");
                }
            }
            catch (SocketException e)
            {
                printMessage("socket reset by remote party");
            }
            catch (Throwable e)
            {
                printMessage("ERROR: " + e);
            }
            finally
            {
                this.bundle.close();
                printMessage("closing connection");
            }
        }
    }

    /**
     * One client connection. Event messages are put in a bounded queue and written by the
     * connection's own sender thread, so a slow or dead client never blocks tag processing.
     */
    public class SocketBundle
    {
        public volatile boolean alive;
        public int id;
        public int localport;
        public int remoteport;
        public String remoteaddr;
        public String name;
        public Socket socket;
        public PrintWriter writer;
        public BufferedReader reader;

        private final LinkedBlockingQueue<String> outgoing = new LinkedBlockingQueue<>(EVENT_QUEUE_CAPACITY);
        private final Object writerLock = new Object();
        private volatile Thread senderThread = null;
        private volatile long sendStartedAtMs = 0;

        public SocketBundle(Socket socket) throws IOException
        {
            this.alive = true;
            this.socket = socket;
            this.socket.setKeepAlive(true);
            this.socket.setTcpNoDelay(true);
            this.id = socket.getPort() % 100;
            this.localport = socket.getLocalPort();
            this.remoteport = socket.getPort();
            this.remoteaddr = socket.getInetAddress().getHostAddress();
            this.name = this.remoteaddr + ":" + this.remoteport;
            this.writer = new PrintWriter( socket.getOutputStream(), true);
            this.reader = new BufferedReader( new InputStreamReader( socket.getInputStream() ));
        }

        public void Print(String msg)
        {
            System.out.println(getTimeNowStr() + " " + this.localport + " '" + msg + "'");
        }

        public void Print(String prefix, String msg)
        {
            System.out.println(getTimeNowStr() + " " + this.localport + prefix + " '" + msg + "'");
        }

        /** Queues an event message. Never blocks. */
        public void QueueForSend(String msg)
        {
            if (this.alive && !this.outgoing.offer(msg))
            {
                this.Print(" -> " + this.remoteaddr + ":" + this.remoteport, "event queue full (" + EVENT_QUEUE_CAPACITY + "), closing slow client");
                close();
            }
        }

        /** Starts the sender thread of an event connection. */
        public void startSender()
        {
            if (!isEvent() || this.senderThread != null)
            {
                return;
            }

            Thread t = new Thread("SiritEventSender-" + this.remoteport)
            {
                @Override
                public void run()
                {
                    try
                    {
                        while (alive && running)
                        {
                            String msg = outgoing.poll(1000, TimeUnit.MILLISECONDS);
                            if (msg != null)
                            {
                                sendNow(msg);
                            }
                        }
                    }
                    catch (InterruptedException e)
                    {
                        // closing
                    }
                    catch (IOException e)
                    {
                        Print(" -> " + remoteaddr + ":" + remoteport, "send failed: " + e.getMessage());
                    }
                    finally
                    {
                        close();
                    }
                }
            };
            t.setDaemon(true);
            this.senderThread = t;
            t.start();
        }

        /** Writes one message now. Used by the sender thread and for command replies. */
        public void sendNow(String msg) throws IOException
        {
            synchronized (this.writerLock)
            {
                if (!this.alive)
                {
                    throw new SocketException("socket is closed");
                }

                this.sendStartedAtMs = System.currentTimeMillis();
                try
                {
                    // Pings are counted in the status line instead of being logged one by one.
                    if (isEvent() && !"ping".equals(msg))
                    {
                        this.Print(" -> " + this.remoteaddr + ":" + this.remoteport, msg);
                    }
                    this.writer.print(msg + "\r\n\r\n");
                    this.writer.flush();
                    if (this.writer.checkError())
                    {
                        throw new IOException("socket write failed");
                    }
                }
                finally
                {
                    this.sendStartedAtMs = 0;
                }
            }
        }

        public boolean isSendStuck()
        {
            long started = this.sendStartedAtMs;
            return started > 0 && System.currentTimeMillis() - started > SOCKET_SEND_TIMEOUT_MS;
        }

        public void close()
        {
            this.alive = false;
            try
            {
                this.socket.close();
            }
            catch (IOException e)
            {
                // already closed
            }

            Thread t = this.senderThread;
            if (t != null && t != Thread.currentThread())
            {
                t.interrupt();
            }
        }

        public boolean isEvent()
        {
            return this.localport == EVENT_PORT;
        }

        public boolean isCommand()
        {
            return this.localport == COMMAND_PORT;
        }

        public boolean isAlive()
        {
            return this.alive;
        }
    }

    /** Accept loop for one port. Survives bind failures and accept errors. */
    public class SiritServerThread extends Thread
    {
        private final int port;

        public SiritServerThread(int port)
        {
            super("SiritServer-" + port);
            this.port = port;
            setDaemon(true);
        }

        public void printMessage(String msg)
        {
            System.out.println(getTimeNowStr() + " " + this.port + " " + msg);
        }

        @Override
        public void run()
        {
            while (running)
            {
                ServerSocket serverSocket = null;
                try
                {
                    serverSocket = new ServerSocket();
                    serverSocket.setReuseAddress(true);
                    serverSocket.bind(new InetSocketAddress(this.port));
                    printMessage("accepting connections");

                    while (running)
                    {
                        Socket s = serverSocket.accept();
                        try
                        {
                            SocketBundle bundle = new SocketBundle(s);
                            Thread handler = (this.port == EVENT_PORT)
                                ? new SiritEventThreadHandler(this.port, bundle)
                                : new SiritCommandThreadHandler(this.port, bundle);
                            handler.setDaemon(true);

                            printMessage("connection accepted from " + bundle.name);
                            socketBundles.put(bundle.remoteport, bundle);
                            bundle.startSender();
                            handler.start();
                        }
                        catch (Throwable t)
                        {
                            printMessage("ERROR setting up connection: " + t);
                            try
                            {
                                s.close();
                            }
                            catch (IOException e)
                            {
                                // ignore
                            }
                        }
                    }
                }
                catch (Throwable t)
                {
                    printMessage("ERROR: server socket failed: " + t + ". Retrying in 5 seconds.");
                }
                finally
                {
                    if (serverSocket != null)
                    {
                        try
                        {
                            serverSocket.close();
                        }
                        catch (IOException e)
                        {
                            // ignore
                        }
                    }
                }

                try
                {
                    Thread.sleep(5000);
                }
                catch (InterruptedException e)
                {
                    return;
                }
            }
        }
    }

    private RFIDReader connectReader() throws InvalidUsageException, OperationFailureException
    {
        this.readerState = "CONNECTING";
        heartbeat("connect");

        RFIDReader r = new RFIDReader(config.hostIp, config.hostPort, 0); // hostname/ip, port (5084), timeout

        // If connecting fails, OperationFailureException is thrown.
        r.connect();
        heartbeat("connected");

        // ********************************************************************************************************
        // Reader MUST be connected before setting events or adding listeners. Otherwise you'll get null exception!
        // ********************************************************************************************************
        // Enables tag read notification. If this is set to false, no tag read notification will be sent.
        r.Events.setTagReadEvent(true);
        // When set to false, use GetReadTags(Ex) method to read the tags.
        r.Events.setAttachTagDataWithReadEvent(false);

        // To see when inventory (tag reading) has started or stopped
        r.Events.setInventoryStartEvent(true);
        r.Events.setInventoryStopEvent(true);

        // To see when the connection to the reader is lost or taken over by another LLRP client
        r.Events.setReaderDisconnectEvent(true);
        r.Events.setReaderExceptionEvent(true);

        // Ask the reader for its own first/last seen timestamps, antenna and seen count. Used for the
        // timestamps sent to the client. Failure is not fatal: processing time is used instead.
        if ("host".equals(config.timeSource))
        {
            this.readerTimeDisabled = true;
            printMessage("time.source=host: timestamps are the processing time, reader timestamps not requested");
        }
        else try
        {
            TagStorageSettings tss = r.Config.getTagStorageSettings();
            tss.setTagFields(new TAG_FIELD[] { TAG_FIELD.ANTENNA_ID, TAG_FIELD.FIRST_SEEN_TIME_STAMP,
                TAG_FIELD.LAST_SEEN_TIME_STAMP, TAG_FIELD.TAG_SEEN_COUNT });
            r.Config.setTagStorageSettings(tss);
        }
        catch (Throwable t)
        {
            printMessage("WARNING: could not enable reader timestamps (TagStorageSettings): " + t);
        }

        applyAntennaPower(r);
        applySession(r);

        // Add listener that only wakes up the main thread
        r.Events.addEventsListener(this.eventsHandler);

        return r;
    }

    /**
     * Sets the transmit power of every antenna to antenna.power.dbm (the nearest value the reader
     * supports). The reader gives its power table in 1/100 dBm (e.g. 1000 = 10.00 dBm).
     * Failure is logged only: the reader keeps its own power.
     */
    private void applyAntennaPower(RFIDReader r)
    {
        int[] table;
        try
        {
            table = r.ReaderCapabilities.getTransmitPowerLevelValues();
        }
        catch (Throwable t)
        {
            printMessage("WARNING: could not read the transmit power table: " + t);
            return;
        }
        if (table == null || table.length == 0)
        {
            printMessage("WARNING: reader gave an empty transmit power table");
            return;
        }
        double scale = table[table.length - 1] > 100 ? 100.0 : 1.0;
        printMessage("Transmit power range " + (table[0] / scale) + " - " + (table[table.length - 1] / scale) + " dBm, "
            + table.length + " steps");

        if (Double.isNaN(config.antennaPowerDbm))
        {
            logAntennaPower(r, table, scale, "reader's own setting (antenna.power.dbm not set)");
            return;
        }

        int best = 0;
        for (int i = 1; i < table.length; i++)
        {
            if (Math.abs(table[i] / scale - config.antennaPowerDbm) < Math.abs(table[best] / scale - config.antennaPowerDbm))
            {
                best = i;
            }
        }

        try
        {
            for (short id : r.Config.Antennas.getAvailableAntennas())
            {
                Antennas.AntennaRfConfig rf = r.Config.Antennas.getAntennaRfConfig(id);
                rf.setTransmitPowerIndex(best);
                r.Config.Antennas.setAntennaRfConfig(id, rf);
            }
            logAntennaPower(r, table, scale, "set from antenna.power.dbm=" + config.antennaPowerDbm);
        }
        catch (Throwable t)
        {
            printMessage("WARNING: could not set antenna power to " + (table[best] / scale) + " dBm: " + t);
        }
    }

    private void applySession(RFIDReader r)
    {
        if (config.session < 0 || config.session > 3)
        {
            return;
        }
        try
        {
            SESSION sess = SESSION.GetSession(config.session);
            for (short id : r.Config.Antennas.getAvailableAntennas())
            {
                Antennas.SingulationControl sc = r.Config.Antennas.getSingulationControl(id);
                sc.setSession(sess);
                r.Config.Antennas.setSingulationControl(id, sc);
            }
            printMessage("Gen2 session set to S" + config.session + " on every antenna");
        }
        catch (Throwable t)
        {
            printMessage("WARNING: could not set Gen2 session S" + config.session + ": " + t);
        }
    }

    private void logAntennaPower(RFIDReader r, int[] table, double scale, String source)
    {
        try
        {
            StringBuilder sb = new StringBuilder();
            for (short id : r.Config.Antennas.getAvailableAntennas())
            {
                int idx = r.Config.Antennas.getAntennaRfConfig(id).getTransmitPowerIndex();
                sb.append(" antenna ").append(id).append('=')
                    .append(idx >= 0 && idx < table.length ? String.valueOf(table[idx] / scale) : "index " + idx).append(" dBm");
            }
            printMessage("Transmit power:" + sb + " (" + source + ")");
        }
        catch (Throwable t)
        {
            printMessage("WARNING: could not read antenna power: " + t);
        }
    }

    private void startInventory(RFIDReader r) throws InvalidUsageException, OperationFailureException
    {
        // Report every tag read at once (tag report trigger 1), so that reads are not held in the
        // reader's buffer. If the reader refuses, fall back to its default reporting.
        boolean started = false;
        if (config.reportEveryTag) try
        {
            TriggerInfo ti = new TriggerInfo();
            ti.StartTrigger.setTriggerType(START_TRIGGER_TYPE.START_TRIGGER_TYPE_IMMEDIATE);
            ti.StopTrigger.setTriggerType(STOP_TRIGGER_TYPE.STOP_TRIGGER_TYPE_IMMEDIATE);
            ti.setTagReportTrigger(1);
            r.Actions.Inventory.perform(null, ti, null);
            started = true;
            printMessage("Inventory started, every tag reported at once (tag report trigger 1)");
        }
        catch (Throwable t)
        {
            printMessage("WARNING: inventory with tag report trigger 1 failed (" + t + "), using the reader's default reporting");
        }
        if (!started)
        {
            r.Actions.Inventory.perform();
            printMessage("Inventory started with the reader's default reporting");
        }
        this.timeDiagLeft = this.readerTimeDisabled ? 0 : 5;
        // Assume running; only an INVENTORY_STOP_EVENT turns this off.
        this.isInventoryRunning = true;
        this.inventoryStoppedAtMs = 0;
    }

    /** Disconnects without ever blocking the main thread for more than 10 seconds. */
    private void safeDisconnect(final RFIDReader r)
    {
        if (r == null)
        {
            this.isInventoryRunning = false;
            this.readerState = "DISCONNECTED";
            return;
        }

        this.readerState = "DISCONNECTING";
        heartbeat("disconnect");

        Thread t = new Thread("ReaderDisconnect")
        {
            @Override
            public void run()
            {
                try
                {
                    r.Events.removeEventsListener(eventsHandler);
                }
                catch (Throwable e)
                {
                    printMessage("removeEventsListener failed: " + e);
                }

                try
                {
                    if (isInventoryRunning && r.isConnected())
                    {
                        r.Actions.Inventory.stop();
                    }
                }
                catch (Throwable e)
                {
                    printMessage("Inventory.stop failed: " + e);
                }

                try
                {
                    if (r.isConnected())
                    {
                        r.disconnect();
                    }
                }
                catch (Throwable e)
                {
                    printMessage("disconnect failed: " + e);
                }
            }
        };
        t.setDaemon(true);
        t.start();

        try
        {
            t.join(10000);
        }
        catch (InterruptedException e)
        {
            // ignore
        }

        if (t.isAlive())
        {
            printMessage("WARNING: disconnect did not finish in 10 seconds, abandoning it");
        }

        this.isInventoryRunning = false;
        this.readerState = "DISCONNECTED";
    }

    /** Returns a reason string if the reader connection needs to be re-established, otherwise null. */
    private String checkReader(RFIDReader r)
    {
        if (this.reconnectRequested)
        {
            return this.reconnectReason;
        }

        boolean connected;
        try
        {
            connected = r.isConnected();
        }
        catch (Throwable t)
        {
            return "isConnected failed: " + t;
        }

        if (!connected)
        {
            return "reader reports not connected";
        }

        if (!this.isInventoryRunning)
        {
            long stoppedFor = System.currentTimeMillis() - this.inventoryStoppedAtMs;

            if (this.inventoryStoppedAtMs == 0 || stoppedFor >= INVENTORY_RESTART_MS)
            {
                printMessage("WARNING: inventory has been stopped for " + (stoppedFor / 1000) + " s, restarting it");
                try
                {
                    startInventory(r);
                }
                catch (Throwable t)
                {
                    return "restarting inventory failed: " + t;
                }
            }
        }

        return null;
    }

    private void logStatus()
    {
        int eventClients = 0;
        int commandClients = 0;
        for (SocketBundle sb : this.socketBundles.values())
        {
            if (sb.alive)
            {
                if (sb.isEvent())
                {
                    eventClients++;
                }
                else
                {
                    commandClients++;
                }
            }
        }

        int present;
        int dbTags;
        synchronized (this.tagLock)
        {
            present = this.presentTags.size();
            dbTags = this.tagDb.size();
            if (this.invalidTagLogged.size() > 1000)
            {
                this.invalidTagLogged.clear();
            }
        }

        long delay = this.maxDelayMs;
        int batch = this.maxBatch;
        printMessage("STATUS reader=" + this.readerState
            + " inventory=" + (this.isInventoryRunning ? "running" : "stopped")
            + " eventClients=" + eventClients
            + " commandClients=" + commandClients
            + " reads=" + statReads.get()
            + " arrives=" + statArrives.get()
            + " departs=" + statDeparts.get()
            + " resendMinSec=" + config.resendMinSec + " suppressed=" + statSuppressed.get()
            + " ignored=" + statInvalid.get()
            + " dbPolls=" + statDbPolls.get()
            + " presentTags=" + present
            + " dbTags=" + dbTags
            + " clockOffsetMs=" + this.clockOffsetMs
            + " timestamps='" + this.readerTimeMode + "' fallbacks=" + this.readerTimeFallbacks
            + " maxDelayMs=" + delay + " maxBatch=" + batch
            + " pings=" + statPings.get()
            + " reconnects=" + statReconnects.get()
            + " msGetReadTags=" + (this.nsGetReadTags / 1000000)
            + " msTimestamps=" + (this.nsTimestamps / 1000000)
            + " msHandle=" + (this.nsHandle / 1000000)
            + " memFreeKB=" + (Runtime.getRuntime().freeMemory() / 1024)
            + " memTotalKB=" + (Runtime.getRuntime().totalMemory() / 1024)
            + " memMaxKB=" + (Runtime.getRuntime().maxMemory() / 1024));
        this.nsGetReadTags = 0;
        this.nsTimestamps = 0;
        this.nsHandle = 0;
        this.maxDelayMs = 0;
        this.maxBatch = 0;
    }

    /** Main loop with the real reader. Never returns while running. */
    private void runReaderLoop()
    {
        long backoffMs = RECONNECT_MIN_MS;
        long lastStatusMs = 0;

        while (running)
        {
            RFIDReader r = null;
            this.reconnectRequested = false;
            this.reconnectReason = "";

            try
            {
                r = connectReader();
                this.reader = r;
                startInventory(r);

                this.readerState = "CONNECTED";
                printMessage("Reader connected and inventory started. Host: " + config.hostIp + ":" + config.hostPort);
                backoffMs = RECONNECT_MIN_MS;

                long lastWatchdogMs = System.currentTimeMillis();

                while (running)
                {
                    heartbeat("loop");
                    // Wake up on a read notification, or at least every LOOP_INTERVAL_MS for departs.
                    readWakeup.poll(LOOP_INTERVAL_MS, TimeUnit.MILLISECONDS);

                    processTags(r);
                    SocketCleanUp();

                    long now = System.currentTimeMillis();
                    if (this.reconnectRequested || now - lastWatchdogMs >= WATCHDOG_INTERVAL_MS)
                    {
                        lastWatchdogMs = now;
                        String reason = checkReader(r);
                        if (reason != null)
                        {
                            printMessage("Reader connection problem: " + reason);
                            break;
                        }
                    }
                    if (now - lastStatusMs >= STATUS_INTERVAL_MS)
                    {
                        lastStatusMs = now;
                        logStatus();
                    }
                }
            }
            catch (OperationFailureException e)
            {
                printMessage("Connecting to RFID reader failed. Hostname: " + config.hostIp + ", port: " + config.hostPort
                    + ". " + e.getStatusDescription() + " " + e.getVendorMessage());
            }
            catch (InvalidUsageException e)
            {
                printMessage("Reader API usage error: " + e.getInfo() + " " + e.getVendorMessage());
            }
            catch (InterruptedException e)
            {
                printMessage("Main loop interrupted");
            }
            catch (Throwable t)
            {
                printMessage("ERROR in main loop: " + t);
                t.printStackTrace();
            }

            this.reader = null;
            safeDisconnect(r);

            if (!running)
            {
                break;
            }

            statReconnects.incrementAndGet();
            printMessage("Reconnecting to reader in " + (backoffMs / 1000.0) + " s");

            long until = System.currentTimeMillis() + backoffMs;
            while (running && System.currentTimeMillis() < until)
            {
                heartbeat("backoff");
                try
                {
                    Thread.sleep(LOOP_INTERVAL_MS);
                }
                catch (InterruptedException e)
                {
                    break;
                }
                // Tags already present still depart while the reader is away.
                synchronized (this.tagLock)
                {
                    processDeparted(System.currentTimeMillis());
                }
                SocketCleanUp();
                long now = System.currentTimeMillis();
                if (now - lastStatusMs >= STATUS_INTERVAL_MS)
                {
                    lastStatusMs = now;
                    logStatus();
                }
            }

            backoffMs = Math.min(backoffMs * 2, RECONNECT_MAX_MS);
        }
    }

    /**
     * Simulation without a reader (sim.tags in the config). Each tag is present for 3-8 s, read every
     * 50-300 ms, then away for 2-6 s. For testing the results service on a PC.
     */
    private void runSimLoop()
    {
        String[] ids = config.simTags.split("[,;\\s]+");
        Random rnd = new Random();
        long[] presentUntil = new long[ids.length];
        long[] awayUntil = new long[ids.length];
        long[] nextRead = new long[ids.length];
        long lastStatusMs = 0;

        this.readerState = "CONNECTED";
        this.isInventoryRunning = true;
        printMessage("SIMULATION: no reader, " + ids.length + " simulated tags");

        while (running)
        {
            heartbeat("sim");
            long now = System.currentTimeMillis();
            synchronized (this.tagLock)
            {
                for (int i = 0; i < ids.length; i++)
                {
                    if (ids[i].isEmpty() || now < awayUntil[i])
                    {
                        continue;
                    }
                    if (presentUntil[i] == 0)
                    {
                        presentUntil[i] = now + 3000 + rnd.nextInt(5000);
                    }
                    if (now >= presentUntil[i])
                    {
                        presentUntil[i] = 0;
                        awayUntil[i] = now + 2000 + rnd.nextInt(4000);
                        continue;
                    }
                    if (now >= nextRead[i])
                    {
                        nextRead[i] = now + 50 + rnd.nextInt(250);
                        handleRead(ids[i], 1, now, now, 1);
                    }
                }
                processDeparted(now);
            }
            SocketCleanUp();
            if (now - lastStatusMs >= STATUS_INTERVAL_MS)
            {
                lastStatusMs = now;
                logStatus();
            }
            try
            {
                Thread.sleep(20);
            }
            catch (InterruptedException e)
            {
                return;
            }
        }
    }

    /** Halts the JVM if the main loop stops making progress. The start script restarts the process. */
    private void startHeartbeatWatchdog()
    {
        Thread t = new Thread("HeartbeatWatchdog")
        {
            @Override
            public void run()
            {
                while (true)
                {
                    try
                    {
                        Thread.sleep(10000);
                    }
                    catch (InterruptedException e)
                    {
                        return;
                    }

                    long silentMs = System.currentTimeMillis() - heartbeatMs.get();

                    if (silentMs > HEARTBEAT_TIMEOUT_MS)
                    {
                        printMessage("FATAL: main loop has been stuck for " + (silentMs / 1000) + " s at '" + heartbeatWhere
                            + "'. Dumping threads and halting so that the process is restarted.");

                        for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet())
                        {
                            System.out.println("Thread " + e.getKey().getName() + " state=" + e.getKey().getState());
                            for (StackTraceElement s : e.getValue())
                            {
                                System.out.println("    at " + s);
                            }
                        }
                        System.out.flush();

                        Runtime.getRuntime().halt(3);
                    }
                }
            }
        };
        t.setDaemon(true);
        t.start();
    }

    // Kept as a static field so the lock is never garbage collected.
    private static FileLock instanceLock = null;

    public static void main(String[] args)
    {
        String configFile = args.length > 0 ? args[0] : "/apps/ZebraGate.config";
        Config config = new Config();
        config.configFile = configFile;

        Properties prop = new Properties();
        try (FileInputStream fis = new FileInputStream(configFile))
        {
            prop.load(fis);
        }
        catch (FileNotFoundException ex)
        {
            System.out.println("FATAL: Configuration file not found. " + configFile);
            System.exit(1);
        }
        catch (IOException ex)
        {
            System.out.println("FATAL: Could not read configuration file. " + configFile);
            System.exit(1);
        }
        config.load(prop);

        try
        {
            RotatingLogStream log = new RotatingLogStream(new File(config.logDir), "ZebraGate.log", config.logMaxBytes, config.logFiles);
            PrintStream ps = new PrintStream(log, true);
            System.setOut(ps);
            System.setErr(ps);
        }
        catch (Throwable t)
        {
            System.out.println("WARNING: could not open log file in " + config.logDir + ", logging to stdout: " + t);
        }

        final ZebraGate app = new ZebraGate(config);

        app.printMessage("==================================================");
        app.printMessage("ZebraGate " + VERSION + " (results service / FX9500 emulation) starting. Config: " + configFile
            + ", reader: " + config.hostIp + ":" + config.hostPort
            + ", depart timeout " + config.departTimeoutMs + " ms"
            + ", resend after " + config.resendMinSec + " s"
            + ", time zone " + app.zone
            + ", antenna power " + (Double.isNaN(config.antennaPowerDbm) ? "reader's own" : config.antennaPowerDbm + " dBm")
            + ", filter: " + (config.rawPrefix.isEmpty() && config.rawLengthMin == 0 && config.rawLengthMax == 0
                ? "none" : "prefix='" + config.rawPrefix + "' length " + config.rawLengthMin + "-" + config.rawLengthMax));

        File lockFile = new File(config.logDir, "ZebraGate.lock");
        try
        {
            FileChannel channel = new RandomAccessFile(lockFile, "rw").getChannel();
            instanceLock = channel.tryLock();
            if (instanceLock == null)
            {
                app.printMessage("FATAL: another ZebraGate instance is already running (" + lockFile + " is locked). Exiting.");
                System.exit(2);
            }
        }
        catch (IOException e)
        {
            app.printMessage("WARNING: could not use lock file " + lockFile + ": " + e);
        }

        Thread.setDefaultUncaughtExceptionHandler((th, ex) ->
        {
            app.printMessage("ERROR: uncaught exception in thread " + th.getName() + ": " + ex);
            ex.printStackTrace();
        });

        app.startHeartbeatWatchdog();

        app.new SiritServerThread(COMMAND_PORT).start();
        app.new SiritServerThread(EVENT_PORT).start();

        if (config.simTags.isEmpty())
        {
            app.runReaderLoop();
        }
        else
        {
            app.runSimLoop();
        }

        app.printMessage("MAIN exit.");
        System.exit(0);
    }
}
