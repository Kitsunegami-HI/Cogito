package dev.cogito;

import com.mojang.logging.LogUtils;
import dev.cogito.compat.Canvas;
import dev.cogito.ui.LlmSettingsScreen;
import net.minecraft.client.KeyMapping;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.ConfigScreenHandler;
import net.minecraftforge.client.event.ClientChatEvent;
import net.minecraftforge.client.event.ClientChatReceivedEvent;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.client.event.RenderGuiEvent;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLEnvironment;
import org.slf4j.Logger;

@Mod(CogitoMod.MOD_ID)
public final class CogitoMod {
    public static final String MOD_ID = "cogito";
    public static final Logger LOG = LogUtils.getLogger();
    public static KeyMapping TAKEOVER_KEY;
    public static KeyMapping SETTINGS_KEY;

    @SuppressWarnings("removal")
    public CogitoMod() {
        if (FMLEnvironment.dist != Dist.CLIENT) {
            return;
        }
        // The Config button in the mod list opens the model provider settings.
        ModLoadingContext.get().registerExtensionPoint(ConfigScreenHandler.ConfigScreenFactory.class,
                () -> new ConfigScreenHandler.ConfigScreenFactory((mc, parent) -> new LlmSettingsScreen(parent)));
        FMLJavaModLoadingContext.get().getModEventBus().addListener(this::registerKeys);
        IEventBus forgeBus = MinecraftForge.EVENT_BUS;
        forgeBus.addListener(this::onClientTick);
        forgeBus.addListener(this::onRenderFrame);
        forgeBus.addListener(this::onRenderGui);
        forgeBus.addListener(this::onRenderScreen);
        forgeBus.addListener(this::onScreenOpening);
        forgeBus.addListener(this::onChatSent);
        forgeBus.addListener(this::onChatReceived);
        forgeBus.addListener(this::onServerStarted);
        dev.cogito.compat.Mc.onClientStopping(CogitoClient::onClientStopping);
    }

    private void onServerStarted(ServerStartedEvent event) {
        CogitoClient.onServerStarted(event.getServer());
    }

    private void registerKeys(RegisterKeyMappingsEvent event) {
        CogitoClient.registerKeys(event::register);
    }

    private void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase == TickEvent.Phase.END) {
            CogitoClient.onClientTick();
        }
    }

    private void onRenderFrame(TickEvent.RenderTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            CogitoClient.onRenderFrame();
        }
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
