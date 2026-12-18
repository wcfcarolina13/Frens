package net.wcfcarolina13.GraphicalUserInterface;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.input.KeyInput;
import net.minecraft.text.Text;
import net.wcfcarolina13.Frens;
import net.wcfcarolina13.ui.ClientVoicePrefs;
import net.wcfcarolina13.ui.SoulVoiceClientPlayer;

/**
 * "My Voices": the fren-voice settings any player can change for themselves, op or not, with or
 * without a fren of their own. Opened from the Guide's footer and from the Admin tab.
 *
 * <ul>
 *   <li><b>Soul Chat voices</b>: mutes spoken Soul Chat replies on this client only
 *       ({@link ClientVoicePrefs}). Text still shows. Nothing is sent to the server.</li>
 *   <li><b>Scripted voice categories</b>: the existing per-category screen. On someone else's
 *       server it changes only this player's mask; in your own world it is the world setting.</li>
 * </ul>
 */
public class MyVoicesScreen extends Screen {

    private static final int POPUP_WIDTH = 300;
    private static final int POPUP_HEIGHT = 132;
    private static final int PAD = 10;

    private final Screen parent;

    public MyVoicesScreen(Screen parent) {
        super(Text.literal("§bMy Voices"));
        this.parent = parent;
    }

    private int popupW() { return UiFitPolicy.popupExtent(POPUP_WIDTH, this.width, 16); }
    private int popupH() { return UiFitPolicy.popupExtent(POPUP_HEIGHT, this.height, 8); }

    /** True on someone else's server (LAN guest or dedicated server), where changes are only yours. */
    private static boolean onOtherServer() {
        return Frens.CONFIG != null && Frens.CONFIG.isRemoteAuthoritative();
    }

    @Override
    protected void init() {
        int cx = (this.width - popupW()) / 2;
        int cy = UiFitPolicy.popupOrigin(this.height, popupH());
        int btnW = popupW() - PAD * 2;

        ButtonWidget soul = ButtonWidget.builder(soulLabel(), b -> toggleSoulVoices())
                .dimensions(cx + PAD, cy + 30, btnW, 20)
                .build();
        soul.setTooltip(Tooltip.of(Text.literal(
                "Spoken Soul Chat replies from every fren, on your game only. Their text still shows.")));
        addDrawableChild(soul);

        ButtonWidget scripted = ButtonWidget.builder(Text.literal("Scripted voice categories >"), b -> {
                    if (this.client != null) {
                        this.client.setScreen(new ConfigureVoiceCategoriesScreen(this));
                    }
                })
                .dimensions(cx + PAD, cy + 56, btnW, 20)
                .build();
        scripted.setTooltip(Tooltip.of(Text.literal(onOtherServer()
                ? "Pre-recorded lines by category. Only changes what you hear."
                : "Pre-recorded lines by category. In your own world this is the world setting.")));
        addDrawableChild(scripted);

        addDrawableChild(ButtonWidget.builder(Text.literal("Done"), b -> close())
                .dimensions(cx + (popupW() - 80) / 2, cy + popupH() - 28, 80, 20)
                .build());
    }

    private static Text soulLabel() {
        return Text.literal(ClientVoicePrefs.isSoulVoiceMuted()
                ? "Soul Chat voices: §7Muted"
                : "Soul Chat voices: §aOn");
    }

    private void toggleSoulVoices() {
        boolean mute = !ClientVoicePrefs.isSoulVoiceMuted();
        boolean saved = ClientVoicePrefs.setSoulVoiceMuted(mute);
        if (mute) {
            SoulVoiceClientPlayer.stopAll();
        }
        Frens.LOGGER.info("[souls] Soul Chat voices {} on this client{}", mute ? "muted" : "unmuted",
                saved ? "" : " (could not save; applies until you quit)");
        this.clearChildren();
        this.init();
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        int cx = (this.width - popupW()) / 2;
        int cy = UiFitPolicy.popupOrigin(this.height, popupH());
        context.fill(cx - 1, cy - 1, cx + popupW() + 1, cy + popupH() + 1, 0xFF00CCCC);
        context.fill(cx, cy, cx + popupW(), cy + popupH(), 0xCC222222);
        context.drawCenteredTextWithShadow(this.textRenderer, this.title, this.width / 2, cy + 10, 0xFFFFFFFF);
        int noteY = cy + 82;
        String note = onOtherServer()
                ? "Only changes what you hear. Text still shows."
                : "Soul Chat voices: only your game. Text still shows.";
        for (String line : UiFitPolicy.wrap(note,
                popupW() - PAD * 2, this.textRenderer::getWidth, 2)) {
            context.drawCenteredTextWithShadow(this.textRenderer, line, this.width / 2, noteY, 0xFFAAAAAA);
            noteY += 10;
        }
        super.render(context, mouseX, mouseY, delta);
    }

    @Override
    public void close() {
        if (this.client != null) {
            this.client.setScreen(parent);
        } else {
            super.close();
        }
    }

    @Override
    public boolean keyPressed(KeyInput input) {
        int key = input != null ? input.key() : -1;
        if (key == org.lwjgl.glfw.GLFW.GLFW_KEY_ESCAPE) {
            close();
            return true;
        }
        return super.keyPressed(input);
    }

    @Override
    public boolean shouldPause() {
        return false;
    }
}
