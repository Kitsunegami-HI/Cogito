package dev.cogito.api;

import com.google.gson.JsonObject;
import dev.cogito.CogitoMod;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/**
 * Lets another mod watch what the agent does, without this mod knowing who is watching. With no listener this costs
 * one empty-list check. Listeners run on the thread doing the work, so they must return quickly.
 *
 * <p>Kinds and their fields:
 * <ul>
 * <li>goal_start: id, ref, text, horizon, source, resumed. goal_end: id, ref, text, source, status, by, result, spent_usd,
 * steps_done, replans, created_at, ended_at, world. status is achieved, done, stopped, spending_limit, gave_up,
 * cancelled, replaced, error or interrupted; by is agent, person, link, mcp or system.
 * <li>goal_state: id, ref, world, state: waiting_for_control, waiting_for_world, running, paused_by_person, set_aside,
 * yielded, detached or replanning. world is the world key the goal belongs to, or null; for detached, the world being
 * left. Every goal of a world being left gets a detached, queued ones too. source is person, link or mcp.
 * <li>plan: goal_id, ref, summary, complete, thinking, model, steps [{instruction, done_when}].
 * <li>step_start: goal_id, ref, index, total, instruction, done_when. step_end: goal_id, ref, index, total, status,
 * summary, lesson.
 * <li>turn (a model reply): thinking, text, stop, input_tokens, output_tokens, model, calls [{tool, input}].
 * <li>picture (an image sent to the model): width, height.
 * <li>call_start: id, fn, args, read. call_end: id, fn, ok, error, message, result. Every game function and screen action.
 * <li>control: control (ai or person), human_locked, reason.
 * <li>world: state (joined or left), key, kind (singleplayer or multiplayer).
 * <li>death: pos, dimension, cause, message. message is the game's own text and may hold names others chose.
 * <li>damage: amount, health, max_health, from, from_untrusted (true when from is a name someone chose).
 * </ul>
 */
public final class AgentEvents {
    @FunctionalInterface
    public interface Listener {
        void on(String kind, JsonObject data);
    }

    /** kinds null: every kind. */
    private record Registration(Listener listener, Set<String> kinds) {
        boolean wants(String kind) {
            return kinds == null || kinds.contains(kind);
        }
    }

    private static final List<Registration> LISTENERS = new CopyOnWriteArrayList<>();

    private AgentEvents() {}

    public static void listen(Listener listener) {
        LISTENERS.add(new Registration(listener, null));
    }

    /**
     * Only these kinds reach the listener. A kind no listener wants costs nothing, not even building its row, which
     * matters for call_start and call_end: they fire for every game function.
     */
    public static void listen(Listener listener, Set<String> kinds) {
        LISTENERS.add(new Registration(listener, Set.copyOf(kinds)));
    }

    public static void emit(String kind, Supplier<JsonObject> data) {
        if (LISTENERS.isEmpty()) {
            return;
        }
        boolean wanted = false;
        for (Registration registration : LISTENERS) {
            if (registration.wants(kind)) {
                wanted = true;
                break;
            }
        }
        if (!wanted) {
            return;
        }
        JsonObject row;
        try {
            row = data.get();
        } catch (RuntimeException e) {
            // The row exists only for watchers, so failing to build it must not break the work either.
            CogitoMod.LOG.warn("Could not build the {} event: {}", kind, e.toString());
            return;
        }
        for (Registration registration : LISTENERS) {
            if (!registration.wants(kind)) {
                continue;
            }
            try {
                registration.listener().on(kind, row);
            } catch (Throwable e) {
                // Someone watching must never break the thing being watched, not even with an Error, such as one from a mod
                // built against another version of this one: on the agent thread it would end every goal for good.
                if (e instanceof VirtualMachineError && !(e instanceof StackOverflowError)) {
                    throw (VirtualMachineError) e;
                }
                if (e instanceof InterruptedException) {
                    // Thrown sneakily from a listener (Kotlin can): it cleared the flag that carries a cancel or a takeover.
                    Thread.currentThread().interrupt();
                }
                CogitoMod.LOG.warn("An agent event listener failed on {}: {}", kind, e.toString());
            }
        }
    }
}
