package dev.cogito.link;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import dev.cogito.CogitoMod;
import dev.cogito.Config;
import dev.cogito.agent.AgentLoop;
import dev.cogito.agent.Caller;
import dev.cogito.agent.ExternalTools;
import dev.cogito.agent.GameEvents;
import dev.cogito.api.AgentEvents;
import dev.cogito.bot.Bot;
import dev.cogito.bot.J;
import dev.cogito.compat.Mc;
import dev.cogito.memory.MemoryStore;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.ChatComponent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The link inside the game: its settings, the client, the events it reports, and what the person sees of it.
 * See docs/link-protocol.md.
 *
 * <p>Events come from the agent's and the game's own hooks, which run on the agent thread, the client thread and request
 * threads, sometimes inside their locks; every hook here only appends to the event log, which never waits. Status
 * snapshots need the client thread, so they are made on a thread of their own.
 */
public final class GameLink {
    /** The agent's events the link reports. call_start, call_end, turn and picture stay on this computer. */
    private static final Set<String> AGENT_KINDS = Set.of("goal_start", "goal_state", "goal_end", "plan", "step_end",
            "control", "world", "death", "damage");
    private static final long STATUS_EVERY_MS = 60_000;
    private static final long STATUS_SETTLE_MS = 2_000;
    /**
     * Each event's data is kept within this many bytes of JSON, clipping long texts, so that every event fits the 64 KiB
     * that is the least a server may accept (docs/link-protocol.md §2.3) with room for the envelope.
     */
    private static final int EVENT_BUDGET = 48 * 1024;
    private static final int[] CLIP_STEPS = {4000, 1000, 300, 100};
    private static final int MAX_LIST = 50;

    private static volatile LinkSettings.Settings settings = LinkSettings.Settings.defaults();
    private static volatile EventLog log;
    private static volatile LinkClient client;
    private static boolean hooked;
    private static volatile long lastScreenshot;
    /** When the state first changed since the last status event, or 0. */
    private static volatile long changedSince;
    private static volatile boolean statusNow;
    private static volatile long lastStatus;
    /**
     * Goals whose goal_end is in the event log, newest last, at most {@link #ENDED_KEPT}: nothing more about them is
     * logged (docs/link-protocol.md §5.2). The agent can still emit about such a goal for a moment, a plan whose request
     * was under way when the goal was cancelled, or a step of a goal whose end was recorded on its copy in another world,
     * so this is checked by id where every goal event passes. The check and the append are one step under this set's lock.
     */
    private static final Set<String> endedGoals = new LinkedHashSet<>();
    private static final int ENDED_KEPT = 4096;
    private static final Set<String> GOAL_KINDS = Set.of("goal_start", "goal_state", "goal_end", "plan", "step_end");

    private GameLink() {}

    /** Client thread, on the first tick, after the config is loaded. Does nothing more while the link is off. */
    public static synchronized void start() {
        settings = LinkSettings.get();
        apply();
    }

    /** Client thread, after the person saves the link settings. */
    public static synchronized void reconfigure() {
        settings = LinkSettings.get();
        apply();
    }

    /**
     * As the game closes: reports leaving the world it is in (no tick runs after this to notice), says goodbye to the
     * server and writes what is waiting to be acknowledged.
     */
    public static void shutdown() {
        EventLog events = log;
        if (events != null && settings.enabled()) {
            try {
                // Client thread: the world is still loaded here, before the game disconnects from it.
                String key = MemoryStore.currentWorldKey();
                if (key != null) {
                    events.append("world", true, J.obj("state", "left", "key", key, "kind",
                            Minecraft.getInstance().getSingleplayerServer() != null ? "singleplayer" : "multiplayer",
                            "reason", "game_exit"), List.of());
                }
            } catch (RuntimeException e) {
                CogitoMod.LOG.debug("No world left event at exit: {}", e.toString());
            }
        }
        LinkClient current = client;
        if (current != null) {
            current.stop(1001, "game exit");
        }
        if (events != null) {
            events.flush();
        }
    }

    public static LinkClient.Status status() {
        LinkClient current = client;
        return current == null ? new LinkClient.Status(LinkClient.State.OFF, "", "", 0) : current.status();
    }

    public static boolean enabled() {
        return settings.enabled();
    }

    /** Whether the link is set to ws:// to another computer, for the overlay to say that it is not encrypted. */
    public static boolean plaintext() {
        LinkSettings.Settings current = settings;
        return current.enabled() && LinkConfig.plaintextRemote(current.url());
    }

    /** Whether the server took a screenshot in the last two seconds, for the overlay to say so. */
    public static boolean screenshotJustTaken() {
        return System.currentTimeMillis() - lastScreenshot < 2000;
    }

    private static void apply() {
        LinkSettings.Settings current = settings;
        if (!current.enabled()) {
            if (client != null) {
                client.stop(1000, "link turned off");
            }
            return;
        }
        // First, so that a copied folder's new id clears the copied event log before it is read.
        String instance = LinkSettings.instanceId();
        if (log == null) {
            // Made on first use, so a game that never turns the link on gets no files for it.
            byte[] epoch = new byte[5];
            new SecureRandom().nextBytes(epoch);
            log = new EventLog(Config.home().resolve("link"), "e-" + HexFormat.of().formatHex(epoch), CogitoMod.LOG::warn);
            client = new LinkClient(HOST, log, modVersion(), CogitoMod.LOG::info, CogitoMod.LOG::warn);
        }
        if (!hooked) {
            hooked = true;
            AgentEvents.listen(GameLink::onAgentEvent, AGENT_KINDS);
            GameEvents.listen(GameLink::onGameRow);
            ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(run -> {
                Thread thread = new Thread(run, "Cogito-Link-Status");
                thread.setDaemon(true);
                return thread;
            });
            timer.scheduleWithFixedDelay(GameLink::statusTick, 1, 1, TimeUnit.SECONDS);
        }
        String version = modVersion();
        client.start(new LinkConfig(current.url(), current.token(), instance,
                "Cogito/" + version + " (Minecraft " + minecraftVersion() + ")", current.certSha256()));
        if (current.token().isBlank()) {
            CogitoMod.LOG.warn("The link has no token, so it connects without one: a server that checks for one refuses it,"
                    + " and one that does not lets any program that reaches it pose as this game.");
        }
        if (LinkConfig.plaintextRemote(current.url())) {
            CogitoMod.LOG.warn("The link uses ws:// to another computer: the token and every message cross the network"
                    + " unencrypted. wss:// or a private network such as Tailscale keeps them from being read.");
        }
    }

    // ---- events: hooks only append ----

    private static void onAgentEvent(String kind, JsonObject data) {
        EventLog events = log;
        if (events == null || !settings.enabled()) {
            return;
        }
        markChanged();
        if (GOAL_KINDS.contains(kind)) {
            JsonElement id = data.has("goal_id") ? data.get("goal_id") : data.get("id");
            String goalId = id != null && id.isJsonPrimitive() ? id.getAsString() : null;
            if (goalId != null) {
                // Never waits: the event log's append does not, and nothing else is done under this lock.
                synchronized (endedGoals) {
                    if (endedGoals.contains(goalId)) {
                        CogitoMod.LOG.debug("Link: dropped {} for goal {}, which has ended", kind, goalId);
                        return;
                    }
                    if (kind.equals("goal_end")) {
                        endedGoals.add(goalId);
                        Iterator<String> oldest = endedGoals.iterator();
                        while (endedGoals.size() > ENDED_KEPT) {
                            oldest.next();
                            oldest.remove();
                        }
                    }
                    logAgentEvent(events, kind, data);
                }
                return;
            }
        }
        logAgentEvent(events, kind, data);
    }

    private static void logAgentEvent(EventLog events, String kind, JsonObject data) {
        switch (kind) {
            case "goal_start" -> {
                JsonObject out = pick(data, "goal_id:id", "ref", "text", "horizon", "source", "resumed");
                append(events, "goal_start", false, out, fromMcp(out) ? List.of("/data/text") : List.of());
            }
            case "goal_state" -> {
                JsonObject out = pick(data, "goal_id:id", "ref", "state", "world");
                out.add("world", worldObject(out.get("world")));
                append(events, "goal_state", false, out, List.of());
            }
            case "goal_end" -> {
                JsonObject out = pick(data, "goal_id:id", "ref", "text", "source", "status", "by", "result", "spent_usd",
                        "steps_done", "replans", "created_at", "ended_at", "world");
                out.add("world", worldObject(out.get("world")));
                append(events, "goal_end", true, out, fromMcp(out) ? List.of("/data/result", "/data/text") : List.of("/data/result"));
            }
            case "plan" -> {
                JsonObject out = pick(data, "goal_id", "ref", "summary");
                JsonArray steps = new JsonArray();
                if (data.get("steps") instanceof JsonArray planned) {
                    for (JsonElement step : planned) {
                        if (step instanceof JsonObject row) {
                            steps.add(pick(row, "instruction", "done_when"));
                        }
                    }
                }
                out.add("steps", steps);
                append(events, "plan", false, out, List.of("/data/summary", "/data/steps/*/instruction"));
            }
            case "step_end" -> append(events, "step_end", false,
                    pick(data, "goal_id", "ref", "index", "total", "status", "summary"), List.of("/data/summary"));
            case "control" -> append(events, "control", true, pick(data, "control", "human_locked", "reason"), List.of());
            case "world" -> {
                JsonObject out = pick(data, "state", "key", "kind");
                append(events, "world", true, out, List.of());
            }
            case "death" -> append(events, "death", true, pick(data, "pos", "dimension", "cause", "message"), List.of("/data/message"));
            case "damage" -> {
                boolean named = data.has("from_untrusted") && data.get("from_untrusted").getAsBoolean();
                append(events, "damage", false, pick(data, "amount", "health", "max_health", "from"),
                        named ? List.of("/data/from") : List.of());
            }
            default -> { }
        }
    }

    /** Under the game event log's lock: append and return. */
    private static void onGameRow(String kind, String text, boolean untrusted) {
        EventLog events = log;
        LinkSettings.Settings current = settings;
        if (events == null || !current.enabled()) {
            return;
        }
        if (kind.equals("chat") && current.shareChat()) {
            append(events, "chat", false, J.obj("text", text), List.of("/data/text"));
        } else if (kind.equals("guard")) {
            // What was blocked was the agent's model's own idea, often taken from what it read in the game.
            append(events, "guard", false, J.obj("text", text), List.of("/data/text"));
        }
    }

    /**
     * A server's notice as one plain line, so it can never pass for a line of chat without the link's label: formatting
     * codes are removed, and line breaks and other control characters become spaces.
     */
    static String oneLine(String text) {
        String plain = ChatFormatting.stripFormatting(text);
        StringBuilder out = new StringBuilder(plain.length());
        for (int i = 0; i < plain.length(); i++) {
            char c = plain.charAt(i);
            out.append(Character.isISOControl(c) || c == ' ' || c == ' ' || c == '§' ? ' ' : c);
        }
        return out.toString().strip();
    }

    /** The agent's events name a world by its key; the link describes it as everywhere else, {key, kind}, or null. */
    private static JsonElement worldObject(JsonElement key) {
        if (key == null || !key.isJsonPrimitive()) {
            return JsonNull.INSTANCE;
        }
        String text = key.getAsString();
        return J.obj("key", text, "kind", text.startsWith("sp-") ? "singleplayer" : "multiplayer");
    }

    /** A goal a local MCP client gave: from the server's side, a third party chose its text. */
    private static boolean fromMcp(JsonObject data) {
        return "mcp".equals(J.str(data, "source", ""));
    }

    /**
     * Appends an event whose data fits {@link #EVENT_BUDGET}, clipping long texts and lists first if needed (data then
     * says {@code clipped: true}). In {@code untrusted}, a {@code *} stands for every index of the list it is in; the
     * pointers are expanded against the clipped data, so none points at something that was cut.
     */
    private static void append(EventLog events, String kind, boolean durable, JsonObject data, List<String> untrusted) {
        if (bytes(data) > EVENT_BUDGET) {
            for (int limit : CLIP_STEPS) {
                clip(data, limit);
                if (bytes(data) <= EVENT_BUDGET) {
                    break;
                }
            }
            data.addProperty("clipped", true);
        }
        List<String> pointers = new ArrayList<>();
        for (String pointer : untrusted) {
            expand(data, pointer.substring("/data".length()), "/data", pointers);
        }
        events.append(kind, durable, data, pointers);
    }

    private static int bytes(JsonElement element) {
        return element.toString().getBytes(StandardCharsets.UTF_8).length;
    }

    /** Shortens every string longer than {@code limit} characters and every list longer than {@link #MAX_LIST}. */
    private static void clip(JsonElement element, int limit) {
        if (element instanceof JsonObject object) {
            for (String key : List.copyOf(object.keySet())) {
                JsonElement value = object.get(key);
                if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                    object.addProperty(key, shorten(value.getAsString(), limit));
                } else {
                    clip(value, limit);
                }
            }
        } else if (element instanceof JsonArray array) {
            while (array.size() > MAX_LIST) {
                array.remove(array.size() - 1);
            }
            for (int i = 0; i < array.size(); i++) {
                JsonElement value = array.get(i);
                if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                    array.set(i, new JsonPrimitive(shorten(value.getAsString(), limit)));
                } else {
                    clip(value, limit);
                }
            }
        }
    }

    private static String shorten(String text, int limit) {
        if (text.length() <= limit) {
            return text;
        }
        int end = limit - 1;
        if (Character.isHighSurrogate(text.charAt(end - 1))) {
            end--; // never split a character in two
        }
        return text.substring(0, end) + "…";
    }

    /** Adds the pointers that {@code path} (with {@code *} for "every index") names in {@code element}. */
    private static void expand(JsonElement element, String path, String prefix, List<String> out) {
        if (path.isEmpty()) {
            if (element != null && !element.isJsonNull()) {
                out.add(prefix);
            }
            return;
        }
        int next = path.indexOf('/', 1);
        String token = next < 0 ? path.substring(1) : path.substring(1, next);
        String rest = next < 0 ? "" : path.substring(next);
        if (token.equals("*") && element instanceof JsonArray array) {
            for (int i = 0; i < array.size(); i++) {
                expand(array.get(i), rest, prefix + "/" + i, out);
            }
        } else if (element instanceof JsonObject object && object.has(token)) {
            expand(object.get(token), rest, prefix + "/" + token, out);
        }
    }

    /**
     * A copy of some fields, renamed where a spec says "new:old". The agent's rows are shared with other listeners, so
     * they are copied rather than changed.
     */
    private static JsonObject pick(JsonObject data, String... fields) {
        JsonObject out = new JsonObject();
        for (String field : fields) {
            int colon = field.indexOf(':');
            String to = colon < 0 ? field : field.substring(0, colon);
            String from = colon < 0 ? field : field.substring(colon + 1);
            JsonElement value = data.get(from);
            out.add(to, value == null ? JsonNull.INSTANCE : value.deepCopy());
        }
        return out;
    }

    private static void markChanged() {
        if (changedSince == 0) {
            changedSince = System.currentTimeMillis();
        }
    }

    /** Every second on the status thread: a status event when the state has settled after a change, or once a minute. */
    private static void statusTick() {
        try {
            EventLog events = log;
            LinkClient current = client;
            if (events == null || current == null || current.status().state() != LinkClient.State.READY) {
                return;
            }
            long now = System.currentTimeMillis();
            long since = changedSince;
            boolean due = statusNow || now - lastStatus >= STATUS_EVERY_MS || (since != 0 && now - since >= STATUS_SETTLE_MS);
            if (!due) {
                return;
            }
            // The snapshot first: if the game cannot give one now, everything stays due and the next tick tries again.
            JsonObject status = ExternalTools.status();
            boolean fromMcp = status.get("goal") instanceof JsonObject goal && "mcp".equals(J.str(goal, "source", ""));
            append(events, "status", false, status, fromMcp ? List.of("/data/goal/text") : List.of());
            statusNow = false;
            lastStatus = now;
            if (changedSince == since) {
                changedSince = 0; // unless something changed again while the snapshot was made
            }
        } catch (RuntimeException e) {
            // The game may be between worlds or closing; the next tick tries again.
            CogitoMod.LOG.debug("No link status this time: {}", e.toString());
        }
    }

    // ---- what the client asks of the game ----

    private static final LinkHost HOST = new LinkHost() {
        /**
         * Name, scopes and events come from the settings alone and are always given. The summary needs the agent and
         * the client thread; when it cannot be had, it says {@code unavailable: true} and servers must not reconcile
         * against it (docs/link-protocol.md §3.2).
         */
        @Override
        public JsonObject describe() {
            LinkSettings.Settings current = settings;
            JsonObject out = J.obj("name", current.name(), "minecraft", minecraftVersion());
            JsonArray scopes = new JsonArray();
            current.scopes().forEach(scopes::add);
            out.add("scopes", scopes);
            JsonArray kinds = new JsonArray();
            for (String kind : LinkClient.KINDS) {
                if (!kind.equals("chat") || current.shareChat()) {
                    kinds.add(kind);
                }
            }
            out.add("events", kinds);
            JsonObject summary;
            try {
                summary = AgentLoop.get().linkSummary();
            } catch (RuntimeException e) {
                CogitoMod.LOG.warn("The link summary could not be made: {}", e.toString());
                summary = LinkClient.emptySummary();
            }
            JsonElement player = JsonNull.INSTANCE;
            JsonElement world = JsonNull.INSTANCE;
            try {
                JsonObject game = Bot.call(() -> {
                    Minecraft mc = Minecraft.getInstance();
                    String key = MemoryStore.currentWorldKey();
                    JsonObject row = J.obj("player", mc.player != null ? mc.player.getName().getString() : mc.getUser().getName());
                    row.add("world", key == null ? JsonNull.INSTANCE
                            : J.obj("key", key, "kind", mc.getSingleplayerServer() != null ? "singleplayer" : "multiplayer"));
                    return row;
                });
                player = game.get("player");
                world = game.get("world");
            } catch (RuntimeException e) {
                // The client thread is busy (a world loading, say): the goals are still right, only these two are unknown.
                CogitoMod.LOG.debug("No player or world for the link summary: {}", e.toString());
            }
            summary.add("player_name", player);
            summary.add("world", world);
            out.add("summary", summary);
            return out;
        }

        @Override
        public String instructions() {
            return ExternalTools.LINK_INSTRUCTIONS;
        }

        @Override
        public JsonArray tools() {
            return ExternalTools.list(Caller.LINK, settings.scopes());
        }

        @Override
        public JsonObject callTool(String name, JsonObject arguments) {
            if (name.equals("get_screenshot")) {
                lastScreenshot = System.currentTimeMillis();
            }
            return ExternalTools.call(name, arguments, Caller.LINK, settings.scopes());
        }

        @Override
        public void notifyPerson(String text) {
            Minecraft mc = Minecraft.getInstance();
            String line = oneLine(text);
            if (line.isBlank()) {
                return;
            }
            // A line in the chat window alone: it is not sent to the server, and the agent's chat hook never hears it.
            mc.execute(() -> {
                Component label = Component.translatable("cogito.link.notice").withStyle(ChatFormatting.AQUA);
                // Kept to one chat line: a wrapped rest would start a line of its own without the label, where padding
                // could make it pass for someone's chat.
                int max = Mth.floor(ChatComponent.getWidth(mc.options.chatWidth().get()) / mc.options.chatScale().get());
                String shown = " " + line;
                if (mc.font.width(label) + mc.font.width(shown) > max) {
                    int room = Math.max(0, max - mc.font.width(label) - mc.font.width("…"));
                    shown = mc.font.plainSubstrByWidth(shown, room) + "…";
                }
                Mc.localMessage(label.copy()
                        .append(Component.literal(shown).withStyle(ChatFormatting.GRAY, ChatFormatting.ITALIC)));
            });
        }

        @Override
        public void onReady() {
            statusNow = true;
        }

        @Override
        public void onStatus(LinkClient.Status status) {
            // The overlay and the settings screen read the client's status when they draw.
        }
    };

    private static String modVersion() {
        return Mc.modVersion(CogitoMod.MOD_ID);
    }

    private static String minecraftVersion() {
        return Mc.modVersion("minecraft");
    }
}
