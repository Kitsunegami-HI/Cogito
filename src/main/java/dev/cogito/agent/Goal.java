package dev.cogito.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.cogito.bot.J;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One thing the agent was asked to do, with what must survive being set aside or a restart of the game.
 * A long-term goal differs in three ways: short goals go ahead of it at step boundaries, only failures in a row
 * count against it, and it has its own spending limit.
 */
final class Goal {
    private static final int MAX_HISTORY = 6000;
    /** How many amendments a goal takes. Past that, a new goal says it better than one more note would. */
    static final int MAX_AMENDMENTS = 10;
    /** How long text and result may be in a summary row; get_goal has the whole record. */
    static final int SUMMARY_CHARS = 300;
    private static final AtomicInteger COUNTER = new AtomicInteger();

    /** Something added to what the goal asks after it was given, by whom. Kept apart from the history, which is trimmed. */
    record Amendment(String text, long at, String by) {
        JsonObject toJson() {
            return J.obj("text", text, "at", Instant.ofEpochMilli(at).toString(), "by", by);
        }
    }

    final String id;
    final String text;
    /** person, link or mcp. */
    final String source;
    final boolean longTerm;
    /** Steps supplied by the external AI, which skip the planner. */
    final Plan givenPlan;
    final String executor;

    private final StringBuilder history = new StringBuilder();
    private final List<Amendment> amendments = new ArrayList<>();
    /** Next step of a given plan. The planner's own plans are rewritten on resume, since the world moved on. */
    volatile int nextStep;
    volatile int replans;
    volatile double spentUsd;
    /** Finished or cancelled: not to run again. */
    volatile boolean ended;
    volatile boolean cancelled;
    /**
     * Its end is in EndedGoals. Until then a goal that has ended is still saved, so a crash in between cannot lose it
     * without a record; from then on it is neither saved nor found as a goal that has not ended. Not saved.
     */
    volatile boolean recorded;
    /** Left behind in another world's file: this session no longer owns it. */
    volatile boolean detached;
    /** With detached: the world it was running in. Not saved. */
    volatile String leftWorld;
    /**
     * It has had a plan, or a step of its own plan has begun. goal_start's resumed and achieved versus done follow it, so
     * a goal that waited, was set aside or was restarted before doing anything still starts fresh. Saved.
     */
    volatile boolean started;
    /** Picked up again after an interrupt nobody explained, since the last step ended. Not saved: a restart starts over. */
    int unexplainedStops;
    /** The caller's own name for this goal, echoed in every report about it, so a reply can find its way back; or null. */
    volatile String ref;
    volatile long createdAt = System.currentTimeMillis();
    /** Steps that ended done, across every plan this goal has had. */
    volatile int stepsDone;
    /**
     * How it ended and by whom, set when the end is decided: with cancelled, whether it was cancelled or replaced; or by
     * the agent thread's finish. Not saved: by then the end is recorded, or about to be.
     */
    volatile String endStatus;
    volatile String endedBy;

    Goal(String text, String source, boolean longTerm, Plan givenPlan, String executor) {
        this("g" + Long.toString(System.currentTimeMillis(), 36) + COUNTER.incrementAndGet(), text, source, longTerm, givenPlan, executor);
    }

    private Goal(String id, String text, String source, boolean longTerm, Plan givenPlan, String executor) {
        this.id = id;
        this.text = text;
        this.source = source;
        this.longTerm = longTerm;
        this.givenPlan = givenPlan;
        this.executor = executor;
    }

    /** person, link or mcp. Files from before the link called a local MCP client's goals "external", or gave no source. */
    static String source(String saved) {
        return "person".equals(saved) || "link".equals(saved) ? saved : "mcp";
    }

    synchronized void note(String line) {
        history.append(line).append('\n');
        if (history.length() > MAX_HISTORY) {
            int cut = history.indexOf("\n", history.length() - MAX_HISTORY);
            history.delete(0, cut < 0 ? history.length() - MAX_HISTORY : cut + 1);
        }
    }

    synchronized String history() {
        return history.toString();
    }

    /** Adds an amendment; false when the goal already has as many as it takes. */
    synchronized boolean amend(String text, String by) {
        if (amendments.size() >= MAX_AMENDMENTS) {
            return false;
        }
        amendments.add(new Amendment(text, System.currentTimeMillis(), by));
        return true;
    }

    synchronized int amendmentCount() {
        return amendments.size();
    }

    synchronized JsonArray amendmentsJson() {
        JsonArray out = new JsonArray();
        amendments.forEach(amendment -> out.add(amendment.toJson()));
        return out;
    }

    /** The amendments as the planner and the executor read them, right after the goal; empty when there are none. */
    synchronized String amendmentsText() {
        if (amendments.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder("\nAdded to the goal later, oldest first; where one disagrees with the goal or with an earlier one, the later one counts:");
        for (Amendment amendment : amendments) {
            out.append("\n- ").append(amendment.text());
        }
        return out.toString();
    }

    String textWithAmendments() {
        return text + amendmentsText();
    }

    String horizon() {
        return longTerm ? "long" : "short";
    }

    /** A copy with everything that is saved and nothing that is not, for a goal no longer run from here. */
    Goal copy() {
        return fromJson(toJson());
    }

    synchronized JsonObject toJson() {
        JsonObject out = J.obj("id", id, "text", text, "source", source, "horizon", horizon(),
                "next_step", nextStep, "replans", replans, "spent_usd", spentUsd, "history", history.toString(),
                "created_ms", createdAt, "steps_done", stepsDone, "started", started);
        J.put(out, "ref", ref);
        if (executor != null) {
            out.addProperty("executor", executor);
        }
        if (givenPlan != null) {
            out.add("steps", stepsJson(givenPlan));
        }
        if (!amendments.isEmpty()) {
            out.add("amendments", amendmentsJson());
        }
        return out;
    }

    static Goal fromJson(JsonObject json) {
        Plan plan = json.has("steps") ? new Plan("plan from the external AI", stepsFromJson(json.getAsJsonArray("steps"))) : null;
        Goal goal = new Goal(J.str(json, "id"), J.str(json, "text"), source(J.str(json, "source", null)),
                "long".equals(J.str(json, "horizon", "short")), plan, J.str(json, "executor", null));
        goal.nextStep = J.integer(json, "next_step", 0);
        goal.replans = J.integer(json, "replans", 0);
        goal.spentUsd = J.number(json, "spent_usd", 0);
        goal.history.append(J.str(json, "history", ""));
        goal.ref = J.str(json, "ref", null);
        goal.createdAt = (long) J.number(json, "created_ms", System.currentTimeMillis());
        goal.stepsDone = J.integer(json, "steps_done", 0);
        // Saved before the flag existed: anything it did or noted about its steps means it had begun.
        goal.started = json.has("started") ? J.bool(json, "started", false)
                : goal.stepsDone > 0 || goal.nextStep > 0 || goal.replans > 0 || goal.history.indexOf("Step \"") >= 0;
        if (json.get("amendments") instanceof JsonArray saved) {
            for (JsonElement element : saved) {
                if (element instanceof JsonObject row && goal.amendments.size() < MAX_AMENDMENTS) {
                    goal.amendments.add(new Amendment(J.str(row, "text", ""), time(J.str(row, "at", null)), J.str(row, "by", "")));
                }
            }
        }
        return goal;
    }

    private static long time(String iso) {
        try {
            return iso == null ? System.currentTimeMillis() : Instant.parse(iso).toEpochMilli();
        } catch (DateTimeParseException e) {
            return System.currentTimeMillis();
        }
    }

    /** A world as goal rows show it, from its key: {key, kind}, or null for none. */
    static JsonElement worldJson(String key) {
        return key == null ? JsonNull.INSTANCE : J.obj("key", key, "kind", key.startsWith("sp-") ? "singleplayer" : "multiplayer");
    }

    /** Characters as the spec and JSON Schema's maxLength count them: code points, so an emoji counts once. */
    static int chars(String text) {
        return text.codePointCount(0, text.length());
    }

    /** At most max characters (code points), ending in an ellipsis when cut, never between the two halves of a surrogate pair. */
    static String clip(String text, int max) {
        if (text == null || chars(text) <= max) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, Math.max(0, max - 1))) + "…";
    }

    static JsonArray stepsJson(Plan plan) {
        JsonArray steps = new JsonArray();
        for (Plan.Step step : plan.steps()) {
            JsonArray conditions = new JsonArray();
            step.doneWhen().forEach(conditions::add);
            JsonObject row = new JsonObject();
            row.addProperty("instruction", step.instruction());
            row.add("done_when", conditions);
            if (!step.run().isEmpty()) {
                JsonArray run = new JsonArray();
                step.run().forEach(run::add);
                row.add("run", run);
            }
            steps.add(row);
        }
        return steps;
    }

    static List<Plan.Step> stepsFromJson(JsonArray array) {
        List<Plan.Step> steps = new ArrayList<>();
        for (JsonElement element : array) {
            JsonObject step = element.getAsJsonObject();
            List<String> conditions = new ArrayList<>();
            if (step.has("done_when") && step.get("done_when").isJsonArray()) {
                step.getAsJsonArray("done_when").forEach(c -> conditions.add(c.getAsString()));
            }
            List<JsonObject> run = new ArrayList<>();
            if (step.has("run") && step.get("run").isJsonArray()) {
                for (JsonElement call : step.getAsJsonArray("run")) {
                    if (call.isJsonObject()) {
                        run.add(call.getAsJsonObject());
                    }
                }
            }
            steps.add(new Plan.Step(J.str(step, "instruction"), conditions, run));
        }
        return steps;
    }
}
