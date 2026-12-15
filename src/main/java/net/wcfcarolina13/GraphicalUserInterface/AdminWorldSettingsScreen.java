package net.wcfcarolina13.GraphicalUserInterface;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;
import net.wcfcarolina13.network.AdminLanGuestBotsPayload;
import net.wcfcarolina13.network.AdminMaxBaseRadiusPayload;
import net.wcfcarolina13.network.AdminSpawnWoodcutPayload;

import java.util.List;

/**
 * Admin-only screen for world-wide frens settings. Currently hosts:
 *
 * <ul>
 *   <li>Max user-settable base radius (integer, bounded by server's absolute ceiling)</li>
 *   <li>Whether bots may cut trees in the automatic Spawn base (default off)</li>
 * </ul>
 *
 * <p>Opens from the Admin tab inside {@link BotPlayerInventoryScreen}. When shown, the screen
 * queries the server (value &lt; 0 on {@link AdminMaxBaseRadiusPayload}) and the resulting
 * state payload is applied via {@link #applyState(int, int)} from the client networking
 * handler. The user can then edit the value and press "Apply" to push it back.
 */
public class AdminWorldSettingsScreen extends Screen {

    /** Kept accessible so the FrensClient S2C receiver can push state into the active screen. */
    private static AdminWorldSettingsScreen INSTANCE;

    private static final String AWAITING = "Applied. Awaiting confirmation...";

    private final Screen parent;

    private int currentMaxRadius = -1;       // -1 = unknown until server responds
    private int hardLimit = 256;             // safe default until server responds
    private TextFieldWidget radiusField;
    private ButtonWidget applyButton;
    private ButtonWidget doneButton;
    private ButtonWidget spawnWoodcutButton;
    private Boolean spawnWoodcutAllowed;     // null = unknown until server responds
    private ButtonWidget lanGuestBotsButton;
    private Boolean lanGuestBotsAllowed;     // null = unknown until server responds
    private String statusMessage = "Requesting current value from server...";

    public AdminWorldSettingsScreen(Screen parent) {
        super(Text.literal("World Settings"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        if (!net.wcfcarolina13.ui.ClientAdminCheck.isLikelyAdmin()) {
            if (this.client != null) {
                this.client.setScreen(this.parent);
            }
            return;
        }
        super.init();
        INSTANCE = this;

        int centerX = this.width / 2;
        int fieldY = this.height / 2 - 22;

        // Rows: radius field + Apply, Spawn-base toggle, Guest bots toggle, Done last (fits 342x328 at GUI scale 5).
        this.radiusField = new TextFieldWidget(this.textRenderer, centerX - 80, fieldY, 75, 20,
                Text.literal("Max base radius"));
        this.radiusField.setMaxLength(5);
        this.radiusField.setText(currentMaxRadius > 0 ? Integer.toString(currentMaxRadius) : "");
        this.radiusField.setChangedListener(s -> updateApplyState());
        this.addDrawableChild(this.radiusField);

        this.applyButton = ButtonWidget.builder(Text.literal("Apply"), b -> onApply())
                .dimensions(centerX + 5, fieldY, 75, 20)
                .build();
        this.addDrawableChild(this.applyButton);

        int toggleWidth = UiFitPolicy.popupExtent(220, this.width, 16);
        this.spawnWoodcutButton = ButtonWidget.builder(Text.literal(spawnWoodcutLabel(toggleWidth)), b -> onToggleSpawnWoodcut())
                .dimensions(centerX - toggleWidth / 2, fieldY + 28, toggleWidth, 20)
                .build();
        this.spawnWoodcutButton.active = this.spawnWoodcutAllowed != null;
        this.addDrawableChild(this.spawnWoodcutButton);

        this.lanGuestBotsButton = ButtonWidget.builder(Text.literal(lanGuestBotsLabel(toggleWidth)), b -> onToggleLanGuestBots())
                .dimensions(centerX - toggleWidth / 2, fieldY + 54, toggleWidth, 20)
                .build();
        this.lanGuestBotsButton.active = this.lanGuestBotsAllowed != null;
        this.addDrawableChild(this.lanGuestBotsButton);

        this.doneButton = ButtonWidget.builder(Text.literal("Done"), b -> close())
                .dimensions(centerX - 37, fieldY + 82, 75, 20)
                .build();
        this.addDrawableChild(this.doneButton);

        // Fire queries to the server; the S2C state handlers push authoritative values.
        ClientPlayNetworking.send(new AdminMaxBaseRadiusPayload(-1));
        ClientPlayNetworking.send(new AdminSpawnWoodcutPayload(-1));
        ClientPlayNetworking.send(new AdminLanGuestBotsPayload(-1));
        updateApplyState();
    }

    private void updateApplyState() {
        if (this.applyButton == null) return;
        Integer parsed = parseRadius(this.radiusField.getText());
        boolean ok = parsed != null && parsed >= 1 && parsed <= this.hardLimit
                && parsed != this.currentMaxRadius;
        this.applyButton.active = ok;
    }

    private static Integer parseRadius(String text) {
        if (text == null || text.isBlank()) return null;
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void onApply() {
        Integer parsed = parseRadius(this.radiusField.getText());
        if (parsed == null || parsed < 1 || parsed > this.hardLimit) {
            this.statusMessage = "Enter a whole number between 1 and " + this.hardLimit + ".";
            return;
        }
        ClientPlayNetworking.send(new AdminMaxBaseRadiusPayload(parsed));
        this.statusMessage = AWAITING;
    }

    private String spawnWoodcutLabel(int buttonWidth) {
        String state = this.spawnWoodcutAllowed == null ? "..." : (this.spawnWoodcutAllowed ? "On" : "Off");
        return UiFitPolicy.pickLabel(List.of(
                "Cut trees in the Spawn base: " + state,
                "Spawn base trees: " + state,
                "Spawn trees: " + state), buttonWidth - 8, this.textRenderer::getWidth);
    }

    private void onToggleSpawnWoodcut() {
        if (this.spawnWoodcutAllowed == null) return;
        ClientPlayNetworking.send(new AdminSpawnWoodcutPayload(this.spawnWoodcutAllowed ? 0 : 1));
        this.statusMessage = AWAITING;
    }

    /** Called by the client networking handler when the server sends the Spawn woodcut toggle. */
    public static void pushSpawnWoodcutState(boolean allowed) {
        AdminWorldSettingsScreen s = INSTANCE;
        if (s != null) {
            s.applySpawnWoodcutState(allowed);
        }
    }

    private void applySpawnWoodcutState(boolean allowed) {
        this.spawnWoodcutAllowed = allowed;
        if (AWAITING.equals(this.statusMessage)) {
            this.statusMessage = allowed ? "Bots may cut trees in the Spawn base." : "Spawn base trees are protected.";
        }
        if (this.spawnWoodcutButton != null) {
            this.spawnWoodcutButton.active = true;
            this.spawnWoodcutButton.setMessage(Text.literal(spawnWoodcutLabel(this.spawnWoodcutButton.getWidth())));
        }
    }

    private String lanGuestBotsLabel(int buttonWidth) {
        String state = this.lanGuestBotsAllowed == null ? "..." : (this.lanGuestBotsAllowed ? "On" : "Off");
        return UiFitPolicy.pickLabel(List.of(
                "Guest bots (LAN/non-op): " + state,
                "Guest bots (own only): " + state,
                "Guest bots: " + state), buttonWidth - 8, this.textRenderer::getWidth);
    }

    private void onToggleLanGuestBots() {
        if (this.lanGuestBotsAllowed == null) return;
        ClientPlayNetworking.send(new AdminLanGuestBotsPayload(this.lanGuestBotsAllowed ? 0 : 1));
        this.statusMessage = AWAITING;
    }

    /** Called by the client networking handler when the server sends the LAN guest bots toggle. */
    public static void pushLanGuestBotsState(boolean allowed) {
        AdminWorldSettingsScreen s = INSTANCE;
        if (s != null) {
            s.applyLanGuestBotsState(allowed);
        }
    }

    private void applyLanGuestBotsState(boolean allowed) {
        this.lanGuestBotsAllowed = allowed;
        if (AWAITING.equals(this.statusMessage)) {
            this.statusMessage = allowed
                    ? "Guests may spawn and command their own frens."
                    : "Guests cannot spawn or use /bot commands.";
        }
        if (this.lanGuestBotsButton != null) {
            this.lanGuestBotsButton.active = true;
            this.lanGuestBotsButton.setMessage(Text.literal(lanGuestBotsLabel(this.lanGuestBotsButton.getWidth())));
        }
    }

    /** Called by the client networking handler when the server sends current state. */
    public static void pushState(int current, int hardLimit) {
        AdminWorldSettingsScreen s = INSTANCE;
        if (s != null) {
            s.applyState(current, hardLimit);
        }
    }

    private void applyState(int current, int hardLimit) {
        this.currentMaxRadius = current;
        this.hardLimit = hardLimit;
        if (this.radiusField != null) {
            String typed = this.radiusField.getText();
            // Only overwrite the field if the user hasn't started editing a different value.
            if (typed == null || typed.isBlank()) {
                this.radiusField.setText(Integer.toString(current));
            }
        }
        this.statusMessage = "Current: " + current + " (limit " + hardLimit + ").";
        updateApplyState();
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        // Manual dim instead of renderBackground() to avoid double-blur crash
        // ("Can only blur once per frame", same fix as AdminPlayerSettingsScreen).
        context.fill(0, 0, this.width, this.height, 0xD0101010);
        super.render(context, mouseX, mouseY, delta);

        int centerX = this.width / 2;
        int titleY = this.height / 2 - 72;
        context.drawCenteredTextWithShadow(this.textRenderer, this.title, centerX, titleY, 0xFFFFFFFF);
        context.drawCenteredTextWithShadow(this.textRenderer,
                Text.literal("Max base radius (blocks)"), centerX, titleY + 20, 0xFFCCCCCC);
        if (this.statusMessage != null) {
            context.drawCenteredTextWithShadow(this.textRenderer,
                    Text.literal(this.statusMessage), centerX, this.height / 2 + 92, 0xFFAAAAAA);
        }
    }

    @Override
    public void close() {
        INSTANCE = null;
        if (this.client != null) {
            this.client.setScreen(this.parent);
        }
    }

    @Override
    public void removed() {
        super.removed();
        if (INSTANCE == this) {
            INSTANCE = null;
        }
    }
}
