package dev.cogito;

import com.mojang.logging.LogUtils;
import dev.cogito.compat.Canvas;
import dev.cogito.ui.LlmSettingsScreen;
import net.minecraft.client.KeyMapping;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientChatEvent;
import net.neoforged.neoforge.client.event.ClientChatReceivedEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import org.slf4j.Logger;

@Mod(value = CogitoMod.MOD_ID, dist = Dist.CLIENT)
public final class CogitoMod {
    public static final String MOD_ID = "cogito";
    public static final Logger LOG = LogUtils.getLogger();
    public static KeyMapping TAKEOVER_KEY;
    public static KeyMapping SETTINGS_KEY;

    public CogitoMod(IEventBus modBus, ModContainer container) {
        // The Config button in the mod list opens the model provider settings.
        container.registerExtensionPoint(IConfigScreenFactory.class, (mod, parent) -> new LlmSettingsScreen(parent));
        modBus.addListener(this::registerKeys);
        NeoForge.EVENT_BUS.addListener(this::onClientTick);
        NeoForge.EVENT_BUS.addListener(this::onRenderFrame);
        NeoForge.EVENT_BUS.addListener(this::onRenderGui);
        NeoForge.EVENT_BUS.addListener(this::onRenderScreen);
        NeoForge.EVENT_BUS.addListener(this::onScreenOpening);
        NeoForge.EVENT_BUS.addListener(this::onChatSent);
        NeoForge.EVENT_BUS.addListener(this::onChatReceived);
        NeoForge.EVENT_BUS.addListener(this::onServerStarted);
        dev.cogito.compat.Mc.onClientStopping(CogitoClient::onClientStopping);
    }

    private void onServerStarted(ServerStartedEvent event) {
        CogitoClient.onServerStarted(event.getServer());
    }

    private void registerKeys(RegisterKeyMappingsEvent event) {
        CogitoClient.registerKeys(event::register);
    }

    private void onClientTick(ClientTickEvent.Post event) {
        CogitoClient.onClientTick();
    }

    private void onRenderFrame(RenderFrameEvent.Pre event) {
        CogitoClient.onRenderFrame();
    }

    private void onRenderGui(RenderGuiEvent.Post event) {
        CogitoClient.onRenderGui(new Canvas(event.getGuiGraphics()));
    }

    private void onRenderScreen(ScreenEvent.Render.Post event) {
        CogitoClient.onRenderScreen(new Canvas(event.getGuiGraphics()));
    }

    private void onScreenOpening(ScreenEvent.Opening event) {
        if (CogitoClient.shouldBlockScreen(event.getNewScreen())) {
            event.setCanceled(true);
        }
    }

    private void onChatSent(ClientChatEvent event) {
        if (CogitoClient.onChatSent(event.getMessage())) {
            event.setCanceled(true);
        }
    }

    private void onChatReceived(ClientChatReceivedEvent event) {
        boolean overlay = event instanceof ClientChatReceivedEvent.System system && system.isOverlay();
        CogitoClient.onChatReceived(overlay, event.getMessage(), event.getSender());
    }
}
