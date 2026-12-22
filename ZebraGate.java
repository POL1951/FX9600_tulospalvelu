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

    // Reconnect if the reader has given no reads for this many seconds although inventory is running
    // (seen on the FX9600 2026-12-20 with 3.0.8: reads stopped for good while the FX9600 was starved).
    // 0 = off (default since 3.0.16): with an empty field it restarted inventory every minute, and the
    // results software expects the reader to read continuously while connected.
    public int noReadReconnectSec = 0;

    // Without reads for this many seconds, check WITHOUT stopping inventory that the reader still answers
    // (one LLRP query, getRadioPowerState) and that inventory is running; repeated at the same interval.
    // Reconnect only if the query fails or the radio is off. 0 = off.
    public int noReadProbeSec = 60;

    // false (default since 3.0.17): nothing restarts by itself. Once the reader connection has worked, any
    // fault (lost connection, inventory stopped, failed probe) leaves the reader disconnected: ZebraGate closes
    // every client connection and refuses new ones, so the results software shows that the connection was lost,
    // and the application LED turns red (if led.onRead is set up). The operator gets reading going again by
    // opening the connection in the results software again (an event connection to 50008 makes ZebraGate try
    // the reader once; that first attempt is refused, the next one works if the reader came back). The
    // watchdog's JVM halt and crashes are not restarted by start_ZebraGate.sh either (ZebraGate.noRestart).
    // Only a reconnect asked by a settings change (operator) is still done. At program start ZebraGate keeps
    // trying until the first connection succeeds (the reader may still be booting).
    // true = the 3.0.16 behaviour: reconnect with back-off, restart inventory, supervisor restarts the JVM.
    public boolean autoRestart = false;

    // Light the reader's application (user) LED green while tags are being read. Needs the reader's
    // admin login (reader management); the password is kept only in the config file on the reader.
    public boolean ledOnRead = false;
    public String rmUser = "admin";
    public String rmPassword = "";

    // GPI that permits reading (0 = not used). Inventory runs only while the input is at gpiReadHigh.
    // An FX9600 input is pulled up inside the reader: open = high, connected to ground = low. The default
    // (high) therefore keeps a reader with nothing wired to the input reading.
    public int gpiReadPort = 1;
    public boolean gpiReadHigh = true;

    // GPO that gives a pulse when a new tag comes into the field (0 = not used). gpoTagHigh is the state
    // set for the pulse; the other state is the idle one.
    public int gpoTagPort = 1;
    public int gpoTagPulseMs = 1000;
    public boolean gpoTagHigh = true;

    // Tags asked from the SDK per getReadTags call.
    public int readBatch = 500;

    // Transmit power of every antenna in dBm. NaN = leave the reader's own setting.
    public double antennaPowerDbm = Double.NaN;

    // Largest number of tags kept in the tag database between two tag.db.get_and_purge() calls.
    public int tagDbMaxTags = 20000;

    // Departs that a results software did not get because of a network break are kept this long (from the
    // tag's last read) and sent when the connection works again. 0 = not kept (3.0.18 and earlier).
    public int keepMaxMin = 120;
    public int keepMaxEvents = 20000;

    // Time zone of the timestamps until the client sends info.time. Empty = system default.
    public String timeZone = "";

    // If true, a ping is only answered while the RFID reader is connected and reading.
    public boolean pingRequiresReader = true;

    // Simulation without a reader: comma separated EPCs (0x...). Empty = use the real reader.
    public String simTags = "";

    public String configFile = "/apps/ZebraGate.config";

    // FX9500-style settings (the "Lukijan asetukset" PC page), saved with reader.profile.save(...).
    // Transmit power per antenna in 0.1 dBm (index = antenna number), 0 = not set (antenna.power.dbm
    // or the reader's own). Replaced as a whole.
    public static final int MAX_ANTENNAS = 16;
    public volatile int[] antennaPowerTenths = new int[MAX_ANTENNAS + 1];
    // Antennas used for inventory, "1 2 3 4"; empty = every antenna.
    public volatile String muxSequence = "";
    // FX9500 setup.tag_volume (e.g. "4_8"): sets the Gen2 tag population. Empty = reader's own.
    public volatile String tagVolume = "";
    // Name answered to reader.profile.active.
    public String profileName = "zebragate";

    // Logging
    public String logDir = "/apps";
    public int logMaxBytes = 1000000;
    public int logFiles = 5;
    // Log every event sent (one line per tag arrive/depart) / every command, also polls.
    public boolean logEvents = false;
    public boolean logCommands = false;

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

    /** high / low (also 1 / 0). */
    static boolean high(Properties p, String key, boolean def)
    {
        String v = str(p, key, "").toLowerCase(Locale.ROOT);
        if (v.equals("high") || v.equals("1"))
        {
            return true;
        }
        if (v.equals("low") || v.equals("0"))
        {
            return false;
        }
        if (!v.isEmpty())
        {
            System.out.println("WARNING: " + key + "='" + v + "' is not high or low. Using default value: " + (def ? "high" : "low"));
        }
        return def;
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
        this.keepMaxMin = Math.max(0, integer(p, "event.keep.maxMin", this.keepMaxMin));
        this.keepMaxEvents = Math.max(100, integer(p, "event.keep.maxEvents", this.keepMaxEvents));
        this.timeZone = str(p, "time.zone", "");
        this.reportEveryTag = Boolean.parseBoolean(str(p, "inventory.reportEveryTag", "false"));
        this.timeSource = str(p, "time.source", "auto").toLowerCase(Locale.ROOT);
        this.readBatch = Math.max(10, integer(p, "reader.batch", this.readBatch));
        this.session = integer(p, "reader.session", -1);
        this.noReadReconnectSec = Math.max(0, integer(p, "reader.noReadReconnectSec", this.noReadReconnectSec));
        this.noReadProbeSec = Math.max(0, integer(p, "reader.noReadProbeSec", this.noReadProbeSec));
        this.autoRestart = Boolean.parseBoolean(str(p, "reader.autoRestart", "false"));
        this.gpiReadPort = Math.max(0, integer(p, "gpi.read.port", this.gpiReadPort));
        this.gpiReadHigh = high(p, "gpi.read.state", this.gpiReadHigh);
        this.gpoTagPort = Math.max(0, integer(p, "gpo.tag.port", this.gpoTagPort));
        this.gpoTagPulseMs = Math.max(50, integer(p, "gpo.tag.pulseMs", this.gpoTagPulseMs));
        this.gpoTagHigh = high(p, "gpo.tag.state", this.gpoTagHigh);
        this.ledOnRead = Boolean.parseBoolean(str(p, "led.onRead", "false"));
        this.rmUser = str(p, "reader.admin.user", this.rmUser);
        this.rmPassword = str(p, "reader.admin.password", "");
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
        int[] tenths = new int[MAX_ANTENNAS + 1];
        for (int i = 1; i <= MAX_ANTENNAS; i++)
        {
            tenths[i] = Math.max(0, integer(p, "antennas." + i + ".conducted_power", 0));
        }
        this.antennaPowerTenths = tenths;
        this.muxSequence = ZebraGate.normalizeMux(str(p, "antennas.mux_sequence", ""));
        this.tagVolume = str(p, "setup.tag_volume", "");
        if (!this.tagVolume.isEmpty() && ZebraGate.tagPopulation(this.tagVolume) <= 0)
        {
            System.out.println("WARNING: could not parse setup.tag_volume='" + this.tagVolume + "', ignored");
            this.tagVolume = "";
        }
        this.profileName = str(p, "reader.profile.name", this.profileName);
        this.pingRequiresReader = Boolean.parseBoolean(str(p, "ping.requiresReader", "true"));
        this.simTags = str(p, "sim.tags", "");
        this.logDir = str(p, "log.dir", this.logDir);
        this.logMaxBytes = integer(p, "log.maxBytes", this.logMaxBytes);
        this.logFiles = integer(p, "log.files", this.logFiles);
        this.logEvents = Boolean.parseBoolean(str(p, "log.events", "false"));
        this.logCommands = Boolean.parseBoolean(str(p, "log.commands", "false"));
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
    // A reader timestamp is believed if it is at most this far ahead of the FX9600 clock and at most
    // READER_TIME_MAX_LAG_MS behind it (processing has been seen to lag over 30 s on a starved FX9600).
    private static final long READER_TIME_MAX_AHEAD_MS = 10000;
    private static final long READER_TIME_MAX_LAG_MS = 600000;

    static boolean plausibleReaderTime(long readerMs, long nowMs)
    {
        return readerMs - nowMs <= READER_TIME_MAX_AHEAD_MS && nowMs - readerMs <= READER_TIME_MAX_LAG_MS;
    }

    static final String VERSION = "3.0.20";

    // GPI: polled this often besides the GPI events; a new state must hold this long before it is used.
    private static final long GPI_POLL_MS = 2000;
    private static final long GPI_DEBOUNCE_MS = 50;

    private static final int COMMAND_PORT = 50007;
    private static final int EVENT_PORT = 50008;

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS");

    /**
     * Log writes go through a queue to their own thread, so that no thread ever waits for the flash:
     * on a starved FX9600 one log line took about a second, which made command replies so late that
     * the results software gave up opening the connection (it waits only about 0.5 s).
     * If the queue is full, lines are dropped and the count is written later.
     */
    static final class AsyncLogStream extends OutputStream
    {
        private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>(20000);
        private final AtomicLong dropped = new AtomicLong();

        AsyncLogStream(final OutputStream target)
        {
            Thread t = new Thread("LogWriter")
            {
                @Override
                public void run()
                {
                    while (true)
                    {
                        try
                        {
                            byte[] b = queue.take();
                            target.write(b);
                            long d = dropped.getAndSet(0);
                            if (d > 0)
                            {
                                target.write(("[log: " + d + " writes dropped, log queue full]\n").getBytes("ISO-8859-1"));
                            }
                        }
                        catch (InterruptedException e)
                        {
                            return;
                        }
                        catch (Throwable e)
                        {
                            // nowhere to report a log failure; keep going
                        }
                    }
                }
            };
            t.setDaemon(true);
            t.start();
        }

        @Override
        public void write(int b)
        {
            write(new byte[] { (byte) b }, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len)
        {
            if (!this.queue.offer(Arrays.copyOfRange(b, off, off + len)))
            {
                this.dropped.incrementAndGet();
            }
        }
    }

    /** Gives the log writer thread a moment before the JVM ends. */
    static void letLogDrain()
    {
        try
        {
            Thread.sleep(1500);
        }
        catch (InterruptedException e)
        {
            // ending anyway
        }
    }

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
    private final HashMap<String, Long> lastPulseMs = new HashMap<>();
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

    // GPI 1 / GPO 1. Every SDK call for them is made by the main thread.
    // True while the GPI does not permit reading: inventory is stopped on purpose, which is not a fault.
    private volatile boolean readingPaused = false;
    private volatile boolean gpiEvent = false;       // set by the SDK's GPI event: read the input now
    private boolean gpiUsable = false;               // the reader has the port and it answered at connect
    private boolean gpoUsable = false;
    private long gpiLastPollMs = 0;
    private long gpiPendingSinceMs = 0;              // a changed state is being debounced since; 0 = none
    private boolean gpiFailed = false;
    private long gpoPulseUntilMs = 0;                // guarded by tagLock (set in handleRead)
    private boolean gpoOn = false;
    private long gpoRetryMs = 0;
    private final AtomicLong statPulses = new AtomicLong();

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
    // Manual mode (reader.autoRestart=false): true until the reader is connected, and again after a fault.
    // While true, client connections are refused.
    private volatile boolean readerDown = true;
    private volatile boolean everConnected = false;
    // Set by a new event connection while the reader is down: try the reader once.
    private volatile boolean operatorRetry = false;
    private volatile String downReason = "not connected yet";
    // The reconnect was asked by a settings change (operator), not by a fault.
    private volatile boolean settingsReconnect = false;
    private volatile String lastProblem = "";

    private boolean isReaderHealthy()
    {
        return "CONNECTED".equals(this.readerState) && (this.isInventoryRunning || this.readingPaused);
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
                if (plausibleReaderTime(utc, nowMs))
                {
                    noteReaderTimeMode("reader timestamp (UTC)");
                    return noteDelay(utc, nowMs);
                }
                long local = systemTimeToEpochMs(st, this.zone);
                if (plausibleReaderTime(local, nowMs))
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
            if (!anyWants(EV_PING))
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
            EventsPrint(EV_PING, "ping");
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

                else if (type == STATUS_EVENT_TYPE.GPI_EVENT)
                {
                    if (e.StatusEventData.GPIEventData.getGPIPort() != config.gpiReadPort)
                    {
                        return;
                    }
                    gpiEvent = true;
                    readWakeup.offer(Boolean.TRUE);
                    return;   // the main loop logs what it does about it
                }

                printMessage("Status Notification: " + type + " isInventoryRunning: " + isInventoryRunning);
            }
            catch (Throwable t)
            {
                printMessage("ERROR in eventStatusNotify: " + t);
            }
        }
    }

    /**
     * Manual mode after a fault: close every client connection (the results software sees the connection
     * lost), keep the reader disconnected and wait until an event connection asks for a retry.
     */
    private void waitForOperator()
    {
        printMessage("READER CONNECTION LOST: " + this.downReason + ". Reading stopped; NOT restarting automatically"
            + " (reader.autoRestart=false). Client connections closed and refused until the results software"
            + " opens its connection again.");
        for (SocketBundle sb : this.socketBundles.values())
        {
            sb.close();
        }
        long lastStatusMs = System.currentTimeMillis();
        while (running && !this.operatorRetry)
        {
            heartbeat("lost");
            try
            {
                readWakeup.poll(LOOP_INTERVAL_MS, TimeUnit.MILLISECONDS);
            }
            catch (InterruptedException e)
            {
                return;
            }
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
        if (this.operatorRetry)
        {
            printMessage("Results software opened its connection: trying the reader once");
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
        this.lastTagReadMs = hostMs;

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
        requestPulse(tagId, hostMs);
        if (anyWants(EV_ARRIVE))
        {
            // Arrive and depart of one pass share the resend window: the depart of a reported arrive is
            // still sent.
            if (resendAllowed(this.lastEventMs, tagId, hostMs))
            {
                present.reported = true;
                EventsPrint(EV_ARRIVE, tagMessage("event.tag.arrive", present, true));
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
                if (departWanted() && (t.reported || resendAllowed(this.lastEventMs, t.tagId, hostNowMs)))
                {
                    if (t.reported && config.resendMinSec > 0)
                    {
                        this.lastEventMs.put(t.tagId, hostNowMs);   // the window runs from the latest report
                    }
                    sendDepart(t);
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

    /**
     * A new tag came into the field: GPO pulse. The pulse ends gpoTagPulseMs after the latest new tag, so
     * a new tag during a pulse makes it longer. tag.resend.minSec applies to pulses too, separately
     * from the events and the tag database. Caller holds tagLock.
     */
    private void requestPulse(String tagId, long nowMs)
    {
        if (config.gpoTagPort <= 0)
        {
            return;
        }
        long minMs = config.resendMinSec * 1000L;
        if (minMs > 0)
        {
            Long prev = this.lastPulseMs.get(tagId);
            if (prev != null && nowMs - prev < minMs)
            {
                return;
            }
            this.lastPulseMs.put(tagId, nowMs);
        }
        // From now, not from the batch time: a late batch still gives a full pulse.
        this.gpoPulseUntilMs = System.currentTimeMillis() + config.gpoTagPulseMs;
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
        for (Map<String, Long> m : Arrays.asList(this.lastEventMs, this.lastDbMs, this.lastPulseMs))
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
    /**
     * Drains the SDK's tag buffer. Main thread only. The SDK calls and timestamp parsing are done
     * without tagLock; the lock is held only to update the tag state of one batch, so command threads
     * (tag.db.get_and_purge) never wait for the reader. Holding it through the whole drain made
     * get_and_purge replies seconds late with many tags, and the results software gave up connecting.
     */
    private void processTags(RFIDReader r)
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
            this.lastReaderReadMs = hostMs;
            this.noReadProbes = 0;

            int n = newTags.length;
            String[] ids = new String[n];
            int[] antennas = new int[n];
            long[] seen = new long[n];
            int[] counts = new int[n];
            long t1 = System.nanoTime();
            for (int i = 0; i < n; i++)
            {
                TagData td = newTags[i];
                if (td == null)
                {
                    continue;
                }
                try
                {
                    counts[i] = Math.max(1, (int) td.getTagSeenCount());
                }
                catch (Throwable t)
                {
                    counts[i] = 1;
                }
                seen[i] = readerSeenMs(td, hostMs);
                ids[i] = td.getTagID();
                antennas[i] = td.getAntennaID();
            }
            long t2 = System.nanoTime();
            this.nsTimestamps += t2 - t1;
            synchronized (this.tagLock)
            {
                for (int i = 0; i < n; i++)
                {
                    if (ids[i] != null)
                    {
                        handleRead(ids[i], antennas[i], seen[i], hostMs, counts[i]);
                    }
                }
            }
            this.nsHandle += System.nanoTime() - t2;
            updateGpo(r);
            heartbeat("processTags");
            if (n < config.readBatch)
            {
                break;
            }
        }
        synchronized (this.tagLock)
        {
            processDeparted(System.currentTimeMillis());
        }
    }

    static final int EV_ARRIVE = 1;
    static final int EV_DEPART = 2;
    static final int EV_PING = 3;

    static boolean wants(SocketBundle sb, int kind)
    {
        return kind == EV_ARRIVE ? sb.wantArrive : kind == EV_DEPART ? sb.wantDepart : sb.wantPing;
    }

    // ------------------------------------------------------------------------------------------
    // Departs over a network break
    // ------------------------------------------------------------------------------------------
    //
    // A results software (an event connection with event.tag.depart but not event.tag.arrive) must get every
    // depart exactly once. Each depart has a running number. A connection keeps its departs until the PC has
    // acknowledged them (TCP level: the kernel's send queue, /proc/net/tcp). If the connection ends because
    // of a network break, the unacknowledged ones, and every depart after them, are kept in a KeptEvents and
    // given to the next connection the results software opens from the same address. That connection gets
    // only departs older than its own registration, so nothing is sent to it twice.
    //
    // The reader cannot open a connection to the PC: if the old connection is gone, the results software has
    // to open a new one.
    //
    // Lock order: tagLock, keepLock, SocketBundle.outLock. writerLock is never taken inside outLock.

    /** One message for an event connection: a depart (tag != null) or plain text (arrive, ping). */
    static final class OutEvent
    {
        final long seq;
        final TagState tag;      // no longer in presentTags, so it does not change
        final String text;
        final long createdMs;
        long sentMs;             // 0 = not written to the socket
        long endOffset;          // bytes written to the connection up to the end of this message

        OutEvent(long seq, TagState tag, String text)
        {
            this.seq = seq;
            this.tag = tag;
            this.text = text;
            this.createdMs = System.currentTimeMillis();
        }
    }

    /** Departs waiting for a results software whose connection was lost. Guarded by keepLock. */
    static final class KeptEvents
    {
        final String remoteaddr;
        final ArrayDeque<OutEvent> events;
        final long sinceMs = System.currentTimeMillis();
        final long lastAckMs;    // the results software was certainly there then

        KeptEvents(String remoteaddr, ArrayDeque<OutEvent> events, long lastAckMs)
        {
            this.lastAckMs = lastAckMs;
            this.remoteaddr = remoteaddr;
            this.events = events;
        }
    }

    private final Object keepLock = new Object();
    private final List<KeptEvents> kept = new ArrayList<>();   // guarded by keepLock
    private long departSeq = 0;                                // guarded by keepLock
    private volatile long keptDroppedLogMs = 0;
    private final AtomicLong statKeptSent = new AtomicLong();

    // The connection is considered broken when the PC has not acknowledged data for this long.
    private static final long ACK_STALL_MS = 3000;
    private static final long ACK_POLL_MS = 200;
    // At most this many unacknowledged bytes, so that a write never blocks and little is in doubt.
    private static final int MAX_UNACKED_BYTES = 8192;
    // Kept departs are sent this long after registration: the results software sets the clock
    // (info.time=) about 0.2 s after registering, and the timestamps are written with that clock.
    private static final long KEPT_SEND_DELAY_MS = 2000;
    private static final long KEPT_OFFER_DELAY_MS = 500;

    /** True if a depart has a receiver: a registered connection or a results software being waited for. */
    boolean departWanted()
    {
        synchronized (this.keepLock)
        {
            if (!this.kept.isEmpty())
            {
                return true;
            }
            for (SocketBundle sb : this.socketBundles.values())
            {
                if (sb.isEvent() && !sb.retired && sb.wantDepart)
                {
                    return true;
                }
            }
            return false;
        }
    }

    /** Gives a depart to every connection that registered it and to every results software waited for. */
    void sendDepart(TagState t)
    {
        List<SocketBundle> overflow = new ArrayList<>();
        synchronized (this.keepLock)
        {
            OutEvent first = new OutEvent(++this.departSeq, t, null);
            for (SocketBundle sb : this.socketBundles.values())
            {
                if (sb.isEvent() && !sb.retired && sb.wantDepart && !sb.enqueue(new OutEvent(first.seq, t, null)))
                {
                    overflow.add(sb);
                }
            }
            for (KeptEvents k : this.kept)
            {
                k.events.add(new OutEvent(first.seq, t, null));
                limitKept(k.events, k.remoteaddr);
            }
        }
        for (SocketBundle sb : overflow)
        {
            sb.closeSlow();
        }
    }

    /** Drops the oldest departs over the limits. Caller holds keepLock, or outLock of a connection's queue. */
    private void limitKept(ArrayDeque<OutEvent> q, String addr)
    {
        int dropped = 0;
        long oldest = System.currentTimeMillis() - config.keepMaxMin * 60000L;
        while (!q.isEmpty() && (q.size() > config.keepMaxEvents || q.peek().createdMs < oldest))
        {
            q.poll();
            dropped++;
        }
        long now = System.currentTimeMillis();
        if (dropped > 0 && now - this.keptDroppedLogMs > STATUS_INTERVAL_MS)
        {
            this.keptDroppedLogMs = now;
            printMessage("WARNING: departs kept for " + addr + " dropped (older than event.keep.maxMin="
                + config.keepMaxMin + " or over event.keep.maxEvents=" + config.keepMaxEvents + "; logged once a minute)");
        }
    }

    /** reader.register_event(id, event.tag.depart) and unregister. */
    void setWantDepart(SocketBundle sb, boolean on)
    {
        synchronized (this.keepLock)
        {
            if (on && !sb.wantDepart)
            {
                sb.departFromSeq = this.departSeq + 1;
                sb.departRegisteredMs = System.currentTimeMillis();
                for (KeptEvents k : this.kept)
                {
                    if (k.remoteaddr.equals(sb.remoteaddr))
                    {
                        sb.holdForKept();   // the kept ones first
                    }
                }
            }
            sb.wantDepart = on;   // kept departs are offered in SocketCleanUp()
        }
    }

    /**
     * Gives kept departs to a results software connection opened after the break, one lost connection's
     * departs to one new connection (several results softwares can run on one PC). Caller holds keepLock.
     */
    private void offerKept()
    {
        for (Iterator<KeptEvents> it = this.kept.iterator(); it.hasNext();)
        {
            KeptEvents k = it.next();
            limitKept(k.events, k.remoteaddr);
            if (k.events.isEmpty() && System.currentTimeMillis() - k.sinceMs > config.keepMaxMin * 60000L)
            {
                it.remove();
                printMessage("No longer waiting for the results software of " + k.remoteaddr + " (event.keep.maxMin)");
                continue;
            }
            for (SocketBundle sb : this.socketBundles.values())
            {
                // Opened after the lost connection last worked (the loss itself may be noticed much later).
                // A connection older than that is another results software of the same PC. The delay
                // lets the settings page register its arrive event, which tells it apart.
                if (!sb.isResultsClient() || sb.retired || !sb.alive || sb.gotKept || !sb.remoteaddr.equals(k.remoteaddr)
                    || sb.registeredMs() <= k.lastAckMs || System.currentTimeMillis() - sb.registeredMs() < KEPT_OFFER_DELAY_MS)
                {
                    continue;
                }
                it.remove();
                ArrayDeque<OutEvent> old = new ArrayDeque<>();
                for (OutEvent e : k.events)
                {
                    // The later ones it has got itself.
                    if (e.seq < sb.departFromSeq)
                    {
                        old.add(new OutEvent(e.seq, e.tag, null));
                    }
                }
                sb.addKept(old);
                printMessage("Results software " + sb.name + " (id " + sb.id + ") is back: sending " + old.size()
                    + " departs kept during the break");
                break;
            }
        }
    }

    /** Kernel's unacknowledged byte count of a connection from /proc/net/tcp*, or -1 if not found. */
    static long unackedBytes(Socket s)
    {
        byte[] ip = s.getInetAddress().getAddress();
        String ports1 = String.format(":%04X", s.getLocalPort());
        String ports2 = String.format(":%04X", s.getPort());
        // The address is printed as a 32-bit word in the CPU's byte order.
        String le = ip.length == 4 ? String.format("%02X%02X%02X%02X", ip[3], ip[2], ip[1], ip[0]) : "";
        String be = ip.length == 4 ? String.format("%02X%02X%02X%02X", ip[0], ip[1], ip[2], ip[3]) : "";
        for (String file : new String[] { "/proc/net/tcp6", "/proc/net/tcp" })
        {
            try (BufferedReader br = new BufferedReader(new FileReader(file)))
            {
                String l;
                while ((l = br.readLine()) != null)
                {
                    // sl local_address rem_address st tx_queue:rx_queue ...
                    if (l.indexOf(ports1) < 0 || l.indexOf(ports2) < 0)
                    {
                        continue;
                    }
                    String[] f = l.trim().split("\\s+");
                    if (f.length > 4 && f[1].endsWith(ports1) && f[2].endsWith(ports2)
                        && (f[2].endsWith(le + ports2) || f[2].endsWith(be + ports2))
                        && !f[3].equals("06") && !f[3].equals("0A"))
                    {
                        return Long.parseLong(f[4].substring(0, f[4].indexOf(':')), 16);
                    }
                }
            }
            catch (IOException | RuntimeException e)
            {
                // not Linux, or no such file
            }
        }
        return -1;
    }

    // Overridden only in tests.
    private static final String SYS_NET = System.getProperty("zebragate.sysClassNet", "/sys/class/net");

    /** Network interface of the connection's local address, or null. */
    static String interfaceOf(Socket s)
    {
        try
        {
            NetworkInterface ni = NetworkInterface.getByInetAddress(s.getLocalAddress());
            return ni == null ? null : ni.getName();
        }
        catch (Throwable t)
        {
            return null;
        }
    }

    /** False if the network cable of the interface is out. True also when it cannot be told. */
    static boolean linkUp(String ifName)
    {
        if (ifName == null)
        {
            return true;
        }
        try (FileInputStream in = new FileInputStream(SYS_NET + "/" + ifName + "/carrier"))
        {
            return in.read() != '0';
        }
        catch (IOException e)
        {
            return true;
        }
    }

    /** True if some live event connection has registered this event. */
    boolean anyWants(int kind)
    {
        for (SocketBundle sb : this.socketBundles.values())
        {
            if (sb.isEvent() && sb.alive && wants(sb, kind))
            {
                return true;
            }
        }
        return false;
    }

    /** Sends an event to every event connection that registered it. */
    public void EventsPrint(int kind, String msg)
    {
        for (SocketBundle sb : this.socketBundles.values())
        {
            if (sb.isEvent() && sb.alive && wants(sb, kind))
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
        synchronized (this.keepLock)
        {
            if (!this.kept.isEmpty())
            {
                offerKept();
            }
        }
    }

    /** Runtime settings changed by the command channel. */
    public class RFIDConfig
    {
        // FX9500 sends nothing until the client registers events (per event connection, see
        // SocketBundle.wantArrive etc.). The results service registers event.tag.depart only.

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
            if (ev == null)
            {
                printMessage("ignoring unknown event in '" + cmd + "'");
                return "ok";
            }
            // reader.register_event(31, event.tag.depart): only event connection 31 gets it (FX9500).
            // Without an id (old ZebraGate clients) every event connection gets it.
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\(\\s*(\\d+)\\s*,").matcher(cmd);
            Integer id = m.find() ? Integer.valueOf(m.group(1)) : null;
            int count = 0;
            for (SocketBundle sb : this.socketBundles.values())
            {
                if (!sb.isEvent() || !sb.alive || (id != null && sb.id != id))
                {
                    continue;
                }
                if ("arrive".equals(ev))
                {
                    sb.wantArrive = on;
                }
                else if ("depart".equals(ev))
                {
                    setWantDepart(sb, on);
                }
                else
                {
                    sb.wantPing = on;
                }
                count++;
            }
            if (id != null && count == 0)
            {
                printMessage("WARNING: no event connection with id " + id + " for '" + cmd + "'");
                return "error.parser.invalid_value";
            }
            printMessage((on ? "registered" : "unregistered") + " event " + ev
                + (id != null ? " for event connection " + id : " for every event connection (" + count + ")"));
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

        String settingReply = readerSettingCommand(cmd, lower);
        if (settingReply != null)
        {
            return settingReply;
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

        if (cmd.indexOf('=') >= 0 && !cmd.contains("("))
        {
            // A setting ZebraGate does not have: say so, so that a settings tool does not think it was saved.
            printMessage("WARNING: unknown setting refused: '" + cmd + "'");
            return "error.parser.unknown_variable";
        }
        printMessage("unknown command answered with ok: '" + cmd + "'");
        return "ok";
    }

    /**
     * Polls (tag.db.get, temperature, info.time query, login, plain queries) are not logged unless
     * log.commands=true: the settings page polls every 2 s, and log writes are slow on the FX9600.
     * Settings (name=value), event registration and profile save are always logged.
     */
    boolean logCommand(String line)
    {
        String l = line.trim().toLowerCase(Locale.ROOT);
        if (l.startsWith("tag.db.get"))
        {
            return false;   // replies can be long
        }
        if (config.logCommands)
        {
            return true;
        }
        return l.contains("=") || l.contains("register_event") || l.contains("profile.save") || l.contains("trigger_event")
            || l.startsWith("tag.db.purge");
    }

    // ---------------------------------------------------------------- FX9500 reader settings

    /** /apps/ZebraGate.config -> /apps/ZebraGate.settings */
    static File settingsFile(String configFile)
    {
        File c = new File(configFile);
        String name = c.getName();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        return new File(c.getAbsoluteFile().getParentFile(), base + ".settings");
    }

    // Filled from the reader at connect (main thread), read by the command threads.
    private volatile int readerPortCount = 0;          // 0 = not known yet
    private volatile int readerMaxPowerTenths = 0;     // 0 = not known yet
    private volatile int readerMinPowerTenths = 0;     // 0 = not known yet
    private volatile int[] readerPowerTenths = new int[Config.MAX_ANTENNAS + 1];
    // Set by a command thread when a setting that needs the reader changed; the main loop reconnects.
    private volatile boolean readerSettingsChanged = false;
    // FX9600 clock of the latest batch of reads (main thread); reset at every connect.
    private long lastReaderReadMs = System.currentTimeMillis();
    private volatile int noReadProbes = 0;
    // FX9600 clock of the latest accepted read, for the LED thread.
    private volatile long lastTagReadMs = 0;

    /**
     * led.onRead: keeps the application LED green while reads come in (one reader management call
     * a second at most, lit for 1 s each time), so it goes dark about a second after the last read.
     * Runs in its own thread: reader management calls go to rmserver and must never hold up reading.
     */
    void startLedThread()
    {
        if (!config.ledOnRead || !config.simTags.isEmpty())
        {
            return;
        }
        if (config.rmPassword.isEmpty())
        {
            printMessage("WARNING: led.onRead=true but reader.admin.password is not set, LED not used");
            return;
        }
        Thread t = new Thread("ReadLed")
        {
            @Override
            public void run()
            {
                ReaderManagement rm = null;
                long nextLoginMs = 0;
                boolean lit = false;
                while (running)
                {
                    try
                    {
                        Thread.sleep(lit ? 900 : 200);
                        long now = System.currentTimeMillis();
                        boolean reading = now - lastTagReadMs < 1000;
                        boolean lost = !config.autoRestart && readerDown && everConnected;
                        if (lost)
                        {
                            reading = true;   // red instead of green, kept lit
                        }
                        if (!reading)
                        {
                            lit = false;   // the LED goes off by itself when its 1 s runs out
                            continue;
                        }
                        if (rm == null)
                        {
                            if (now < nextLoginMs)
                            {
                                continue;
                            }
                            nextLoginMs = now + 60000;
                            ReaderManagement m = new ReaderManagement();
                            try
                            {
                                m.login(new LoginInfo("127.0.0.1", config.rmUser, config.rmPassword, SECURE_MODE.HTTP, false),
                                    READER_TYPE.FX);
                            }
                            catch (OperationFailureException e)
                            {
                                // Readers with the web server on HTTPS only.
                                m.login(new LoginInfo("127.0.0.1", config.rmUser, config.rmPassword, SECURE_MODE.HTTPS, false),
                                    READER_TYPE.FX);
                            }
                            rm = m;
                            printMessage("Read LED: reader management login ok");
                        }
                        rm.setUserLED(new LedInfo(lost ? LED_COLOR.LED_RED : LED_COLOR.LED_GREEN, 1, false));
                        lit = true;
                    }
                    catch (InterruptedException e)
                    {
                        return;
                    }
                    catch (OperationFailureException e)
                    {
                        printMessage("WARNING: read LED failed (retry in 60 s): " + e.getStatusDescription() + " " + e.getVendorMessage());
                        rm = null;
                        lit = false;
                    }
                    catch (Throwable e)
                    {
                        printMessage("WARNING: read LED failed (retry in 60 s): " + e);
                        rm = null;
                        lit = false;
                    }
                }
            }
        };
        t.setDaemon(true);
        t.start();
    }
    private final Object configFileLock = new Object();

    int portCount()
    {
        int n = this.readerPortCount;
        return n > 0 ? Math.min(n, Config.MAX_ANTENNAS) : 4;
    }

    int maxPowerTenths()
    {
        int m = this.readerMaxPowerTenths;
        return m > 0 ? m : 330;
    }

    /** "1, 2  3" -> "1 2 3"; anything that is not a number is dropped. */
    static String normalizeMux(String text)
    {
        StringBuilder sb = new StringBuilder();
        for (String w : text.trim().split("[\\s,]+"))
        {
            if (w.matches("\\d+"))
            {
                sb.append(sb.length() > 0 ? " " : "").append(Integer.parseInt(w));
            }
        }
        return sb.toString();
    }

    /** FX9500 setup.tag_volume ("1", "4_8", "1024_2048") -> Gen2 tag population (upper value). 0 = invalid. */
    static int tagPopulation(String volume)
    {
        String v = volume.trim();
        if (!v.matches("\\d+(_\\d+)?"))
        {
            return 0;
        }
        String[] parts = v.split("_");
        try
        {
            int n = Integer.parseInt(parts[parts.length - 1]);
            return n >= 1 && n <= 32767 ? n : 0;
        }
        catch (NumberFormatException e)
        {
            return 0;
        }
    }

    /** Antennas used for inventory (from antennas.mux_sequence), or null = every antenna. */
    short[] muxAntennas()
    {
        String mux = config.muxSequence;
        if (mux.isEmpty())
        {
            return null;
        }
        String[] w = mux.split(" ");
        short[] ids = new short[w.length];
        for (int i = 0; i < w.length; i++)
        {
            ids[i] = Short.parseShort(w[i]);
        }
        return ids;
    }

    private void settingsChanged(String what)
    {
        printMessage(what + " (applied to the reader now; saved only with reader.profile.save)");
        this.readerSettingsChanged = true;
    }

    /**
     * FX9500 commands of the "Lukijan asetukset" PC page: antennas.*, setup.tag_volume, reader.profile.*,
     * reader.login. Returns null if the command is not one of them.
     */
    String readerSettingCommand(String cmd, String lower)
    {
        int eq = cmd.indexOf('=');
        String name = (eq < 0 ? lower : lower.substring(0, eq)).trim();
        String value = eq < 0 ? null : cmd.substring(eq + 1).trim();

        if (name.startsWith("reader.login"))
        {
            return "ok";   // no users on ZebraGate
        }
        if (name.equals("reader.profile.active"))
        {
            return value == null ? "ok " + config.profileName : "ok";
        }
        if (name.startsWith("reader.profile.save"))
        {
            String err = saveConfigFile();
            return err == null ? "ok" : err;
        }
        if (name.equals("antennas.port_count"))
        {
            return value == null ? "ok " + portCount() : "error.parser.read_only";
        }
        if (name.equals("antennas.max_set_conducted_power"))
        {
            return value == null ? "ok " + maxPowerTenths() : "error.parser.read_only";
        }
        if (name.equals("antennas.mux_sequence"))
        {
            if (value == null)
            {
                String mux = config.muxSequence;
                if (mux.isEmpty())
                {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 1; i <= portCount(); i++)
                    {
                        sb.append(i > 1 ? " " : "").append(i);
                    }
                    mux = sb.toString();
                }
                return "ok " + mux;
            }
            String mux = normalizeMux(value);
            if (mux.isEmpty())
            {
                return "error.parser.invalid_value";
            }
            for (String w : mux.split(" "))
            {
                int a = Integer.parseInt(w);
                if (a < 1 || a > portCount())
                {
                    return "error.parser.invalid_value";
                }
            }
            config.muxSequence = mux;
            settingsChanged("antennas.mux_sequence set to '" + mux + "'");
            return "ok";
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("antennas\\.(\\d+)\\.(conducted_power|advanced\\.computed_conducted_power)").matcher(name);
        if (m.matches())
        {
            int a = Integer.parseInt(m.group(1));
            if (a < 1 || a > Config.MAX_ANTENNAS)
            {
                return "error.parser.invalid_value";
            }
            boolean computed = !m.group(2).equals("conducted_power");
            if (value == null)
            {
                return "ok " + (computed ? this.readerPowerTenths[a] : config.antennaPowerTenths[a]);
            }
            if (computed)
            {
                return "error.parser.read_only";
            }
            Long v = parseLongOrNull(value);
            // 0 = not set; otherwise within the reader's power table (FX9600: 100..292 = 10.0..29.2 dBm).
            if (v == null || v < 0 || v > maxPowerTenths() || (v > 0 && v < this.readerMinPowerTenths))
            {
                return "error.parser.invalid_value";
            }
            int[] t = config.antennaPowerTenths.clone();
            t[a] = v.intValue();
            config.antennaPowerTenths = t;
            settingsChanged("antenna " + a + " power set to " + v + " (0.1 dBm" + (v == 0 ? ", 0 = antenna.power.dbm or the reader's own" : "") + ")");
            return "ok";
        }
        if (name.equals("setup.tag_volume"))
        {
            if (value == null)
            {
                return "ok " + config.tagVolume;
            }
            if (tagPopulation(value) <= 0)
            {
                return "error.parser.invalid_value";
            }
            config.tagVolume = value;
            settingsChanged("setup.tag_volume set to " + value + " (Gen2 tag population " + tagPopulation(value) + ")");
            return "ok";
        }
        return null;
    }

    /**
     * reader.profile.save(...): writes the settings that can be changed by command into the config file,
     * replacing the existing lines (a commented "#key=" line too) and adding the missing ones at the end.
     * Returns null on success, else the error reply.
     */
    String saveConfigFile()
    {
        LinkedHashMap<String, String> values = new LinkedHashMap<>();
        values.put("tag.depart.timeoutMs", String.valueOf(config.departTimeoutMs));
        values.put("tag.resend.minSec", String.valueOf(config.resendMinSec));
        values.put("antennas.mux_sequence", config.muxSequence);
        values.put("setup.tag_volume", config.tagVolume);
        int[] t = config.antennaPowerTenths;
        for (int i = 1; i <= Config.MAX_ANTENNAS; i++)
        {
            if (t[i] > 0 || i <= portCount())
            {
                values.put("antennas." + i + ".conducted_power", String.valueOf(t[i]));
            }
        }

        synchronized (this.configFileLock)
        {
            File file = settingsFile(config.configFile);
            try
            {
                byte[] bytes = file.isFile() ? java.nio.file.Files.readAllBytes(file.toPath())
                    : ("# ZebraGate settings saved with reader.profile.save (Lukijan asetukset page).\n"
                        + "# They override ZebraGate.config and survive installing a new package. Delete this file to\n"
                        + "# go back to ZebraGate.config.\n").getBytes("ISO-8859-1");
                String text = new String(bytes, "ISO-8859-1");
                String nl = text.contains("\r\n") ? "\r\n" : "\n";
                List<String> lines = new ArrayList<>(Arrays.asList(text.split("\r?\n", -1)));
                if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty())
                {
                    lines.remove(lines.size() - 1);
                }
                Set<String> done = new HashSet<>();
                // First a real "key=" line, then a commented "#key=" line.
                for (int pass = 0; pass < 2; pass++)
                {
                    for (int i = 0; i < lines.size(); i++)
                    {
                        String l = lines.get(i).trim();
                        if (pass == 1)
                        {
                            if (!l.startsWith("#"))
                            {
                                continue;
                            }
                            l = l.substring(1).trim();
                        }
                        else if (l.startsWith("#"))
                        {
                            continue;
                        }
                        int e = l.indexOf('=');
                        if (e <= 0)
                        {
                            continue;
                        }
                        String key = l.substring(0, e).trim();
                        if (values.containsKey(key) && !done.contains(key))
                        {
                            lines.set(i, key + "=" + values.get(key));
                            done.add(key);
                        }
                    }
                }
                boolean header = false;
                for (Map.Entry<String, String> en : values.entrySet())
                {
                    if (!done.contains(en.getKey()))
                    {
                        if (!header)
                        {
                            lines.add("");
                            lines.add("# Saved with reader.profile.save (Lukijan asetukset). Power in 0.1 dBm, 0 = not set.");
                            header = true;
                        }
                        lines.add(en.getKey() + "=" + en.getValue());
                    }
                }
                StringBuilder sb = new StringBuilder();
                for (String l : lines)
                {
                    sb.append(l).append(nl);
                }
                File tmp = new File(file.getPath() + ".tmp");
                java.nio.file.Files.write(tmp.toPath(), sb.toString().getBytes("ISO-8859-1"));
                java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                printMessage("Settings saved to " + file + ": " + values);
                return null;
            }
            catch (Throwable e)
            {
                printMessage("WARNING: could not save settings to " + file + ": " + e);
                return "error.profile.save_failed";
            }
        }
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
                    long startNs = System.nanoTime();
                    String reply = handleCommand(fromClient, this.bundle);
                    if (reply == null)
                    {
                        continue;
                    }
                    // Reply first, then log.
                    this.bundle.sendNow(reply);
                    long tookMs = (System.nanoTime() - startNs) / 1000000;
                    if (tookMs >= 300)
                    {
                        // The results software waits only about 0.5 s for a reply.
                        printMessage("WARNING: slow reply " + tookMs + " ms to '" + fromClient.trim() + "'");
                    }
                    if (logCommand(fromClient))
                    {
                        printMessage("'" + fromClient.trim() + "' -> '" + reply + "'");
                    }
                    else if (config.logCommands)
                    {
                        // tag.db replies: count only (they can be long).
                        int lines = reply.split("\r\n", -1).length - 1;
                        printMessage("'" + fromClient.trim() + "' -> ok, " + lines + " tag lines, " + tookMs + " ms");
                    }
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
                if (config.logCommands)
                {
                    printMessage("sent 'event.connection id = " + this.bundle.id + "'");
                }
                String fromClient;
                while (running && (fromClient = this.bundle.reader.readLine()) != null)
                {
                    printMessage("unexpected line on event channel: '" + fromClient + "'");
                }
            }
            catch (SocketException e)
            {
                // A keepalive or retransmission timeout is a network break, a reset is not.
                this.bundle.noteError(e);
                printMessage("connection ended: " + e.getMessage());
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
    private final java.util.concurrent.atomic.AtomicInteger bundleSerial = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger connectionIds = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * Id for "event.connection id = N": always two digits, 10..99, not used by a live event connection.
     * The results software fails to open the connection unless the id has exactly two digits (ids 112..1012
     * and 4 failed, 26..93 worked; the FX9500 gave 31).
     */
    synchronized int nextConnectionId()
    {
        for (int tries = 0; tries < 90; tries++)
        {
            int id = 10 + Math.floorMod(connectionIds.getAndIncrement(), 90);
            boolean used = false;
            for (SocketBundle sb : this.socketBundles.values())
            {
                if (sb.isEvent() && sb.alive && sb.id == id)
                {
                    used = true;
                    break;
                }
            }
            if (!used)
            {
                return id;
            }
        }
        return 10 + Math.floorMod(connectionIds.getAndIncrement(), 90);
    }

    public class SocketBundle
    {
        public volatile boolean alive;
        // Events registered for this event connection (reader.register_event(id, ...)), like the FX9500.
        public volatile boolean wantArrive;
        public volatile boolean wantDepart;
        public volatile boolean wantPing;
        public int id;
        public int localport;
        public int remoteport;
        public String remoteaddr;
        public String name;
        public Socket socket;
        public PrintWriter writer;
        public BufferedReader reader;

        // Messages of an event connection: waiting to be written, and written but not acknowledged.
        private final Object outLock = new Object();
        private ArrayDeque<OutEvent> outgoing = new ArrayDeque<>();        // guarded by outLock
        private final ArrayDeque<OutEvent> unacked = new ArrayDeque<>();   // guarded by outLock
        private long holdUntilMs = 0;               // guarded by outLock
        private long lastAckMs = System.currentTimeMillis();   // guarded by outLock
        private long writtenBytes = 0;              // guarded by writerLock
        private final String ifName;                // network interface, null = not known
        private boolean ackUnknown = false;         // sender thread only: no /proc/net/tcp (PC simulation)
        private boolean ackSeen = false;            // sender thread only
        private int ackFailures = 0;                // sender thread only
        private long lastAckPollMs = 0;             // sender thread only
        private boolean brokenLogged = false;       // sender thread only
        private volatile boolean linkWasDown = false;   // cable out while departs were waiting
        private volatile boolean timedOut = false;

        // Guarded by keepLock (written), read also without it.
        volatile boolean retired = false;           // closed, its departs have been handed over
        volatile boolean gotKept = false;
        volatile long departFromSeq = Long.MAX_VALUE;   // first depart this connection gets as its own
        private volatile long departRegisteredMs = 0;

        private final Object writerLock = new Object();
        private volatile Thread senderThread = null;
        private volatile long sendStartedAtMs = 0;

        public SocketBundle(Socket socket) throws IOException
        {
            this.alive = true;
            this.socket = socket;
            this.socket.setKeepAlive(true);
            this.socket.setTcpNoDelay(true);
            this.id = nextConnectionId();
            this.localport = socket.getLocalPort();
            this.remoteport = socket.getPort();
            this.remoteaddr = socket.getInetAddress().getHostAddress();
            this.ifName = isEvent() ? interfaceOf(socket) : null;
            if (isEvent())
            {
                // Room for MAX_UNACKED_BYTES as small packets: a write must not block during a break.
                this.socket.setSendBufferSize(65536);
            }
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

        /** A results software: gets departs but not arrives (the settings page registers both). */
        public boolean isResultsClient()
        {
            return config.keepMaxMin > 0 && isEvent() && this.wantDepart && !this.wantArrive;
        }

        long registeredMs()
        {
            return this.departRegisteredMs;
        }

        int pending()
        {
            synchronized (this.outLock)
            {
                return this.outgoing.size() + this.unacked.size();
            }
        }

        /** Queues a message. Never blocks. False = the queue is full and the client is to be closed. */
        boolean enqueue(OutEvent e)
        {
            boolean keep = isResultsClient();
            synchronized (this.outLock)
            {
                if (!keep && this.outgoing.size() >= EVENT_QUEUE_CAPACITY)
                {
                    return false;
                }
                this.outgoing.add(e);
                if (keep)
                {
                    limitKept(this.outgoing, this.remoteaddr);
                }
                this.outLock.notifyAll();
            }
            return true;
        }

        void holdForKept()
        {
            synchronized (this.outLock)
            {
                this.holdUntilMs = this.departRegisteredMs + KEPT_SEND_DELAY_MS;
            }
        }

        /** Departs of the results software's lost connection, to be sent before its new ones. */
        void addKept(ArrayDeque<OutEvent> old)
        {
            synchronized (this.outLock)
            {
                this.gotKept = true;
                statKeptSent.addAndGet(old.size());
                old.addAll(this.outgoing);
                this.outgoing = old;
                this.holdUntilMs = this.departRegisteredMs + KEPT_SEND_DELAY_MS;
                this.outLock.notifyAll();
            }
        }

        void closeSlow()
        {
            this.Print(" -> " + this.remoteaddr + ":" + this.remoteport, "event queue full (" + EVENT_QUEUE_CAPACITY + "), closing slow client");
            close();
        }

        /** Queues an event message (arrive, ping). Never blocks. */
        public void QueueForSend(String msg)
        {
            if (this.alive && !enqueue(new OutEvent(0, null, msg)))
            {
                closeSlow();
            }
        }

        void noteError(IOException e)
        {
            String m = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
            if (m.contains("timed out") || m.contains("no route") || m.contains("unreachable"))
            {
                this.timedOut = true;
            }
        }

        /** Removes the messages the PC has acknowledged. Sender thread only. */
        private void updateAcks()
        {
            long written;
            synchronized (this.writerLock)
            {
                written = this.writtenBytes;
            }
            long queued = this.ackUnknown ? 0 : unackedBytes(this.socket);
            if (queued < 0)
            {
                if (this.ackSeen || !this.alive || ++this.ackFailures < 5)
                {
                    return;   // the kernel has already dropped the connection
                }
                // Never found (not Linux): do not hold back anything because of it.
                this.ackUnknown = true;
                printMessage("WARNING: " + this.name + " not found in /proc/net/tcp: messages are considered delivered when written");
                queued = 0;
            }
            else if (!this.ackUnknown)
            {
                this.ackSeen = true;
            }
            synchronized (this.outLock)
            {
                while (!this.unacked.isEmpty() && this.unacked.peek().endOffset <= written - queued)
                {
                    this.unacked.poll();
                    this.lastAckMs = System.currentTimeMillis();
                }
                if (this.unacked.isEmpty() && this.outgoing.isEmpty())
                {
                    this.linkWasDown = false;
                }
            }
        }

        /** One round of the sender thread: waits for something to do, then writes at most a few kB. */
        private void sendRound() throws IOException, InterruptedException
        {
            boolean waitingAck;
            synchronized (this.outLock)
            {
                if (this.outgoing.isEmpty() && this.unacked.isEmpty())
                {
                    this.outLock.wait(1000);
                }
                if (this.outgoing.isEmpty() && this.unacked.isEmpty())
                {
                    return;
                }
                waitingAck = !this.unacked.isEmpty();
            }
            if (waitingAck && System.currentTimeMillis() - this.lastAckPollMs >= ACK_POLL_MS)
            {
                updateAcks();
                this.lastAckPollMs = System.currentTimeMillis();
            }
            boolean up = linkUp(this.ifName);
            List<OutEvent> batch = new ArrayList<>();
            long now = System.currentTimeMillis();
            long waitMs = 0;
            boolean stalled;
            int waiting;
            synchronized (this.outLock)
            {
                OutEvent oldest = this.unacked.peek();
                long unackedForMs = oldest == null ? 0 : now - oldest.sentMs;
                stalled = unackedForMs > ACK_STALL_MS;
                waiting = this.outgoing.size() + this.unacked.size();
                if (!up && waiting > 0)
                {
                    this.linkWasDown = true;
                }
                if (this.outgoing.isEmpty() || !up || stalled || now < this.holdUntilMs
                    || this.unacked.size() >= MAX_UNACKED_BYTES / 100)
                {
                    // Nothing may be written now. New messages do not need a wake-up then.
                    waitMs = !up || stalled ? 250 : now < this.holdUntilMs ? Math.min(250, this.holdUntilMs - now)
                        : ACK_POLL_MS;
                }
                else
                {
                    while (!this.outgoing.isEmpty() && this.unacked.size() + batch.size() < MAX_UNACKED_BYTES / 100)
                    {
                        OutEvent e = this.outgoing.poll();
                        e.sentMs = now;
                        e.endOffset = Long.MAX_VALUE;   // set when written
                        batch.add(e);
                    }
                }
                // In one step from one queue to the other: retire() must find every depart in either.
                this.unacked.addAll(batch);
                if (waitMs > 0)
                {
                    this.outLock.wait(waitMs);
                }
            }
            if ((!up || stalled) != this.brokenLogged)
            {
                this.brokenLogged = !this.brokenLogged;
                Print(" -> " + this.remoteaddr + ":" + this.remoteport, this.brokenLogged
                    ? "network break (" + (up ? "PC does not acknowledge" : "no link on " + this.ifName + ", cable out") + "), "
                        + "messages are kept until it is over"
                    : "network works again, " + waiting + " messages waiting");
            }
            if (!batch.isEmpty())
            {
                writeBatch(batch);
            }
        }

        private void writeBatch(List<OutEvent> batch) throws IOException
        {
            StringBuilder sb = new StringBuilder();
            synchronized (this.writerLock)
            {
                synchronized (this.outLock)
                {
                    if (this.retired)
                    {
                        return;
                    }
                    for (OutEvent e : batch)
                    {
                        // The timestamp is written now: info.time may have come after the read.
                        String msg = e.tag != null ? tagMessage("event.tag.depart", e.tag, false) : e.text;
                        if (config.logEvents && !"ping".equals(msg))
                        {
                            this.Print(" -> " + this.remoteaddr + ":" + this.remoteport, msg);
                        }
                        sb.append(msg).append("\r\n\r\n");
                        e.endOffset = this.writtenBytes + sb.length();   // ASCII
                    }
                }
                writeNow(sb.toString());
            }
        }

        /** Hands over the undelivered departs of a closed connection if it was lost in a network break. */
        private void retire()
        {
            boolean up = linkUp(this.ifName);
            synchronized (keepLock)
            {
                if (this.retired)
                {
                    return;
                }
                ArrayDeque<OutEvent> left = new ArrayDeque<>();
                boolean broken;
                long ackMs;
                synchronized (this.outLock)
                {
                    this.retired = true;
                    long now = System.currentTimeMillis();
                    this.unacked.addAll(this.outgoing);
                    this.outgoing = new ArrayDeque<>();
                    boolean old = false;
                    for (OutEvent e : this.unacked)
                    {
                        if (e.tag != null)
                        {
                            left.add(e);
                            old |= e.seq < this.departFromSeq || now - e.createdMs > ACK_STALL_MS;
                        }
                    }
                    // The results software closes its connection with a reset also when it is simply closed.
                    // It was a break if departs had waited, or if the first depart after a quiet time got
                    // no acknowledgement (the PC had dropped the connection during the break).
                    broken = this.timedOut || !up || readerDown || (!left.isEmpty() && (old || this.linkWasDown
                        || left.peek().createdMs - this.lastAckMs > ACK_STALL_MS));
                    ackMs = this.lastAckMs;
                    this.unacked.clear();
                }
                if (!isResultsClient() || !broken || !running)
                {
                    return;
                }
                kept.add(new KeptEvents(this.remoteaddr, left, ackMs));
                printMessage("Results software " + this.name + " (id " + this.id + ") lost in a network break: "
                    + left.size() + " undelivered departs and new ones are kept until it opens a new connection (max "
                    + config.keepMaxMin + " min)");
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
                            sendRound();
                        }
                    }
                    catch (InterruptedException e)
                    {
                        // closing
                    }
                    catch (IOException e)
                    {
                        noteError(e);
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

        /** Writes one message now. Used for command replies and the connection id. */
        public void sendNow(String msg) throws IOException
        {
            writeNow(msg + "\r\n\r\n");
        }

        private void writeNow(String data) throws IOException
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
                    this.writtenBytes += data.length();
                    this.writer.print(data);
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
            if (isEvent())
            {
                retire();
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
                        if (!config.autoRestart && readerDown && config.simTags.isEmpty())
                        {
                            // Reader is down: refuse, so the results software shows the connection failed.
                            // An event connection is the results software opening its connection = operator
                            // asks for reading: try the reader once (after a fault; at start it keeps trying).
                            boolean retry = this.port == EVENT_PORT && everConnected;
                            if (retry)
                            {
                                operatorRetry = true;
                                readWakeup.offer(Boolean.TRUE);
                            }
                            if (this.port == EVENT_PORT || config.logCommands)
                            {
                                printMessage("connection from " + s.getRemoteSocketAddress() + " refused: reader is down ("
                                    + downReason + ")" + (retry ? ", trying the reader again" : ""));
                            }
                            try
                            {
                                s.close();
                            }
                            catch (IOException e)
                            {
                                // ignore
                            }
                            continue;
                        }
                        try
                        {
                            SocketBundle bundle = new SocketBundle(s);
                            Thread handler = (this.port == EVENT_PORT)
                                ? new SiritEventThreadHandler(this.port, bundle)
                                : new SiritCommandThreadHandler(this.port, bundle);
                            handler.setDaemon(true);

                            // The results service and the settings page open a short command connection
                            // for every poll: log those only with log.commands=true.
                            if (this.port == EVENT_PORT || config.logCommands)
                            {
                                printMessage("connection accepted from " + bundle.name);
                            }
                            // Keyed by a serial number: the same remote port can be in use towards 50007 and
                            // 50008 at once, and a port is soon reused by a new connection.
                            socketBundles.put(bundleSerial.incrementAndGet(), bundle);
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
        applySingulation(r);

        // Add listener that only wakes up the main thread
        r.Events.addEventsListener(this.eventsHandler);

        return r;
    }

    /**
     * Sets the transmit power of each antenna: antennas.N.conducted_power (0.1 dBm) if set, else
     * antenna.power.dbm, else the reader's own. The nearest value the reader supports is used; the
     * reader gives its power table in 1/100 dBm (e.g. 1000 = 10.00 dBm). Failure is logged only.
     */
    private void applyAntennaPower(RFIDReader r)
    {
        short[] ids;
        try
        {
            ids = r.Config.Antennas.getAvailableAntennas();
            this.readerPortCount = ids.length;
        }
        catch (Throwable t)
        {
            printMessage("WARNING: could not read the antenna list: " + t);
            return;
        }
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
        this.readerMaxPowerTenths = (int) Math.round(table[table.length - 1] / scale * 10);
        this.readerMinPowerTenths = (int) Math.round(table[0] / scale * 10);
        printMessage("Antennas " + ids.length + ", transmit power range " + (table[0] / scale) + " - "
            + (table[table.length - 1] / scale) + " dBm, " + table.length + " steps");

        int[] tenths = config.antennaPowerTenths;
        for (short id : ids)
        {
            double dbm = id >= 1 && id < tenths.length && tenths[id] > 0 ? tenths[id] / 10.0 : config.antennaPowerDbm;
            if (Double.isNaN(dbm))
            {
                continue;
            }
            int best = 0;
            for (int i = 1; i < table.length; i++)
            {
                if (Math.abs(table[i] / scale - dbm) < Math.abs(table[best] / scale - dbm))
                {
                    best = i;
                }
            }
            try
            {
                Antennas.AntennaRfConfig rf = r.Config.Antennas.getAntennaRfConfig(id);
                rf.setTransmitPowerIndex(best);
                r.Config.Antennas.setAntennaRfConfig(id, rf);
            }
            catch (Throwable t)
            {
                printMessage("WARNING: could not set antenna " + id + " power to " + (table[best] / scale) + " dBm: " + t);
            }
        }
        logAntennaPower(r, ids, table, scale);
    }

    /** Gen2 session (reader.session) and tag population (setup.tag_volume) for every antenna. */
    private void applySingulation(RFIDReader r)
    {
        boolean setSession = config.session >= 0 && config.session <= 3;
        int population = config.tagVolume.isEmpty() ? 0 : tagPopulation(config.tagVolume);
        if (!setSession && population <= 0)
        {
            return;
        }
        try
        {
            for (short id : r.Config.Antennas.getAvailableAntennas())
            {
                Antennas.SingulationControl sc = r.Config.Antennas.getSingulationControl(id);
                if (setSession)
                {
                    sc.setSession(SESSION.GetSession(config.session));
                }
                if (population > 0)
                {
                    sc.setTagPopulation((short) population);
                }
                r.Config.Antennas.setSingulationControl(id, sc);
            }
            printMessage("Singulation set on every antenna:" + (setSession ? " session S" + config.session : "")
                + (population > 0 ? " tag population " + population + " (setup.tag_volume=" + config.tagVolume + ")" : ""));
        }
        catch (Throwable t)
        {
            printMessage("WARNING: could not set singulation (session/tag population): " + t);
        }
    }

    private void logAntennaPower(RFIDReader r, short[] ids, int[] table, double scale)
    {
        int[] tenths = new int[Config.MAX_ANTENNAS + 1];
        try
        {
            StringBuilder sb = new StringBuilder();
            for (short id : ids)
            {
                int idx = r.Config.Antennas.getAntennaRfConfig(id).getTransmitPowerIndex();
                boolean ok = idx >= 0 && idx < table.length;
                if (ok && id >= 1 && id <= Config.MAX_ANTENNAS)
                {
                    tenths[id] = (int) Math.round(table[idx] / scale * 10);
                }
                sb.append(" antenna ").append(id).append('=')
                    .append(ok ? String.valueOf(table[idx] / scale) : "index " + idx).append(" dBm");
            }
            this.readerPowerTenths = tenths;
            printMessage("Transmit power:" + sb);
        }
        catch (Throwable t)
        {
            printMessage("WARNING: could not read antenna power: " + t);
        }
    }

    private AntennaInfo muxInfo()
    {
        short[] ids = muxAntennas();
        return ids == null ? null : new AntennaInfo(ids);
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
            r.Actions.Inventory.perform(null, ti, muxInfo());
            started = true;
            printMessage("Inventory started, every tag reported at once (tag report trigger 1)");
        }
        catch (Throwable t)
        {
            printMessage("WARNING: inventory with tag report trigger 1 failed (" + t + "), using the reader's default reporting");
        }
        if (!started)
        {
            AntennaInfo ai = muxInfo();
            if (ai == null)
            {
                r.Actions.Inventory.perform();
            }
            else
            {
                r.Actions.Inventory.perform(null, null, ai);
            }
            printMessage("Inventory started with the reader's default reporting, antennas "
                + (ai == null ? "all" : config.muxSequence));
        }
        this.timeDiagLeft = this.readerTimeDisabled ? 0 : 5;
        this.lastReaderReadMs = System.currentTimeMillis();
        // Assume running; only an INVENTORY_STOP_EVENT turns this off.
        this.isInventoryRunning = true;
        this.inventoryStoppedAtMs = 0;
    }

    // ------------------------------------------------------------------------------------------
    // GPI (reading permitted) and GPO (new tag pulse). Main thread only.
    // ------------------------------------------------------------------------------------------

    /** After connect: GPO to idle, GPI enabled and its state read. Failures never prevent reading. */
    private void setupGpio(RFIDReader r)
    {
        this.gpiUsable = false;
        this.gpoUsable = false;
        this.gpiEvent = false;
        this.gpiFailed = false;
        this.gpiPendingSinceMs = 0;
        this.gpoOn = false;
        this.gpoRetryMs = 0;
        this.readingPaused = false;

        if (config.gpoTagPort > 0)
        {
            try
            {
                int count = r.Config.GPO.getLength();
                if (config.gpoTagPort > count)
                {
                    printMessage("WARNING: gpo.tag.port=" + config.gpoTagPort + " but the reader has " + count + " outputs, no pulses");
                }
                else
                {
                    setGpo(r, false);
                    this.gpoUsable = true;
                    printMessage("GPO " + config.gpoTagPort + ": " + config.gpoTagPulseMs + " ms pulse ("
                        + (config.gpoTagHigh ? "high" : "low") + ") for a new tag");
                }
            }
            catch (Throwable t)
            {
                printMessage("WARNING: GPO " + config.gpoTagPort + " can not be used, no pulses: " + describe(t));
            }
        }

        if (config.gpiReadPort > 0)
        {
            try
            {
                int count = r.Config.GPI.getLength();
                if (config.gpiReadPort > count)
                {
                    printMessage("WARNING: gpi.read.port=" + config.gpiReadPort + " but the reader has " + count
                        + " inputs, reading is always permitted");
                    return;
                }
                r.Config.GPI.enablePort(config.gpiReadPort, true);
                r.Events.setGPIEvent(true);
                Boolean permitted = readGpi(r);
                for (int i = 0; permitted == null && i < 10; i++)
                {
                    Thread.sleep(100);   // the state can be unknown for a moment after enabling the port
                    permitted = readGpi(r);
                }
                if (permitted == null)
                {
                    printMessage("WARNING: the reader does not know the state of GPI " + config.gpiReadPort
                        + ", reading is always permitted");
                    return;
                }
                this.gpiUsable = true;
                this.gpiLastPollMs = System.currentTimeMillis();
                this.readingPaused = !permitted;
                printMessage("GPI " + config.gpiReadPort + " permits reading when " + (config.gpiReadHigh ? "high" : "low")
                    + "; now " + (permitted == config.gpiReadHigh ? "high" : "low") + ", reading "
                    + (permitted ? "permitted" : "NOT permitted"));
            }
            catch (Throwable t)
            {
                printMessage("WARNING: GPI " + config.gpiReadPort + " can not be used, reading is always permitted: " + describe(t));
            }
        }
    }

    private static String describe(Throwable t)
    {
        if (t instanceof OperationFailureException)
        {
            OperationFailureException e = (OperationFailureException) t;
            return e.getStatusDescription() + " " + e.getVendorMessage();
        }
        if (t instanceof InvalidUsageException)
        {
            InvalidUsageException e = (InvalidUsageException) t;
            return e.getInfo() + " " + e.getVendorMessage();
        }
        return String.valueOf(t);
    }

    /** True = the input permits reading, false = it does not, null = the reader does not know the state. */
    private Boolean readGpi(RFIDReader r) throws InvalidUsageException, OperationFailureException
    {
        GPI_PORT_STATE st = r.Config.GPI.getPortState(config.gpiReadPort);
        if (st == GPI_PORT_STATE.GPI_PORT_STATE_HIGH)
        {
            return config.gpiReadHigh;
        }
        if (st == GPI_PORT_STATE.GPI_PORT_STATE_LOW)
        {
            return !config.gpiReadHigh;
        }
        return null;
    }

    /**
     * Follows the GPI: stops inventory when it no longer permits reading, starts it when it does. If the
     * state can not be read the last known state stays; a lost reader is found by checkReader.
     * An exception from stopping or starting inventory is a reader fault and ends the main loop.
     */
    private void updateGpi(RFIDReader r) throws InvalidUsageException, OperationFailureException, InterruptedException
    {
        long now = System.currentTimeMillis();
        if (!this.gpiUsable || (!this.gpiEvent && this.gpiPendingSinceMs == 0 && now - this.gpiLastPollMs < GPI_POLL_MS))
        {
            return;
        }
        this.gpiEvent = false;
        this.gpiLastPollMs = now;
        Boolean permitted = null;
        String problem = "state unknown";
        try
        {
            permitted = readGpi(r);
        }
        catch (Throwable t)
        {
            problem = describe(t);
        }
        if (permitted == null)
        {
            this.gpiPendingSinceMs = 0;
            if (!this.gpiFailed)
            {
                this.gpiFailed = true;
                printMessage("WARNING: GPI " + config.gpiReadPort + " could not be read (" + problem + "), reading stays "
                    + (this.readingPaused ? "stopped" : "on"));
            }
            return;
        }
        this.gpiFailed = false;
        if (permitted == !this.readingPaused)
        {
            this.gpiPendingSinceMs = 0;
            return;
        }
        if (this.gpiPendingSinceMs == 0)
        {
            this.gpiPendingSinceMs = now;
            return;
        }
        if (now - this.gpiPendingSinceMs < GPI_DEBOUNCE_MS)
        {
            return;
        }
        this.gpiPendingSinceMs = 0;
        if (permitted)
        {
            printMessage("GPI " + config.gpiReadPort + " permits reading: starting inventory");
            startInventory(r);
            this.readingPaused = false;
        }
        else
        {
            printMessage("GPI " + config.gpiReadPort + " does not permit reading: stopping inventory (client connections stay open)");
            this.readingPaused = true;
            if (this.isInventoryRunning)
            {
                processTags(r);   // the SDK may drop reads not yet fetched when inventory stops
                r.Actions.Inventory.stop();
                // Wait for the reader's stop event, so that a quick restart does not meet a running inventory.
                long until = System.currentTimeMillis() + 2000;
                while (this.isInventoryRunning && System.currentTimeMillis() < until)
                {
                    Thread.sleep(20);
                }
                this.isInventoryRunning = false;
            }
        }
    }

    private void setGpo(RFIDReader r, boolean on) throws InvalidUsageException, OperationFailureException
    {
        r.Config.GPO.setPortState(config.gpoTagPort, on == config.gpoTagHigh ? GPO_PORT_STATE.TRUE : GPO_PORT_STATE.FALSE);
    }

    /** Switches the GPO on or off as the pulse asked by handleRead requires. */
    private void updateGpo(RFIDReader r)
    {
        if (!this.gpoUsable)
        {
            return;
        }
        long now = System.currentTimeMillis();
        long until;
        synchronized (this.tagLock)
        {
            until = this.gpoPulseUntilMs;
        }
        boolean on = now < until;
        if (on == this.gpoOn || now < this.gpoRetryMs)
        {
            return;
        }
        try
        {
            setGpo(r, on);
            this.gpoOn = on;
            this.gpoRetryMs = 0;
            if (on)
            {
                statPulses.incrementAndGet();
            }
        }
        catch (Throwable t)
        {
            this.gpoRetryMs = now + 1000;
            printMessage("WARNING: GPO " + config.gpoTagPort + " could not be set " + (on ? "on" : "off")
                + " (retry in 1 s): " + describe(t));
        }
    }

    /** How long the main loop may wait: shorter when a pulse is about to end or a GPI change is debounced. */
    private long loopWaitMs()
    {
        long wait = this.gpiPendingSinceMs != 0 ? GPI_DEBOUNCE_MS : LOOP_INTERVAL_MS;
        if (this.gpoOn)
        {
            synchronized (this.tagLock)
            {
                wait = Math.min(wait, this.gpoPulseUntilMs - System.currentTimeMillis());
            }
        }
        return Math.max(1, wait);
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
                    // Do not leave the output on.
                    if (gpoOn && r.isConnected())
                    {
                        setGpo(r, false);
                    }
                }
                catch (Throwable e)
                {
                    printMessage("GPO off failed: " + describe(e));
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
    /**
     * No reads for a while: an empty field or a stalled reader. Check without stopping inventory that the
     * reader answers an LLRP query and that its radio is on. Returns a reconnect reason, or null if fine.
     */
    private String probeReader(RFIDReader r)
    {
        long t0 = System.currentTimeMillis();
        try
        {
            RADIO_POWER_STATE st = r.Config.getRadioPowerState();
            long ms = System.currentTimeMillis() - t0;
            this.noReadProbes++;
            if (st == RADIO_POWER_STATE.OFF && !this.readingPaused)
            {
                return "no reads and the reader's radio is off";
            }
            if (this.noReadProbes == 1 || this.noReadProbes % 10 == 0)
            {
                printMessage("No reads for " + ((System.currentTimeMillis() - this.lastReaderReadMs) / 1000)
                    + " s; reader answers (" + ms + " ms), radio " + st + ", inventory "
                    + inventoryText() + " - not restarting (probe "
                    + this.noReadProbes + ")");
            }
            return null;
        }
        catch (OperationFailureException e)
        {
            return "no reads and reader query failed: " + e.getStatusDescription() + " " + e.getVendorMessage();
        }
        catch (Throwable t)
        {
            return "no reads and reader query failed: " + t;
        }
    }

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

        if (!this.isInventoryRunning && !this.readingPaused)
        {
            long stoppedFor = System.currentTimeMillis() - this.inventoryStoppedAtMs;

            if (!config.autoRestart && (this.inventoryStoppedAtMs == 0 || stoppedFor >= INVENTORY_RESTART_MS))
            {
                return "inventory has been stopped for " + (stoppedFor / 1000) + " s";
            }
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

    private String inventoryText()
    {
        return this.readingPaused ? "paused(GPI " + config.gpiReadPort + ")" : this.isInventoryRunning ? "running" : "stopped";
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

        // Departs not yet acknowledged by an open results software, or kept for a lost one.
        int undelivered = 0;
        int waited;
        synchronized (this.keepLock)
        {
            waited = this.kept.size();
            for (KeptEvents k : this.kept)
            {
                undelivered += k.events.size();
            }
        }
        for (SocketBundle sb : this.socketBundles.values())
        {
            if (sb.isEvent() && !sb.retired)
            {
                undelivered += sb.pending();
            }
        }

        long delay = this.maxDelayMs;
        int batch = this.maxBatch;
        printMessage("STATUS reader=" + this.readerState
            + " inventory=" + inventoryText()
            + " gpoPulses=" + statPulses.get()
            + " eventClients=" + eventClients
            + " commandClients=" + commandClients
            + " undelivered=" + undelivered + " waitedClients=" + waited + " keptSent=" + statKeptSent.get()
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
        int staleConnectionTries = 0;

        if (!config.hostIp.startsWith("127.") && !config.hostIp.equalsIgnoreCase("localhost"))
        {
            printMessage("WARNING: host.ip=" + config.hostIp + " is a LAN address: reading stops when the reader's network"
                + " cable is out. On the reader use host.ip=127.0.0.1");
        }

        while (running)
        {
            RFIDReader r = null;
            this.reconnectRequested = false;
            this.reconnectReason = "";
            this.lastProblem = "";

            try
            {
                r = connectReader();
                this.reader = r;
                setupGpio(r);
                if (!this.readingPaused)
                {
                    startInventory(r);
                }

                this.readerState = "CONNECTED";
                this.readerDown = false;
                this.everConnected = true;
                this.operatorRetry = false;
                this.settingsReconnect = false;
                this.downReason = "";
                printMessage("Reader connected and inventory "
                    + (this.readingPaused ? "waiting for GPI " + config.gpiReadPort : "started") + ". Host: " + config.hostIp + ":" + config.hostPort);
                backoffMs = RECONNECT_MIN_MS;

                long lastWatchdogMs = System.currentTimeMillis();
                long lastProbeMs = System.currentTimeMillis();

                while (running)
                {
                    heartbeat("loop");
                    // Wake up on a read notification, or at least every LOOP_INTERVAL_MS for departs.
                    readWakeup.poll(loopWaitMs(), TimeUnit.MILLISECONDS);

                    updateGpi(r);
                    processTags(r);
                    updateGpo(r);
                    SocketCleanUp();
                    if (config.autoRestart && config.noReadReconnectSec > 0 && !this.reconnectRequested && !this.readingPaused
                        && System.currentTimeMillis() - this.lastReaderReadMs >= config.noReadReconnectSec * 1000L)
                    {
                        this.reconnectReason = "no reads for " + config.noReadReconnectSec + " s (reader.noReadReconnectSec)";
                        this.reconnectRequested = true;
                    }
                    if (config.noReadProbeSec > 0 && !this.reconnectRequested)
                    {
                        long nowMs = System.currentTimeMillis();
                        if (nowMs - this.lastReaderReadMs >= config.noReadProbeSec * 1000L
                            && nowMs - lastProbeMs >= config.noReadProbeSec * 1000L)
                        {
                            lastProbeMs = nowMs;
                            String problem = probeReader(r);
                            if (problem != null)
                            {
                                this.reconnectReason = problem;
                                this.reconnectRequested = true;
                            }
                        }
                    }
                    if (this.readerSettingsChanged)
                    {
                        // Simplest safe way to apply antenna settings: connect again (all settings are
                        // applied at connect). Tags present keep their state; the gap is a second or two.
                        this.readerSettingsChanged = false;
                        this.reconnectReason = "reader settings changed by a client";
                        this.reconnectRequested = true;
                        this.settingsReconnect = true;
                    }

                    long now = System.currentTimeMillis();
                    if (this.reconnectRequested || now - lastWatchdogMs >= WATCHDOG_INTERVAL_MS)
                    {
                        lastWatchdogMs = now;
                        String reason = checkReader(r);
                        if (reason != null)
                        {
                            printMessage("Reader connection problem: " + reason);
                            this.lastProblem = reason;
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
                this.lastProblem = "reader operation failed: " + e.getStatusDescription();
            }
            catch (InvalidUsageException e)
            {
                printMessage("Reader API usage error: " + e.getInfo() + " " + e.getVendorMessage());
                this.lastProblem = "reader API usage error: " + e.getInfo();
            }
            catch (InterruptedException e)
            {
                printMessage("Main loop interrupted");
            }
            catch (Throwable t)
            {
                printMessage("ERROR in main loop: " + t);
                t.printStackTrace();
                this.lastProblem = "error: " + t;
            }

            this.reader = null;
            this.readingPaused = false;
            boolean byOperator = this.settingsReconnect && this.lastProblem.equals("reader settings changed by a client");
            this.settingsReconnect = false;
            if (!config.autoRestart && this.everConnected && r == null && running
                && this.lastProblem.toLowerCase(Locale.ROOT).contains("already exists") && staleConnectionTries < 10)
            {
                // The operator asked for this attempt, but the reader has not yet noticed that the old LLRP
                // connection is dead (seen 2026-12-22 after a cable break). Finish the attempt: try for about 10 s.
                staleConnectionTries++;
                printMessage("The reader still holds the old connection, trying again in 1 s (" + staleConnectionTries + "/10)");
                heartbeat("stale connection");
                try
                {
                    Thread.sleep(1000);
                }
                catch (InterruptedException e)
                {
                    // try at once
                }
                continue;
            }
            staleConnectionTries = 0;
            if (!config.autoRestart && this.everConnected && !byOperator && running)
            {
                // No automatic restart: stay disconnected until the operator opens the connection again.
                this.readerDown = true;
                this.operatorRetry = false;
                this.downReason = this.lastProblem.isEmpty() ? "reader connection lost" : this.lastProblem;
                this.readerState = "LOST";
                safeDisconnect(r);
                this.readerState = "LOST";
                waitForOperator();
                continue;
            }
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
        this.readerDown = false;
        this.isInventoryRunning = true;
        printMessage("SIMULATION: no reader, " + ids.length + " simulated tags; GPI and GPO not used");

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
                        letLogDrain();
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
        // Settings saved with reader.profile.save live in their own file, which a package install does not
        // overwrite (the .deb brings a fresh ZebraGate.config). They override the config file.
        File settings = settingsFile(configFile);
        boolean haveSettings = false;
        if (settings.isFile())
        {
            try (FileInputStream fis = new FileInputStream(settings))
            {
                prop.load(fis);
                haveSettings = true;
            }
            catch (IOException ex)
            {
                System.out.println("WARNING: could not read " + settings + ": " + ex);
            }
        }
        config.load(prop);

        try
        {
            RotatingLogStream log = new RotatingLogStream(new File(config.logDir), "ZebraGate.log", config.logMaxBytes, config.logFiles);
            PrintStream ps = new PrintStream(new AsyncLogStream(log), true);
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
            + (haveSettings ? " + " + settings : "")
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
                letLogDrain();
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

        // start_ZebraGate.sh restarts the JVM after an exit only if this file does not exist.
        File noRestart = new File(new File(configFile).getAbsoluteFile().getParentFile(), "ZebraGate.noRestart");
        try
        {
            if (config.autoRestart || !config.simTags.isEmpty())
            {
                noRestart.delete();
            }
            else
            {
                new FileOutputStream(noRestart).close();
            }
        }
        catch (IOException e)
        {
            app.printMessage("WARNING: could not write " + noRestart + ": " + e);
        }

        app.startHeartbeatWatchdog();

        app.new SiritServerThread(COMMAND_PORT).start();
        app.new SiritServerThread(EVENT_PORT).start();

        app.startLedThread();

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
