package dev.cogito.compat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.layouts.GridLayout;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.Layout;
import net.minecraft.client.gui.layouts.LayoutElement;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;

import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/** Minecraft 1.20.1: screen widgets and layouts adapted to 1.20.1 constructors and GridLayout. */
public final class Widgets {
    private Widgets() {}

    public static <T> CycleButton.Builder<T> cycle(Function<T, Component> text, T initial) {
        return CycleButton.builder(text).withInitialValue(initial);
    }

    /** What is typed shows as stars. */
    public static void mask(EditBox box) {
        box.setFormatter((text, offset) -> FormattedCharSequence.forward("*".repeat(text.length()), Style.EMPTY));
    }

    public static void filter(EditBox box, Predicate<String> filter) {
        box.setFilter(filter);
    }

    public static void addTitleHeader(HeaderAndFooterLayout layout, Component title, Font font) {
        layout.addToHeader(new StringWidget(title, font));
    }

    public static int contentHeight(HeaderAndFooterLayout layout) {
        return layout.getHeight() - layout.getHeaderHeight() - layout.getFooterHeight();
    }

    public static <T extends LayoutElement> T addToContents(HeaderAndFooterLayout layout, T child) {
        // 1.20.1 HeaderAndFooterLayout defaults contentsFrame to paddingTop(30); clear it so the scroller fills the content band.
        return layout.addToContents(child, layout.newContentLayoutSettings().paddingTop(0));
    }

    public static EditBox editBox(Font font, int width, int height, Component title) {
        return new EditBox(font, 0, 0, width, height, title);
    }

    public static Box vertical(int spacing) {
        return new Box(true, spacing);
    }

    public static Box horizontal(int spacing) {
        return new Box(false, spacing);
    }

    /** A vertical or horizontal stack of layout elements, backed by GridLayout in 1.20.1. */
    public static final class Box implements Layout {
        private final GridLayout grid = new GridLayout();
        private final boolean vertical;
        private int count;

        private Box(boolean vertical, int spacing) {
            this.vertical = vertical;
            if (vertical) {
                grid.rowSpacing(spacing);
            } else {
                grid.columnSpacing(spacing);
            }
        }

        public void alignLeft() {
            grid.defaultCellSetting().alignHorizontallyLeft();
        }

        public <T extends LayoutElement> T addChild(T child) {
            int row = vertical ? count : 0;
            int col = vertical ? 0 : count;
            count++;
            return grid.addChild(child, row, col);
        }

        @Override
        public void arrangeElements() {
            grid.arrangeElements();
        }

        @Override
        public void visitChildren(Consumer<LayoutElement> visitor) {
            grid.visitChildren(visitor);
        }

        @Override
        public void visitWidgets(Consumer<AbstractWidget> visitor) {
            grid.visitWidgets(visitor);
        }

        @Override
        public void setX(int x) {
            grid.setX(x);
        }

        @Override
        public void setY(int y) {
            grid.setY(y);
        }

        @Override
        public int getX() {
            return grid.getX();
        }

        @Override
        public int getY() {
            return grid.getY();
        }

        @Override
        public int getWidth() {
            return grid.getWidth();
        }

        @Override
        public int getHeight() {
            return grid.getHeight();
        }
    }

    /**
     * A layout that scrolls its content when it is taller than the room it has. This version has no scroll area for
     * layouts, so the content moves under the wheel and the rows that do not fit entirely are hidden.
     */
    public static final class Scroller implements Layout {
        private static final int STEP = 20;

        private final Layout content;
        private int maxHeight;
        private int x;
        private int y;
        private int scroll;

        public Scroller(Minecraft minecraft, Layout content, int maxHeight) {
            this.content = content;
            this.maxHeight = maxHeight;
        }

        /** Lays the content out again for this much room. */
        public void fit(int maxHeight) {
            this.maxHeight = maxHeight;
            arrangeElements();
        }

        /** Scrolls when the wheel turns over the content; true when it did. */
        public boolean scrolled(double mouseX, double mouseY, double amount) {
            if (mouseX < x || mouseX >= x + getWidth() || mouseY < y || mouseY >= y + getHeight()) {
                return false;
            }
            int before = scroll;
            scroll = clampScroll(scroll - (int) Math.round(amount * STEP));
            if (scroll == before) {
                return false;
            }
            place();
            return true;
        }

        private int clampScroll(int value) {
            return Math.max(0, Math.min(value, Math.max(0, content.getHeight() - maxHeight)));
        }

        private void place() {
            content.setPosition(x, y - scroll);
            int bottom = y + getHeight();
            content.visitWidgets(widget -> widget.visible = widget.getY() >= y && widget.getY() + widget.getHeight() <= bottom);
        }

        @Override
        public void arrangeElements() {
            content.arrangeElements();
            scroll = clampScroll(scroll);
            place();
        }

        @Override
        public void visitChildren(Consumer<LayoutElement> visitor) {
            visitor.accept(content);
        }

        @Override
        public void visitWidgets(Consumer<AbstractWidget> visitor) {
            content.visitWidgets(visitor);
        }

        @Override
        public void setX(int x) {
            this.x = x;
            place();
        }

        @Override
        public void setY(int y) {
            this.y = y;
            place();
        }

        @Override
        public int getX() {
            return x;
        }

        @Override
        public int getY() {
            return y;
        }

        @Override
        public int getWidth() {
            return content.getWidth();
        }

        @Override
        public int getHeight() {
            return Math.min(content.getHeight(), maxHeight);
        }
    }
}
