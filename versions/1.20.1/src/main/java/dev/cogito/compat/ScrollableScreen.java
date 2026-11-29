package dev.cogito.compat;

import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Minecraft 1.20.1: bridges 3-argument mouseScrolled to the shared 2D scroll callback. */
public abstract class ScrollableScreen extends Screen {
    protected ScrollableScreen(Component title) {
        super(title);
    }

    protected abstract boolean onScroll(double mouseX, double mouseY, double scrollY);

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double delta) {
        return onScroll(mouseX, mouseY, delta) || super.mouseScrolled(mouseX, mouseY, delta);
    }
}
