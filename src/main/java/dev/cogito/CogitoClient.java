package dev.cogito;

import dev.cogito.agent.AgentLoop;
import dev.cogito.agent.GameEvents;
import dev.cogito.agent.Reflexes;
import dev.cogito.compat.Canvas;
import dev.cogito.compat.Mc;
import dev.cogito.control.Control;
import dev.cogito.control.VirtualInput;
import dev.cogito.link.GameLink;
import dev.cogito.mcp.McpServer;
import dev.cogito.memory.WorldFacts;
import dev.cogito.ui.LinkSettingsScreen;
import dev.cogito.ui.LlmSettingsScreen;
import dev.cogito.ui.Overlay;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConfirmLinkScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import org.lwjgl.glfw.GLFW;

import java.util.UUID;
import java.util.function.Consumer;

/** Loader-independent client lifecycle shared across all supported Minecraft and loader versions. */
public final class CogitoClient {
    private static boolean started;

    private CogitoClient() {}

    /** Dev runs only: a second test client has no real account, so a world opened to LAN must not ask for one. */
    public static void onServerStarted(MinecraftServer server) {
        if (Boolean.getBoolean("cogito.devOfflineLan")) {
            server.setUsesAuthentication(false);
        }
    }

    public static void registerKeys(Consumer<KeyMapping> register) {
        CogitoMod.TAKEOVER_KEY = Mc.keyMapping("key.cogito.takeover", GLFW.GLFW_KEY_F8);
        register.accept(CogitoMod.TAKEOVER_KEY);
        CogitoMod.SETTINGS_KEY = Mc.keyMapping("key.cogito.settings", GLFW.GLFW_KEY_F9);
        register.accept(CogitoMod.SETTINGS_KEY);
    }

    public static void onClientTick() {
        if (!started) {
            started = true;
            Config.load();
            Control.loadLock();
            McpServer.start();
            AgentLoop.get().start();
            GameLink.start();
        }
        Minecraft mc = Minecraft.getInstance();
        while (CogitoMod.SETTINGS_KEY != null && CogitoMod.SETTINGS_KEY.consumeClick()) {
            if (!Control.isAi() && mc.screen == null) {
                mc.setScreen(new LlmSettingsScreen(null));
            }
        }
        LlmSettingsScreen.tick(mc);
        GameEvents.tick();
        AgentLoop.get().tick();
        Reflexes.tick();
        WorldFacts.tick();
    }

    /** The game is closing: the linked server hears a goodbye instead of a dropped connection. */
    public static void onClientStopping() {
        AgentLoop.onGameExit();
        GameLink.shutdown();
    }

    public static void onRenderFrame() {
        VirtualInput.onFrame();
    }

    public static void onRenderGui(Canvas canvas) {
        if (Minecraft.getInstance().screen == null) {
            Overlay.draw(canvas, false);
        }
    }

    public static void onRenderScreen(Canvas canvas) {
        Overlay.draw(canvas, true);
    }

    /** A link would leave the game, and the model settings hold the person's keys, so the AI may open neither. */
    public static boolean shouldBlockScreen(Screen newScreen) {
        if (Control.isAi() && newScreen instanceof ConfirmLinkScreen) {
            GameEvents.add("guard", "Blocked an external link while the AI was in control");
            return true;
        }
        if (Control.isAi() && newScreen instanceof LlmSettingsScreen) {
            GameEvents.add("guard", "Blocked the model settings screen while the AI was in control");
            return true;
        }
        // It holds the token, and says who may give this game goals.
        if (Control.isAi() && newScreen instanceof LinkSettingsScreen) {
            GameEvents.add("guard", "Blocked the link settings screen while the AI was in control");
            return true;
        }
        // Rebinding the takeover key would leave the person without a way back.
        if (Control.isAi() && Mc.isKeyBindsScreen(newScreen)) {
            GameEvents.add("guard", "Blocked the key binds screen while the AI was in control");
            return true;
        }
        return false;
    }

    /** "!ai <goal>" typed by the person sets a goal and hands over control; it never reaches the server. */
    public static boolean onChatSent(String rawMessage) {
        String message = rawMessage.trim();
        if (message.equals("!ai") || message.startsWith("!ai ")) {
            if (Control.isAi()) {
                // The AI's chat goes through the same sendChat, and this event fires for it too. The person's keys are
                // dropped while the AI drives, so the line came from the AI, and only the person gives goals this way.
                GameEvents.add("guard", "Ignored an !ai command sent while the AI was in control: only the person can use it");
                return true;
            }
            AgentLoop.get().onPersonCommand(message.substring(3).trim());
            return true;
        }
        return false;
    }

    public static void onChatReceived(boolean overlay, Component message, UUID sender) {
        // The line above the hotbar is not chat: a mod's HUD can refresh it many times a second, which would push every
        // real event out of what the model reads. The status function has it as action_bar.
        if (overlay) {
            return;
        }
        String text = message.getString();
        GameEvents.addUntrusted("chat", text);
        WorldFacts.heard(sender, text);
    }
}
