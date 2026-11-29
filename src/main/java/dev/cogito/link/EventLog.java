package dev.cogito.link;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Every event the link reports, numbered once and for good. Durable events (a goal's end, a change of control, a world
 * joined or left, a death, a gap) stay on disk until a server acknowledges them, so neither a dropped connection nor a
 * restart of the game loses a report; the others live in memory, the newest {@value #RING} of them, and losing those is
 * expected.
 *
 * <p>Appending never blocks on I/O. Events come from the agent thread, the client thread and request threads, sometimes
 * while those hold their own locks, so the one lock here is a leaf: nothing is called while holding it, warnings
 * included. Files are written on a thread of their own, and a write that fails is tried again, a second later at
 * first. The only wait is a new block of numbers, once every {@value #LEASE} events, and that block is asked for
 * halfway through the last one, so in practice it is ready. When the disk refuses it, the wait is one retry after a
 * short pause, and then numbering carries on without a reservation.
 *
 * <p>Numbers are leased in blocks written to disk before any number in them is used. A crash therefore never reuses a
 * number, at the cost of a jump in the sequence after a restart; the protocol says the sequence is not contiguous. The
 * first number ever used is 1, so an acknowledgement of 0 means nothing was handled.
 *
 * <p>The outbox keeps at most {@value #OUTBOX} durable events. When it is full, the oldest control, world or death event
 * goes first, and a goal_end or a gap only when no other kind is left; a gap that goes takes what it reported into the
 * next one. Every event dropped that way is recorded as a loss, in the outbox file too, and reported in a gap event when
 * the next server that speaks the link is ready.
 */
public final class EventLog {
    /** One event as it goes out in cogito/event. */
    public record Event(long seq, String epoch, long ts, String kind, boolean durable, JsonObject data, JsonArray untrusted) {
        JsonObject toParams() {
            JsonObject params = new JsonObject();
            params.addProperty("seq", seq);
            params.addProperty("epoch", epoch);
            params.addProperty("ts", ts);
            params.addProperty("kind", kind);
            params.addProperty("durable", durable);
            params.add("data", data);
            // Always there, empty when nothing in the event was chosen by a third party.
            params.add("untrusted", untrusted == null ? new JsonArray() : untrusted);
            return params;
        }

        static Event fromParams(JsonObject json) {
            return new Event(json.get("seq").getAsLong(), json.get("epoch").getAsString(), json.get("ts").getAsLong(),
                    json.get("kind").getAsString(), json.get("durable").getAsBoolean(), json.getAsJsonObject("data"),
                    json.has("untrusted") ? json.getAsJsonArray("untrusted") : new JsonArray());
        }

        Event renumbered(long newSeq) {
            return new Event(newSeq, epoch, ts, kind, durable, data, untrusted);
        }
    }

    static final int RING = 1024;
    static final int OUTBOX = 256;
    static final long LEASE = 10_000;
    /** Durable kinds a full outbox gives up only when no other durable kind is left in it. */
    static final Set<String> KEPT_LONGEST = Set.of("goal_end", "gap");
    static final String OUTBOX_FULL = "outbox_full";
    static final String OUTBOX_UNREADABLE = "outbox_unreadable";
    static final String TOO_LARGE = "too_large";
    /** Kept events of an earlier run at or below the ack_seq of a server that is ahead of this game's own record. */
    static final String SERVER_AHEAD = "server_ahead";
    /** The largest ack_seq numbering is moved past, unless numbering is already there (LinkClient refuses the rest). */
    static final long MAX_RENUMBER_ACK = 1L << 52;
    /** How long the wait for a block of numbers may take, at most, before numbering carries on without one. */
    static final long LEASE_WAIT_MS = 5_000;
    /** After a reservation failed, the pause before the one retry a wait makes. */
    static final long LEASE_PAUSE_MS = 250;
    /** After a reservation failed, how often one is asked for ahead of need. */
    static final long LEASE_RETRY_MS = 5_000;
    /** After a failed outbox write, the first retry; each further failure doubles it, up to the second value. */
    static final long OUTBOX_RETRY_MS = 1_000;
    static final long OUTBOX_RETRY_MAX_MS = 30_000;
    /** While outbox writes keep failing, how often that is logged. */
    static final long OUTBOX_WARN_MS = 60_000;

    private final Path stateFile;
    private final Path outboxFile;
    private final String epoch;
    private final Consumer<String> warn;
    private final ExecutorService disk = Executors.newSingleThreadExecutor(run -> {
        Thread thread = new Thread(run, "Cogito-Link-Disk");
        thread.setDaemon(true);
        return thread;
    });

    private final Object lock = new Object();
    /** Every event still kept, durable or not, by number. Durable ones leave only when acknowledged or evicted. */
    private final TreeMap<Long, Event> kept = new TreeMap<>();
    /** Numbers of the volatile events in {@link #kept}, oldest first, so the oldest can be dropped. */
    private final ArrayDeque<Long> volatileOrder = new ArrayDeque<>();
    private int durableCount;
    private long nextSeq;
    /** The first number this run could use; everything below it was numbered by an earlier run. */
    private final long firstSeq;
    /** The highest number this run has sent on any connection, or 0. */
    private long sentUpTo;
    /** Numbers below this are on disk as reserved. */
    private long leaseUpto;
    private boolean leasePending;
    /** The last reservation failed, at {@link #leaseFailedAt} (System.nanoTime); cleared by one that succeeds. */
    private boolean leaseFailing;
    private long leaseFailedAt;
    /** Numbering went on without a reservation, and that has been logged once since the last good one. */
    private boolean leaseFallbackWarned;
    /** Durable events dropped unacknowledged since the last gap event, or null. */
    private Loss loss;
    private boolean outboxDirty;
    /** A write of the outbox is queued on the disk thread, or scheduled there after a failed one, and not begun. */
    private boolean outboxWriteQueued;
    /** A delayed retry after a failed write is pending. Kept apart from a queued write, so a new durable event is still written at once. */
    private boolean outboxRetryScheduled;
    /** Outbox writes that failed in a row, and when that was last logged (System.nanoTime). */
    private int outboxFailures;
    private long outboxWarnedAt;
    /** Warnings noted while holding the lock, given out once it is let go. */
    private final List<String> deferred = new ArrayList<>();
    private Runnable onAppend = () -> {};

    /**
     * Reads what was kept at the last run. Call once, at start; it does file I/O on the calling thread.
     *
     * @param dir  the link's folder in the game directory
     * @param warn where problems are reported, without secrets
     */
    public EventLog(Path dir, String epoch, Consumer<String> warn) {
        this.stateFile = dir.resolve("state.json");
        this.outboxFile = dir.resolve("outbox.json");
        this.epoch = epoch;
        this.warn = warn;
        long leased = 0;
        try {
            Files.createDirectories(dir);
            if (Files.exists(stateFile)) {
                leased = JsonParser.parseString(Files.readString(stateFile)).getAsJsonObject().get("lease_upto").getAsLong();
            }
        } catch (IOException | RuntimeException e) {
            warn.accept("Could not read " + stateFile + ": " + e);
        }
        long highest = 0;
        RuntimeException unreadable = null;
        if (Files.exists(outboxFile)) {
            try {
                JsonObject saved = JsonParser.parseString(Files.readString(outboxFile)).getAsJsonObject();
                for (JsonElement element : saved.getAsJsonArray("events")) {
                    try {
                        Event event = Event.fromParams(element.getAsJsonObject());
                        if (event.durable() && kept.putIfAbsent(event.seq(), event) == null) {
                            durableCount++;
                            highest = Math.max(highest, event.seq());
                        }
                    } catch (RuntimeException e) {
                        // One bad entry: the others are still worth sending.
                        unreadable = e;
                    }
                }
                if (saved.has("lost") && !saved.get("lost").isJsonNull()) {
                    loss = Loss.fromJson(saved.getAsJsonObject("lost"));
                    highest = Math.max(highest, loss.to);
                }
            } catch (IOException | RuntimeException e) {
                unreadable = e instanceof RuntimeException runtime ? runtime : new IllegalStateException(e);
            }
        }
        // A restart starts after everything the last run may have used: its whole lease.
        nextSeq = Math.max(Math.max(leased, highest + 1), 1);
        firstSeq = nextSeq;
        leaseUpto = nextSeq;
        if (unreadable != null) {
            warn.accept("Could not read all of " + outboxFile + ", so unacknowledged reports from the last run may be lost;"
                    + " the next server hears of it in a gap event: " + unreadable);
            // What was in the file is unknown, so the loss says only that it ended before this run.
            loss = Loss.merge(loss, Loss.unknownUpTo(firstSeq - 1));
        }
        reserve(nextSeq + LEASE);
        if (unreadable != null) {
            synchronized (lock) {
                // On disk at once, so a crash before the next server connects does not forget it.
                outboxDirty = true;
                queueOutboxWrite();
            }
        }
    }

    /** Called after every append, outside the lock; it must not block. */
    public void onAppend(Runnable wake) {
        this.onAppend = wake;
    }

    public String epoch() {
        return epoch;
    }

    /**
     * Records an event and returns its number. Never blocks on I/O, except when a new block of numbers is due and the
     * one asked for in advance has not been written yet.
     *
     * @param untrusted JSON Pointers into the event's params, such as "/data/text", for text that others chose
     */
    public long append(String kind, boolean durable, JsonObject data, List<String> untrusted) {
        JsonArray pointers = new JsonArray();
        if (untrusted != null) {
            untrusted.forEach(pointers::add);
        }
        long seq;
        synchronized (lock) {
            seq = appendLocked(kind, durable, data, pointers);
        }
        drainWarnings();
        onAppend.run();
        return seq;
    }

    /** Holding the lock: a warning for when the lock is let go. */
    private void warnLater(String text) {
        deferred.add(text);
    }

    /** Not holding the lock: gives out the warnings noted under it. */
    private void drainWarnings() {
        List<String> out;
        synchronized (lock) {
            if (deferred.isEmpty()) {
                return;
            }
            out = new ArrayList<>(deferred);
            deferred.clear();
        }
        out.forEach(warn);
    }

    /** Holding the lock. */
    private long appendLocked(String kind, boolean durable, JsonObject data, JsonArray pointers) {
        while (nextSeq >= leaseUpto) {
            // The block asked for in advance is not on disk yet: wait for it rather than use an unreserved number.
            awaitLease(nextSeq + 1);
        }
        long seq = nextSeq++;
        kept.put(seq, new Event(seq, epoch, System.currentTimeMillis(), kind, durable, data, pointers));
        if (durable) {
            durableCount++;
            outboxDirty = true;
            while (durableCount > OUTBOX) {
                evictDurable();
            }
            queueOutboxWrite();
        } else {
            volatileOrder.addLast(seq);
            while (volatileOrder.size() > RING) {
                kept.remove(volatileOrder.removeFirst());
            }
        }
        leaseAhead();
        return seq;
    }

    /**
     * Holding the lock, with the outbox over its size. The oldest durable event that is not a goal_end or a gap goes;
     * only when there is none, the oldest goal_end or gap. Either way it is recorded as lost; a gap that goes is not
     * counted itself, what it reported is carried into the next one.
     */
    private void evictDurable() {
        Event victim = null;
        for (Event event : kept.values()) {
            if (!event.durable()) {
                continue;
            }
            if (!KEPT_LONGEST.contains(event.kind())) {
                victim = event;
                break;
            }
            if (victim == null) {
                victim = event;
            }
        }
        if (victim == null) {
            durableCount = 0;
            return;
        }
        kept.remove(victim.seq());
        durableCount--;
        loss = Loss.merge(loss, lossOf(victim, OUTBOX_FULL));
        outboxDirty = true;
    }

    /**
     * What dropping this event loses, for this reason: the event itself, or for a gap, everything the gap reported,
     * since a gap that is never delivered reports nothing. The reason is the drop's, unless the extent is unknown
     * because an outbox could not be read.
     */
    private static Loss lossOf(Event event, String reason) {
        if ("gap".equals(event.kind()) && event.data() != null) {
            try {
                Loss carried = Loss.fromJson(event.data());
                if (!OUTBOX_UNREADABLE.equals(carried.reason)) {
                    carried.reason = reason;
                }
                return carried;
            } catch (RuntimeException e) {
                // Not a loss record after all: the gap counts as one lost event.
            }
        }
        return Loss.of(event, reason);
    }

    /**
     * Holding the lock. Asks for the next block of numbers once the current one is half used; while reservations fail,
     * at most once every {@value #LEASE_RETRY_MS} ms.
     */
    private void leaseAhead() {
        if (leasePending || nextSeq < leaseUpto - LEASE / 2) {
            return;
        }
        if (leaseFailing && System.nanoTime() - leaseFailedAt < TimeUnit.MILLISECONDS.toNanos(LEASE_RETRY_MS)) {
            return;
        }
        leasePending = true;
        long upto = leaseUpto + LEASE;
        disk.execute(() -> reserve(upto));
    }

    /**
     * Writes a new end of the lease before any number below it is handed out. Runs on the disk thread, or once at start
     * on the constructing thread. A failure is remembered, and logged once until a reservation succeeds again.
     */
    private void reserve(long upto) {
        IOException failure = null;
        try {
            writeAtomically(stateFile, "{\"lease_upto\":" + upto + "}");
        } catch (IOException e) {
            failure = e;
        }
        String note = null;
        synchronized (lock) {
            leasePending = false;
            if (failure == null) {
                leaseUpto = Math.max(leaseUpto, upto);
                if (leaseFailing) {
                    note = "Event numbers are reserved in " + stateFile + " again";
                }
                leaseFailing = false;
                leaseFallbackWarned = false;
            } else {
                if (!leaseFailing) {
                    note = "Could not reserve event numbers in " + stateFile + ": " + failure;
                }
                leaseFailing = true;
                leaseFailedAt = System.nanoTime();
            }
            lock.notifyAll();
        }
        if (note != null) {
            warn.accept(note);
        }
    }

    /**
     * Holding the lock. Waits until every number below {@code needed} is reserved on disk, asking the disk thread for it
     * if no reservation is under way. The lock is let go while waiting, so others may append meanwhile. When the disk
     * refuses, this tries once more after a short pause, and then carries on without a reservation.
     */
    private void awaitLease(long needed) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LEASE_WAIT_MS);
        // Whether this wait has asked again since a reservation failed: it does so once.
        boolean retried = false;
        while (leaseUpto < needed) {
            long now = System.nanoTime();
            long left = deadline - now;
            if (left <= 0) {
                // The disk does not answer in time: carry on rather than freeze the game.
                leaseFallback(needed);
                return;
            }
            long wait = left;
            if (!leasePending) {
                if (leaseFailing && retried) {
                    leaseFallback(needed);
                    return;
                }
                long pause = leaseFailing ? TimeUnit.MILLISECONDS.toNanos(LEASE_PAUSE_MS) - (now - leaseFailedAt) : 0;
                if (pause <= 0) {
                    retried |= leaseFailing;
                    leasePending = true;
                    long upto = Math.max(leaseUpto, needed) + LEASE;
                    disk.execute(() -> reserve(upto));
                    continue;
                }
                wait = Math.min(pause, left);
            }
            try {
                lock.wait(TimeUnit.NANOSECONDS.toMillis(wait) + 1);
            } catch (InterruptedException e) {
                // The caller's interrupt carries a cancel or a takeover: keep it for them.
                Thread.currentThread().interrupt();
                leaseUpto = needed + LEASE;
                return;
            }
        }
    }

    /**
     * Holding the lock: numbering goes on without a reservation. A number may then repeat after a crash, which the
     * server's dedupe, keyed with the epoch, does not mistake for an event it has seen.
     */
    private void leaseFallback(long needed) {
        leaseUpto = needed + LEASE;
        if (!leaseFallbackWarned) {
            leaseFallbackWarned = true;
            warnLater("Event numbers could not be reserved on disk; continuing without a reservation");
        }
    }

    /**
     * The server has handled every event up to and including {@code seq}. Acknowledged events are dropped, and the
     * outbox file follows. A number the log never gave out is ignored for the dropping. The caller keeps an
     * acknowledgement within what its connection has sent.
     */
    public void ack(long seq) {
        synchronized (lock) {
            long upto = Math.min(seq, nextSeq - 1);
            boolean durableGone = false;
            while (!kept.isEmpty() && kept.firstKey() <= upto) {
                Event event = kept.pollFirstEntry().getValue();
                if (event.durable()) {
                    durableCount--;
                    durableGone = true;
                } else {
                    volatileOrder.remove(event.seq());
                }
            }
            if (durableGone) {
                outboxDirty = true;
                queueOutboxWrite();
            }
        }
    }

    /**
     * The ack_seq a server gave in its handshake, which counts as an acknowledgement. May wait for the disk.
     *
     * <p>A server can be ahead of this run: the link state was deleted, or a backup of the game folder restored, so this
     * run started numbering at or below numbers the server has already handled. Then every event this run numbered and
     * never sent, with a number up to ack_seq or after it, is first renumbered, in order, after ack_seq and anything
     * already numbered, so the server still gets it; numbering then carries on from there. The outbox with the new
     * numbers is written before the lease that goes past ack_seq, so a crash in between still starts the next run after
     * them. Kept durable events of earlier runs up to ack_seq are acknowledged, as the server says it handled them, but
     * also recorded as lost (server_ahead): after a rollback an earlier run may have numbered them without ever reaching
     * this server, and a gap then says so. Renumbered events keep their epoch and time.
     */
    public void handshakeAck(long ackSeq) {
        int renumbered = 0;
        int ahead = 0;
        Future<?> written = null;
        synchronized (lock) {
            // The link refuses a handshake ack_seq above 2^52 that this log has not reached itself, which keeps
            // numbering far below 2^53; so does this.
            if (ackSeq >= firstSeq && ackSeq > sentUpTo && ackSeq <= Math.max(MAX_RENUMBER_ACK, nextSeq - 1)) {
                ahead = lossAhead(ackSeq);
                renumbered = renumberAfter(ackSeq);
                if (outboxDirty) {
                    // Directly behind whatever the disk thread has queued, and before any lease asked for from now on.
                    written = disk.submit(this::writeOutbox);
                }
            }
            ack(ackSeq);
        }
        if (written != null) {
            try {
                written.get(LEASE_WAIT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | TimeoutException e) {
                // A failed write is retried on the disk thread; the numbers are leased all the same.
            }
        }
        synchronized (lock) {
            // The renumbering may have moved numbering past the lease: reserve what comes next before it is used.
            if (nextSeq >= leaseUpto) {
                awaitLease(nextSeq + 1);
            }
            leaseAhead();
        }
        drainWarnings();
        if (renumbered > 0 || ahead > 0) {
            warn.accept("The link server has handled event numbers up to " + ackSeq + ", beyond this game's own record;"
                    + " " + renumbered + " events not sent yet were renumbered after it, and " + ahead
                    + " kept from an earlier run at or below it will be reported as possibly lost");
        }
    }

    /**
     * Holding the lock. Every kept durable event of an earlier run with a number up to {@code ackSeq} goes into the loss
     * record as server_ahead, before the acknowledgement drops it. Returns how many there were.
     */
    private int lossAhead(long ackSeq) {
        int count = 0;
        for (Event event : kept.headMap(ackSeq, true).values()) {
            if (event.durable() && !event.epoch().equals(epoch)) {
                loss = Loss.merge(loss, lossOf(event, SERVER_AHEAD));
                count++;
            }
        }
        if (count > 0) {
            outboxDirty = true;
        }
        return count;
    }

    /**
     * Holding the lock. See {@link #handshakeAck}. Moves numbering after {@code ackSeq} even when nothing moves; the
     * caller then has the outbox written and the lease extended. Returns how many events were renumbered.
     */
    private int renumberAfter(long ackSeq) {
        List<Event> moving = new ArrayList<>();
        for (Event event : kept.tailMap(sentUpTo, false).values()) {
            if (event.epoch().equals(epoch)) {
                moving.add(event);
            }
        }
        long start = Math.max(nextSeq, ackSeq + 1);
        for (Event event : moving) {
            kept.remove(event.seq());
        }
        if (moving.stream().anyMatch(event -> !event.durable())) {
            volatileOrder.removeIf(seq -> !kept.containsKey(seq));
        }
        long seq = start;
        for (Event event : moving) {
            kept.put(seq, event.renumbered(seq));
            if (event.durable()) {
                outboxDirty = true;
            } else {
                volatileOrder.addLast(seq);
            }
            seq++;
        }
        nextSeq = seq;
        return moving.size();
    }

    /** A connection is about to send this event. Once it may have reached a server, it is never renumbered. */
    public void markSent(long seq) {
        synchronized (lock) {
            sentUpTo = Math.max(sentUpTo, seq);
        }
    }

    /** The events after {@code seq}, oldest first, at most {@code max}. */
    public List<Event> after(long seq, int max) {
        List<Event> out = new ArrayList<>();
        synchronized (lock) {
            for (Event event : kept.tailMap(seq, false).values()) {
                if (out.size() >= max) {
                    break;
                }
                out.add(event);
            }
        }
        return out;
    }

    /** Whether any event after {@code seq} is still kept. */
    public boolean hasAfter(long seq) {
        synchronized (lock) {
            return kept.higherKey(seq) != null;
        }
    }

    /** The durable events still waiting for an acknowledgement, oldest first. */
    public List<Event> durable() {
        List<Event> out = new ArrayList<>();
        synchronized (lock) {
            for (Event event : kept.values()) {
                if (event.durable()) {
                    out.add(event);
                }
            }
        }
        return out;
    }

    /**
     * Durable events that were dropped unacknowledged, as a gap event appended now, or nothing. Call when a server that
     * speaks the link is ready; the gap gets a fresh number, so it goes out after everything replayed, and the loss is
     * cleared in the same step (the gap itself then waits in the outbox like any durable event).
     */
    public void reportLoss() {
        synchronized (lock) {
            if (loss == null) {
                return;
            }
            appendGapLocked();
        }
        drainWarnings();
        onAppend.run();
    }

    /**
     * A durable event that does not fit in what the server accepts, even clipped, so it was skipped. It counts as lost,
     * and a gap saying so (with any loss not yet reported) is appended at once, for the server listening now.
     */
    public void skippedTooLarge(Event event) {
        synchronized (lock) {
            loss = Loss.merge(loss, lossOf(event, TOO_LARGE));
            appendGapLocked();
        }
        drainWarnings();
        onAppend.run();
    }

    /** Holding the lock, with a loss to report. */
    private void appendGapLocked() {
        // Room for the gap first, so what that pushes out is in this report rather than the next one.
        while (durableCount >= OUTBOX) {
            evictDurable();
        }
        JsonObject data = loss.toJson();
        loss = null;
        outboxDirty = true;
        appendLocked("gap", true, data, new JsonArray());
    }

    /** The highest number given out so far, or 0. */
    public long lastSeq() {
        synchronized (lock) {
            return nextSeq - 1;
        }
    }

    public long nextSeq() {
        synchronized (lock) {
            return nextSeq;
        }
    }

    /** The oldest number still kept, or {@link #nextSeq()} when nothing is. */
    public long oldestSeq() {
        synchronized (lock) {
            return kept.isEmpty() ? nextSeq : kept.firstKey();
        }
    }

    /** Holding the lock. Asks the disk thread to write the outbox once, however many changes come before it runs. */
    private void queueOutboxWrite() {
        if (outboxWriteQueued) {
            return;
        }
        outboxWriteQueued = true;
        disk.execute(this::writeOutbox);
    }

    /**
     * On the disk thread: writes the outbox as it is now, if it changed since the last write. A write that fails (a
     * virus scanner or a sync client holding the file, a full disk) leaves the outbox marked changed and is tried again
     * after {@value #OUTBOX_RETRY_MS} ms, then less and less often, up to every {@value #OUTBOX_RETRY_MAX_MS} ms.
     */
    private void writeOutbox() {
        String text;
        synchronized (lock) {
            outboxWriteQueued = false;
            if (!outboxDirty) {
                return;
            }
            outboxDirty = false;
            JsonObject saved = new JsonObject();
            JsonArray events = new JsonArray();
            for (Event event : kept.values()) {
                if (event.durable()) {
                    events.add(event.toParams());
                }
            }
            saved.add("events", events);
            if (loss != null) {
                saved.add("lost", loss.toJson());
            }
            text = saved.toString();
        }
        IOException failure = null;
        try {
            writeAtomically(outboxFile, text);
        } catch (IOException e) {
            failure = e;
        }
        String note = null;
        synchronized (lock) {
            if (failure == null) {
                if (outboxFailures > 0) {
                    note = "Wrote " + outboxFile + " again, after " + outboxFailures + " failed attempts";
                }
                outboxFailures = 0;
            } else {
                outboxFailures++;
                // What failed to land is still to be written, along with anything that changed meanwhile.
                outboxDirty = true;
                long delay = Math.min(OUTBOX_RETRY_MAX_MS, OUTBOX_RETRY_MS << Math.min(outboxFailures - 1, 10));
                if (!outboxRetryScheduled) {
                    outboxRetryScheduled = true;
                    CompletableFuture.delayedExecutor(delay, TimeUnit.MILLISECONDS, disk).execute(() -> {
                        synchronized (lock) {
                            outboxRetryScheduled = false;
                        }
                        writeOutbox();
                    });
                }
                long now = System.nanoTime();
                if (outboxFailures == 1 || now - outboxWarnedAt >= TimeUnit.MILLISECONDS.toNanos(OUTBOX_WARN_MS)) {
                    outboxWarnedAt = now;
                    note = "Could not write " + outboxFile + " (attempt " + outboxFailures + "), trying again in "
                            + delay / 1000.0 + " s: " + failure;
                }
            }
        }
        if (note != null) {
            warn.accept(note);
        }
    }

    /**
     * For a clean shutdown: waits for the writes already queued, then writes the outbox once more if it still has
     * changes that are not on disk (a write that failed and waits for its retry, say). Waits two seconds at most.
     */
    public void flush() {
        try {
            disk.submit(() -> {
                boolean dirty;
                synchronized (lock) {
                    dirty = outboxDirty;
                }
                if (dirty) {
                    writeOutbox();
                }
            }).get(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            // Shutting down anyway; the outbox written last is what the next run finds.
        }
    }

    static void writeAtomically(Path file, String text) throws IOException {
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        // Bytes, not Files.writeString: that refuses a string with an unpaired surrogate, and one such string in one
        // event would then keep every later change off the disk.
        Files.write(temp, wellFormed(text).getBytes(StandardCharsets.UTF_8));
        // Without ATOMIC_MOVE, Windows deletes the old file first, and a crash in between would leave neither.
        Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * The text with every unpaired UTF-16 surrogate replaced by U+FFFD, so that it can be encoded as UTF-8; the same
     * string when it has none. Both take three bytes in UTF-8, so a size counted before still holds.
     */
    static String wellFormed(String text) {
        int n = text.length();
        int i = 0;
        while (i < n) {
            char c = text.charAt(i);
            if (!Character.isSurrogate(c)) {
                i++;
            } else if (Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(text.charAt(i + 1))) {
                i += 2;
            } else {
                break;
            }
        }
        if (i == n) {
            return text;
        }
        StringBuilder out = new StringBuilder(n);
        out.append(text, 0, i);
        while (i < n) {
            char c = text.charAt(i);
            if (!Character.isSurrogate(c)) {
                out.append(c);
                i++;
            } else if (Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(text.charAt(i + 1))) {
                out.append(c).append(text.charAt(i + 1));
                i += 2;
            } else {
                out.append('�');
                i++;
            }
        }
        return out.toString();
    }

    /**
     * Durable events dropped without an acknowledgement, as the data of a gap event: {from_seq, to_seq, count, kinds,
     * reason}. from_seq and to_seq span the dropped numbers, inclusive, and the span may hold events that were kept.
     * Null means unknown: an outbox that could not be read gives only to_seq, the number before this run's first.
     * reason: outbox_full, outbox_unreadable, too_large or server_ahead. A gap that is dropped counts with what it
     * reported, not as one lost event.
     */
    private static final class Loss {
        Long from;
        long to;
        Long count;
        /** By kind, or null when unknown. */
        TreeMap<String, Long> kinds;
        String reason;

        static Loss of(Event event, String reason) {
            Loss out = new Loss();
            out.from = event.seq();
            out.to = event.seq();
            out.count = 1L;
            out.kinds = new TreeMap<>(Map.of(event.kind(), 1L));
            out.reason = reason;
            return out;
        }

        static Loss unknownUpTo(long to) {
            Loss out = new Loss();
            out.to = Math.max(0, to);
            out.reason = OUTBOX_UNREADABLE;
            return out;
        }

        /**
         * Two losses before a report, as one: the span of both and the counts added up. The reason is the later one's,
         * except that an unreadable outbox stays the reason, since it is why the extent is unknown.
         */
        static Loss merge(Loss earlier, Loss later) {
            if (earlier == null) {
                return later;
            }
            if (later == null) {
                return earlier;
            }
            Loss out = new Loss();
            out.from = earlier.from == null || later.from == null ? null : Math.min(earlier.from, later.from);
            out.to = Math.max(earlier.to, later.to);
            out.count = earlier.count == null || later.count == null ? null : earlier.count + later.count;
            if (earlier.kinds != null && later.kinds != null) {
                out.kinds = new TreeMap<>(earlier.kinds);
                later.kinds.forEach((kind, n) -> out.kinds.merge(kind, n, Long::sum));
            }
            out.reason = OUTBOX_UNREADABLE.equals(earlier.reason) || OUTBOX_UNREADABLE.equals(later.reason)
                    ? OUTBOX_UNREADABLE : later.reason;
            return out;
        }

        JsonObject toJson() {
            JsonObject out = new JsonObject();
            out.add("from_seq", from == null ? JsonNull.INSTANCE : new JsonPrimitive(from));
            out.addProperty("to_seq", to);
            out.add("count", count == null ? JsonNull.INSTANCE : new JsonPrimitive(count));
            if (kinds == null) {
                out.add("kinds", JsonNull.INSTANCE);
            } else {
                JsonObject byKind = new JsonObject();
                kinds.forEach(byKind::addProperty);
                out.add("kinds", byKind);
            }
            out.addProperty("reason", reason);
            return out;
        }

        static Loss fromJson(JsonObject saved) {
            Loss out = new Loss();
            out.from = saved.get("from_seq").isJsonNull() ? null : saved.get("from_seq").getAsLong();
            out.to = saved.get("to_seq").getAsLong();
            out.count = saved.get("count").isJsonNull() ? null : saved.get("count").getAsLong();
            if (saved.get("kinds") instanceof JsonObject byKind) {
                out.kinds = new TreeMap<>();
                byKind.entrySet().forEach(entry -> out.kinds.put(entry.getKey(), entry.getValue().getAsLong()));
            }
            out.reason = saved.get("reason").getAsString();
            return out;
        }
    }
}
