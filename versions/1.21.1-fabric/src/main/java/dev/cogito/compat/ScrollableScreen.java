package dev.cogito.compat;

import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Minecraft 1.21.1: bridges 4-argument mouseScrolled to the shared scroll callback. */
public abstract class ScrollableScreen extends Screen {
    protected ScrollableScreen(Component title) {
        super(title);
    }

    protected abstract boolean onScroll(double mouseX, double mouseY, double scrollY);

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        return onScroll(mouseX, mouseY, scrollY) || super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }
}
