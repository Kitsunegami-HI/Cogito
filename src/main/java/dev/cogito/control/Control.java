package dev.cogito.control;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;
import dev.cogito.CogitoMod;
import dev.cogito.Config;
import dev.cogito.agent.AgentLoop;
import dev.cogito.agent.GameEvents;
import dev.cogito.api.AgentEvents;
import dev.cogito.bot.J;
import dev.cogito.ui.LinkSettingsScreen;
import dev.cogito.ui.LlmSettingsScreen;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.options.controls.KeyBindsScreen;
import net.minecraft.client.input.KeyEvent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Who owns the client right now. The person always wins: pressing the takeover key locks the AI out
 * until the person gives control back, and nothing on the AI or MCP side can clear that lock.
 */
public final class Control {
    private static final int GLFW_CURSOR_NORMAL = 212993;
    private static final int GLFW_CURSOR_DISABLED = 212995;
    private static final String LOCK_FILE = "control.json";

    private static volatile boolean ai;
    private static volatile boolean humanLock;
    /** Client-thread only: true while VirtualInput is feeding an event into the game. */
    private static boolean injecting;

    private Control() {}

    public static boolean isAi() {
        return ai;
    }

    public static boolean isHumanLocked() {
        return humanLock;
    }

    public static boolean blocksRealInput() {
        return ai && !injecting;
    }

    /** While the AI drives, slash commands need the setting; private messages are the one exception. */
    public static boolean blocksCommand(String command) {
        if (!ai || Config.get().allowCommands || command.startsWith("msg ") || command.startsWith("tell ") || command.startsWith("w ")) {
            return false;
        }
        GameEvents.add("guard", "Blocked a slash command while the AI was in control: /" + command);
        return true;
    }

    static void setInjecting(boolean value) {
        injecting = value;
    }

    /** Handles the takeover key. Returns true when the event was consumed. */
    public static boolean onRealKey(int action, KeyEvent event) {
        if (injecting || action != 1 || CogitoMod.TAKEOVER_KEY == null) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        // The person may be rebinding this very key. While the AI drives, though, the key must still take control back:
        // the screen would get nothing anyway, since every other real key is dropped.
        if (!ai && mc.screen instanceof KeyBindsScreen) {
            return false;
        }
        InputConstants.Key bound = CogitoMod.TAKEOVER_KEY.getKey();
        boolean takeover = bound.getType() == InputConstants.Type.KEYSYM && bound.getValue() == event.key();
        // While the AI drives, the default key (F8) works as well. Every other real key is dropped then, so it means nothing
        // else, and a binding changed on a modded screen, or bound to a mouse button, cannot leave the person without a way back.
        InputConstants.Key standard = CogitoMod.TAKEOVER_KEY.getDefaultKey();
        if (ai && standard.getType() == InputConstants.Type.KEYSYM && standard.getValue() == event.key()) {
            takeover = true;
        }
        if (!takeover) {
            return false;
        }
        if (ai) {
            giveToHuman("takeover key");
        } else {
            handOverByPerson("takeover key");
        }
        return true;
    }

    /**
     * Client thread, at start. The person's lock outlasts a restart: goals are kept per world and resume on their own,
     * so a lock that reset on launch would let an external takeover start them although the person had taken control back.
     */
    public static void loadLock() {
        if (Boolean.getBoolean("cogito.forgetLockOnStart")) {
            // Dev runs only: their test drivers take control over MCP on every launch, with nobody at the keyboard.
            return;
        }
        Path file = Config.home().resolve(LOCK_FILE);
        try {
            if (Files.exists(file.resolveSibling(LOCK_FILE + ".tmp"))) {
                // A save that never completed (a completed one leaves no temp file): its value may be the newer one, so
                // assume the person had taken control, which only they can undo.
                humanLock = true;
            } else if (Files.exists(file)) {
                humanLock = JsonParser.parseString(Files.readString(file)).getAsJsonObject().get("human_lock").getAsBoolean();
            }
        } catch (IOException | RuntimeException e) {
            // Unreadable: fail closed, the same way. The takeover key or !ai in the game lifts it.
            humanLock = true;
            CogitoMod.LOG.warn("Could not read {}, so the AI waits for the person to hand over: {}", file, e.toString());
        }
        if (humanLock) {
            CogitoMod.LOG.info("The person had taken control back before the game closed: only they can hand it over again");
        }
    }

    private static void saveLock() {
        Path file = Config.home().resolve(LOCK_FILE);
        JsonObject out = new JsonObject();
        out.addProperty("human_lock", humanLock);
        try {
            Path temp = file.resolveSibling(LOCK_FILE + ".tmp");
            Files.writeString(temp, out.toString());
            // Without ATOMIC_MOVE, Windows deletes the old file first, and a failed rename would leave no lock at all.
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            CogitoMod.LOG.warn("Could not write {}: {}", file, e.toString());
        }
    }

    /** Client thread. The person explicitly hands over, which also lifts their own lock. */
    public static void handOverByPerson(String reason) {
        if (humanLock) {
            humanLock = false;
            saveLock();
        }
        takeForAi(reason);
    }

    /** Client thread. Hands control to the AI. */
    public static void takeForAi(String reason) {
        if (ai) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        // Release the OS cursor while the mixin still lets the call through.
        if (mc.mouseHandler.isMouseGrabbed()) {
            InputConstants.grabOrReleaseMouse(mc.getWindow(), GLFW_CURSOR_NORMAL,
                    mc.getWindow().getScreenWidth() / 2.0, mc.getWindow().getScreenHeight() / 2.0);
        }
        KeyMapping.releaseAll();
        VirtualInput.reset();
        // Handing over from the pause menu, or one that opened when the window lost focus, means the game should go on.
        if (mc.screen instanceof PauseScreen) {
            mc.setScreen(null);
        }
        // An external takeover, or F8 pressed on one of these screens, can find the person where the AI could rebind the
        // takeover key or change Cogito's own settings (the link's address and token, the models). The AI may not open
        // them, so it may not inherit them either.
        if (mc.screen instanceof KeyBindsScreen keyBinds) {
            keyBinds.selectedKey = null;
            mc.setScreen(null);
        } else if (mc.screen instanceof LinkSettingsScreen || mc.screen instanceof LlmSettingsScreen) {
            mc.setScreen(null);
        }
        ai = true;
        GameEvents.add("control", "AI took control (" + reason + ")");
        AgentEvents.emit("control", () -> J.obj("control", "ai", "human_locked", humanLock, "reason", reason));
        CogitoMod.LOG.info("AI took control: {}", reason);
    }

    /** Client thread. Hands control to the person and stops whatever the AI is doing. */
    public static void giveToHuman(String reason) {
        if (!ai) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        // The AI's released keys, and then the takeover key's own release, would land in a key binds entry left selected.
        if (mc.screen instanceof KeyBindsScreen keyBinds) {
            keyBinds.selectedKey = null;
        }
        VirtualInput.releaseAll();
        VirtualInput.reset();
        if (!humanLock) {
            humanLock = true;
            saveLock();
        }
        ai = false;
        AgentLoop.get().onHumanTookOver();
        if (mc.mouseHandler.isMouseGrabbed()) {
            InputConstants.grabOrReleaseMouse(mc.getWindow(), GLFW_CURSOR_DISABLED,
                    mc.getWindow().getScreenWidth() / 2.0, mc.getWindow().getScreenHeight() / 2.0);
            mc.mouseHandler.setIgnoreFirstMove();
        }
        KeyMapping.setAll();
        GameEvents.add("control", "Person took control (" + reason + ")");
        AgentEvents.emit("control", () -> J.obj("control", "person", "human_locked", humanLock, "reason", reason));
        CogitoMod.LOG.info("Person took control: {}", reason);
    }
}
