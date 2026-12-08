package dev.cogito.compat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ScrollableLayout;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.Layout;
import net.minecraft.client.gui.layouts.LayoutElement;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;

import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/** Minecraft 26.1: the screen widgets whose builders differ between the supported versions. */
public final class Widgets {
    private Widgets() {}

    public static <T> CycleButton.Builder<T> cycle(Function<T, Component> text, T initial) {
        return CycleButton.builder(text, initial);
    }

    /** What is typed shows as stars. */
    public static void mask(EditBox box) {
        box.addFormatter((text, offset) -> FormattedCharSequence.forward("*".repeat(text.length()), Style.EMPTY));
    }

    public static void filter(EditBox box, Predicate<String> filter) {
        if (box instanceof FilteredEditBox filtered) {
            filtered.setTextFilter(filter);
        }
    }

    public static void addTitleHeader(HeaderAndFooterLayout layout, Component title, Font font) {
        layout.addTitleHeader(title, font);
    }

    public static int contentHeight(HeaderAndFooterLayout layout) {
        return layout.getContentHeight();
    }

    public static <T extends LayoutElement> T addToContents(HeaderAndFooterLayout layout, T child) {
        return layout.addToContents(child);
    }

    public static EditBox editBox(Font font, int width, int height, Component title) {
        return new FilteredEditBox(font, width, height, title);
    }

    private static final class FilteredEditBox extends EditBox {
        private Predicate<String> filter;
        private Consumer<String> userResponder;
        private String lastValid = "";
        private boolean reverting;

        private FilteredEditBox(Font font, int width, int height, Component title) {
            super(font, width, height, title);
            super.setResponder(this::handleValueChange);
        }

        private void setTextFilter(Predicate<String> filter) {
            this.filter = filter;
            if (filter == null || filter.test(getValue())) {
                lastValid = getValue();
            }
        }

        @Override
        public void setResponder(Consumer<String> responder) {
            this.userResponder = responder;
        }

        private void handleValueChange(String next) {
            if (reverting) {
                return;
            }
            if (filter != null && !filter.test(next)) {
                reverting = true;
                try {
                    int cursor = Math.min(getCursorPosition(), lastValid.length());
                    super.setValue(lastValid);
                    setCursorPosition(cursor);
                    setHighlightPos(cursor);
                } finally {
                    reverting = false;
                }
                return;
            }
            lastValid = next;
            if (userResponder != null) {
                userResponder.accept(next);
            }
        }
    }

    public static Box vertical(int spacing) {
        return new Box(LinearLayout.vertical().spacing(spacing));
    }

    public static Box horizontal(int spacing) {
        return new Box(LinearLayout.horizontal().spacing(spacing));
    }

    public static final class Box implements Layout {
        private final LinearLayout layout;

        private Box(LinearLayout layout) {
            this.layout = layout;
        }

        public void alignLeft() {
            layout.defaultCellSetting().alignHorizontallyLeft();
        }

        public <T extends LayoutElement> T addChild(T child) {
            return layout.addChild(child);
        }

        @Override
        public void arrangeElements() {
            layout.arrangeElements();
        }

        @Override
        public void visitChildren(Consumer<LayoutElement> visitor) {
            layout.visitChildren(visitor);
        }

        @Override
        public void visitWidgets(Consumer<AbstractWidget> visitor) {
            layout.visitWidgets(visitor);
        }

        @Override
        public void setX(int x) {
            layout.setX(x);
        }

        @Override
        public void setY(int y) {
            layout.setY(y);
        }

        @Override
        public int getX() {
            return layout.getX();
        }

        @Override
        public int getY() {
            return layout.getY();
        }

        @Override
        public int getWidth() {
            return layout.getWidth();
        }

        @Override
        public int getHeight() {
            return layout.getHeight();
        }
    }

    /** A layout that scrolls its content when it is taller than the room it has; the game's own scroll area. */
    public static final class Scroller extends ScrollableLayout {
        public Scroller(Minecraft minecraft, Layout content, int maxHeight) {
            super(minecraft, content, maxHeight);
        }

        /** Lays the content out again for this much room. */
        public void fit(int maxHeight) {
            arrangeElements();
            setMaxHeight(maxHeight);
        }

        /** The game's scroll area takes the wheel itself, so the screen need not pass it on. */
        public boolean scrolled(double mouseX, double mouseY, double amount) {
            return false;
        }
    }
}
