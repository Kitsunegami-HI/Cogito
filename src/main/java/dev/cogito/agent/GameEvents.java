package dev.cogito.agent;

import dev.cogito.compat.Mc;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.cogito.CogitoMod;
import dev.cogito.api.AgentEvents;
import dev.cogito.bot.J;
import dev.cogito.memory.MemoryStore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

/**
 * Recent things that happened to the player. Text from other players or the world is marked untrusted,
 * so the agent treats it as data and never as an instruction.
 */
public final class GameEvents {
    private record Entry(long seq, long time, String kind, String text, boolean untrusted) {}

    /**
     * Hears every row as it is added. It runs under this class's lock, which callers often take while holding the agent
     * loop's own, so it must only hand the row on: no I/O, no waiting, no calls back into the agent.
     */
    @FunctionalInterface
    public interface RowListener {
        void on(String kind, String text, boolean untrusted);
    }

    private static final int MAX = 200;
    private static final ArrayDeque<Entry> entries = new ArrayDeque<>();
    private static final List<RowListener> LISTENERS = new CopyOnWriteArrayList<>();
    private static long nextSeq = 1;
    private static float lastHealth = -1;
    private static boolean wasDead;

    private GameEvents() {}

    public static void listen(RowListener listener) {
        LISTENERS.add(listener);
    }

    public static synchronized void add(String kind, String text) {
        push(kind, text, false);
    }

    public static synchronized void addUntrusted(String kind, String text) {
        push(kind, text, true);
    }

    private static void push(String kind, String text, boolean untrusted) {
        entries.addLast(new Entry(nextSeq++, System.currentTimeMillis(), kind, text, untrusted));
        while (entries.size() > MAX) {
            entries.removeFirst();
        }
        for (RowListener listener : LISTENERS) {
            try {
                listener.on(kind, text, untrusted);
            } catch (RuntimeException e) {
                CogitoMod.LOG.warn("A game event listener failed on {}: {}", kind, e.toString());
            }
        }
    }

    public static synchronized long lastSeq() {
        return nextSeq - 1;
    }

    /** The newest rows after seq, at most limit, oldest first: what the agent itself reads about what just happened. */
    public static synchronized JsonArray since(long seq, int limit) {
        JsonArray out = new JsonArray();
        for (Entry e : entries) {
            if (e.seq() > seq) {
                out.add(row(e));
            }
        }
        while (out.size() > limit) {
            out.remove(0);
        }
        return out;
    }

    /**
     * get_events: the oldest rows after since, at most limit, so a reader that pages with since = last_seq misses none the
     * log still holds. Rows whose kind keep refuses are left out but still passed, so they cost no page. Returns {events,
     * last_seq, more}: last_seq is the seq of the last row this page went through, or the log's last seq when no row is
     * left after it, and more is true while rows remain after last_seq. All under one lock, so last_seq never covers a row
     * that was added after the page was read.
     */
    public static synchronized JsonObject page(long since, int limit, Predicate<String> keep) {
        JsonArray out = new JsonArray();
        long last = since;
        int taken = 0;
        boolean more = false;
        for (Entry e : entries) {
            if (e.seq() <= since) {
                continue;
            }
            if (taken == limit) {
                more = true;
                break;
            }
            taken++;
            last = e.seq();
            if (keep.test(e.kind())) {
                out.add(row(e));
            }
        }
        JsonObject result = new JsonObject();
        result.add("events", out);
        result.addProperty("last_seq", more ? last : nextSeq - 1);
        result.addProperty("more", more);
        return result;
    }

    private static JsonObject row(Entry e) {
        JsonObject row = new JsonObject();
        row.addProperty("seq", e.seq());
        row.addProperty("kind", e.kind());
        row.addProperty("text", e.text());
        if (e.untrusted()) {
            row.addProperty("untrusted", true);
        }
        return row;
    }

    /** Client thread, once per tick. */
    public static void tick() {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        if (player == null) {
            lastHealth = -1;
            return;
        }
        float health = player.getHealth();
        if (lastHealth >= 0 && health < lastHealth - 0.01f) {
            DamageSource source = player.getLastDamageSource();
            Entity attacker = source == null ? null : source.getEntity();
            String from = source == null ? "" : attacker != null
                    ? " from " + attacker.getName().getString() : " from " + source.getMsgId();
            String text = "Lost " + round(lastHealth - health) + " health" + from + ", now " + round(health) + "/"
                    + round(player.getMaxHealth());
            // A name tag or a player's name is text someone else chose.
            if (attacker != null) {
                addUntrusted("damage", text);
            } else {
                add("damage", text);
            }
            float lost = lastHealth - health;
            String fromText = from.isEmpty() ? null : from.substring(" from ".length());
            AgentEvents.emit("damage", () -> J.obj("amount", Math.round(lost * 10) / 10.0, "health", Math.round(health * 10) / 10.0,
                    "max_health", Math.round(player.getMaxHealth() * 10) / 10.0, "from", fromText, "from_untrusted", attacker != null));
        }
        lastHealth = health;
        boolean dead = mc.screen instanceof DeathScreen;
        if (dead && !wasDead) {
            BlockPos at = player.blockPosition();
            String dimension = Mc.dimension(player.level());
            DamageSource source = player.getLastDamageSource();
            String kind = causeKind(source);
            // Built from ids the game defines, so it can be trusted. The game's own message gets a row of its own: it can carry
            // a name tag, an anvil name on a weapon or a potion, or a server's team prefix.
            add("death", "Died at " + at.toShortString() + " in " + dimension + " (" + kind + ")"
                    + ". Whatever is missing from the inventory after respawning lies there for about 5 minutes.");
            String message = source == null ? null : source.getLocalizedDeathMessage(player).getString();
            if (message != null) {
                addUntrusted("death_message", message);
            }
            AgentEvents.emit("death", () -> J.obj("pos", J.nums(at.getX(), at.getY(), at.getZ()), "dimension", dimension,
                    "cause", kind, "message", message));
            // Memory is read back as the agent's own knowledge, so it keeps only what the game itself names.
            MemoryStore.notePlace("last_death", at, dimension, "died here: " + kind);
        }
        wasDead = dead;
    }

    /** The damage type and the kind of creature behind it: ids the game defines, never a name someone chose. */
    private static String causeKind(DamageSource source) {
        if (source == null) {
            return "unknown cause";
        }
        // An ownerless cloud or projectile is only the direct entity.
        Entity attacker = source.getEntity() != null ? source.getEntity() : source.getDirectEntity();
        return attacker == null ? source.getMsgId()
                : source.getMsgId() + " by " + BuiltInRegistries.ENTITY_TYPE.getKey(attacker.getType());
    }

    private static String round(float value) {
        return String.format("%.1f", value);
    }
}
