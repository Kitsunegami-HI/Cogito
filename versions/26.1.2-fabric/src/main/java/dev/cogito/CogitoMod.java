package dev.cogito;

import com.mojang.logging.LogUtils;
import dev.cogito.compat.Canvas;
import dev.cogito.compat.Mc;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;

/** Fabric 26.1.2 client entrypoint forwarding loader callbacks to {@link CogitoClient}. */
public final class CogitoMod implements ClientModInitializer {
    public static final String MOD_ID = "cogito";
    public static final Logger LOG = LogUtils.getLogger();
    public static KeyMapping TAKEOVER_KEY;
    public static KeyMapping SETTINGS_KEY;

    @Override
    public void onInitializeClient() {
        CogitoClient.registerKeys(KeyMappingHelper::registerKeyMapping);
        ClientTickEvents.END_CLIENT_TICK.register(client -> CogitoClient.onClientTick());
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath(MOD_ID, "overlay"),
                (graphics, tickCounter) -> CogitoClient.onRenderGui(new Canvas(graphics)));
        ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) ->
                ScreenEvents.afterExtract(screen).register((s, graphics, mouseX, mouseY, tickDelta) ->
                        CogitoClient.onRenderScreen(new Canvas(graphics))));
        ClientSendMessageEvents.ALLOW_CHAT.register(message -> !CogitoClient.onChatSent(message));
        ClientReceiveMessageEvents.CHAT.register((message, signedMessage, sender, params, receptionTimestamp) ->
                CogitoClient.onChatReceived(false, message, sender == null ? null : sender.id()));
        ClientReceiveMessageEvents.GAME.register((message, overlay) ->
                CogitoClient.onChatReceived(overlay, message, null));
        ServerLifecycleEvents.SERVER_STARTED.register(CogitoClient::onServerStarted);
        Mc.onClientStopping(CogitoClient::onClientStopping);
    }
}
