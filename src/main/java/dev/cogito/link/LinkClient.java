package dev.cogito.link;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import javax.net.ssl.SSLException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.nio.channels.UnresolvedAddressException;
import java.nio.channels.UnsupportedAddressTypeException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * The outbound WebSocket to an agent's server, kept up for as long as the link is on. See docs/link-protocol.md.
 *
 * <p>Threads, per connection: the JDK delivers frames to the listener one at a time, and pongs go out only after a
 * callback returns, so the listener just joins fragments and hands whole messages on; it never blocks and always asks
 * for the next frame, also while closing, so that the server's close frame is read. A reader thread handles messages
 * in order; tool calls run on a small pool; one writer thread sends every text frame, because the JDK allows a single
 * one in flight (close frames and pings may go from other threads); and a timer thread does the heartbeat, the
 * handshake timeouts and the deadlines. A supervisor thread reconnects with backoff when the connection ends.
 *
 * <p>Close codes this side sends: 1000 when the link is turned off, 1001 when the game exits, 4000 when the settings
 * are saved (it reconnects at once), 4002 when the server did not select cogito.v1, 4008 when the handshake stalls,
 * 4009 for a message over 4 MiB, and 4010 for a link version it does not speak. The JDK client may send only 1000,
 * 1001, 1008, 1011 and 3000 to 4999. When the server closes first, its code is echoed where the JDK allows that, and
 * 1000 otherwise.
 */
public final class LinkClient {
    public enum State { OFF, CONNECTING, WAITING, READY, STOPPED }

    /** For the settings screen and the overlay. {@code detail} never holds the token. */
    public record Status(State state, String detail, String host, long sinceMillis) {}

    static final String SUBPROTOCOL = "cogito.v1";
    static final String PROTOCOL_VERSION = "2025-06-18";
    static final int MAX_INBOUND_BYTES = 4 * 1024 * 1024;
    static final int DEFAULT_PEER_MAX = 1024 * 1024;
    static final int MIN_PEER_MAX = 64 * 1024;
    /** The largest seq a server may name: the largest integer a JSON number holds exactly everywhere. */
    static final long MAX_SEQ = (1L << 53) - 1;
    /**
     * The largest ack_seq a handshake may give, unless this game has numbered further itself. A server ahead of this
     * game's own record moves numbering past its ack_seq (see EventLog.handshakeAck), so this leaves 2^52 numbers below
     * {@link #MAX_SEQ} for what follows; a seq Cogito has used is always accepted back.
     */
    static final long MAX_HANDSHAKE_ACK = 1L << 52;
    /** A frame may take this long to send, plus a second per {@link #SEND_BYTES_PER_SECOND} bytes of it. */
    static final long SEND_WAIT_MS = 30_000;
    static final long SEND_BYTES_PER_SECOND = 32 * 1024;
    /** deadline_ms is held to this (about 34 years), so that times computed from it cannot overflow. */
    static final long MAX_DEADLINE_MS = 1L << 40;
    static final long PING_MS = 20_000;
    static final long DEAD_MS = 60_000;
    static final long INIT_TIMEOUT_MS = 10_000;
    static final long CLOSE_WAIT_MS = 2_000;
    static final long STABLE_MS = 60_000;
    static final long UNREADABLE_LOG_MS = 10_000;
    static final int WORKERS = 4;
    static final int QUEUED = 12;
    static final int NOTIFY_MAX = 500;
    /** Sent whatever the server subscribed to. */
    static final Set<String> ALWAYS = Set.of("goal_end", "control", "gap");
    /**
     * Every event kind this version sends; chat only with the chat scope. For an initialize when the game cannot say
     * which kinds it offers: narrowing them would let durable events be passed over and then acknowledged away.
     */
    static final List<String> KINDS = List.of("goal_start", "goal_state", "goal_end", "plan", "step_end", "control",
            "death", "world", "status", "damage", "guard", "gap", "chat");
    /** Notifications this side reads. One of them that carries "id": null is still read as that notification. */
    static final Set<String> NOTIFICATIONS = Set.of("notifications/initialized", "notifications/cancelled", "cogito/ack",
            "cogito/notify");
    /** Tools that change the goals: offered only with the goals scope. */
    static final Set<String> GOAL_TOOLS = Set.of("set_goal", "amend_goal", "cancel");
    /**
     * Tools that change something. They are quick, and once one has started it runs to its end and is answered, past
     * its deadline or a cancel: stopping it halfway could leave the change half made.
     */
    static final Set<String> MUTATING = Set.of("set_goal", "amend_goal", "cancel", "put_blueprint");

    // Cogito's own JSON-RPC errors, outside the block JSON-RPC reserves: MCP SDKs raise -32000 and -32001 themselves.
    static final int NOT_INITIALIZED = -31000;
    static final int BUSY = -31001;
    static final int TOO_LARGE = -31002;
    static final int DEADLINE = -31004;

    static final int CLOSE_SETTINGS = 4000;
    static final int CLOSE_SUBPROTOCOL = 4002;
    static final int CLOSE_HANDSHAKE = 4008;
    static final int CLOSE_TOO_BIG = 4009;
    static final int CLOSE_VERSION = 4010;

    private final LinkHost host;
    private final EventLog log;
    private final String modVersion;
    private final Consumer<String> info;
    private final Consumer<String> warn;
    private final AtomicInteger threadIds = new AtomicInteger();
    private volatile Status status = new Status(State.OFF, "", "", System.currentTimeMillis());
    private volatile Supervisor supervisor;
    private final AtomicReference<Session> active = new AtomicReference<>();
    /** What the last successful describe() said about this instance, for an initialize when it fails. */
    private volatile JsonObject lastDescribed;

    public LinkClient(LinkHost host, EventLog log, String modVersion, Consumer<String> info, Consumer<String> warn) {
        this.host = host;
        this.log = log;
        this.modVersion = modVersion;
        this.info = info;
        this.warn = warn;
        log.onAppend(() -> {
            Session current = active.get();
            if (current != null) {
                current.signal();
            }
        });
    }

    public Status status() {
        return status;
    }

    /**
     * Connects with this configuration, replacing any earlier one: a connection still open is closed with 4000, and the
     * new one starts at once. Returns at once.
     */
    public synchronized void start(LinkConfig config) {
        Supervisor old = supervisor;
        lastDescribed = null;
        Supervisor next = new Supervisor(config);
        supervisor = next;
        if (old != null) {
            old.stop(CLOSE_SETTINGS, "settings changed");
        }
        next.thread.start();
    }

    /**
     * Closes the connection, if any, with this code, and stops reconnecting: 1000 when the link is turned off, 1001 when
     * the game exits. Returns at once; the close finishes in the background.
     */
    public synchronized void stop(int code, String reason) {
        Supervisor old = supervisor;
        supervisor = null;
        if (old != null) {
            old.stop(code, reason);
        }
        setStatus(State.OFF, "", "");
    }

    /**
     * Holding this object's monitor, as start() and stop() do, so that a supervisor's check that it is still the current
     * one and its write cannot be split by them. Nothing that holds the monitor waits on a link thread, and
     * {@link LinkHost#onStatus} must not either.
     */
    private void setStatus(State state, String detail, String hostName) {
        status = new Status(state, detail, hostName, System.currentTimeMillis());
        try {
            host.onStatus(status);
        } catch (RuntimeException e) {
            warn.accept("Link status listener failed: " + e);
        }
    }

    private Thread thread(Runnable run, String name) {
        Thread thread = new Thread(run, name + "-" + threadIds.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    }

    // ---- reconnecting ----

    /** How a connection ended, and what to do about it. A negative delay means back off; null stops. */
    private record Outcome(String detail, Long delayMs) {
        static Outcome backoff(String detail) {
            return new Outcome(detail, -1L);
        }

        static Outcome after(String detail, long delayMs) {
            return new Outcome(detail, delayMs);
        }

        static Outcome stop(String detail) {
            return new Outcome(detail, null);
        }
    }

    private static final class StopException extends Exception {
        StopException(String message) {
            super(message);
        }
    }

    /** One configuration's thread: it connects, waits for the connection to end, and reconnects until stopped. */
    private final class Supervisor implements Runnable {
        final LinkConfig config;
        final Thread thread;
        private volatile Session session;
        private volatile boolean stopped;
        private volatile int stopCode = 1000;
        private volatile String stopReason = "";

        Supervisor(LinkConfig config) {
            this.config = config;
            this.thread = new Thread(this, "Cogito-Link");
            thread.setDaemon(true);
        }

        void stop(int code, String reason) {
            stopCode = code;
            stopReason = reason;
            stopped = true;
            Session current = session;
            // The close frame first: the interrupt then lets this thread give the server a moment to answer it.
            if (current != null) {
                current.close(code, reason, null);
            }
            thread.interrupt();
        }

        /**
         * Status changes from a supervisor that has been replaced or stopped are dropped. The check and the write are
         * one step under the client's monitor, which start() and stop() hold too, so a stale status never lands after
         * the one they write.
         */
        void status(State state, String detail) {
            synchronized (LinkClient.this) {
                if (supervisor == this && !stopped) {
                    setStatus(state, detail, config.host());
                }
            }
        }

        @Override
        public void run() {
            int failures = 0;
            while (!stopped) {
                // Only what a change of the settings fixes stops here; a host name that does not resolve is retried.
                String problem = config.problem();
                if (problem != null) {
                    status(State.STOPPED, problem);
                    return;
                }
                status(State.CONNECTING, "");
                Outcome outcome;
                long readyFor = 0;
                try {
                    if (stopped) {
                        return;
                    }
                    Session opened = open(this);
                    session = opened;
                    active.set(opened);
                    if (stopped) {
                        // Turned off or reconfigured while connecting: say goodbye properly instead of leaving it open.
                        opened.close(stopCode, stopReason, null);
                    }
                    outcome = opened.runUntilClosed();
                    readyFor = opened.readyMillis();
                } catch (InterruptedException e) {
                    return;
                } catch (StopException e) {
                    outcome = Outcome.stop(e.getMessage());
                } catch (ExecutionException e) {
                    outcome = classify(e.getCause(), config);
                } catch (TimeoutException e) {
                    outcome = Outcome.backoff("the server did not answer the connection in time");
                } catch (RuntimeException e) {
                    outcome = Outcome.backoff(scrubbed(e, config));
                } finally {
                    Session last = session;
                    session = null;
                    if (last != null) {
                        active.compareAndSet(last, null);
                    }
                }
                if (stopped) {
                    return;
                }
                if (outcome.delayMs() == null) {
                    info.accept("Link stopped: " + outcome.detail());
                    status(State.STOPPED, outcome.detail());
                    return;
                }
                // Random between 0 and min(60 s, 2^n s); n counts failures since the last connection that held for a minute.
                if (readyFor >= STABLE_MS) {
                    failures = 0;
                }
                long delay = outcome.delayMs() >= 0 ? outcome.delayMs()
                        : ThreadLocalRandom.current().nextLong(Math.min(60_000L, 1000L << Math.min(failures, 16)) + 1);
                failures++;
                info.accept("Link closed (" + outcome.detail() + "); reconnecting in " + delay / 1000 + " s");
                status(State.WAITING, outcome.detail());
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    /**
     * A failed opening handshake. What will not fix itself stops until the settings change: a refused token or
     * instance, a redirect (they are not followed), a certificate that is not the pinned one.
     */
    private Outcome classify(Throwable cause, LinkConfig config) {
        int depth = 0;
        for (Throwable t = cause; t != null && depth < 32; t = t.getCause(), depth++) {
            if (t instanceof Pinning.Mismatch) {
                return Outcome.stop(t.getMessage());
            }
        }
        depth = 0;
        for (Throwable t = cause; t != null && depth < 32; t = t.getCause(), depth++) {
            if (t instanceof WebSocketHandshakeException handshake) {
                int code = handshake.getResponse().statusCode();
                if (code >= 300 && code < 400) {
                    return Outcome.stop("the server answered with a redirect (HTTP " + code + "), which is not followed;"
                            + " put the final address in the settings");
                }
                return switch (code) {
                    case 101 -> mentionsSubprotocol(handshake)
                            ? Outcome.stop("the server did not select the cogito.v1 subprotocol; is the address right?")
                            : Outcome.backoff("the server's answer to the upgrade was not valid");
                    case 400 -> Outcome.stop("the server rejected the connection request (HTTP 400)");
                    case 401 -> Outcome.stop(config.token() == null || config.token().isBlank()
                            ? "the server asks for a token (HTTP 401); enter the one it gave you"
                            : "the server refused the token (HTTP 401)");
                    case 403 -> Outcome.stop("the server does not allow this instance (HTTP 403)");
                    // Proxies answer 404 while the server behind them restarts, so this is retried, slowly.
                    case 404 -> Outcome.after("the server has no link at this path (HTTP 404)", 10 * 60_000L);
                    case 429, 503 -> Outcome.after("the server asked to wait (HTTP " + code + ")", retryAfter(handshake));
                    default -> Outcome.backoff("the server answered HTTP " + code);
                };
            }
            if (t instanceof SSLException) {
                return Outcome.after("TLS failed: " + scrubbed(t.getMessage(), config), 10 * 60_000L);
            }
            if (t instanceof HttpTimeoutException) {
                return Outcome.backoff("timed out connecting");
            }
            if (t instanceof UnresolvedAddressException) {
                // Looked up again on the next attempt: the network or the VPN may not be up yet.
                return Outcome.backoff("could not resolve " + config.host());
            }
            if (t instanceof ConnectException) {
                return Outcome.backoff("could not connect");
            }
        }
        // Never the text of an exception nobody foresaw: a message such as the JDK's for a header value quotes the token.
        if (cause instanceof IOException) {
            return Outcome.backoff("the connection failed (" + cause.getClass().getName() + ": "
                    + scrubbed(cause.getMessage(), config) + ")");
        }
        return Outcome.backoff("the connection failed (" + (cause == null ? "no cause" : cause.getClass().getName()) + ")");
    }

    /** Text for the log or the status line, with the token taken out should it be in it. */
    static String scrubbed(String text, LinkConfig config) {
        if (text == null) {
            return "";
        }
        String token = config.token();
        return token == null || token.isEmpty() ? text : text.replace(token, "<token>");
    }

    static String scrubbed(Throwable failure, LinkConfig config) {
        return failure == null ? "" : failure.getClass().getName() + ": " + scrubbed(failure.getMessage(), config);
    }

    /** The JDK turns down a 101 that selects a subprotocol it did not offer; it says so in the cause's message. */
    private static boolean mentionsSubprotocol(Throwable failure) {
        int depth = 0;
        for (Throwable t = failure; t != null && depth < 32; t = t.getCause(), depth++) {
            if (t.getMessage() != null && t.getMessage().toLowerCase().contains("subprotocol")) {
                return true;
            }
        }
        return false;
    }

    /** Retry-After in delta-seconds, held to 1 s to 1 h; any other form, or none, means 5 minutes. */
    private static long retryAfter(WebSocketHandshakeException handshake) {
        return handshake.getResponse().headers().firstValue("Retry-After").map(String::trim).map(value -> {
            if (value.isEmpty() || !value.chars().allMatch(c -> c >= '0' && c <= '9')) {
                return 300_000L;
            }
            long seconds = value.length() > 7 ? 3600 : Long.parseLong(value);
            return Math.max(1, Math.min(3600, seconds)) * 1000L;
        }).orElse(300_000L);
    }

    private static final String HEADER_REFUSED = "the address, the token or the instance id cannot be used in the request";

    /** Printable ASCII for a header that only informs, such as User-Agent: anything else becomes '?'. */
    static String headerText(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            out.append(c >= 0x20 && c <= 0x7E ? c : '?');
        }
        return out.toString();
    }

    private Session open(Supervisor owner) throws ExecutionException, TimeoutException, InterruptedException, StopException {
        LinkConfig config = owner.config;
        HttpClient.Builder builder = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(10))
                .executor(Executors.newCachedThreadPool(run -> thread(run, "Cogito-Link-IO")));
        if (config.certSha256() != null && !config.certSha256().isBlank()) {
            try {
                builder.sslContext(Pinning.context(config.certSha256()));
            } catch (GeneralSecurityException | IllegalArgumentException e) {
                throw new StopException("the pinned certificate fingerprint cannot be used: " + e.getMessage());
            }
        }
        HttpClient http = builder.build();
        Session opened = new Session(owner, http);
        WebSocket.Builder ws;
        try {
            ws = http.newWebSocketBuilder();
            if (config.token() != null && !config.token().isBlank()) {
                ws.header("Authorization", "Bearer " + config.token());
            }
            ws.header("X-Cogito-Instance", config.instanceId())
                    .subprotocols(SUBPROTOCOL)
                    .connectTimeout(Duration.ofSeconds(15));
        } catch (IllegalArgumentException | NullPointerException e) {
            // Never the exception's text: it could quote the token.
            opened.discard();
            throw new StopException(HEADER_REFUSED);
        }
        try {
            if (config.userAgent() != null) {
                ws.header("User-Agent", headerText(config.userAgent()));
            }
        } catch (IllegalArgumentException e) {
            // Some runtimes keep this header to themselves; the server does not need it.
        }
        WebSocket socket;
        try {
            socket = ws.buildAsync(config.uri(), opened).get(20, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            opened.discard();
            // The JDK checks header values only here: the failed future's own cause is then an IllegalArgumentException
            // whose message quotes the value, the token included. LinkConfig refuses such tokens first; this is the
            // backstop, and it never passes the message on. Deeper in the chain, an UnresolvedAddressException (also an
            // IllegalArgumentException) only means a name did not resolve this time, which the caller retries.
            Throwable cause = e.getCause();
            if (cause instanceof IllegalArgumentException
                    && !(cause instanceof UnresolvedAddressException) && !(cause instanceof UnsupportedAddressTypeException)) {
                throw new StopException(HEADER_REFUSED);
            }
            throw e;
        } catch (TimeoutException | InterruptedException e) {
            opened.discard();
            throw e;
        }
        if (!SUBPROTOCOL.equals(socket.getSubprotocol())) {
            // The JDK accepts a 101 without one: this is some other WebSocket service, so the address is wrong.
            opened.refuse(socket);
            throw new StopException("the server did not select the cogito.v1 subprotocol; is the address right?");
        }
        opened.attach(socket);
        info.accept("Link connected to " + config.host());
        return opened;
    }

    // ---- one connection ----

    private enum Phase { AWAIT_INIT, INITIALIZED, READY }

    /** A whole message from the server, and when its last frame came. */
    private record Inbound(String text, long receivedNanos) {}

    /** In the writer's queue: close once everything queued before it has been sent. */
    private record CloseAfter(int code, String reason, Outcome next) {}

    /** What a server asked for in initialize's cogito.link. {@code events} null means every kind. */
    private record Handshake(long version, Long ackSeq, int peerMax, Set<String> events) {}

    /** A tools/call on this connection. Its stage and flags are guarded by the object itself. */
    private static final class Call {
        enum Stage { QUEUED, RUNNING, DONE }

        final JsonElement id;
        final String key;
        final String name;
        final JsonObject arguments;
        final boolean mutating;
        /** Whether deadline_ms was given, and when it passes (System.nanoTime). */
        final boolean hasDeadline;
        final long deadlineAt;
        FutureTask<Void> task;
        Stage stage = Stage.QUEUED;
        /** Cancelled by the server: MCP says no response goes back. */
        boolean silenced;
        /** Interrupted because its deadline_ms passed. */
        boolean timedOut;

        Call(JsonElement id, String key, String name, JsonObject arguments, boolean hasDeadline, long deadlineAt) {
            this.id = id;
            this.key = key;
            this.name = name;
            this.arguments = arguments;
            this.mutating = MUTATING.contains(name);
            this.hasDeadline = hasDeadline;
            this.deadlineAt = deadlineAt;
        }

        boolean pastDeadline() {
            return hasDeadline && System.nanoTime() - deadlineAt >= 0;
        }
    }

    private final class Session implements WebSocket.Listener {
        private final Supervisor owner;
        private final LinkConfig config;
        private final HttpClient http;
        private volatile WebSocket socket;
        // The listener's own, on one JDK thread at a time.
        private StringBuilder partialText = new StringBuilder();
        private ByteArrayOutputStream partialBinary = new ByteArrayOutputStream();
        private long partialBytes;
        private boolean oversized;
        private final BlockingQueue<Inbound> inbound = new LinkedBlockingQueue<>();
        private final BlockingQueue<Object> outbound = new LinkedBlockingQueue<>();
        private final Object sendSignal = new Object();
        private final CountDownLatch ended = new CountDownLatch(1);
        private final ConcurrentHashMap<String, Call> calls = new ConcurrentHashMap<>();
        private final ThreadPoolExecutor workers;
        private final ScheduledExecutorService timers;
        private volatile Phase phase = Phase.AWAIT_INIT;
        /** A well-formed initialize is being answered, which can wait on the game for a while. */
        private volatile boolean initializing;
        // Closing: once either side has begun, no call starts. The first close this side begins decides what follows.
        private final Object closeLock = new Object();
        private volatile boolean closing;
        private boolean closeSent;
        private volatile Outcome localOutcome;
        /** A close is queued behind a reply: nothing more is taken on. */
        private volatile boolean closeQueued;
        private volatile long lastInbound = System.nanoTime();
        private volatile long readySince;
        private volatile int closeCode = -1;
        private volatile String closeReason = "";
        private volatile Throwable error;
        private volatile CompletableFuture<WebSocket> ping;
        private volatile long lastUnreadableLog;
        // Set by a successful initialize.
        private volatile boolean linkAware;
        private volatile Long ackSeq;
        private volatile int peerMax = DEFAULT_PEER_MAX;
        private volatile Set<String> wanted = Set.of();
        private volatile Set<String> scopes = Set.of();
        private volatile Set<String> toolNames = Set.of();
        /** The highest cogito/ack seen on this connection, the handshake's included; on the reader thread. */
        private long lastAck = -1;
        /**
         * The highest seq this connection has sent or passed over. Moved by the writer once events flow; an
         * acknowledgement is held to it.
         */
        private volatile long cursor;
        private long durableOnlyUpTo = -1;
        private volatile long lastNotify;

        Session(Supervisor owner, HttpClient http) {
            this.owner = owner;
            this.config = owner.config;
            this.http = http;
            workers = new ThreadPoolExecutor(WORKERS, WORKERS, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(QUEUED),
                    run -> thread(run, "Cogito-Link-Call"));
            timers = Executors.newSingleThreadScheduledExecutor(run -> thread(run, "Cogito-Link-Timer"));
        }

        void attach(WebSocket socket) {
            this.socket = socket;
            thread(this::readLoop, "Cogito-Link-Read").start();
            thread(this::writeLoop, "Cogito-Link-Write").start();
            timers.schedule(this::checkInitialize, INIT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            timers.scheduleAtFixedRate(this::heartbeat, PING_MS, PING_MS, TimeUnit.MILLISECONDS);
        }

        /** Ten seconds after the upgrade: a server that has not initialized by now is closed with 4008. */
        private void checkInitialize() {
            if (phase != Phase.AWAIT_INIT || closing || closeQueued) {
                return;
            }
            if (initializing) {
                // Being answered: look again once it is done, in case it fails.
                timers.schedule(this::checkInitialize, 1, TimeUnit.SECONDS);
                return;
            }
            warn.accept("Link: the server did not initialize within 10 s");
            close(CLOSE_HANDSHAKE, "initialize not received", Outcome.backoff("the server did not initialize within 10 s"));
        }

        long readyMillis() {
            return readySince == 0 ? 0 : TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - readySince);
        }

        /** A connection that never opened: nothing ran, only the pools and the HTTP client need closing. */
        void discard() {
            workers.shutdownNow();
            timers.shutdownNow();
            closeHttp(http);
        }

        /** The upgrade went through, but to the wrong kind of server: close with 4002 and give it a moment to answer. */
        void refuse(WebSocket socket) throws InterruptedException {
            this.socket = socket;
            try {
                close(CLOSE_SUBPROTOCOL, "cogito.v1 was not selected", null);
                ended.await(CLOSE_WAIT_MS, TimeUnit.MILLISECONDS);
            } finally {
                shutDown();
            }
        }

        Outcome runUntilClosed() throws InterruptedException {
            boolean stopping = false;
            try {
                ended.await();
            } catch (InterruptedException e) {
                // Stopping: the close frame is on its way, so give the server a moment to answer it.
                stopping = true;
                ended.await(CLOSE_WAIT_MS, TimeUnit.MILLISECONDS);
            } finally {
                shutDown();
            }
            if (stopping) {
                throw new InterruptedException();
            }
            Outcome local = localOutcome;
            if (local != null) {
                return local;
            }
            int code = closeCode;
            String reason = closeReason == null || closeReason.isBlank() ? "" : ": " + closeReason;
            if (code < 0 || code == 1006) {
                return Outcome.backoff(error == null ? "the connection was lost" : "the connection failed: " + scrubbed(error, config));
            }
            String detail = "the server closed the link with " + code + reason;
            return switch (code) {
                case 1012 -> Outcome.after(detail, ThreadLocalRandom.current().nextLong(1000, 5001));
                case 1008, 4001 -> Outcome.after(detail, 10 * 60_000L);
                case 4003 -> Outcome.after("another connection for this instance took over" + reason, 5 * 60_000L);
                case 4004 -> Outcome.stop("the server does not allow this instance" + reason);
                case 4010 -> Outcome.stop("the server does not speak this version of the protocol" + reason);
                default -> Outcome.backoff(detail);
            };
        }

        private void end() {
            ended.countDown();
            signal();
        }

        /**
         * The dead-man rule: whatever was running for this server stops with it, except a change to the goals that has
         * already started, which finishes (its answer has nowhere to go). Goals carry on.
         */
        private void shutDown() {
            for (Call call : calls.values()) {
                boolean interrupt = false;
                boolean cancel = false;
                synchronized (call) {
                    if (call.stage == Call.Stage.QUEUED) {
                        call.stage = Call.Stage.DONE;
                        cancel = true;
                    } else if (call.stage == Call.Stage.RUNNING && !call.mutating) {
                        call.silenced = true;
                        interrupt = true;
                    }
                }
                if (cancel || interrupt) {
                    call.task.cancel(interrupt);
                }
            }
            calls.clear();
            // Not shutdownNow: that would interrupt a set_goal while it writes its files.
            workers.shutdown();
            timers.shutdownNow();
            WebSocket current = socket;
            if (current != null) {
                current.abort();
            }
            closeHttp(http);
        }

        /**
         * Begins the closing handshake from this side. {@code next} says what the supervisor does after a close this
         * side began for a reason of its own; null goes by the server's code, or is for stopping. If the JDK refuses to
         * send the close, the connection is dropped at once; if the server does not answer, after two seconds.
         */
        void close(int code, String reason, Outcome next) {
            WebSocket current = socket;
            boolean send;
            synchronized (closeLock) {
                if (!closing) {
                    closing = true;
                    localOutcome = next;
                }
                send = current != null && !closeSent && !current.isOutputClosed();
                if (send) {
                    closeSent = true;
                }
            }
            if (current == null) {
                end();
                return;
            }
            if (send) {
                current.sendClose(code, reason).whenComplete((ws, failure) -> {
                    if (failure != null) {
                        warn.accept("Link: could not send the close frame: " + failure);
                        current.abort();
                        end();
                    }
                });
            }
            // The server answers a close with its own, which ends the session; if it does not, stop waiting.
            CompletableFuture.delayedExecutor(CLOSE_WAIT_MS, TimeUnit.MILLISECONDS).execute(() -> {
                current.abort();
                end();
            });
        }

        void signal() {
            synchronized (sendSignal) {
                sendSignal.notifyAll();
            }
        }

        private void heartbeat() {
            WebSocket current = socket;
            if (current == null) {
                return;
            }
            if (System.nanoTime() - lastInbound > TimeUnit.MILLISECONDS.toNanos(DEAD_MS)) {
                warn.accept("Link: nothing heard from the server for 60 s; reconnecting");
                current.abort();
                end();
                return;
            }
            CompletableFuture<WebSocket> previous = ping;
            if (!closing && (previous == null || previous.isDone())) {
                ping = current.sendPing(ByteBuffer.wrap(new byte[] {'h', 'b'}));
            }
        }

        // ---- listener: never blocks, always asks for more ----

        @Override
        public void onOpen(WebSocket webSocket) {
            socket = webSocket;
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            lastInbound = System.nanoTime();
            if (!oversized) {
                partialBytes += utf8Length(data);
                if (partialBytes > MAX_INBOUND_BYTES) {
                    tooBig();
                } else {
                    partialText.append(data);
                }
            }
            if (last) {
                if (!oversized) {
                    inbound.add(new Inbound(partialText.toString(), System.nanoTime()));
                }
                partialText = partialText.length() > 65_536 ? new StringBuilder() : partialText.delete(0, partialText.length());
                partialBytes = 0;
                oversized = false;
            }
            webSocket.request(1);
            return null;
        }

        /** Not part of the protocol, but some libraries send JSON that way: read as UTF-8 text, like a text frame. */
        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            lastInbound = System.nanoTime();
            if (!oversized) {
                partialBytes += data.remaining();
                if (partialBytes > MAX_INBOUND_BYTES) {
                    tooBig();
                } else {
                    byte[] chunk = new byte[data.remaining()];
                    data.get(chunk);
                    partialBinary.write(chunk, 0, chunk.length);
                }
            }
            if (last) {
                if (!oversized) {
                    inbound.add(new Inbound(partialBinary.toString(StandardCharsets.UTF_8), System.nanoTime()));
                }
                if (partialBinary.size() > 65_536) {
                    partialBinary = new ByteArrayOutputStream();
                } else {
                    partialBinary.reset();
                }
                partialBytes = 0;
                oversized = false;
            }
            webSocket.request(1);
            return null;
        }

        /** The listener's thread. The rest of this message is dropped as it comes, and the connection closes. */
        private void tooBig() {
            oversized = true;
            partialText = new StringBuilder();
            partialBinary = new ByteArrayOutputStream();
            warn.accept("Link: the server sent a message over 4 MiB");
            close(CLOSE_TOO_BIG, "message over 4 MiB", Outcome.backoff("the server sent a message over 4 MiB"));
        }

        @Override
        public CompletionStage<?> onPing(WebSocket webSocket, ByteBuffer message) {
            // The JDK answers with a pong itself.
            lastInbound = System.nanoTime();
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
            lastInbound = System.nanoTime();
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closeCode = statusCode;
            closeReason = reason;
            boolean answer;
            synchronized (closeLock) {
                closing = true;
                answer = statusCode != 1006 && !closeSent && !webSocket.isOutputClosed();
                if (answer) {
                    closeSent = true;
                }
            }
            if (!answer) {
                // The answer to this side's close, or a connection that ended without a close frame.
                end();
                return null;
            }
            // The server began: answer with its code where the JDK may send it, so it sees a clean close, then let go.
            webSocket.sendClose(echoable(statusCode) ? statusCode : 1000, "").whenComplete((ws, failure) -> end());
            CompletableFuture.delayedExecutor(CLOSE_WAIT_MS, TimeUnit.MILLISECONDS).execute(() -> {
                webSocket.abort();
                end();
            });
            // Never completed: the close just sent is the answer, so the JDK sends none of its own.
            return new CompletableFuture<Void>();
        }

        @Override
        public void onError(WebSocket webSocket, Throwable failure) {
            error = failure;
            end();
        }

        // ---- writing: the only thread that sends text ----

        private void writeLoop() {
            try {
                while (ended.getCount() > 0 && !closing) {
                    Object next = outbound.poll();
                    if (next == null && phase == Phase.READY && linkAware) {
                        next = nextEvent();
                    }
                    if (next == null) {
                        synchronized (sendSignal) {
                            if (outbound.isEmpty() && ended.getCount() > 0 && !closing
                                    && !(phase == Phase.READY && linkAware && log.hasAfter(cursor))) {
                                sendSignal.wait(1000);
                            }
                        }
                        continue;
                    }
                    if (next instanceof CloseAfter close) {
                        // Everything queued before it, the reply that says why included, has gone.
                        close(close.code(), close.reason(), close.next());
                        return;
                    }
                    send((String) next);
                }
            } catch (InterruptedException e) {
                // Shutting down.
            } catch (ExecutionException | TimeoutException | RuntimeException e) {
                if (ended.getCount() > 0 && !closing) {
                    warn.accept("Link: sending failed: " + scrubbed(e, config));
                    error = e;
                    WebSocket current = socket;
                    if (current != null) {
                        current.abort();
                    }
                    end();
                }
            }
        }

        /**
         * The one place a text frame goes out. The JDK's encoder refuses an unpaired UTF-16 surrogate (a server's text
         * cut inside an emoji, say), which would fail the send and drop the connection, again on every replay: each is
         * sent as U+FFFD instead. That takes three bytes in UTF-8 as {@link #utf8Length} counts it, so the size checks
         * made before stay exact. A frame may take {@value #SEND_WAIT_MS} ms plus a second per
         * {@value #SEND_BYTES_PER_SECOND} bytes to go, so a large result over a slow uplink is not cut off.
         */
        private void send(String frame) throws ExecutionException, TimeoutException, InterruptedException {
            long waitMs = SEND_WAIT_MS + utf8Length(frame) * 1000 / SEND_BYTES_PER_SECOND;
            socket.sendText(EventLog.wellFormed(frame), true).get(waitMs, TimeUnit.MILLISECONDS);
        }

        /** The next event this server should get, or null. Moves the cursor past the ones it should not. */
        private String nextEvent() {
            for (EventLog.Event event : log.after(cursor, 32)) {
                cursor = event.seq();
                if (durableOnlyUpTo >= 0 && event.seq() <= durableOnlyUpTo && !event.durable()) {
                    continue;
                }
                if (!wanted.contains(event.kind())) {
                    continue;
                }
                String frame = notification("cogito/event", event.toParams());
                long size = utf8Length(frame);
                if (size > peerMax) {
                    // GameLink clips event data well below the smallest limit, so this is a backstop.
                    warn.accept("Link: event " + event.seq() + " (" + event.kind() + ") is " + size + " bytes, more than the "
                            + peerMax + " the server accepts; skipped");
                    if (event.durable()) {
                        log.skippedTooLarge(event);
                    }
                    continue;
                }
                log.markSent(event.seq());
                return frame;
            }
            return null;
        }

        private void queue(Object frame) {
            outbound.add(frame);
            signal();
        }

        /** A tool's result, or for a read-only tool -31002 when it is over what the server accepts. */
        private void respond(JsonElement id, JsonObject result, boolean mutating) {
            String frame = resultFrame(id, result);
            long size = utf8Length(frame);
            if (size > peerMax) {
                if (mutating) {
                    // Never happens for the small answers these tools give; -32603 because the call did take effect.
                    respondError(id, -32603, "the call took effect, but its result is " + size + " bytes, over the " + peerMax
                            + " the server accepts", null);
                    return;
                }
                JsonObject data = kind("too_large");
                data.addProperty("bytes", size);
                data.addProperty("limit", peerMax);
                respondError(id, TOO_LARGE, "the result is " + size + " bytes, over the " + peerMax + " the server accepts;"
                        + " ask for less, such as a smaller max_edge or format jpeg", data);
                return;
            }
            queue(frame);
        }

        private void respondError(JsonElement id, int code, String message, JsonObject data) {
            JsonObject error = new JsonObject();
            error.addProperty("code", code);
            error.addProperty("message", message);
            if (data != null) {
                error.add("data", data);
            }
            JsonObject out = new JsonObject();
            out.addProperty("jsonrpc", "2.0");
            out.add("id", id);
            out.add("error", error);
            queue(out.toString());
        }

        // ---- reading: messages in the order they came ----

        private void readLoop() {
            try {
                while (ended.getCount() > 0) {
                    Inbound message = inbound.poll(1, TimeUnit.SECONDS);
                    if (message != null) {
                        try {
                            handle(message.text(), message.receivedNanos());
                        } catch (RuntimeException e) {
                            warn.accept("Link: could not handle a message: " + e);
                        }
                    }
                }
            } catch (InterruptedException e) {
                // Shutting down.
            }
        }

        /** A message nothing can answer, since MCP has no null id: noted, at most once in ten seconds. */
        private void unreadable(String why) {
            long now = System.nanoTime();
            if (now - lastUnreadableLog >= TimeUnit.MILLISECONDS.toNanos(UNREADABLE_LOG_MS) || lastUnreadableLog == 0) {
                lastUnreadableLog = now;
                warn.accept("Link: ignored a message from the server (" + why + "); without a usable id it gets no reply");
            }
        }

        private void handle(String text, long receivedNanos) {
            JsonElement parsed;
            try {
                parsed = JsonParser.parseString(text);
            } catch (JsonParseException e) {
                unreadable("not valid JSON");
                return;
            }
            if (!(parsed instanceof JsonObject message)) {
                unreadable("not a JSON object; batches are not used");
                return;
            }
            JsonElement methodElement = message.get("method");
            boolean isMethod = methodElement instanceof JsonPrimitive primitive && primitive.isString();
            String method = isMethod ? methodElement.getAsString() : null;
            JsonElement id = message.get("id");
            boolean usableId = id instanceof JsonPrimitive primitive && (primitive.isNumber() || primitive.isString());
            // No id member is a notification. So is "id": null on a notification this side reads: servers that dump a
            // model with an optional id send that, and taking it for a request nobody can answer would stall the link.
            boolean notification = isMethod && (id == null || (id.isJsonNull() && NOTIFICATIONS.contains(method)));
            JsonObject params = message.get("params") instanceof JsonObject object ? object : new JsonObject();
            if (closing || closeQueued) {
                // Closing: no call starts now, but an acknowledgement still saves a resend.
                if (notification && method.equals("cogito/ack")) {
                    ack(params.get("seq"));
                }
                return;
            }
            if (!isMethod) {
                if (methodElement == null && (message.has("result") || message.has("error"))) {
                    // A response: this side never sends requests, so there is nothing it could answer.
                    return;
                }
                if (usableId) {
                    respondError(id, -32600, "not a JSON-RPC request: method must be a string", null);
                } else {
                    unreadable("no method and no usable id");
                }
                return;
            }
            if (notification) {
                notificationIn(method, params);
                return;
            }
            if (!usableId) {
                unreadable("a request whose id is not a string or a number");
                return;
            }
            if (calls.containsKey(id.toString())) {
                respondError(id, -32600, "a request with this id is still running", null);
                return;
            }
            try {
                request(method, id, params, receivedNanos);
            } catch (RuntimeException e) {
                warn.accept("Link: " + method + " failed: " + e);
                respondError(id, -32603, "internal error in the mod: " + e, null);
            }
        }

        private void request(String method, JsonElement id, JsonObject params, long receivedNanos) {
            switch (method) {
                case "initialize" -> initialize(id, params);
                case "ping" -> respond(id, new JsonObject(), false);
                case "tools/list" -> {
                    if (phase == Phase.AWAIT_INIT) {
                        respondError(id, NOT_INITIALIZED, "send initialize first", kind("not_initialized"));
                        return;
                    }
                    JsonObject result = new JsonObject();
                    result.add("tools", host.tools());
                    respond(id, result, false);
                }
                case "tools/call" -> {
                    if (phase == Phase.AWAIT_INIT) {
                        respondError(id, NOT_INITIALIZED, "send initialize first", kind("not_initialized"));
                        return;
                    }
                    call(id, params, receivedNanos);
                }
                default -> respondError(id, -32601, "no method " + method, null);
            }
        }

        // ---- the handshake ----

        private void initialize(JsonElement id, JsonObject params) {
            if (phase != Phase.AWAIT_INIT) {
                respondError(id, -32600, "already initialized on this connection", null);
                return;
            }
            Handshake asked;
            try {
                asked = readHandshake(params);
            } catch (IllegalArgumentException e) {
                // Nothing changes: a corrected initialize may follow within the same ten seconds.
                respondError(id, -32602, e.getMessage(), null);
                return;
            }
            if (asked != null && asked.version() != 1) {
                respondError(id, -32602, "link protocol version " + asked.version() + " is not supported; this mod speaks 1", null);
                // Through the writer, behind the reply, so the server reads why before the close.
                closeQueued = true;
                queue(new CloseAfter(CLOSE_VERSION, "unsupported link protocol version",
                        Outcome.stop("the server wants link protocol version " + asked.version() + "; this mod speaks 1")));
                return;
            }
            initializing = true;
            try {
                answer(id, asked);
            } finally {
                initializing = false;
            }
        }

        /** cogito.link from capabilities.experimental, or from capabilities.extensions (mcp 2.x), or null. */
        private Handshake readHandshake(JsonObject params) {
            JsonElement found = null;
            if (params.get("capabilities") instanceof JsonObject capabilities) {
                if (capabilities.get("experimental") instanceof JsonObject experimental) {
                    found = experimental.get("cogito.link");
                }
                if ((found == null || found.isJsonNull()) && capabilities.get("extensions") instanceof JsonObject extensions) {
                    found = extensions.get("cogito.link");
                }
            }
            if (found == null || found.isJsonNull()) {
                return null;
            }
            if (!(found instanceof JsonObject link)) {
                throw new IllegalArgumentException("cogito.link must be an object");
            }
            long version = 1;
            if (present(link, "v")) {
                BigDecimal v = integral(link.get("v"));
                if (v == null) {
                    throw new IllegalArgumentException("cogito.link v must be an integer");
                }
                version = clamp(v, Long.MIN_VALUE, Long.MAX_VALUE);
            }
            Long ack = null;
            if (present(link, "ack_seq")) {
                // Not up to MAX_SEQ as in cogito/ack: numbering moves past a handshake's ack_seq, and must stay in range.
                // Above 2^52 only what this instance has numbered itself (after a server took it there) is accepted.
                BigDecimal value = integral(link.get("ack_seq"));
                long highest = Math.min(MAX_SEQ, Math.max(MAX_HANDSHAKE_ACK, log.lastSeq()));
                if (value == null || value.signum() < 0 || value.compareTo(BigDecimal.valueOf(highest)) > 0) {
                    throw new IllegalArgumentException("cogito.link ack_seq must be null or an integer from 0 to 2^52"
                            + " (or up to the last seq this game has used)");
                }
                ack = value.longValue();
            }
            int max = DEFAULT_PEER_MAX;
            if (present(link, "max_frame_bytes")) {
                BigDecimal value = integral(link.get("max_frame_bytes"));
                if (value == null) {
                    throw new IllegalArgumentException("cogito.link max_frame_bytes must be an integer");
                }
                // Below 64 KiB counts as 64 KiB.
                max = (int) clamp(value, MIN_PEER_MAX, Integer.MAX_VALUE);
            }
            Set<String> events = null;
            if (present(link, "events")) {
                if (!(link.get("events") instanceof JsonArray asked)) {
                    throw new IllegalArgumentException("cogito.link events must be null or an array of kinds");
                }
                events = strings(asked);
            }
            return new Handshake(version, ack, max, events);
        }

        private void answer(JsonElement id, Handshake asked) {
            if (asked != null && asked.ackSeq() != null) {
                // The handshake's ack_seq counts as an acknowledgement. A server ahead of this run first gets this run's
                // unsent events renumbered after it, so they still reach it.
                log.handshakeAck(asked.ackSeq());
            }
            JsonObject described = describe();
            Set<String> granted = strings(described.get("scopes"));
            Set<String> available = strings(described.get("events"));
            if (!granted.contains("chat")) {
                available.remove("chat");
            }
            // Unknown kinds, and chat without its scope, are left out without a word: the result says what will come.
            Set<String> subscribed = new LinkedHashSet<>();
            if (asked != null) {
                for (String kind : available) {
                    if (asked.events() == null || asked.events().contains(kind)) {
                        subscribed.add(kind);
                    }
                }
                subscribed.addAll(ALWAYS);
            }
            Set<String> names = new LinkedHashSet<>();
            try {
                for (JsonElement tool : host.tools()) {
                    if (tool instanceof JsonObject object && object.get("name") instanceof JsonPrimitive name) {
                        names.add(name.getAsString());
                    }
                }
            } catch (RuntimeException e) {
                warn.accept("Link: could not list the tools: " + e);
            }

            JsonObject mine = new JsonObject();
            mine.addProperty("v", 1);
            mine.addProperty("instance_id", config.instanceId());
            mine.addProperty("name", described.get("name") instanceof JsonPrimitive name ? name.getAsString() : "");
            mine.addProperty("epoch", log.epoch());
            mine.addProperty("mod_version", modVersion);
            if (described.has("minecraft")) {
                mine.add("minecraft", described.get("minecraft"));
            }
            JsonObject resume = new JsonObject();
            resume.addProperty("next_seq", log.nextSeq());
            resume.addProperty("oldest_seq", log.oldestSeq());
            mine.add("resume", resume);
            JsonArray scopeList = new JsonArray();
            granted.forEach(scopeList::add);
            mine.add("scopes", scopeList);
            mine.addProperty("max_frame_bytes", MAX_INBOUND_BYTES);
            JsonArray events = new JsonArray();
            subscribed.forEach(events::add);
            mine.add("events", events);
            JsonObject summary = described.get("summary") instanceof JsonObject given ? given : emptySummary();
            mine.add("summary", summary);

            JsonObject experimental = new JsonObject();
            experimental.add("cogito.link", mine);
            JsonObject capabilities = new JsonObject();
            capabilities.add("tools", new JsonObject());
            capabilities.add("experimental", experimental);
            JsonObject serverInfo = new JsonObject();
            serverInfo.addProperty("name", "cogito");
            serverInfo.addProperty("version", modVersion);
            JsonObject result = new JsonObject();
            result.addProperty("protocolVersion", PROTOCOL_VERSION);
            result.add("capabilities", capabilities);
            result.add("serverInfo", serverInfo);
            String instructions;
            try {
                instructions = host.instructions();
            } catch (RuntimeException e) {
                instructions = "";
            }
            result.addProperty("instructions", instructions);

            int max = asked == null ? DEFAULT_PEER_MAX : asked.peerMax();
            String frame = fit(id, result, summary, max);
            if (frame == null) {
                respondError(id, -32602, "the initialize result does not fit in max_frame_bytes " + max
                        + ", even without summary.ended; allow larger messages", null);
                return;
            }
            // Only a successful initialize changes the connection.
            linkAware = asked != null;
            ackSeq = asked == null ? null : asked.ackSeq();
            lastAck = ackSeq == null ? -1 : ackSeq;
            peerMax = max;
            wanted = Set.copyOf(subscribed);
            scopes = Set.copyOf(granted);
            toolNames = Set.copyOf(names);
            phase = Phase.INITIALIZED;
            queue(frame);
            timers.schedule(() -> {
                if (phase == Phase.INITIALIZED && !closing) {
                    warn.accept("Link: the server sent no notifications/initialized within 10 s of the initialize result");
                    close(CLOSE_HANDSHAKE, "notifications/initialized not received",
                            Outcome.backoff("the server did not finish the handshake (no notifications/initialized)"));
                }
            }, INIT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        }

        /**
         * The initialize result as one frame within {@code max} bytes. When it is over, rows of summary.ended go, oldest
         * first (the list is newest first), and summary.ended_truncated says so. Null if even that is not enough.
         */
        private String fit(JsonElement id, JsonObject result, JsonObject summary, int max) {
            String frame = resultFrame(id, result);
            long excess = utf8Length(frame) - max;
            JsonArray ended = summary.get("ended") instanceof JsonArray rows ? rows : null;
            while (excess > 0 && ended != null && !ended.isEmpty()) {
                summary.addProperty("ended_truncated", true);
                // Drop about as much as is over, then measure again.
                while (excess > 0 && !ended.isEmpty()) {
                    excess -= utf8Length(ended.remove(ended.size() - 1).toString()) + 1;
                }
                frame = resultFrame(id, result);
                excess = utf8Length(frame) - max;
            }
            return excess > 0 ? null : frame;
        }

        /**
         * The game's own description. When it cannot give one, the summary is the placeholder (its keys with nothing in
         * them, and "unavailable": true), and name, minecraft, scopes and events are as the last description since the
         * settings were saved gave them. Never narrower than that: events not known are every kind this version sends
         * (chat only with the chat scope known), since a kind left out would let durable events be passed over and then
         * acknowledged away; scopes not known are observe, with goals when the tools this connection may use change goals.
         */
        private JsonObject describe() {
            try {
                JsonObject described = host.describe();
                if (described == null) {
                    throw new IllegalStateException("no description");
                }
                JsonObject known = new JsonObject();
                for (String key : List.of("name", "minecraft", "scopes", "events")) {
                    if (described.has(key)) {
                        known.add(key, described.get(key).deepCopy());
                    }
                }
                lastDescribed = known;
                return described;
            } catch (RuntimeException e) {
                warn.accept("Link: could not describe the game for initialize: " + e);
                JsonObject known = lastDescribed;
                JsonObject out = known == null ? new JsonObject() : known.deepCopy();
                if (!(out.get("scopes") instanceof JsonArray)) {
                    JsonArray scopes = new JsonArray();
                    scopes.add("observe");
                    // The tool list follows the scopes (§4.1), so these tools mean their scopes are granted.
                    if (offersTool(GOAL_TOOLS)) {
                        scopes.add("goals");
                    }
                    if (offersTool(Set.of("put_blueprint"))) {
                        scopes.add("blueprints");
                    }
                    out.add("scopes", scopes);
                }
                if (!(out.get("events") instanceof JsonArray)) {
                    boolean chat = strings(out.get("scopes")).contains("chat");
                    JsonArray kinds = new JsonArray();
                    for (String kind : KINDS) {
                        if (chat || !kind.equals("chat")) {
                            kinds.add(kind);
                        }
                    }
                    out.add("events", kinds);
                }
                out.add("summary", emptySummary());
                return out;
            }
        }

        /** Whether the tools this connection may use include one of these. */
        private boolean offersTool(Set<String> names) {
            try {
                for (JsonElement tool : host.tools()) {
                    if (tool instanceof JsonObject object && object.get("name") instanceof JsonPrimitive name
                            && names.contains(name.getAsString())) {
                        return true;
                    }
                }
            } catch (RuntimeException e) {
                // Not known either: observe alone.
            }
            return false;
        }

        private void notificationIn(String method, JsonObject params) {
            switch (method) {
                case "notifications/initialized" -> ready();
                case "notifications/cancelled" -> cancelled(params.get("requestId"));
                case "cogito/ack" -> ack(params.get("seq"));
                case "cogito/notify" -> notifyPerson(params.get("text"));
                default -> { }
            }
        }

        private void ready() {
            if (phase != Phase.INITIALIZED) {
                return;
            }
            readySince = System.nanoTime();
            if (linkAware) {
                if (ackSeq == null) {
                    // No record on the server: what was kept in memory is stale, the durable reports are not.
                    cursor = 0;
                    durableOnlyUpTo = log.lastSeq();
                } else {
                    cursor = ackSeq;
                    durableOnlyUpTo = -1;
                }
            }
            phase = Phase.READY;
            owner.status(State.READY, "");
            if (linkAware) {
                // After everything kept: the gap gets a fresh number, so it goes out behind the replay.
                log.reportLoss();
                try {
                    host.onReady();
                } catch (RuntimeException e) {
                    warn.accept("Link: onReady failed: " + e);
                }
            }
            signal();
        }

        /**
         * cogito/ack, cumulative. Held to what this connection has sent or passed over (or the handshake's ack_seq), so
         * an early or wrong one cannot delete unsent reports; one lower than an earlier one, or malformed, is ignored.
         */
        private void ack(JsonElement value) {
            if (!linkAware) {
                return;
            }
            BigDecimal number = integral(value);
            if (number == null || number.signum() < 0 || number.compareTo(BigDecimal.valueOf(MAX_SEQ)) > 0) {
                return;
            }
            long seq = number.longValue();
            if (seq < lastAck) {
                return;
            }
            lastAck = seq;
            Long base = ackSeq;
            log.ack(Math.min(seq, Math.max(base == null ? 0 : base, cursor)));
        }

        /** A local line for the person, only for a server allowed to manage goals. */
        private void notifyPerson(JsonElement value) {
            if (!scopes.contains("goals") || !(value instanceof JsonPrimitive primitive) || !primitive.isString()) {
                return;
            }
            String line = primitive.getAsString();
            long now = System.currentTimeMillis();
            if (line.isEmpty() || now - lastNotify < 1000) {
                return;
            }
            lastNotify = now;
            if (line.length() > NOTIFY_MAX) {
                int end = Character.isHighSurrogate(line.charAt(NOTIFY_MAX - 1)) ? NOTIFY_MAX - 1 : NOTIFY_MAX;
                line = line.substring(0, end);
            }
            try {
                host.notifyPerson(line);
            } catch (RuntimeException e) {
                warn.accept("Link: could not show a notice: " + e);
            }
        }

        // ---- tool calls ----

        private void call(JsonElement id, JsonObject params, long receivedNanos) {
            if (!(params.get("name") instanceof JsonPrimitive nameElement) || !nameElement.isString()) {
                respondError(id, -32602, "tools/call needs a name", null);
                return;
            }
            String name = nameElement.getAsString();
            if (!toolNames.contains(name)) {
                respondError(id, -32602, "unknown tool " + name + "; tools/list shows the tools this connection may use", null);
                return;
            }
            JsonElement given = params.get("arguments");
            JsonObject arguments;
            if (given == null || given.isJsonNull()) {
                arguments = new JsonObject();
            } else if (given instanceof JsonObject object) {
                arguments = object;
            } else {
                respondError(id, -32602, "tools/call arguments must be an object", null);
                return;
            }
            // From when the request came in, time waiting behind other messages included. One that has already passed
            // is answered now, and the call never starts.
            Long deadline = deadlineMillis(params);
            long deadlineAt = deadline == null ? 0 : receivedNanos + TimeUnit.MILLISECONDS.toNanos(deadline);
            if (deadline != null && System.nanoTime() - deadlineAt >= 0) {
                respondError(id, DEADLINE, "deadline_ms passed before the call could start; it did not run", kind("deadline"));
                return;
            }
            String key = id.toString();
            Call call = new Call(id, key, name, arguments, deadline != null, deadlineAt);
            call.task = new FutureTask<>(() -> run(call), null);
            if (calls.putIfAbsent(key, call) != null) {
                respondError(id, -32600, "a request with this id is still running", null);
                return;
            }
            try {
                workers.execute(call.task);
            } catch (RejectedExecutionException e) {
                calls.remove(key, call);
                respondError(id, BUSY, "busy: " + WORKERS + " calls are running and " + QUEUED + " are waiting; retry later",
                        kind("busy"));
                return;
            }
            if (deadline != null) {
                long left = TimeUnit.NANOSECONDS.toMillis(deadlineAt - System.nanoTime());
                try {
                    timers.schedule(() -> deadlinePassed(call), Math.max(0, left), TimeUnit.MILLISECONDS);
                } catch (RejectedExecutionException e) {
                    // Shutting down: the call goes with the connection.
                }
            }
        }

        private Long deadlineMillis(JsonObject params) {
            if (params.get("_meta") instanceof JsonObject meta && meta.get("deadline_ms") instanceof JsonPrimitive value
                    && value.isNumber()) {
                double ms = value.getAsDouble();
                return Double.isNaN(ms) ? null : (long) Math.max(1, Math.min(ms, (double) MAX_DEADLINE_MS));
            }
            return null;
        }

        /**
         * deadline_ms has passed. A call still queued never runs, and is answered -31004 now; a read-only call is
         * interrupted, and answered -31004 when it stops without a result; a change to the goals that has started runs
         * to its end and is answered as usual.
         */
        private void deadlinePassed(Call call) {
            boolean drop = false;
            boolean interrupt = false;
            synchronized (call) {
                if (call.stage == Call.Stage.QUEUED) {
                    call.stage = Call.Stage.DONE;
                    drop = true;
                } else if (call.stage == Call.Stage.RUNNING && !call.mutating) {
                    call.timedOut = true;
                    interrupt = true;
                }
            }
            if (drop) {
                calls.remove(call.key, call);
                call.task.cancel(false);
                workers.remove(call.task);
                respondError(call.id, DEADLINE, "deadline_ms passed while the call was waiting; it did not run", kind("deadline"));
            } else if (interrupt) {
                call.task.cancel(true);
            }
        }

        /**
         * notifications/cancelled: a call still queued is dropped and a read-only one interrupted, neither answered, as
         * in MCP. A change to the goals that has started cannot be taken back; it is answered as usual.
         */
        private void cancelled(JsonElement requestId) {
            if (!(requestId instanceof JsonPrimitive)) {
                return;
            }
            Call call = calls.get(requestId.toString());
            if (call == null) {
                return;
            }
            boolean drop = false;
            boolean interrupt = false;
            synchronized (call) {
                if (call.stage == Call.Stage.QUEUED) {
                    call.stage = Call.Stage.DONE;
                    drop = true;
                } else if (call.stage == Call.Stage.RUNNING && !call.mutating) {
                    call.silenced = true;
                    interrupt = true;
                }
            }
            if (drop) {
                calls.remove(call.key, call);
                call.task.cancel(false);
                workers.remove(call.task);
            } else if (interrupt) {
                call.task.cancel(true);
            }
        }

        private void run(Call call) {
            boolean start;
            boolean expired;
            synchronized (call) {
                // Nothing new starts once the connection is closing, nor once the call's deadline has passed: a worker
                // may come to it before the deadline's timer does.
                expired = call.stage == Call.Stage.QUEUED && call.pastDeadline();
                start = call.stage == Call.Stage.QUEUED && !closing && !expired;
                call.stage = start ? Call.Stage.RUNNING : Call.Stage.DONE;
            }
            if (!start) {
                calls.remove(call.key, call);
                if (expired && !closing && ended.getCount() > 0) {
                    respondError(call.id, DEADLINE, "deadline_ms passed while the call was waiting; it did not run",
                            kind("deadline"));
                }
                return;
            }
            JsonObject result = null;
            Throwable failure = null;
            try {
                result = host.callTool(call.name, call.arguments);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError && !(t instanceof StackOverflowError)) {
                    throw (VirtualMachineError) t;
                }
                failure = t;
            } finally {
                synchronized (call) {
                    call.stage = Call.Stage.DONE;
                }
                calls.remove(call.key, call);
            }
            boolean silenced;
            boolean timedOut;
            synchronized (call) {
                silenced = call.silenced;
                timedOut = call.timedOut;
            }
            if (silenced || ended.getCount() == 0 || closing) {
                // Cancelled by the server, or the connection is going: whatever came back has nowhere to go.
                return;
            }
            if (result != null) {
                // Whenever a tool gave a result it is sent, even past the deadline.
                respond(call.id, result, call.mutating);
            } else if (timedOut) {
                // A read-only call stopped by its deadline, with nothing to show for it (the tool threw when interrupted).
                respondError(call.id, DEADLINE, "the call ran past its deadline_ms and was stopped", kind("deadline"));
            } else {
                // A failure inside the mod; a change to the goals may have been made before it.
                warn.accept("Link: tool " + call.name + " failed: " + failure);
                respondError(call.id, -32603, "the tool failed inside the mod: " + failure, null);
            }
        }
    }

    // ---- framing ----

    /**
     * Stops an HTTP client's connections and threads. HttpClient.shutdownNow arrived in Java 21; the game may run on 17
     * (Minecraft 1.20.1), where it is called only if present and the client's executor, which is this class's own,
     * is shut down either way. Each connection has its own client and executor, so nothing else is affected.
     */
    static void closeHttp(HttpClient http) {
        try {
            HttpClient.class.getMethod("shutdownNow").invoke(http);
        } catch (ReflectiveOperationException e) {
            // Java 17: no such method; the executor below and the socket's abort do the rest.
        }
        http.executor().ifPresent(executor -> {
            if (executor instanceof java.util.concurrent.ExecutorService service) {
                service.shutdownNow();
            }
        });
    }

    static String notification(String method, JsonObject params) {
        JsonObject out = new JsonObject();
        out.addProperty("jsonrpc", "2.0");
        out.addProperty("method", method);
        out.add("params", params);
        return out.toString();
    }

    static String resultFrame(JsonElement id, JsonObject result) {
        JsonObject message = new JsonObject();
        message.addProperty("jsonrpc", "2.0");
        message.add("id", id);
        message.add("result", result);
        return message.toString();
    }

    /**
     * The placeholder summary, for an initialize when the game cannot describe itself: the keys with nothing known, and
     * "unavailable": true, so a server takes the empty goals and ended for unknown, not for nothing pending, and asks
     * get_goal about what it waits on.
     */
    static JsonObject emptySummary() {
        JsonObject summary = new JsonObject();
        for (String key : List.of("control", "human_locked", "phase", "player_name", "world")) {
            summary.add(key, JsonNull.INSTANCE);
        }
        summary.add("goals", new JsonArray());
        summary.add("ended", new JsonArray());
        summary.addProperty("unavailable", true);
        return summary;
    }

    static JsonObject kind(String kind) {
        JsonObject data = new JsonObject();
        data.addProperty("kind", kind);
        return data;
    }

    /** Codes the JDK client may send: 1000, 1001, 1008, 1011 and 3000 to 4999. */
    static boolean echoable(int code) {
        return code == 1000 || code == 1001 || code == 1008 || code == 1011 || (code >= 3000 && code <= 4999);
    }

    private static boolean present(JsonObject object, String key) {
        return object.has(key) && !object.get(key).isJsonNull();
    }

    /** A JSON number with no fraction, or null for anything else. */
    static BigDecimal integral(JsonElement value) {
        if (!(value instanceof JsonPrimitive primitive) || !primitive.isNumber()) {
            return null;
        }
        try {
            BigDecimal number = primitive.getAsBigDecimal();
            return number.signum() == 0 || number.stripTrailingZeros().scale() <= 0 ? number : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static long clamp(BigDecimal value, long min, long max) {
        if (value.compareTo(BigDecimal.valueOf(min)) < 0) {
            return min;
        }
        return value.compareTo(BigDecimal.valueOf(max)) > 0 ? max : value.longValue();
    }

    /** The strings in a JSON array, in order; anything else gives none. */
    static Set<String> strings(JsonElement value) {
        Set<String> out = new LinkedHashSet<>();
        if (value instanceof JsonArray array) {
            for (JsonElement element : array) {
                if (element instanceof JsonPrimitive primitive && primitive.isString()) {
                    out.add(primitive.getAsString());
                }
            }
        }
        return out;
    }

    /** UTF-8 bytes, counted without encoding. */
    static long utf8Length(CharSequence text) {
        long bytes = 0;
        for (int i = 0, n = text.length(); i < n; i++) {
            char c = text.charAt(i);
            if (c < 0x80) {
                bytes++;
            } else if (c < 0x800) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(text.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }
}
