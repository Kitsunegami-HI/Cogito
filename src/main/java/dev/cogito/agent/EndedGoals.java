package dev.cogito.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.cogito.CogitoMod;
import dev.cogito.Config;
import dev.cogito.bot.J;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * How each goal of the last week ended, across worlds, so a result can still be found after the fact: get_goal,
 * set_goal's answer for a ref it has already seen, cancel on a goal that is over, and the summary a link server
 * reconciles against when it connects. Kept in {@code <game>/cogito/ended_goals.json}, written whenever a goal ends.
 *
 * <p>A goal with a ref is kept for the whole week, which is what ref dedupe and a server's reconciling rely on, up to
 * {@link #KEEP_WITH_REF} of them. Goals without one (the person's, and a local MCP client's given none) can only be asked
 * about by id, and the newest {@link #KEEP_WITHOUT_REF} of those are kept. A file that cannot be read is never written
 * over: after a read error it is read again later, and one that cannot be parsed, in whole or in part, is first kept
 * beside it as {@code ended_goals.json.unreadable}.
 *
 * <p>A write that fails (the file held by another program, or the writing thread interrupted by the person's takeover
 * key) is not left to the next goal's end, which may never come: it is tried again every few seconds on a thread of its
 * own, and once more as the game closes ({@link #flush}), since goals.json has already let go of those goals.
 */
final class EndedGoals {
    static final long KEEP_MILLIS = 7L * 24 * 3600 * 1000;
    /** Rows with a ref, kept for the week; past this many, the oldest go first. */
    static final int KEEP_WITH_REF = 2000;
    /** Rows without a ref, kept for the week; past this many, the oldest go first. Counted apart, so they never push out a ref. */
    static final int KEEP_WITHOUT_REF = 300;
    private static final String FILE = "ended_goals.json";
    private static final String ASIDE = FILE + ".unreadable";
    /** After a read error, how long until the file is read again. */
    private static final long RETRY_MILLIS = 5000;

    record Ended(String id, String ref, String text, String source, String horizon, String status, String by, String result,
                 double spentUsd, int stepsDone, int replans, long createdAt, long endedAt, String world, JsonArray amendments) {
        /** As goal_end carries it. world is the key, or absent. */
        JsonObject toJson() {
            JsonObject out = J.obj("id", id, "ref", ref, "text", text, "source", source, "state", "ended", "status", status,
                    "by", by, "result", result, "spent_usd", Math.round(spentUsd * 10000) / 10000.0, "steps_done", stepsDone,
                    "replans", replans, "created_at", Instant.ofEpochMilli(createdAt).toString(),
                    "ended_at", Instant.ofEpochMilli(endedAt).toString());
            J.put(out, "world", world);
            return out;
        }

        /** As get_goal and cancel describe it: the fields of a goal that has not ended, where they apply, and how it ended. */
        JsonObject toRecord() {
            JsonObject out = new JsonObject();
            out.addProperty("id", id);
            out.add("ref", ref == null ? JsonNull.INSTANCE : new JsonPrimitive(ref));
            out.addProperty("text", text);
            out.addProperty("horizon", horizon);
            out.addProperty("source", source);
            out.addProperty("state", "ended");
            out.addProperty("status", status);
            out.addProperty("by", by);
            out.addProperty("result", result);
            out.add("world", Goal.worldJson(world));
            out.add("amendments", amendments.deepCopy());
            out.addProperty("spent_usd", Math.round(spentUsd * 10000) / 10000.0);
            out.addProperty("steps_done", stepsDone);
            out.addProperty("replans", replans);
            out.addProperty("created_at", Instant.ofEpochMilli(createdAt).toString());
            out.addProperty("ended_at", Instant.ofEpochMilli(endedAt).toString());
            return out;
        }

        /**
         * One row of summary.ended. Long text and result are clipped, and the row says so; get_goal has them whole. source
         * tells a server whose words text is: those of a local MCP client are a third party's.
         */
        JsonObject summaryRow() {
            boolean clipped = Goal.chars(text) > Goal.SUMMARY_CHARS || Goal.chars(result) > Goal.SUMMARY_CHARS;
            JsonObject out = J.obj("id", id, "ref", ref, "text", Goal.clip(text, Goal.SUMMARY_CHARS), "source", source,
                    "status", status, "by", by, "result", Goal.clip(result, Goal.SUMMARY_CHARS),
                    "ended_at", Instant.ofEpochMilli(endedAt).toString());
            if (clipped) {
                out.addProperty("clipped", true);
            }
            return out;
        }

        /** As saved: times as numbers, to read back exactly. */
        JsonObject toSaved() {
            JsonObject out = toJson();
            out.addProperty("created_ms", createdAt);
            out.addProperty("ended_ms", endedAt);
            out.addProperty("horizon", horizon);
            if (!amendments.isEmpty()) {
                out.add("amendments", amendments);
            }
            return out;
        }

        static Ended fromSaved(JsonObject json) {
            return new Ended(J.str(json, "id"), J.str(json, "ref", null), J.str(json, "text", ""), Goal.source(J.str(json, "source", null)),
                    J.str(json, "horizon", "short"), J.str(json, "status", ""), J.str(json, "by", ""), J.str(json, "result", ""),
                    J.number(json, "spent_usd", 0), J.integer(json, "steps_done", 0), J.integer(json, "replans", 0),
                    (long) J.number(json, "created_ms", 0), (long) J.number(json, "ended_ms", 0), J.str(json, "world", null),
                    json.get("amendments") instanceof JsonArray saved ? saved : new JsonArray());
        }
    }

    /** One goal to record: how it ended, by whom, and in which world (a key, or null). */
    record Ending(Goal goal, String status, String by, String result, double spentUsd, String world) {}

    /** Every row known, oldest first: the file's, once read, and each one recorded since. Guarded by the class lock. */
    private static final List<Ended> ended = new ArrayList<>();
    /** The file's rows are in the list, or there was no file. Until then nothing is written over it. */
    private static boolean read;
    /** Why the file must be kept aside before the next write, as it could not be parsed in whole or in part; or null. */
    private static String setAside;
    private static long retryAt;
    private static boolean warnedUnread;
    /** Rows in memory that the file does not have yet: a write failed or was put off. Guarded by the class lock. */
    private static boolean dirty;
    private static boolean retryScheduled;
    private static ScheduledExecutorService retrier;

    private EndedGoals() {}

    private static Path file() {
        return Config.home().resolve(FILE);
    }

    /** Holding the class lock. The rows known, after reading the file if that has not worked yet. */
    private static List<Ended> all() {
        if (!read && System.currentTimeMillis() >= retryAt) {
            load();
        }
        return ended;
    }

    /**
     * Holding the class lock. Reads the file into the list, ahead of anything recorded before the read worked. A row that
     * cannot be read is skipped on its own; a file that cannot be parsed counts as no rows. Either way the file is kept
     * aside before it is written again. A read error leaves the file unread, to be tried again a little later.
     */
    private static void load() {
        Path file = file();
        byte[] bytes;
        try {
            if (!Files.exists(file)) {
                read = true;
                return;
            }
            bytes = Files.readAllBytes(file);
        } catch (IOException e) {
            // Most likely held for a moment by another program, such as a backup or a sync tool.
            retryAt = System.currentTimeMillis() + RETRY_MILLIS;
            if (!warnedUnread) {
                warnedUnread = true;
                CogitoMod.LOG.warn("Could not read {} ({}); it is read again later and not written over meanwhile", file, e.toString());
            }
            return;
        }
        String problem = null;
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            text = new String(bytes, StandardCharsets.UTF_8);
            problem = "it is not valid UTF-8";
        }
        List<Ended> rows = new ArrayList<>();
        int skipped = 0;
        try {
            JsonElement root = JsonParser.parseString(text);
            if (root.isJsonArray()) {
                for (JsonElement element : root.getAsJsonArray()) {
                    try {
                        rows.add(Ended.fromSaved(element.getAsJsonObject()));
                    } catch (RuntimeException e) {
                        skipped++;
                    }
                }
            } else if (!root.isJsonNull()) {
                problem = "it is not a list";
            }
        } catch (RuntimeException e) {
            problem = "it is not JSON (" + e.getMessage() + ")";
        }
        if (problem == null && skipped > 0) {
            problem = skipped + " of its rows could not be read";
        }
        if (problem != null) {
            setAside = problem;
            CogitoMod.LOG.warn("{} could not be read in full: {}. Kept {} of its rows; the file is kept as {} before it is written again",
                    file, problem, rows.size(), ASIDE);
        }
        boolean pending = !ended.isEmpty();
        rows.addAll(ended);
        ended.clear();
        ended.addAll(rows);
        read = true;
        warnedUnread = false;
        if (pending) {
            // Goals that ended while the file could not be read are only in memory: write them now, not at the next end,
            // which may never come before the game closes.
            save(ended);
        }
    }

    /** Records how a goal ended and returns the record. Writes the file; any thread. */
    static Ended record(Goal goal, String status, String by, String result, double spentUsd, String world) {
        return record(List.of(new Ending(goal, status, by, result, spentUsd, world))).get(0);
    }

    /** Records several ends with one write of the file, in order, and returns their records. Any thread. */
    static synchronized List<Ended> record(List<Ending> endings) {
        if (endings.isEmpty()) {
            return List.of();
        }
        long now = System.currentTimeMillis();
        List<Ended> added = new ArrayList<>();
        for (Ending ending : endings) {
            Goal goal = ending.goal();
            added.add(new Ended(goal.id, goal.ref, goal.text, goal.source, goal.horizon(), ending.status(), ending.by(),
                    ending.result(), ending.spentUsd(), goal.stepsDone, goal.replans, goal.createdAt, now, ending.world(),
                    goal.amendmentsJson()));
        }
        List<Ended> list = all();
        list.addAll(added);
        prune(list, now);
        save(list);
        return added;
    }

    /** The week's rows, within both bounds, dropping the oldest of each kind first. */
    private static void prune(List<Ended> list, long now) {
        long oldest = now - KEEP_MILLIS;
        list.removeIf(e -> e.endedAt() < oldest);
        int withRef = 0;
        int without = 0;
        for (Ended e : list) {
            if (e.ref() != null) {
                withRef++;
            } else {
                without++;
            }
        }
        for (Iterator<Ended> it = list.iterator(); it.hasNext() && (withRef > KEEP_WITH_REF || without > KEEP_WITHOUT_REF); ) {
            Ended e = it.next();
            if (e.ref() != null && withRef > KEEP_WITH_REF) {
                it.remove();
                withRef--;
            } else if (e.ref() == null && without > KEEP_WITHOUT_REF) {
                it.remove();
                without--;
            }
        }
    }

    /** Holding the class lock. Writes the list, unless the file is there and could not be read yet. */
    private static void save(List<Ended> list) {
        Path file = file();
        if (!read) {
            // Written now, it would hold this session's rows alone and the week's would be gone; they stay in memory meanwhile.
            CogitoMod.LOG.warn("{} is not written while it cannot be read; the goals ended since are kept in memory", file);
            dirty = true;
            scheduleRetry();
            return;
        }
        JsonArray out = new JsonArray();
        list.forEach(e -> out.add(e.toSaved()));
        try {
            if (setAside != null) {
                if (Files.exists(file)) {
                    Path aside = file.resolveSibling(ASIDE);
                    if (Files.exists(aside)) {
                        aside = file.resolveSibling(ASIDE + "-" + System.currentTimeMillis());
                    }
                    Files.move(file, aside, StandardCopyOption.ATOMIC_MOVE);
                    CogitoMod.LOG.warn("{} is kept as {} ({})", file, aside.getFileName(), setAside);
                }
                setAside = null;
            }
            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling(FILE + ".tmp");
            // Encoded with replacement: half of a surrogate pair in one goal's text must not stop every later write.
            Files.write(temp, out.toString().getBytes(StandardCharsets.UTF_8));
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            if (dirty) {
                CogitoMod.LOG.info("{} is written again", file);
            }
            dirty = false;
        } catch (IOException e) {
            // A file that could not be kept aside is not written over: the retry tries both again.
            CogitoMod.LOG.warn("Could not write {}: {}; trying again shortly", file, e.toString());
            dirty = true;
            scheduleRetry();
        }
    }

    /** Holding the class lock. One retry at a time, on a daemon thread that no takeover key interrupts. */
    private static void scheduleRetry() {
        if (retryScheduled) {
            return;
        }
        if (retrier == null) {
            retrier = Executors.newSingleThreadScheduledExecutor(run -> {
                Thread thread = new Thread(run, "Cogito-EndedGoals");
                thread.setDaemon(true);
                return thread;
            });
        }
        retryScheduled = true;
        retrier.schedule(EndedGoals::flush, RETRY_MILLIS + 100, TimeUnit.MILLISECONDS);
    }

    /**
     * Writes the rows the file does not have yet, if any: reading the file first when that has not worked, as a write
     * must not lose the week's rows. Tried again later while it fails. Any thread; also called as the game closes.
     */
    static synchronized void flush() {
        retryScheduled = false;
        if (!dirty) {
            return;
        }
        if (!read) {
            retryAt = 0;
            load(); // writes what is pending once the file has been read
        } else {
            save(ended);
        }
        if (dirty) {
            scheduleRetry();
        }
    }

    /** The newest record with this id, or null. */
    static synchronized Ended byId(String id) {
        List<Ended> list = all();
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).id().equals(id)) {
                return list.get(i);
            }
        }
        return null;
    }

    /** The newest record with this ref within the week, or null. */
    static synchronized Ended byRef(String ref) {
        List<Ended> list = all();
        long oldest = System.currentTimeMillis() - KEEP_MILLIS;
        for (int i = list.size() - 1; i >= 0; i--) {
            Ended e = list.get(i);
            if (ref.equals(e.ref()) && e.endedAt() >= oldest) {
                return e;
            }
        }
        return null;
    }

    /** The week's goals that had a ref, newest first, at most {@code max}: what a link server reconciles against. */
    static synchronized JsonArray summary(int max) {
        List<Ended> list = all();
        long oldest = System.currentTimeMillis() - KEEP_MILLIS;
        JsonArray out = new JsonArray();
        for (int i = list.size() - 1; i >= 0 && out.size() < max; i--) {
            Ended e = list.get(i);
            if (e.ref() != null && e.endedAt() >= oldest) {
                out.add(e.summaryRow());
            }
        }
        return out;
    }
}
