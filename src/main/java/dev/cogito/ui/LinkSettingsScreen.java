package dev.cogito.ui;

import dev.cogito.compat.Widgets;
import dev.cogito.control.Control;
import dev.cogito.link.GameLink;
import dev.cogito.link.LinkClient;
import dev.cogito.link.LinkSettings;
import dev.cogito.llm.LlmSettings;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

import java.io.IOException;

/**
 * Where the link goes, with which token, and what the server may do (docs/link-protocol.md). For the person only: the
 * AI cannot open it, as it cannot open the model settings, because whoever has the token can give this game goals.
 */
public final class LinkSettingsScreen extends Screen {
    private static final int WIDTH = 368;
    private static final int LABEL = 110;
    private static final int FIELD = WIDTH - LABEL - 4;
    private static final int GAP = 4;

    private final @Nullable Screen parent;
    private final LinkSettings.Settings saved;
    private HeaderAndFooterLayout layout;
    private Widgets.Scroller scroller;
    private CycleButton<Boolean> enabled;
    private CycleButton<Boolean> goals;
    private CycleButton<Boolean> shareChat;
    private CycleButton<Boolean> insecureLan;
    private EditBox name;
    private EditBox url;
    private EditBox token;
    private EditBox cert;
    private MultiLineTextWidget tokenState;
    private MultiLineTextWidget statusText;
    private boolean clearToken;
    private @Nullable Component notice;

    public LinkSettingsScreen(@Nullable Screen parent) {
        super(Component.translatable("cogito.link.title"));
        this.parent = parent;
        this.saved = LinkSettings.get();
    }

    @Override
    protected void init() {
        layout = new HeaderAndFooterLayout(this, 28, 52);
        layout.addTitleHeader(title, font);

        LinearLayout body = LinearLayout.vertical().spacing(GAP);
        body.defaultCellSetting().alignHorizontallyLeft();
        body.addChild(new MultiLineTextWidget(Component.translatable("cogito.link.intro").withStyle(ChatFormatting.GRAY), font)
                .setMaxWidth(WIDTH));
        enabled = body.addChild(CycleButton.onOffBuilder(saved.enabled())
                .create(0, 0, WIDTH, 20, Component.translatable("cogito.link.enabled")));
        name = field(body, "cogito.link.name", 64, "cogito.link.name.tip");
        name.setValue(saved.name());
        url = field(body, "cogito.link.url", 512, "cogito.link.url.tip");
        url.setValue(saved.url());
        url.setHint(Component.literal("wss://agent.example.com/cogito").withStyle(ChatFormatting.DARK_GRAY));
        token = field(body, "cogito.link.token", 512, "cogito.link.token.tip");
        // What is typed shows as stars; the saved token is never put back into the box.
        Widgets.mask(token);
        token.setResponder(s -> {
            clearToken = false;
            refreshTokenState();
        });
        LinearLayout tokenRow = LinearLayout.horizontal().spacing(GAP);
        tokenState = tokenRow.addChild(new MultiLineTextWidget(Component.empty(), font).setMaxWidth(WIDTH - 90 - GAP));
        tokenRow.addChild(Button.builder(Component.translatable("cogito.link.clear_token"), b -> {
            token.setValue("");
            clearToken = true;
            refreshTokenState();
        }).width(90).build());
        body.addChild(tokenRow);
        cert = field(body, "cogito.link.cert", 100, "cogito.link.cert.tip");
        cert.setValue(saved.certSha256());
        cert.setFilter(s -> s.matches("[0-9a-fA-F:]*"));
        insecureLan = toggle(body, saved.allowInsecureLan(), "cogito.link.insecure_lan");
        goals = toggle(body, saved.goals(), "cogito.link.goals");
        shareChat = toggle(body, saved.shareChat(), "cogito.link.share_chat");
        body.addChild(new MultiLineTextWidget(Component.translatable("cogito.link.instance", LinkSettings.instanceId())
                .withStyle(ChatFormatting.GRAY), font).setMaxWidth(WIDTH));
        body.addChild(new MultiLineTextWidget(Component.translatable("cogito.link.where", LlmSettings.DIR.toString())
                .withStyle(ChatFormatting.GRAY), font).setMaxWidth(WIDTH));

        scroller = new Widgets.Scroller(minecraft, body, layout.getContentHeight());
        layout.addToContents(scroller);

        LinearLayout footer = LinearLayout.vertical().spacing(GAP);
        statusText = footer.addChild(new MultiLineTextWidget(Component.empty(), font).setMaxWidth(WIDTH).setMaxRows(2));
        LinearLayout buttons = LinearLayout.horizontal().spacing(8);
        buttons.addChild(Button.builder(Component.translatable("cogito.link.save"), b -> save()).width(150).build());
        buttons.addChild(Button.builder(Component.translatable("gui.done"), b -> onClose()).width(150).build());
        footer.addChild(buttons);
        layout.addToFooter(footer);

        layout.visitWidgets(this::addRenderableWidget);
        refreshTokenState();
        refreshStatus();
        repositionElements();
    }

    @Override
    protected void repositionElements() {
        if (layout == null) {
            return;
        }
        scroller.fit(layout.getContentHeight());
        layout.arrangeElements();
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        return (scroller != null && scroller.scrolled(mouseX, mouseY, scrollY)) || super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public void tick() {
        super.tick();
        if (Control.isAi()) {
            // Only the person may change these settings; Control closes this screen on a takeover, and this is the backstop.
            minecraft.setScreen(null);
            return;
        }
        refreshStatus();
    }

    @Override
    public void onClose() {
        minecraft.setScreen(parent);
    }

    private EditBox field(LinearLayout body, String label, int maxLength, String tip) {
        LinearLayout row = LinearLayout.horizontal().spacing(GAP);
        row.addChild(new StringWidget(LABEL, 20, Component.translatable(label), font));
        EditBox box = new EditBox(font, FIELD, 20, Component.translatable(label));
        box.setMaxLength(maxLength);
        box.setTooltip(Tooltip.create(Component.translatable(tip)));
        row.addChild(box);
        body.addChild(row);
        return box;
    }

    private CycleButton<Boolean> toggle(LinearLayout body, boolean value, String label) {
        CycleButton<Boolean> button = body.addChild(CycleButton.onOffBuilder(value)
                .create(0, 0, WIDTH, 20, Component.translatable(label)));
        button.setTooltip(Tooltip.create(Component.translatable(label + ".tip")));
        return button;
    }

    private void refreshTokenState() {
        Component state;
        if (!token.getValue().isEmpty()) {
            state = Component.translatable("cogito.link.token.new");
        } else if (clearToken || saved.token().isEmpty()) {
            state = Component.translatable(saved.token().isEmpty() ? "cogito.link.token.none" : "cogito.link.token.cleared");
        } else {
            state = Component.translatable("cogito.link.token.saved", LlmSettings.hint(saved.token()));
        }
        tokenState.setMessage(state.copy().withStyle(ChatFormatting.GRAY));
    }

    private void refreshStatus() {
        if (statusText == null) {
            return;
        }
        if (notice != null) {
            statusText.setMessage(notice);
            return;
        }
        LinkClient.Status status = GameLink.status();
        Component text = switch (status.state()) {
            case OFF -> Component.translatable("cogito.link.state.off").withStyle(ChatFormatting.GRAY);
            case CONNECTING -> Component.translatable("cogito.link.state.connecting", status.host()).withStyle(ChatFormatting.YELLOW);
            case WAITING -> Component.translatable("cogito.link.state.waiting", status.detail()).withStyle(ChatFormatting.YELLOW);
            case READY -> Component.translatable("cogito.link.state.ready", status.host()).withStyle(ChatFormatting.GREEN);
            case STOPPED -> Component.translatable("cogito.link.state.stopped", status.detail()).withStyle(ChatFormatting.RED);
        };
        statusText.setMessage(text);
    }

    private void save() {
        if (Control.isAi()) {
            return; // a click the AI made: only the person may change these settings
        }
        String newToken = !token.getValue().isEmpty() ? token.getValue().strip() : clearToken ? "" : saved.token();
        LinkSettings.Settings next = new LinkSettings.Settings(enabled.getValue(), url.getValue().strip(), newToken,
                name.getValue().strip(), insecureLan.getValue(), cert.getValue().strip(), shareChat.getValue(), goals.getValue());
        try {
            LinkSettings.save(next);
        } catch (IOException e) {
            notice = Component.translatable("cogito.link.save_failed", e.getClass().getSimpleName()).withStyle(ChatFormatting.RED);
            refreshStatus();
            return;
        }
        GameLink.reconfigure();
        // Stay, so the person sees the connection come up or fail.
        notice = null;
        minecraft.setScreen(new LinkSettingsScreen(parent));
    }
}
