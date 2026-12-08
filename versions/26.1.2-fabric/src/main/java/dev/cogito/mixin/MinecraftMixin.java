package dev.cogito.mixin;

import dev.cogito.CogitoClient;
import dev.cogito.control.Control;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Keeps the AI running while the window is in the background, advances per-frame virtual input,
 * and prevents the AI from opening screens that hold secrets or external links.
 */
@Mixin(Minecraft.class)
public abstract class MinecraftMixin {
    @Inject(method = "isWindowActive", at = @At("HEAD"), cancellable = true)
    private void cogito$isWindowActive(CallbackInfoReturnable<Boolean> cir) {
        if (Control.isAi()) {
            cir.setReturnValue(true);
        }
    }

    @Inject(method = "pauseIfInactive", at = @At("HEAD"), cancellable = true)
    private void cogito$pauseIfInactive(CallbackInfo ci) {
        if (Control.isAi()) {
            ci.cancel();
        }
    }

    @Inject(method = "runTick", at = @At("HEAD"))
    private void cogito$onRenderFrame(boolean renderLevel, CallbackInfo ci) {
        if (renderLevel) {
            CogitoClient.onRenderFrame();
        }
    }

    @Inject(method = "setScreen", at = @At("HEAD"), cancellable = true)
    private void cogito$onScreenOpening(Screen newScreen, CallbackInfo ci) {
        if (CogitoClient.shouldBlockScreen(newScreen)) {
            ci.cancel();
        }
    }
}
