package dev.cogito.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.cogito.CogitoMod;
import dev.cogito.Config;
import dev.cogito.api.AgentEvents;
import dev.cogito.bot.Api;
import dev.cogito.bot.ApiError;
import dev.cogito.bot.Bot;
import dev.cogito.bot.J;
import dev.cogito.bot.ModText;
import dev.cogito.control.Control;
import dev.cogito.llm.Llm;
import dev.cogito.llm.LlmException;
import dev.cogito.ui.LlmSettingsScreen;
import dev.cogito.memory.MemoryStore;
import dev.cogito.usage.UsageRegistry;
import dev.cogito.vision.FrameGrabber;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Runs goals one at a time: plan, run each step, verify, replan on failure. Goals are kept per world, so they
 * outlast a restart, and a goal can be set aside for a more urgent one and picked up again afterwards. The goals of the
 * other worlds wait in their files and in an index read at startup, so any of them can be found, cancelled or amended
 * from anywhere; goals given while no world is loaded have a file of their own until the next world entered takes them.
 * Personality and long-term relationships are not here; an external AI, or the person, supplies goals.
 *
 * <p>This object's lock guards the queue, the current goal and the index, and every goals file is written under it.
 * Events go out after it is released, since listeners run on the emitting thread and the render thread takes this lock
 * every frame. Nothing waits for the client thread while holding it.
 */
public final class AgentLoop {
    private static final String GOALS_FILE = "goals.json";
    /** In {@code <game>/cogito}: goals given while no world was loaded, until a world takes them. */
    private static final String NO_WORLD_FILE = "goals_no_world.json";
    private static final String NOTHING_DONE = "its done_when was already true before it ran, so nothing was done";
    private static final String BACK_AGAIN = "The game was restarted or the world was re-entered here; check the state before assuming earlier steps still hold.";
    private static final AgentLoop INSTANCE = new AgentLoop();

    /** Waiting goals of the loaded world, or of none while no world is loaded, in the order they will run. */
    private final List<Goal> queue = new ArrayList<>();
    /**
     * Goals that have not ended and wait in another world's goals.json, by world key, in that file's order: they run when
     * the game is back in that world. Copies, owned by this map alone; each list is what its file holds.
     */
    private final Map<String, List<Goal>> parked = new LinkedHashMap<>();
    private volatile Goal current;
    /** The world whose goals are loaded; only the client thread changes it. */
    private volatile String world;
    private volatile Plan plan;
    private volatile int stepIndex;
    private volatile String phase = "idle";
    private volatile String lastAction = "";
    private volatile String lastResult = "";
    private volatile double goalCostStart;
    private volatile Thread worker;
    /** Set when the person takes over: the running step stops and is retried when control comes back. */
    private volatile boolean pausedByPerson;
    /** The running goal should stop now, whether it was dropped or only set aside. */
    private volatile boolean stopRequested;
    /** The saved goals are read. Guarded by this lock. */
    private boolean loaded;

    private AgentLoop() {}

    /** The game is closing: whatever record of ended goals could not be written yet gets one more try. */
    public static void onGameExit() {
        EndedGoals.flush();
    }

    public static AgentLoop get() {
        return INSTANCE;
    }

    public void start() {
        if (worker != null) {
            return;
        }
        synchronized (this) {
            ensureLoaded();
        }
        Thread thread = new Thread(this::runForever, "Cogito-Agent");
        thread.setDaemon(true);
        worker = thread;
        thread.start();
    }

    /**
     * Holding the lock. Reads the saved goals the first time anything needs them, which is normally start(): the MCP
     * server is listening a moment before that, and a goal set then must not be overwritten by the read.
     */
    private void ensureLoaded() {
        if (!loaded) {
            loaded = true;
            loadSaved();
        }
    }

    /**
     * A refusal from set_goal, amend_goal or cancel, with fields for programs beside the words, such as the goal it is
     * about. ExternalTools answers it with isError, as it does an ApiError.
     */
    static final class Refusal extends RuntimeException {
        final String kind;
        final String hint;
        final JsonObject detail;

        Refusal(String kind, String message, String hint, JsonObject detail) {
            super(message, null, false, false);
            this.kind = kind;
            this.hint = hint;
            this.detail = detail;
        }
    }

    /** What a lookup by id or ref found: a goal that has not ended (waiting in parkedIn's file, or loaded), or how one ended. */
    private record Found(Goal goal, String parkedIn, EndedGoals.Ended ended) {}

    // ---- inputs ----

    /**
     * Places a goal and returns set_goal's answer. mode: replace ends every other goal the caller may end (see endAll),
     * queue waits its turn, interrupt runs now and resumes what it set aside afterwards.
     *
     * <p>A ref names one goal in this instance. Given again with the same text, nothing new is set: the answer points at
     * that goal, whether it runs, waits in any world, or ended this week, so a retry over a dropped connection cannot start
     * the same work twice. With other text it is refused, as most likely the same ref was used for two things.
     * setupProblem, when not null, refuses a goal that would be new, never the answer to a retry.
     *
     * <p>Reports about goals this ends go out after the lock is released, as do all of this class's events: listeners
     * run on the emitting thread, and the render thread takes this lock every frame.
     */
    JsonObject setGoal(Goal goal, String mode, Caller caller, String setupProblem) {
        List<Runnable> after = new ArrayList<>();
        JsonObject answer;
        synchronized (this) {
            ensureLoaded();
            if (goal.ref != null) {
                JsonObject same = sameRef(goal);
                if (same != null) {
                    return same;
                }
            }
            if (setupProblem != null) {
                // Without a model the goal would wait for F8 and only then fail: say so now.
                throw new ApiError("setup_problem", setupProblem, "the person sets a provider and a model with F9");
            }
            switch (mode) {
                case "queue" -> queue.add(goal);
                case "interrupt" -> interrupt(goal, caller, after);
                case "replace" -> {
                    Goal person = caller == Caller.LINK ? personGoalHere() : null;
                    if (person != null) {
                        throw new Refusal("person_goal", "a goal the person set is running or waiting in this world, and only they may replace it",
                                "use mode queue", J.obj("goal_id", person.id));
                    }
                    endAll(caller, "replaced", after);
                    queue.add(goal);
                }
                default -> throw new ApiError("bad_argument", "mode must be replace, queue or interrupt");
            }
            shortGoalsFirst();
            saveGoals();
            notifyAll();
            GameEvents.add("goal", "New " + goal.horizon() + " goal from " + goal.source + " (" + mode + "): " + goal.text);
            answer = placedAnswer(goal, null, false);
        }
        after.forEach(Runnable::run);
        return answer;
    }

    /** Holding the lock. set_goal's answer for the goal already known by this goal's ref, or null if there is none. */
    private JsonObject sameRef(Goal goal) {
        Found found = find(null, goal.ref);
        if (found == null) {
            return null;
        }
        String id = found.ended() != null ? found.ended().id() : found.goal().id;
        String text = found.ended() != null ? found.ended().text() : found.goal().text;
        if (!text.trim().equals(goal.text.trim())) {
            String state = found.ended() != null ? "ended" : stateOf(found.goal(), found.parkedIn());
            throw new Refusal("ref_conflict", "ref " + goal.ref + " already names goal " + id + ", which is " + state
                    + (found.ended() != null ? " (" + found.ended().status() + ")" : "") + ", with other text",
                    "give every goal a ref of its own; amend_goal changes a goal that has not ended", J.obj("goal_id", id, "state", state));
        }
        return found.ended() != null ? endedAnswer(found.ended()) : placedAnswer(found.goal(), found.parkedIn(), true);
    }

    /**
     * Holding the lock. The new goal goes first and the one running waits right behind it, except that a long goal does
     * not push a short one aside: it waits behind the short goals, where it would yield to them at once anyway. The
     * linked server never pushes the person's own goals back: while the person has a goal running or waiting in this
     * world, it may only queue (docs/link-protocol.md §6.2), as with replace.
     */
    private void interrupt(Goal goal, Caller caller, List<Runnable> after) {
        Goal running = liveCurrent();
        if (caller == Caller.LINK) {
            // Every goal of this world's queue would move back by one, wherever it stands, so any of the person's counts.
            Goal person = running != null && isPerson(running) ? running
                    : queue.stream().filter(AgentLoop::isPerson).findFirst().orElse(null);
            if (person != null) {
                throw new Refusal("person_goal", person == running
                        ? "the goal the agent is on is the person's own, and only they may set it aside"
                        : "the person has a goal waiting in this world, and only they may put another goal ahead of it",
                        "use mode queue", J.obj("goal_id", person.id));
            }
        }
        boolean setAside = running != null && !queue.contains(running) && (!goal.longTerm || running.longTerm);
        queue.add(0, goal);
        if (goal.longTerm) {
            // The short goals waiting go ahead of it again.
            shortGoalsFirst();
        }
        if (setAside) {
            queue.add(queue.indexOf(goal) + 1, running);
            running.note("Set aside for a more urgent goal: " + goal.text);
            stopRunning();
            String key = world;
            after.add(() -> emitState(running, "set_aside", key));
        }
    }

    /**
     * cancel with neither id nor ref: every goal this caller may end (see endAll). The person's "!ai stop" comes here.
     * Returns cancel's answer.
     */
    public JsonObject cancel(Caller caller) {
        List<Runnable> after = new ArrayList<>();
        List<String> ids;
        synchronized (this) {
            ensureLoaded();
            ids = endAll(caller, "cancelled", after);
            saveGoals();
        }
        after.forEach(Runnable::run);
        return cancelled(ids);
    }

    /**
     * Cancels one goal, by id or else by ref, wherever it waits; the others carry on. A goal that has already ended is not
     * an error: the answer says so and carries its record, so a cancel sent again after a lost answer comes out the same.
     */
    JsonObject cancelOne(String id, String ref, Caller caller) {
        List<Runnable> after = new ArrayList<>();
        JsonObject answer;
        synchronized (this) {
            ensureLoaded();
            Found found = find(id, ref);
            if (found == null) {
                throw notFound(id, ref);
            }
            if (found.ended() != null) {
                answer = J.obj("cancelled", new JsonArray(), "already_ended", true, "goal", found.ended().toRecord());
            } else {
                Goal goal = found.goal();
                if (!mayCancel(caller, goal)) {
                    throw new Refusal("person_goal", "this goal is the person's own, and only they may cancel it", null,
                            J.obj("goal_id", goal.id));
                }
                // Every end is recorded here and now, so a crash or a quit before the agent thread notices cannot bring the
                // goal back. A goal found ended but not recorded is one whose end is being recorded as this runs.
                if (!goal.ended) {
                    if (found.parkedIn() != null) {
                        List<EndedGoals.Ending> ending = List.of(endWaiting(goal, "cancelled", caller,
                                "Cancelled while waiting in another world: " + goal.text, found.parkedIn()));
                        parked.get(found.parkedIn()).remove(goal);
                        recordEnds(ending, after);
                        writeParked(found.parkedIn());
                    } else if (goal == current && !queue.contains(goal)) {
                        recordEnds(List.of(stopAs(goal, "cancelled", caller)), after);
                    } else {
                        // Waiting; or the goal the agent is on, already back in the queue (it yielded, or is being set aside or
                        // replanned): the agent thread has let go of it, or will, without ending it, so it ends as a waiting goal.
                        queue.remove(goal);
                        recordEnds(List.of(endWaiting(goal, "cancelled", caller, "Cancelled while waiting: " + goal.text, world)), after);
                    }
                    saveGoals();
                }
                answer = cancelled(List.of(goal.id));
            }
        }
        after.forEach(Runnable::run);
        return answer;
    }

    private static JsonObject cancelled(List<String> ids) {
        JsonArray out = new JsonArray();
        ids.forEach(out::add);
        return J.obj("cancelled", out);
    }

    /**
     * Adds an amendment to a goal that has not ended, wherever it waits, for every later plan to read. With replan, the
     * goal the agent is on, if the planner works on it and it has a plan or is planning one, plans again from where it
     * is, keeping its id and ref; any other goal only keeps the amendment. Returns amend_goal's answer.
     */
    JsonObject amend(String id, String ref, String text, boolean replan, Caller caller) {
        Goal goal;
        boolean replanning = false;
        String key;
        synchronized (this) {
            ensureLoaded();
            Found found = find(id, ref);
            if (found == null) {
                throw notFound(id, ref);
            }
            if (found.ended() != null) {
                throw ended(found.ended().id(), found.ended().status());
            }
            goal = found.goal();
            if (caller == Caller.LINK && isPerson(goal)) {
                throw new Refusal("person_goal", "this goal is the person's own, and only they may change it", null,
                        J.obj("goal_id", goal.id));
            }
            if (goal.ended) {
                throw ended(goal.id, goal.endStatus);
            }
            if (!goal.amend(text, caller.id)) {
                throw new Refusal("bad_argument", "too many amendments: a goal takes at most " + Goal.MAX_AMENDMENTS,
                        "cancel it and set a new goal that says it all", J.obj("goal_id", goal.id));
            }
            goal.note("Amendment " + goal.amendmentCount() + " came from " + who(caller) + "; the amendments follow the goal.");
            key = found.parkedIn() != null ? found.parkedIn() : world;
            if (found.parkedIn() != null) {
                writeParked(found.parkedIn());
            } else {
                // Only a goal the agent has begun on, with a plan or planning one, has a plan to drop. One that has not got
                // that far, such as the goal waiting for F8 before its first plan, reads the amendment in the plan it makes.
                boolean begun = plan != null || "planning".equals(phase);
                if (replan && begun && goal == current && !queue.contains(goal) && goal.givenPlan == null) {
                    // Back to the front of the queue: the worker stops, takes it again at once, and plans with the amendment.
                    queue.add(0, goal);
                    stopRunning();
                    replanning = true;
                }
                saveGoals();
            }
        }
        if (replanning) {
            emitState(goal, "replanning", key);
        }
        return J.obj("goal_id", goal.id, "replanning", replanning);
    }

    /**
     * Holding the lock. Ends the goal the agent is on as cancelled or replaced, by whom, and stops it. Returns its end for
     * the caller to record at once, in the same hold of this lock, so the end is on disk before the agent thread even sees
     * the interrupt: a crash or a quit in between cannot bring the goal back. The agent thread then only unwinds, and its
     * finish() finds the end recorded.
     */
    private EndedGoals.Ending stopAs(Goal running, String status, Caller caller) {
        String result = ("replaced".equals(status) ? "Replaced: " : "Cancelled: ") + running.text;
        running.cancelled = true;
        running.endStatus = status;
        running.endedBy = caller.id;
        running.ended = true;
        GameEvents.add("goal_end", result);
        lastResult = result;
        stopRunning();
        return new EndedGoals.Ending(running, status, caller.id, result, spentOn(running), worldOf(running, null));
    }

    /**
     * Holding the lock. Ends every goal this caller may end, as cancelled or replaced, and returns their ids: the linked
     * server's reach every world but never the person's own goals; the person's and a local MCP client's reach the loaded
     * world, the one in front of them. Every end is recorded here, in one write and before the files lose the goals; the
     * running goal is also stopped, and the agent thread only unwinds it. A running goal already back in the queue (it
     * yielded, or is being set aside or replanned) has been let go of, and ends with the waiting ones.
     */
    private List<String> endAll(Caller caller, String status, List<Runnable> after) {
        List<String> ids = new ArrayList<>();
        List<EndedGoals.Ending> endings = new ArrayList<>();
        String verb = status.equals("replaced") ? "Replaced" : "Cancelled";
        Goal running = liveCurrent();
        if (running != null && mayCancel(caller, running) && !queue.contains(running)) {
            endings.add(stopAs(running, status, caller));
            ids.add(running.id);
        }
        for (Iterator<Goal> it = queue.iterator(); it.hasNext(); ) {
            Goal goal = it.next();
            if (goal.ended || !mayCancel(caller, goal)) {
                continue;
            }
            it.remove();
            endings.add(endWaiting(goal, status, caller, verb + " while waiting: " + goal.text, world));
            ids.add(goal.id);
        }
        List<String> changed = new ArrayList<>();
        if (caller == Caller.LINK) {
            for (Map.Entry<String, List<Goal>> entry : parked.entrySet()) {
                for (Iterator<Goal> it = entry.getValue().iterator(); it.hasNext(); ) {
                    Goal goal = it.next();
                    if (!mayCancel(caller, goal)) {
                        continue;
                    }
                    it.remove();
                    endings.add(endWaiting(goal, status, caller, verb + " while waiting in another world: " + goal.text, entry.getKey()));
                    ids.add(goal.id);
                    if (!changed.contains(entry.getKey())) {
                        changed.add(entry.getKey());
                    }
                }
            }
        }
        recordEnds(endings, after);
        changed.forEach(this::writeParked);
        return ids;
    }

    /** Holding the lock. A goal that ends before it ever ran, or while it waits: reported like one that ran. */
    private static EndedGoals.Ending endWaiting(Goal goal, String status, Caller caller, String result, String key) {
        goal.ended = true;
        GameEvents.add("goal_end", result);
        return new EndedGoals.Ending(goal, status, caller.id, result, goal.spentUsd, key);
    }

    /** Holding the lock. Records goals that ended, with one write, and reports each once the lock is released. */
    private static void recordEnds(List<EndedGoals.Ending> endings, List<Runnable> after) {
        for (EndedGoals.Ended ended : EndedGoals.record(endings)) {
            after.add(() -> AgentEvents.emit("goal_end", ended::toJson));
        }
        endings.forEach(ending -> ending.goal().recorded = true);
    }

    private static boolean isPerson(Goal goal) {
        return "person".equals(goal.source);
    }

    private static boolean mayCancel(Caller caller, Goal goal) {
        return caller != Caller.LINK || !isPerson(goal);
    }

    private static String who(Caller caller) {
        return switch (caller) {
            case PERSON -> "the person";
            case MCP -> "a local MCP client";
            case LINK -> "the linked server";
        };
    }

    private static ApiError notFound(String id, String ref) {
        return new ApiError("not_found", "no goal with " + (id != null ? "id " + id : "ref " + ref)
                + " is running or waiting in any world, or ended this week", "get_status shows the current goal");
    }

    private static Refusal ended(String id, String status) {
        return new Refusal("ended", "goal " + id + (status == null ? " is ending" : " has ended: " + status), "set a new goal instead",
                status == null ? J.obj("goal_id", id) : J.obj("goal_id", id, "status", status));
    }

    /** Holding the lock. A goal the person set that runs or waits in the loaded world, or null. */
    private Goal personGoalHere() {
        Goal running = liveCurrent();
        if (running != null && isPerson(running)) {
            return running;
        }
        for (Goal goal : queue) {
            if (!goal.ended && isPerson(goal)) {
                return goal;
            }
        }
        return null;
    }

    /** Holding the lock. The goal the agent is on, while it is still this world's and has not ended. */
    private Goal liveCurrent() {
        Goal running = current;
        return running != null && !running.ended && running.leftWorld == null ? running : null;
    }

    /**
     * Holding the lock. The loaded world's goals in the order they run (with none loaded, the goals given outside a world):
     * the one the agent is on, unless its end is recorded or it belongs to a world the game left, and then the queue. An
     * ended goal stays here until its end is recorded, so a crash in between cannot lose it without a record.
     */
    private List<Goal> loadedGoals() {
        List<Goal> out = new ArrayList<>();
        Goal running = current;
        if (running != null && !running.recorded && running.leftWorld == null && !queue.contains(running)) {
            out.add(running);
        }
        for (Goal goal : queue) {
            if (!goal.detached) {
                out.add(goal);
            }
        }
        return out;
    }

    /**
     * Holding the lock. A goal by id, or else by ref: one that has not ended, loaded first and then waiting in another
     * world; then how one ended this week. Every end is recorded where it is decided, so an ended goal is normally found
     * by its record; the goal the agent is on, ended but unrecorded, is only there if recording its end failed. Null if none.
     */
    private Found find(String id, String ref) {
        Predicate<Goal> wanted = id != null ? goal -> goal.id.equals(id) : goal -> ref.equals(goal.ref);
        for (Goal goal : loadedGoals()) {
            if (!goal.ended && wanted.test(goal)) {
                return new Found(goal, null, null);
            }
        }
        for (Map.Entry<String, List<Goal>> entry : parked.entrySet()) {
            for (Goal goal : entry.getValue()) {
                if (wanted.test(goal)) {
                    return new Found(goal, entry.getKey(), null);
                }
            }
        }
        Goal running = current;
        if (running != null && running.ended && !running.recorded && wanted.test(running)) {
            return new Found(running, null, null);
        }
        EndedGoals.Ended ended = id != null ? EndedGoals.byId(id) : EndedGoals.byRef(ref);
        return ended == null ? null : new Found(null, null, ended);
    }

    /** Holding the lock. The copy of a goal waiting in another world, by id, or null. */
    private Goal parkedCopy(String id) {
        for (List<Goal> goals : parked.values()) {
            for (Goal goal : goals) {
                if (goal.id.equals(id)) {
                    return goal;
                }
            }
        }
        return null;
    }

    /** Holding the lock. Rewrites the file of a world the game is not in from the index, after a change to its goals. */
    private void writeParked(String key) {
        List<Goal> goals = parked.getOrDefault(key, List.of());
        writeGoalsFile(key, goals);
        if (goals.isEmpty()) {
            parked.remove(key);
        }
    }

    /** Emits goal_state with the world the goal belongs to: the one the game left, for a goal left behind. */
    private void emitState(Goal goal, String state) {
        String left = goal.leftWorld;
        emitState(goal, state, left != null ? left : world);
    }

    private static void emitState(Goal goal, String state, String worldKey) {
        if (goal.recorded) {
            return; // its goal_end is out: a cancel recorded it while the agent was still letting go
        }
        AgentEvents.emit("goal_state", () -> {
            JsonObject row = J.obj("id", goal.id, "state", state);
            row.add("ref", nullable(goal.ref));
            row.add("world", nullable(worldKey));
            return row;
        });
    }

    private static void emitWorld(String state, String key) {
        AgentEvents.emit("world", () -> J.obj("state", state, "key", key, "kind", key.startsWith("sp-") ? "singleplayer" : "multiplayer"));
    }

    private static JsonElement nullable(String value) {
        return value == null ? JsonNull.INSTANCE : new JsonPrimitive(value);
    }

    private void stopRunning() {
        stopRequested = true;
        Thread thread = worker;
        if (thread != null) {
            thread.interrupt();
        }
    }

    /** The person typed "!ai ...": it sets a goal and hands control to the AI. "long " makes it long-term. */
    public void onPersonCommand(String text) {
        if (text.isEmpty() || text.equals("stop")) {
            cancel(Caller.PERSON);
            return;
        }
        String problem = setupProblem();
        if (problem != null) {
            // The person keeps control, and gets the settings screen with what is missing.
            GameEvents.add("guard", problem);
            LlmSettingsScreen.openSoon(problem);
            return;
        }
        boolean longTerm = text.startsWith("long ");
        setGoal(new Goal(longTerm ? text.substring(5).trim() : text, "person", longTerm, null, null), "replace", Caller.PERSON, null);
        Minecraft.getInstance().execute(() -> Control.handOverByPerson("!ai command"));
    }

    /** What keeps a goal the person gives in chat from reaching a model, or null. */
    static String setupProblem() {
        return setupProblem(true, true, Config.get().executor);
    }

    /**
     * What keeps a goal from reaching a model, or null: the planner unless the goal brings its own steps, and the
     * executor model when the goal's executor is the LLM and some step is the executor's (steps absent, or one without
     * run). A step whose run leaves it undone still goes to the executor, and fails there without a model.
     */
    static String setupProblem(boolean needsPlanner, boolean needsExecutor, String executor) {
        String problem = needsPlanner ? Llm.problem(Llm.Role.PLANNER) : null;
        if (problem == null && needsExecutor && usesLlm(executor)) {
            problem = Llm.problem(Llm.Role.EXECUTOR);
        }
        return problem;
    }

    /** chooseExecutor's rule: vla and scripted are device policies, and anything else is the LLM executor. */
    static boolean usesLlm(String executor) {
        return !"vla".equals(executor) && !"scripted".equals(executor);
    }

    /** Client thread, from the takeover key. */
    public void onHumanTookOver() {
        pausedByPerson = true;
        Goal goal = current;
        if (goal != null && worker != null) {
            worker.interrupt();
            emitState(goal, "paused_by_person");
        }
    }

    public void takeControlFromExternal() {
        Config config = Config.get();
        if (!config.allowExternalTakeover) {
            throw new ApiError("not_allowed", "external takeover is off", "the person presses the takeover key, or sets allowExternalTakeover in config.json");
        }
        if (Control.isHumanLocked()) {
            throw lockedOut();
        }
        if (Control.isAi()) {
            return;
        }
        // A request that timed out must not hand over control a moment later. The lock is checked again on the client thread,
        // where the takeover key is handled, so a press that lands while this waits in the queue still wins.
        Bot.runUnlessLate(() -> {
            if (Control.isHumanLocked()) {
                throw lockedOut();
            }
            Control.takeForAi("external request");
        });
    }

    private static ApiError lockedOut() {
        return new ApiError("human_in_control", "the person took control back; only they can hand it over again",
                "the takeover key or !ai in the game hands it over; the lock outlasts a restart (cogito/control.json)");
    }

    // ---- worlds ----

    /** What leaving one world for another changed: the world left, or null, and its goals, which wait there now. */
    private record WorldChange(String left, List<Goal> detached) {}

    /** Client thread, once per tick. Each world keeps its own goals. */
    public void tick() {
        String key = MemoryStore.currentWorldKey();
        if (!Objects.equals(key, world)) {
            WorldChange change = onWorldChanged(key);
            for (Goal goal : change.detached()) {
                emitState(goal, "detached", change.left());
            }
            if (change.left() != null) {
                emitWorld("left", change.left());
            }
            if (key != null) {
                emitWorld("joined", key);
            }
        }
    }

    /**
     * The goals of the world left go to its file and the index, and the running one stops without ending; those of the
     * world entered come out of the index into the queue. Goals given while no world was loaded join the world entered.
     */
    private synchronized WorldChange onWorldChanged(String key) {
        ensureLoaded();
        String left = world;
        List<Goal> detached = new ArrayList<>();
        if (left != null) {
            // What is running stays in the file of the world it belongs to; it is neither finished nor failed.
            Goal running = current;
            boolean live = running != null && !running.ended && running.leftWorld == null;
            if (live) {
                running.note("The game left this world while this goal was running.");
            }
            List<Goal> goals = loadedGoals();
            // A goal that has ended stays in the file until its end is recorded, which also takes it out again (finish).
            writeGoalsFile(left, goals);
            List<Goal> copies = new ArrayList<>();
            for (Goal goal : goals) {
                if (!goal.ended) {
                    copies.add(goal.copy());
                    detached.add(goal);
                }
            }
            if (copies.isEmpty()) {
                parked.remove(left);
            } else {
                parked.put(left, copies);
            }
            queue.clear();
            if (running != null && !running.recorded && running.leftWorld == null) {
                running.leftWorld = left;
                if (live) {
                    running.detached = true;
                    stopRunning();
                }
            }
        }
        world = key;
        if (key == null) {
            // From now on the file for goals given outside a world; nothing is left in it.
            saveGoals();
            return new WorldChange(left, detached);
        }
        List<Goal> stored = parked.remove(key);
        if (stored == null) {
            stored = readGoals(key).goals();
        }
        stored.removeIf(goal -> EndedGoals.byId(goal.id) != null);
        stored.forEach(goal -> goal.note(BACK_AGAIN));
        // The world's own goals are older than any given while no world was loaded, so they come first, and then the
        // ordering rules apply: a goal someone else gave never goes ahead of a long goal of the person's. That includes
        // one the agent had already taken up while it waited for a world: if it no longer runs first, it is set aside.
        Goal waiting = left == null ? liveCurrent() : null;
        boolean recheck = waiting != null && !queue.contains(waiting) && !waiting.started && !isPerson(waiting)
                && !stored.isEmpty();
        List<Goal> given = new ArrayList<>(queue);
        queue.clear();
        queue.addAll(stored);
        if (recheck) {
            queue.add(waiting);
        }
        queue.addAll(given);
        shortGoalsFirst();
        if (recheck) {
            if (queue.get(0) == waiting) {
                queue.remove(0); // still first: it keeps going
            } else {
                waiting.note("Set aside: a goal of the person's, kept for this world, goes first.");
                stopRunning();
            }
        }
        saveGoals();
        if (left == null) {
            // The goals given outside a world, if any, are this world's now, and its file holds them.
            writeGoalsFile(null, List.of());
        }
        if (!stored.isEmpty()) {
            GameEvents.add("goal", "Resuming " + stored.size() + " goal(s) kept for this world, starting with: " + stored.get(0).text);
        }
        notifyAll();
        return new WorldChange(left, detached);
    }

    /**
     * Holding the lock, once, before the agent thread starts: every world's waiting goals into the index, and the goals
     * given outside a world into the queue, for the next world entered. A file that still lists goals whose end is
     * recorded is written again without them while their records last: the records expire, and the goals must not come
     * back then and run again.
     */
    private void loadSaved() {
        for (String key : MemoryStore.worldKeys()) {
            if (key.equals(world)) {
                continue;
            }
            Saved saved = readGoals(key);
            if (!saved.goals().isEmpty()) {
                parked.put(key, saved.goals());
            }
            if (saved.dropped() && saved.whole()) {
                writeGoalsFile(key, saved.goals());
            }
        }
        Saved outside = readGoals(null);
        boolean dropped = outside.dropped();
        for (Goal goal : outside.goals()) {
            // Also in a world's file if the game stopped between saving that file and emptying this one: that copy counts.
            if (parkedCopy(goal.id) == null) {
                queue.add(goal);
            } else {
                dropped = true;
            }
        }
        if (dropped && outside.whole()) {
            writeGoalsFile(null, queue);
        }
        shortGoalsFirst();
    }

    /**
     * A goals file as read: the goals that have not ended; whether it listed any whose end is recorded, which are left
     * out; and whether every entry could be read, without which the file is not written again from this read.
     */
    private record Saved(List<Goal> goals, boolean dropped, boolean whole) {}

    /**
     * Holding the lock. A world's saved goals, or with key null those given outside a world, without any whose end is
     * already recorded: such a goal ended between the record and the next save of its file, as the game stopped, and
     * must not run again. An entry that cannot be read is skipped on its own.
     */
    private Saved readGoals(String key) {
        List<Goal> out = new ArrayList<>();
        String text = key == null ? readNoWorldFile() : MemoryStore.readWorldFile(key, GOALS_FILE);
        if (text == null || text.isBlank()) {
            return new Saved(out, false, true);
        }
        String where = key == null ? "no world" : key;
        JsonArray entries;
        try {
            entries = JsonParser.parseString(text).getAsJsonArray();
        } catch (RuntimeException e) {
            CogitoMod.LOG.warn("Could not read the saved goals of {}: {}", where, e.toString());
            return new Saved(out, false, false);
        }
        boolean dropped = false;
        boolean whole = true;
        for (JsonElement element : entries) {
            try {
                Goal goal = Goal.fromJson(element.getAsJsonObject());
                if (EndedGoals.byId(goal.id) == null) {
                    out.add(goal);
                } else {
                    dropped = true;
                }
            } catch (RuntimeException e) {
                whole = false;
                CogitoMod.LOG.warn("Skipped a saved goal of {} that could not be read: {}", where, e.toString());
            }
        }
        return new Saved(out, dropped, whole);
    }

    private static String readNoWorldFile() {
        Path file = Config.home().resolve(NO_WORLD_FILE);
        try {
            return Files.exists(file) ? Files.readString(file) : null;
        } catch (IOException e) {
            CogitoMod.LOG.warn("Could not read {}: {}", file, e.toString());
            return null;
        }
    }

    /** Holding the lock. A world's goals.json, or with key null the file for goals given outside a world. */
    private static void writeGoalsFile(String key, List<Goal> goals) {
        JsonArray out = new JsonArray();
        goals.forEach(goal -> out.add(goal.toJson()));
        if (key != null) {
            MemoryStore.writeWorldFile(key, GOALS_FILE, out.toString());
            return;
        }
        Path file = Config.home().resolve(NO_WORLD_FILE);
        try {
            if (goals.isEmpty() && !Files.exists(file)) {
                return;
            }
            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling(NO_WORLD_FILE + ".tmp");
            // Encoded with replacement: half of a surrogate pair in one goal must not stop every later save of the file.
            Files.write(temp, out.toString().getBytes(StandardCharsets.UTF_8));
            // Without ATOMIC_MOVE, Windows deletes the old file first, so a crash in between would lose the goals.
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            CogitoMod.LOG.warn("Could not write {}: {}", file, e.toString());
        }
    }

    /** Written on every change, so a crash loses at most the step in progress. */
    private synchronized void saveGoals() {
        writeGoalsFile(world, loadedGoals());
    }

    // ---- notes from the running layers ----

    public void noteAction(String action) {
        lastAction = action;
    }

    /** What a skill is up to: it runs for minutes with no model, so this is the only account of it. */
    public void noteSkill(String text) {
        GameEvents.add("skill", text);
        AgentTrace.note("skill", text);
    }

    /** Direct calls from an external AI wait their turn: one body, one driver. */
    public void requireNotBusyFor(Thread thread) {
        if (current != null && thread != worker) {
            throw new ApiError("agent_busy", "the agent is working on a goal", "cancel it first, give it a new goal, or use chat, which is always allowed");
        }
    }

    private double spentOn(Goal goal) {
        return goal.spentUsd + Llm.estimatedCostUsd() - goalCostStart;
    }

    /** The goal's spending limit in US dollars; 0 or less in config.json means none, as the person chose. */
    private double limitFor(Goal goal) {
        double limit = goal.longTerm ? Config.get().maxLongGoalCostUsd : Config.get().maxGoalCostUsd;
        return limit > 0 ? limit : Double.POSITIVE_INFINITY;
    }

    /** Where the limit that stopped a goal is set, so that whoever reads the stop can move it. */
    private String limitNote(Goal goal) {
        return "about $" + Math.round(spentOn(goal) * 100) / 100.0 + " of $" + limitFor(goal) + "; the limit is "
                + (goal.longTerm ? "maxLongGoalCostUsd" : "maxGoalCostUsd") + " in cogito/config.json (0 for none),"
                + " and a model with no price entered in the Cogito settings is costed like a paid one (enter 0 for a free one)";
    }

    private void updateSpend(Goal goal) {
        double now = Llm.estimatedCostUsd();
        goal.spentUsd += now - goalCostStart;
        goalCostStart = now;
    }

    /** Called between model turns inside a step. */
    void checkBudget() {
        Goal goal = current;
        if (goal != null && spentOn(goal) > limitFor(goal)) {
            throw new ApiError("budget", "this goal is over its spending limit: " + limitNote(goal));
        }
    }

    // ---- the loop ----

    private void runForever() {
        while (true) {
            Goal goal = null;
            try {
                goal = nextGoal();
                goalCostStart = Llm.estimatedCostUsd();
                AgentTrace.start(goal.text);
                Goal started = goal;
                boolean resumed = goal.started;
                // A cancel can record the end before the agent gets here; nothing about a goal follows its goal_end.
                if (!started.recorded) AgentEvents.emit("goal_start", () -> {
                    JsonObject row = J.obj("id", started.id, "text", started.text, "horizon", started.horizon(), "source", started.source,
                            "resumed", resumed);
                    J.put(row, "ref", started.ref);
                    return row;
                });
                runGoal(goal);
            } catch (InterruptedException e) {
                // A new goal, a cancel, or leaving the world.
                Thread.interrupted();
                if (goal != null && goal.cancelled) {
                    boolean replaced = "replaced".equals(goal.endStatus);
                    finish(goal, replaced ? "replaced" : "cancelled", goal.endedBy == null ? Caller.PERSON.id : goal.endedBy,
                            (replaced ? "Replaced: " : "Cancelled: ") + goal.text);
                } else if (goal != null && !keepIfDropped(goal)) {
                    finish(goal, "interrupted", "system", "Stopped: interrupted again and again with no cancel or takeover: " + goal.text);
                }
            } catch (RuntimeException | Error e) {
                if (e instanceof VirtualMachineError && !(e instanceof StackOverflowError)) {
                    // Out of memory or a failing JVM: nothing here can recover from that.
                    throw e;
                }
                // A broken goal must not take the agent thread down with it: nothing would restart the thread, and every
                // later goal would wait forever. That includes an Error, such as one from a mod built against another version.
                CogitoMod.LOG.error("Agent error", e);
                if (goal != null) {
                    finish(goal, "error", "system", "error: " + e);
                }
            } finally {
                if (goal != null) {
                    updateSpend(goal);
                }
                List<Runnable> after = new ArrayList<>();
                synchronized (this) {
                    if (goal != null && goal.ended && !goal.recorded) {
                        // Ended, but finish() failed on the way, or was never called: record it here, so that no goal ends
                        // without a goal_end. Normally every end is recorded where it is decided.
                        try {
                            String status = goal.endStatus != null ? goal.endStatus : "error";
                            endOwn(goal, status, goal.endedBy != null ? goal.endedBy : "system", endText(status) + goal.text, after);
                        } catch (RuntimeException | Error e) {
                            if (e instanceof VirtualMachineError && !(e instanceof StackOverflowError)) {
                                throw e;
                            }
                            CogitoMod.LOG.error("Could not record the end of goal {}", goal.id, e);
                        }
                    }
                    current = null;
                    plan = null;
                    phase = "idle";
                    saveGoals();
                }
                after.forEach(Runnable::run);
            }
        }
    }

    private static String endText(String status) {
        return switch (status) {
            case "cancelled" -> "Cancelled: ";
            case "replaced" -> "Replaced: ";
            default -> "Stopped: ";
        };
    }

    /**
     * A cancel ends a goal, a set-aside puts it back in the queue, and leaving the world keeps it in that world's file.
     * An interrupt that was none of these must not lose the goal without a report, so it goes back to the front, a couple of
     * times at most. Returns false when the goal should end instead, which the caller does outside this lock.
     */
    private synchronized boolean keepIfDropped(Goal goal) {
        if (goal.ended || goal.detached || queue.contains(goal)) {
            return true;
        }
        if (++goal.unexplainedStops > 2) {
            return false;
        }
        CogitoMod.LOG.warn("The agent was interrupted outside a cancel, a set-aside or a world change; keeping goal {}", goal.id);
        goal.note("Interrupted for no recorded reason; picked up again.");
        queue.add(0, goal);
        return true;
    }

    /** Short goals before long ones, as a long goal always waits behind them. */
    private synchronized Goal nextGoal() throws InterruptedException {
        while (queue.isEmpty()) {
            wait();
        }
        shortGoalsFirst();
        Goal goal = queue.remove(0);
        current = goal;
        stopRequested = false;
        // A stop meant for the goal before, sent after that goal had already been let go of, must not cut this one's first
        // call short. A cancel, a set-aside or a world change stops this goal under this lock, so only after this; a takeover
        // also leaves the person in control, which the wait for control sees.
        Thread.interrupted();
        return goal;
    }

    /**
     * Holding the lock. Moves waiting short goals ahead of long ones, so the queue shows the order goals really run in: a
     * long goal waits behind the short ones, except that a goal of the person's waits only for the person's own.
     */
    private void shortGoalsFirst() {
        List<Goal> order = ordered(queue);
        queue.clear();
        queue.addAll(order);
    }

    /**
     * The order these goals run in: each goal, taken in turn, moves ahead of the goals before it that it passes, and stops
     * at the first it does not. Goals that do not pass each other keep their order. Applied again, it changes nothing.
     */
    private static List<Goal> ordered(List<Goal> goals) {
        List<Goal> out = new ArrayList<>(goals.size());
        for (Goal goal : goals) {
            int at = out.size();
            while (at > 0 && passes(goal, out.get(at - 1))) {
                at--;
            }
            out.add(at, goal);
        }
        return out;
    }

    /**
     * Whether a goal waiting behind another goes ahead of it: a short goal goes ahead of a long one, but a goal someone
     * else set never goes ahead of a long goal of the person's, which waits only for the person's own short goals.
     */
    private static boolean passes(Goal goal, Goal ahead) {
        return !goal.longTerm && ahead.longTerm && (isPerson(goal) || !isPerson(ahead));
    }

    /**
     * The agent thread ends the goal it ran. status is achieved, done, stopped, spending_limit, gave_up, cancelled, replaced,
     * error or interrupted; by is agent, person, link, mcp or system. A cancel or replace has already recorded its end
     * (stopAs), so for those this only tidies up; whichever end was recorded first is the one that counts.
     */
    private void finish(Goal goal, String status, String by, String result) {
        Thread.interrupted();
        List<Runnable> after = new ArrayList<>();
        synchronized (this) {
            try {
                endOwn(goal, status, by, result, after);
            } catch (RuntimeException e) {
                // Left ended and unrecorded: runForever's finally records it, rather than this killing the agent thread.
                CogitoMod.LOG.error("Could not record the end of goal {}", goal.id, e);
            }
        }
        after.forEach(Runnable::run);
        // The end that counts: this one, or the one a cancel or replace recorded first.
        EndedGoals.Ended counted = EndedGoals.byId(goal.id);
        String outcome = counted != null ? counted.result() : result;
        lastResult = outcome;
        AgentTrace.note("goal_end", outcome + " | cost about $" + Math.round(spentOn(goal) * 10000) / 10000.0);
        try {
            MemoryStore.journal("goal_end", outcome);
        } catch (RuntimeException e) {
            CogitoMod.LOG.warn("Could not write the journal: {}", e.toString());
        }
    }

    /**
     * Holding the lock. Ends a goal the agent thread ran: records it and reports it once the lock is released, unless its
     * end is already recorded. That is so when a cancel or replace decided it first (it records at once), or when the copy
     * of a goal left behind in another world was cancelled there; either way it gets no second goal_end. Then it goes from
     * every list and file, wherever it or a copy of it still is. All in one hold of the lock, so nothing can find the goal,
     * or a copy, between its record and its removal.
     */
    private void endOwn(Goal goal, String status, String by, String result, List<Runnable> after) {
        if (!goal.ended) {
            goal.endStatus = status;
            goal.endedBy = by;
            goal.ended = true;
        }
        if (!goal.recorded && EndedGoals.byId(goal.id) == null) {
            String left = goal.leftWorld;
            GameEvents.add("goal_end", result);
            lastResult = result;
            recordEnds(List.of(new EndedGoals.Ending(goal, status, by, result, spentOn(goal), left != null ? left : world)), after);
        }
        goal.recorded = true;
        dropEnded(goal);
    }

    /**
     * Holding the lock. After a goal's end is recorded: takes every copy of it out of the queue and the index, and writes
     * each file that still lists it. That is the loaded world's, or, for a goal the game left behind in another world, that
     * world's, which onWorldChanged wrote with the goal still in it.
     */
    private void dropEnded(Goal goal) {
        queue.removeIf(other -> other == goal || other.id.equals(goal.id));
        List<String> changed = new ArrayList<>();
        parked.forEach((key, goals) -> {
            if (goals.removeIf(other -> other.id.equals(goal.id))) {
                changed.add(key);
            }
        });
        String left = goal.leftWorld;
        if (left != null && !left.equals(world) && !changed.contains(left)) {
            changed.add(left);
        }
        changed.forEach(this::writeParked);
        saveGoals();
    }

    private void runGoal(Goal goal) throws InterruptedException {
        Executor executor = chooseExecutor(goal);
        plan = goal.givenPlan;
        while (true) {
            if (plan == null) {
                if (spentOn(goal) > limitFor(goal)) {
                    finish(goal, "spending_limit", "system", "Stopped at the spending limit (" + limitNote(goal) + "): " + goal.text);
                    return;
                }
                Planner.Output output = planWithPauses(goal);
                if (output == null) {
                    emitState(goal, "yielded");
                    return;
                }
                if (output.complete() || output.plan().steps().isEmpty()) {
                    boolean fresh = !goal.started;
                    finish(goal, fresh ? "achieved" : "done", "agent",
                            (fresh ? "Goal already achieved: " : "Done: ") + goal.text + " - " + output.plan().summary());
                    return;
                }
                plan = output.plan();
                markStarted(goal);
            }
            boolean failed = false;
            boolean progressed = false;
            for (stepIndex = goal.givenPlan != null ? goal.nextStep : 0; stepIndex < plan.steps().size(); stepIndex++) {
                // The stop is cooperative, and a step can come back normally after one (a model call that does not hear the
                // interrupt): a goal cancelled, set aside or left behind starts no further step.
                if (stopRequested) {
                    throw new InterruptedException();
                }
                if (spentOn(goal) > limitFor(goal)) {
                    finish(goal, "spending_limit", "system", "Stopped at the spending limit (" + limitNote(goal) + "): " + goal.text);
                    return;
                }
                if (yieldToShortGoal(goal)) {
                    emitState(goal, "yielded");
                    return;
                }
                markStarted(goal);
                Plan.Step step = plan.steps().get(stepIndex);
                phase = "executing";
                lastAction = "";
                int index = stepIndex;
                int total = plan.steps().size();
                AgentEvents.emit("step_start", () -> {
                    JsonArray conditions = new JsonArray();
                    step.doneWhen().forEach(conditions::add);
                    JsonObject row = J.obj("goal_id", goal.id, "index", index, "total", total, "instruction", step.instruction(), "done_when", conditions);
                    J.put(row, "ref", goal.ref);
                    return row;
                });
                Executor.StepResult result = runStepWithPauses(goal, step, executor);
                if (result.status() != Executor.Status.DONE && stopRequested) {
                    // Cut short by the stop, not failed: it must not end a given plan as stopped, nor count as a failed plan.
                    throw new InterruptedException();
                }
                goal.unexplainedStops = 0;
                if (result.status() == Executor.Status.DONE) {
                    goal.stepsDone++;
                }
                if (!goal.recorded) AgentEvents.emit("step_end", () -> {
                    JsonObject row = J.obj("goal_id", goal.id, "index", index, "total", total, "status", result.status().name().toLowerCase(),
                            "summary", result.summary(), "lesson", result.lesson());
                    J.put(row, "ref", goal.ref);
                    return row;
                });
                String line = "Step \"" + step.instruction() + "\": " + result.status() + " - " + result.summary()
                        + (result.lesson() == null || result.lesson().isBlank() ? "" : " Lesson: " + result.lesson());
                goal.note(line);
                AgentTrace.note("step", line);
                MemoryStore.journal("step", line);
                GameEvents.add("step", line);
                if (result.lesson() != null && !result.lesson().isBlank()) {
                    MemoryStore.journal("lesson", result.lesson());
                    MemoryStore.addLesson(result.lesson(), goal.text + " " + step.instruction(), result.status() == Executor.Status.DONE);
                }
                goal.nextStep = stepIndex + 1;
                updateSpend(goal);
                saveGoals();
                if (result.status() != Executor.Status.DONE) {
                    failed = true;
                    break;
                }
                progressed |= !NOTHING_DONE.equals(result.summary());
            }
            if (goal.givenPlan != null) {
                finish(goal, failed ? "stopped" : "done", "agent", (failed ? "Stopped: " : "Done: ") + goal.text);
                return;
            }
            // A long goal is ended by failing over and over with nothing to show for it, not by how many plans it has taken
            // or by dying on the way to somewhere it did get to. Its spending limit still ends a run that goes in circles.
            goal.replans = goal.longTerm && (!failed || progressed) ? 0 : goal.replans + 1;
            if (goal.replans > Config.get().maxReplans) {
                finish(goal, "gave_up", "agent", "Gave up after " + Config.get().maxReplans + " replans: " + goal.text);
                return;
            }
            if (stopRequested || goal.ended) {
                throw new InterruptedException(); // cancelled as the plan finished: no replan, and no event after its end
            }
            plan = null;
            emitState(goal, "replanning");
        }
    }

    /**
     * Its first plan is made, or the first step of its given plan begins: from then on the goal counts as started, which
     * is saved at once, so goal_start says resumed and a plan that finds it complete says done rather than achieved.
     */
    private void markStarted(Goal goal) {
        if (!goal.started) {
            goal.started = true;
            saveGoals();
            MemoryStore.journal("goal", goal.text);
        }
    }

    /**
     * A long goal runs behind short ones: at a step boundary, and before it plans, it lets a waiting short goal go first,
     * and goes back into the queue where the run order puts it. A long goal of the person's lets only the person's own
     * short goals go first, never those of anyone else. It yields only when some goal really goes ahead of it, or it would
     * be taken straight back and yield again. Not a goal on its way out: one cancelled, set aside or left behind must not
     * come back into the queue from here.
     */
    private synchronized boolean yieldToShortGoal(Goal goal) {
        if (!goal.longTerm || stopRequested || goal.ended || goal.detached || queue.contains(goal)) {
            return false;
        }
        List<Goal> order = new ArrayList<>(queue.size() + 1);
        order.add(goal);
        order.addAll(queue);
        order = ordered(order);
        if (order.get(0) == goal) {
            return false;
        }
        queue.clear();
        queue.addAll(order);
        goal.note("Paused for a short goal.");
        saveGoals();
        return true;
    }

    /** A plan, or null when a short goal came first: checked after any wait and before the paid call, not after it. */
    private Planner.Output planWithPauses(Goal goal) throws InterruptedException {
        int failures = 0;
        while (true) {
            waitForWorldAndControl(goal);
            pausedByPerson = false;
            if (stopRequested) {
                // Stopped while waiting or while the last attempt failed: no paid plan for a goal on its way out.
                throw new InterruptedException();
            }
            if (yieldToShortGoal(goal)) {
                return null;
            }
            phase = "planning";
            try {
                Planner.Output output = Planner.plan(goal, stateText(), planningImage(goal));
                if (Thread.interrupted()) {
                    throw new InterruptedException();
                }
                GameEvents.add("plan", output.plan().summary());
                AgentTrace.plan(output.plan(), output.complete(), output.thinking());
                updateSpend(goal);
                return output;
            } catch (InterruptedException | RuntimeException e) {
                // The SDK reports an interrupted request as a runtime error, so both land here.
                Thread.interrupted();
                if (stopRequested) {
                    throw new InterruptedException();
                }
                if (heldUp()) {
                    continue;
                }
                if (e instanceof InterruptedException) {
                    continue;
                }
                if (e instanceof LlmException llm && llm.setup) {
                    // No key or no model: asking again will not help until the person changes the settings.
                    throw llm;
                }
                CogitoMod.LOG.warn("Planning failed", e);
                if (++failures >= 3) {
                    throw (RuntimeException) e;
                }
                // Inside this catch, an interrupt would skip the checks above: the person taking over during the wait would
                // drop the goal without a word. Only a stop ends the goal; otherwise the loop waits for control and plans again.
                try {
                    Thread.sleep(5000L * failures);
                } catch (InterruptedException stopped) {
                    if (stopRequested) {
                        throw stopped;
                    }
                }
            }
        }
    }

    private FrameGrabber.Frame planningImage(Goal goal) {
        if (!Config.get().planWithScreenshot) {
            return null;
        }
        try {
            return FrameGrabber.grab(Config.get().autoScreenshotEdge, null);
        } catch (ApiError e) {
            return null;
        }
    }

    private Executor chooseExecutor(Goal goal) {
        String kind = goal.executor != null ? goal.executor : Config.get().executor;
        return switch (kind) {
            case "vla", "scripted" -> VlaExecutor.fromConfig(kind);
            default -> new LlmExecutor();
        };
    }

    /**
     * Carries a step out with code alone. Returns what happened in words if that did not finish it, or null if it did.
     * A device-level executor plays the game itself, so it never gets here.
     */
    private String runSkills(Plan.Step step, Vec3 start) throws InterruptedException {
        phase = "running skills";
        List<String> report = new ArrayList<>();
        boolean allOk = true;
        for (JsonObject call : step.run()) {
            JsonObject args = call.has("args") && call.get("args").isJsonObject() ? call.getAsJsonObject("args") : new JsonObject();
            JsonObject result = Api.call(J.str(call, "fn", ""), args);
            boolean ok = result.get("ok").getAsBoolean();
            AgentTrace.tool("skill", call, result.toString(), false, !ok);
            String kind = J.str(result, "error", "");
            // Stopped from outside: the same handling as for a model step, so the loop waits or moves on. Judged by this loop's
            // own signals rather than the error's kind: a mod's action can report "interrupted" with nothing stopping it, and
            // that is a failed call for the report below, not a stop.
            if (Thread.interrupted() || stopRequested || heldUp()) {
                throw new InterruptedException();
            }
            report.add(call.get("fn") + ": " + (ok ? result.get("result") : kind + ": " + J.str(result, "message", "")));
            if (!ok) {
                allOk = false;
                break;
            }
        }
        Verifier.Result verified = Bot.call(() -> Verifier.check(step.doneWhen(), start));
        boolean done = step.doneWhen().isEmpty() ? allOk : verified.met();
        return done ? null : String.join("; ", report) + (step.doneWhen().isEmpty() ? "" : "; check: " + verified.detail());
    }

    /** Runs a step; if the person takes over, waits for them to hand back and starts the step again. */
    private Executor.StepResult runStepWithPauses(Goal goal, Plan.Step step, Executor executor) throws InterruptedException {
        while (true) {
            waitForWorldAndControl(goal);
            pausedByPerson = false;
            try {
                Vec3 start = Bot.call(() -> Bot.player().position());
                if (!step.doneWhen().isEmpty() && Bot.call(() -> Verifier.check(step.doneWhen(), start)).met()) {
                    // Said plainly, so a replan does not take a condition that was always true for work that got done.
                    return new Executor.StepResult(Executor.Status.DONE,
                            NOTHING_DONE, null);
                }
                String attempt = null;
                if (!step.run().isEmpty() && !(executor instanceof VlaExecutor)) {
                    attempt = runSkills(step, start);
                    if (attempt == null) {
                        return new Executor.StepResult(Executor.Status.DONE, "done by code, with no model turns", null);
                    }
                    GameEvents.add("skill", "Code did not finish this step, so the executor takes over: " + attempt);
                    phase = "executing";
                }
                String state = stateText() + (attempt == null ? "" : "\n\nCode already tried this step before you, and this is what it reported: " + attempt);
                // The amendments go with the goal, so a step is carried out with what was added later in view.
                Executor.Context context = new Executor.Context(goal.textWithAmendments(), step, start,
                        () -> Bot.call(() -> Verifier.check(step.doneWhen(), start)), state);
                return executor.run(context);
            } catch (InterruptedException | ApiError e) {
                Thread.interrupted();
                if (stopRequested) {
                    throw new InterruptedException();
                }
                if (heldUp()) {
                    // The step starts again once the AI drives in a world again, or the world change detaches the goal.
                    phase = Minecraft.getInstance().player == null ? "waiting for a world" : "paused: person in control";
                    continue;
                }
                if (e instanceof ApiError api) {
                    return new Executor.StepResult(Executor.Status.FAILED, api.kind + ": " + api.getMessage(), null);
                }
                // Interrupted with no stop and no takeover: a failed step the planner can see, not a goal thrown away.
                return new Executor.StepResult(Executor.Status.FAILED, "interrupted, with no cancel or takeover", null);
            } catch (RuntimeException e) {
                // A transport interruption from the SDK looks like this when the person takes over mid-request.
                Thread.interrupted();
                if (stopRequested) {
                    throw new InterruptedException();
                }
                if (heldUp()) {
                    phase = Minecraft.getInstance().player == null ? "waiting for a world" : "paused: person in control";
                    continue;
                }
                CogitoMod.LOG.warn("Executor failed", e);
                return new Executor.StepResult(Executor.Status.FAILED, e.toString(), null);
            }
        }
    }

    /**
     * The person has the controls, or there is no world to play in: a step or a plan cut short by that is tried again once
     * the AI drives in a world, not counted as failed. A world left for good detaches the goal at the next tick, and that
     * stop then ends the wait.
     */
    private boolean heldUp() {
        return pausedByPerson || !Control.isAi() || Minecraft.getInstance().player == null;
    }

    /**
     * Waits until the AI drives in a world. A wait that actually happens is reported, and so is its end. With both missing,
     * it waits for a world, as waiting_for says: the world comes first.
     */
    private void waitForWorldAndControl(Goal goal) throws InterruptedException {
        String waitingFor = null;
        while (true) {
            if (stopRequested) {
                // Also when the interrupt that came with the stop was used up elsewhere.
                throw new InterruptedException();
            }
            boolean noWorld = world == null || Minecraft.getInstance().player == null;
            if (!noWorld && Control.isAi()) {
                break;
            }
            String state = noWorld ? "waiting_for_world" : "waiting_for_control";
            phase = noWorld ? "waiting for a world" : "waiting for control";
            if (!state.equals(waitingFor)) {
                waitingFor = state;
                emitState(goal, state);
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                if (stopRequested) {
                    throw e;
                }
            }
        }
        if (waitingFor != null) {
            emitState(goal, "running");
        }
    }

    /** What the planner and the executor start from. */
    String stateText() {
        JsonObject state = new JsonObject();
        state.add("status", Api.call("status", new JsonObject()).get("result"));
        state.add("inventory", Api.call("inventory", new JsonObject()).get("result"));
        JsonElement entities = Api.call("entities", J.obj("radius", 16)).get("result");
        state.add("nearby", entities);
        JsonElement chests = Api.call("chestsKnown", J.obj("radius", 48, "max", 8)).get("result");
        if (chests != null && chests.getAsJsonObject().get("known").getAsInt() > 0) {
            state.add("chests_known", chests);
        }
        Goal goal = current;
        if (Minecraft.getInstance().player != null) {
            JsonObject notes = Bot.call(() -> ModText.notesInPlay(goal == null ? null : goal.text));
            if (notes.size() > 0) {
                state.add("mod_notes", notes);
            }
            // What mods wrote for the things carried or near, and for whatever the goal names.
            JsonArray usage = UsageRegistry.relevant(goal == null ? null : goal.text, 3);
            if (!usage.isEmpty()) {
                state.add("usage_declarations", usage);
            }
        }
        JsonArray events = GameEvents.since(Math.max(0, GameEvents.lastSeq() - 8), 8);
        if (!events.isEmpty()) {
            state.add("recent_events", events);
        }
        return state.toString();
    }

    // ---- what the HUD, MCP and recordings read ----

    /** The running goal, or null. */
    public String goalText() {
        Goal goal = current;
        return goal == null ? null : goal.text;
    }

    /** The running goal's ref, or null. */
    public String goalRef() {
        Goal goal = current;
        return goal == null ? null : goal.ref;
    }

    /** The running goal's id, or null. */
    public String goalId() {
        Goal goal = current;
        return goal == null ? null : goal.id;
    }

    /** No goal and nothing of its own running; a function called from outside may still be. */
    public boolean isIdle() {
        return "idle".equals(phase);
    }

    /** The running step, or an empty string. */
    public String stepText() {
        Plan activePlan = plan;
        int index = stepIndex;
        return activePlan != null && index < activePlan.steps().size() ? activePlan.steps().get(index).instruction() : "";
    }

    public List<String> hudLines() {
        List<String> out = new ArrayList<>();
        Goal goal = current;
        Plan activePlan = plan;
        String reflex = Reflexes.doing();
        if (!reflex.isEmpty()) {
            out.add("反应：" + reflex);
        }
        if (goal == null) {
            out.add("没有目标（" + phase + "）");
            if (!lastResult.isEmpty()) {
                out.add(lastResult);
            }
            return out;
        }
        int waiting = queueSize();
        out.add((goal.longTerm ? "长期目标：" : "目标：") + goal.text + (waiting > 0 ? "（还有 " + waiting + " 个排队）" : ""));
        int index = stepIndex;
        if (activePlan != null && index < activePlan.steps().size()) {
            out.add("步骤 " + (index + 1) + "/" + activePlan.steps().size() + "：" + activePlan.steps().get(index).instruction());
        } else {
            out.add(phase);
        }
        if (!lastAction.isEmpty()) {
            out.add(lastAction);
        }
        return out;
    }

    public JsonObject stateJson() {
        Goal goal = current;
        Plan activePlan = plan;
        JsonObject out = J.obj("control", Control.isAi() ? "ai" : "person", "human_locked", Control.isHumanLocked(),
                "phase", phase, "goal", goal == null ? null : goal.text, "queued", queueSize(),
                "last_action", lastAction, "last_result", lastResult, "reflex", Reflexes.doing(),
                "usage", Llm.usageJson(), "trace", AgentTrace.path());
        out.add("goals", goalsJson(Detail.LIST));
        if (activePlan != null) {
            JsonArray steps = new JsonArray();
            for (int i = 0; i < activePlan.steps().size(); i++) {
                Plan.Step step = activePlan.steps().get(i);
                JsonArray conditions = new JsonArray();
                step.doneWhen().forEach(conditions::add);
                steps.add(J.obj("index", i, "instruction", step.instruction(), "done_when", conditions,
                        "current", i == stepIndex));
            }
            out.add("plan", J.obj("summary", activePlan.summary(), "steps", steps));
        }
        return out;
    }

    /** How much of a goal a row gives: a summary row clips long text, and get_goal's record adds the amendments. */
    private enum Detail { SUMMARY, LIST, RECORD }

    /** Every goal that has not ended: the loaded world's in the order they run, then those waiting in other worlds. */
    private synchronized JsonArray goalsJson(Detail detail) {
        ensureLoaded();
        JsonArray out = new JsonArray();
        for (Goal goal : loadedGoals()) {
            out.add(goalObject(goal, null, detail));
        }
        parked.forEach((key, goals) -> goals.forEach(goal -> out.add(goalObject(goal, key, detail))));
        return out;
    }

    /** Holding the lock. A goal that has not ended, waiting in parkedIn's file or loaded when that is null. */
    private JsonObject goalObject(Goal goal, String parkedIn, Detail detail) {
        String waitingFor = parkedIn != null ? "world" : waitingFor(goal);
        boolean clipped = detail == Detail.SUMMARY && Goal.chars(goal.text) > Goal.SUMMARY_CHARS;
        JsonObject row = new JsonObject();
        row.addProperty("id", goal.id);
        row.add("ref", nullable(goal.ref));
        row.addProperty("text", clipped ? Goal.clip(goal.text, Goal.SUMMARY_CHARS) : goal.text);
        row.addProperty("horizon", goal.horizon());
        row.addProperty("source", goal.source);
        row.addProperty("state", waitingFor == null ? "running" : "waiting");
        row.add("waiting_for", nullable(waitingFor));
        row.add("world", Goal.worldJson(worldOf(goal, parkedIn)));
        row.addProperty("spent_usd", Math.round(goal.spentUsd * 10000) / 10000.0);
        row.addProperty("replans", goal.replans);
        row.addProperty("steps_done", goal.stepsDone);
        row.addProperty("created_at", Instant.ofEpochMilli(goal.createdAt).toString());
        if (detail == Detail.RECORD) {
            row.add("amendments", goal.amendmentsJson());
        }
        if (clipped) {
            row.addProperty("clipped", true);
        }
        return row;
    }

    /** Holding the lock. The world a goal belongs to: where it is parked, the one the game left for a goal left behind, or the loaded one. */
    private String worldOf(Goal goal, String parkedIn) {
        if (parkedIn != null) {
            return parkedIn;
        }
        String left = goal.leftWorld;
        return left != null ? left : world;
    }

    /**
     * Holding the lock. What a goal of the loaded world waits for, first that applies: "world" (none loaded, or the player
     * is not in it yet), "control" (the person has it), "queue" (another goal goes first), or null for the goal the agent is
     * on, or is about to take up, with nothing in its way.
     */
    private String waitingFor(Goal goal) {
        if (world == null || goal.leftWorld != null || Minecraft.getInstance().player == null) {
            return "world";
        }
        if (!Control.isAi()) {
            return "control";
        }
        if (goal == current && !queue.contains(goal)) {
            return null;
        }
        Goal running = liveCurrent();
        Goal next = running != null && !queue.contains(running) ? running : queue.isEmpty() ? null : queue.get(0);
        return goal == next ? null : "queue";
    }

    /** Holding the lock. running or waiting, for a goal that has not ended. */
    private String stateOf(Goal goal, String parkedIn) {
        return parkedIn == null && waitingFor(goal) == null ? "running" : "waiting";
    }

    /** Holding the lock. set_goal's answer for a goal that has not ended. */
    private JsonObject placedAnswer(Goal goal, String parkedIn, boolean duplicate) {
        String waitingFor = parkedIn != null ? "world" : waitingFor(goal);
        JsonObject out = new JsonObject();
        out.addProperty("goal_id", goal.id);
        out.add("ref", nullable(goal.ref));
        out.addProperty("state", waitingFor == null ? "running" : "waiting");
        out.add("waiting_for", nullable(waitingFor));
        out.add("world", Goal.worldJson(worldOf(goal, parkedIn)));
        out.addProperty("duplicate", duplicate);
        return out;
    }

    /** set_goal's answer for a ref whose goal has ended. */
    private static JsonObject endedAnswer(EndedGoals.Ended ended) {
        JsonObject out = new JsonObject();
        out.addProperty("goal_id", ended.id());
        out.add("ref", nullable(ended.ref()));
        out.addProperty("state", "ended");
        out.add("waiting_for", JsonNull.INSTANCE);
        out.add("world", Goal.worldJson(ended.world()));
        out.addProperty("duplicate", true);
        out.addProperty("status", ended.status());
        out.addProperty("ended_at", Instant.ofEpochMilli(ended.endedAt()).toString());
        return out;
    }

    /** get_goal: a goal running, waiting in any world, or ended this week, found by id or else by ref. */
    JsonObject goalRecord(String id, String ref) {
        synchronized (this) {
            ensureLoaded();
            Found found = find(id, ref);
            if (found == null) {
                throw notFound(id, ref);
            }
            return found.ended() != null ? found.ended().toRecord() : goalObject(found.goal(), found.parkedIn(), Detail.RECORD);
        }
    }

    /** The short answer to "what is it doing": no game reads, so no wait on the client thread. */
    public JsonObject briefJson() {
        JsonObject out = J.obj("control", Control.isAi() ? "ai" : "person", "human_locked", Control.isHumanLocked(),
                "phase", phase, "queued", queueSize());
        out.add("goal", currentGoalJson());
        return out;
    }

    /** get_status's goal: the one the agent is on, with its step counted from 0 like step_end's index, or null. */
    private synchronized JsonElement currentGoalJson() {
        Goal goal = current;
        if (goal == null || goal.recorded || goal.leftWorld != null) {
            return JsonNull.INSTANCE;
        }
        Plan activePlan = plan;
        int index = stepIndex;
        boolean planned = activePlan != null && !activePlan.steps().isEmpty();
        String waitingFor = waitingFor(goal);
        JsonObject row = new JsonObject();
        row.addProperty("id", goal.id);
        row.add("ref", nullable(goal.ref));
        row.addProperty("text", goal.text);
        // Whose words text is: those of a local MCP client are a third party's to a link server.
        row.addProperty("source", goal.source);
        row.addProperty("state", waitingFor == null ? "running" : "waiting");
        row.add("waiting_for", nullable(waitingFor));
        row.add("step_index", planned ? new JsonPrimitive(Math.max(0, Math.min(index, activePlan.steps().size() - 1))) : JsonNull.INSTANCE);
        row.add("steps", planned ? new JsonPrimitive(activePlan.steps().size()) : JsonNull.INSTANCE);
        return row;
    }

    /**
     * What a link server reconciles against when it connects: every goal that has not ended, in any world, and how this
     * week's goals with a ref ended, newest first. Long text is clipped in both.
     */
    public JsonObject linkSummary() {
        JsonObject out = J.obj("control", Control.isAi() ? "ai" : "person", "human_locked", Control.isHumanLocked(), "phase", phase);
        out.add("goals", goalsJson(Detail.SUMMARY));
        out.add("ended", EndedGoals.summary(200));
        return out;
    }

    private synchronized int queueSize() {
        return queue.size();
    }
}
