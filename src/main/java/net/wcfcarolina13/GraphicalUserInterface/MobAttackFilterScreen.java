package net.wcfcarolina13.GraphicalUserInterface;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.Click;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;
import net.minecraft.util.math.MathHelper;
import net.wcfcarolina13.GameAI.services.MobAttackFilterPolicy;
import net.wcfcarolina13.network.RequestMobAttackFilterPayload;
import net.wcfcarolina13.network.SaveMobAttackFilterPayload;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Per-bot mob attack filter screen.
 *
 * <p>Separate from the Attack Named Mobs toggle. Mobs marked IGNORED are never attacked by this
 * bot (combat, self-defense, animal defense, guard/patrol/follow, hunting) and trigger flee when
 * they damage the bot.
 */
public class MobAttackFilterScreen extends Screen {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Type MAP_TYPE = new TypeToken<Map<String, Object>>() {}.getType();

    private static final int ROW_H = 16;
    private static final int SCROLLBAR_W = 8;
    private static final int BUTTON_H = 20;
    private static final String[] CATEGORIES = {"All", "Hostile", "Neutral", "Ignored"};

    private static volatile String lastBotName = "";
    private static volatile boolean lastAttackNamedMobs = false;
    private static volatile List<String> lastFilteredMobs = List.of();
    private static volatile List<MobAttackFilterPolicy.MobEntry> lastCatalog = MobAttackFilterPolicy.DEFAULT_CATALOG;
    private static volatile long stateRevision = 0L;

    public static void applyFilterJson(String json) {
        if (json == null || json.isBlank()) return;
        try {
            Map<String, Object> parsed = GSON.fromJson(json, MAP_TYPE);
            if (parsed == null) return;
            String bot = parsed.get("botName") instanceof String s ? s : "";
            boolean attackNamed = parsed.get("attackNamedMobs") instanceof Boolean b && b;
            List<String> filtered = parsed.get("filteredMobs") instanceof List<?> list
                    ? list.stream().filter(o -> o instanceof String).map(o -> (String) o).toList()
                    : List.of();
            List<MobAttackFilterPolicy.MobEntry> catalog = new ArrayList<>();
            if (parsed.get("catalog") instanceof List<?> catList) {
                for (Object item : catList) {
                    if (!(item instanceof Map<?, ?> map)) continue;
                    String id = map.get("id") instanceof String s ? s : "";
                    String label = map.get("label") instanceof String s ? s : id;
                    String category = map.get("category") instanceof String s ? s : "Hostile";
                    if (!id.isBlank()) {
                        catalog.add(new MobAttackFilterPolicy.MobEntry(id, label, category));
                    }
                }
            }
            lastBotName = bot;
            lastAttackNamedMobs = attackNamed;
            lastFilteredMobs = MobAttackFilterPolicy.sanitizeFilterList(filtered);
            lastCatalog = catalog.isEmpty() ? MobAttackFilterPolicy.mergedCatalog(lastFilteredMobs) : List.copyOf(catalog);
            stateRevision++;
        } catch (Exception ignored) {
        }
    }

    private final Screen parent;
    private final String botTarget;
    private final Set<String> filteredMobs = new LinkedHashSet<>();
    private List<MobAttackFilterPolicy.MobEntry> catalog = MobAttackFilterPolicy.DEFAULT_CATALOG;
    private boolean attackNamedMobs = false;
    private long appliedRevision = -1L;

    private TextFieldWidget searchField;
    private ButtonWidget categoryBtn;
    private int categoryIndex = 0;
    private int scroll = 0;
    private boolean draggingThumb = false;
    private double dragAnchorY = 0.0;
    private int dragStartScroll = 0;

    public MobAttackFilterScreen(Screen parent, String botTarget) {
        super(Text.literal("Mob Attack Filter"));
        this.parent = parent;
        this.botTarget = botTarget == null ? "" : botTarget.trim();
    }

    private int panelW() {
        return UiFitPolicy.popupExtent(300, this.width, 16);
    }

    private int panelX() {
        return (this.width - panelW()) / 2;
    }

    @Override
    protected void init() {
        syncFromServerSnapshot();

        int pw = panelW();
        int px = panelX();
        int y = 26;

        // Row 1: Search field + Category filter button
        int catW = 86;
        int searchW = Math.max(80, pw - catW - 6);
        String prevSearch = this.searchField != null ? this.searchField.getText() : "";
        this.searchField = new TextFieldWidget(this.textRenderer, px, y, searchW, 18, Text.literal("Search mobs"));
        this.searchField.setMaxLength(64);
        this.searchField.setPlaceholder(Text.literal("Search mob name or id..."));
        this.searchField.setText(prevSearch);
        this.searchField.setChangedListener(s -> this.scroll = 0);
        this.addDrawableChild(this.searchField);

        this.categoryBtn = ButtonWidget.builder(Text.literal("Show: " + CATEGORIES[categoryIndex]), btn -> {
            categoryIndex = (categoryIndex + 1) % CATEGORIES.length;
            btn.setMessage(Text.literal("Show: " + CATEGORIES[categoryIndex]));
            scroll = 0;
        }).dimensions(px + searchW + 6, y - 1, catW, BUTTON_H).build();
        this.categoryBtn.setTooltip(Tooltip.of(Text.literal("Filter the list by All, Hostile, Neutral, or Ignored mobs")));
        this.addDrawableChild(this.categoryBtn);

        // Row 2: Clear All + Close
        y += 24;
        int halfW = (pw - 6) / 2;
        ButtonWidget clearBtn = ButtonWidget.builder(Text.literal("Allow All (Clear Filter)"), btn -> {
            filteredMobs.clear();
            saveConfig();
        }).dimensions(px, y, halfW, BUTTON_H).build();
        clearBtn.setTooltip(Tooltip.of(Text.literal("Remove every mob from this bot's ignore list")));
        this.addDrawableChild(clearBtn);

        ButtonWidget closeBtn = ButtonWidget.builder(Text.literal("Close"), btn -> close())
                .dimensions(px + halfW + 6, y, pw - halfW - 6, BUTTON_H).build();
        this.addDrawableChild(closeBtn);

        requestRefresh();
    }

    private void requestRefresh() {
        if (!botTarget.isBlank() && ClientPlayNetworking.canSend(RequestMobAttackFilterPayload.ID)) {
            ClientPlayNetworking.send(new RequestMobAttackFilterPayload(botTarget));
        }
    }

    private void syncFromServerSnapshot() {
        long rev = stateRevision;
        if (rev == appliedRevision) return;
        if (!lastBotName.isBlank() && !botTarget.isBlank() && !lastBotName.equalsIgnoreCase(botTarget)) {
            return;
        }
        appliedRevision = rev;
        filteredMobs.clear();
        filteredMobs.addAll(lastFilteredMobs);
        catalog = lastCatalog != null && !lastCatalog.isEmpty() ? lastCatalog : MobAttackFilterPolicy.DEFAULT_CATALOG;
        attackNamedMobs = lastAttackNamedMobs;
    }

    private void saveConfig() {
        if (botTarget.isBlank() || !ClientPlayNetworking.canSend(SaveMobAttackFilterPayload.ID)) return;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("botName", botTarget);
        out.put("filteredMobs", MobAttackFilterPolicy.sanitizeFilterList(filteredMobs));
        ClientPlayNetworking.send(new SaveMobAttackFilterPayload(GSON.toJson(out)));
    }

    private List<MobAttackFilterPolicy.MobEntry> visibleEntries() {
        String query = searchField == null ? "" : searchField.getText().trim().toLowerCase(Locale.ROOT);
        String cat = CATEGORIES[categoryIndex];
        List<MobAttackFilterPolicy.MobEntry> out = new ArrayList<>();
        for (MobAttackFilterPolicy.MobEntry entry : catalog) {
            boolean ignored = filteredMobs.contains(entry.id());
            if ("Ignored".equals(cat) && !ignored) continue;
            if (("Hostile".equals(cat) || "Neutral".equals(cat)) && !cat.equalsIgnoreCase(entry.category())) continue;
            if (!query.isEmpty()) {
                boolean matches = entry.label().toLowerCase(Locale.ROOT).contains(query)
                        || entry.id().toLowerCase(Locale.ROOT).contains(query);
                if (!matches) continue;
            }
            out.add(entry);
        }
        return out;
    }

    private Rect listRect() {
        int px = panelX();
        int pw = panelW();
        // Fixed reserved policy notice region above the list (y = 74..98)
        int listY = 100;
        int listH = MathHelper.clamp(this.height - listY - 26, 60, 240);
        return new Rect(px, listY, pw, listH);
    }

    private int visibleRows(int listH) {
        return Math.max(1, (listH - 4) / ROW_H);
    }

    private Rect thumbRect(Rect list, int totalEntries, int rows) {
        int trackX = list.right() - SCROLLBAR_W - 2;
        int trackY = list.y + 2;
        int trackH = Math.max(12, list.h - 4);
        if (totalEntries <= rows) {
            return new Rect(trackX, trackY, SCROLLBAR_W, trackH);
        }
        int thumbH = Math.max(16, (int) ((long) trackH * rows / totalEntries));
        int maxScroll = Math.max(1, totalEntries - rows);
        int travel = Math.max(1, trackH - thumbH);
        int thumbY = trackY + (int) ((long) travel * scroll / maxScroll);
        return new Rect(trackX, thumbY, SCROLLBAR_W, thumbH);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
        Rect list = listRect();
        if (list.contains(mouseX, mouseY)) {
            int delta = verticalAmount > 0 ? -1 : (verticalAmount < 0 ? 1 : 0);
            if (delta != 0) {
                List<MobAttackFilterPolicy.MobEntry> entries = visibleEntries();
                int maxScroll = Math.max(0, entries.size() - visibleRows(list.h));
                scroll = MathHelper.clamp(scroll + delta, 0, maxScroll);
                return true;
            }
        }
        return super.mouseScrolled(mouseX, mouseY, horizontalAmount, verticalAmount);
    }

    @Override
    public boolean mouseClicked(Click click, boolean isInside) {
        Rect list = listRect();
        if (list.contains(click.x(), click.y())) {
            List<MobAttackFilterPolicy.MobEntry> entries = visibleEntries();
            int rows = visibleRows(list.h);
            int maxScroll = Math.max(0, entries.size() - rows);
            int trackX = list.right() - SCROLLBAR_W - 2;

            // Scrollbar click / thumb drag
            if (click.x() >= trackX - 1 && maxScroll > 0) {
                Rect thumb = thumbRect(list, entries.size(), rows);
                if (thumb.contains(click.x(), click.y())) {
                    draggingThumb = true;
                    dragAnchorY = click.y();
                    dragStartScroll = scroll;
                } else {
                    int trackY = list.y + 2;
                    int trackH = Math.max(1, list.h - 4);
                    double ratio = MathHelper.clamp((click.y() - trackY) / trackH, 0.0, 1.0);
                    scroll = MathHelper.clamp((int) Math.round(ratio * maxScroll), 0, maxScroll);
                }
                return true;
            }

            // Row click toggles ignore state
            int row = (int) ((click.y() - list.y - 2) / ROW_H);
            int idx = scroll + row;
            if (row >= 0 && idx >= 0 && idx < entries.size()) {
                String id = entries.get(idx).id();
                if (filteredMobs.contains(id)) {
                    filteredMobs.remove(id);
                } else {
                    filteredMobs.add(id);
                }
                saveConfig();
                return true;
            }
        }
        return super.mouseClicked(click, isInside);
    }

    @Override
    public boolean mouseDragged(Click click, double deltaX, double deltaY) {
        if (draggingThumb) {
            Rect list = listRect();
            List<MobAttackFilterPolicy.MobEntry> entries = visibleEntries();
            int rows = visibleRows(list.h);
            int maxScroll = Math.max(0, entries.size() - rows);
            if (maxScroll > 0) {
                int trackH = Math.max(12, list.h - 4);
                int thumbH = Math.max(16, (int) ((long) trackH * rows / entries.size()));
                int travel = Math.max(1, trackH - thumbH);
                int deltaRows = (int) Math.round(((click.y() - dragAnchorY) / travel) * maxScroll);
                scroll = MathHelper.clamp(dragStartScroll + deltaRows, 0, maxScroll);
            }
            return true;
        }
        return super.mouseDragged(click, deltaX, deltaY);
    }

    @Override
    public boolean mouseReleased(Click click) {
        if (draggingThumb) {
            draggingThumb = false;
            return true;
        }
        return super.mouseReleased(click);
    }

    @Override
    public void close() {
        MinecraftClient client = this.client;
        if (client != null) {
            client.setScreen(parent);
        }
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    @Override
    public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
        super.renderBackground(context, mouseX, mouseY, delta);
        Rect list = listRect();
        context.fill(list.x, list.y, list.right(), list.bottom(), 0xBB101010);
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        syncFromServerSnapshot();
        super.render(context, mouseX, mouseY, delta);

        int cx = this.width / 2;
        String heading = botTarget.isBlank() ? "Mob Attack Filter" : "Mob Attack Filter: " + botTarget;
        context.drawCenteredTextWithShadow(this.textRenderer, Text.literal(heading), cx, 8, 0xFFFFFFFF);

        // Reserved policy notice region (y = 74..98)
        context.drawCenteredTextWithShadow(
                this.textRenderer,
                Text.literal("Ignored mobs are never hit, and the bot flees if attacked."),
                cx, 74, 0xFFE6D7A3);
        String namedState = attackNamedMobs ? "ON" : "OFF";
        context.drawCenteredTextWithShadow(
                this.textRenderer,
                Text.literal("Separate from Attack Named Mobs (currently " + namedState + ")."),
                cx, 85, 0xFFB0B0B0);

        Rect list = listRect();
        List<MobAttackFilterPolicy.MobEntry> entries = visibleEntries();
        int rows = visibleRows(list.h);
        int maxScroll = Math.max(0, entries.size() - rows);
        scroll = MathHelper.clamp(scroll, 0, maxScroll);

        context.enableScissor(list.x + 1, list.y + 1, list.right() - SCROLLBAR_W - 3, list.bottom() - 1);
        if (entries.isEmpty()) {
            context.drawText(this.textRenderer, "No matching mobs.", list.x + 6, list.y + 6, 0xFFB8A76A, false);
        } else {
            int start = scroll;
            int end = Math.min(entries.size(), start + rows + 1);
            int y = list.y + 2;
            int contentRight = list.right() - SCROLLBAR_W - 4;
            for (int i = start; i < end; i++) {
                MobAttackFilterPolicy.MobEntry entry = entries.get(i);
                boolean ignored = filteredMobs.contains(entry.id());
                boolean hovered = mouseX >= list.x + 1 && mouseX < contentRight && mouseY >= y && mouseY < y + ROW_H;

                int bg = ignored ? (hovered ? 0x668C2D2D : 0x44722222) : (hovered ? 0x33444444 : 0x00000000);
                if (bg != 0) {
                    context.fill(list.x + 1, y, contentRight, y + ROW_H, bg);
                }

                String badge = ignored ? "[IGNORE] " : "[ATTACK] ";
                int badgeColor = ignored ? 0xFFFF7A7A : 0xFF8BE07B;
                context.drawText(this.textRenderer, badge, list.x + 4, y + 4, badgeColor, false);
                int badgeW = this.textRenderer.getWidth(badge);
                int nameColor = ignored ? 0xFFFFD0D0 : 0xFFE6E6E6;
                context.drawText(this.textRenderer, entry.label(), list.x + 4 + badgeW, y + 4, nameColor, false);

                String catTag = entry.category();
                int catW = this.textRenderer.getWidth(catTag);
                if (list.x + 8 + badgeW + this.textRenderer.getWidth(entry.label()) + catW < contentRight) {
                    context.drawText(this.textRenderer, catTag, contentRight - catW - 4, y + 4, 0xFF909090, false);
                }
                y += ROW_H;
            }
        }
        context.disableScissor();

        // Scrollbar track + draggable thumb
        int trackX = list.right() - SCROLLBAR_W - 2;
        context.fill(trackX, list.y + 2, trackX + SCROLLBAR_W, list.bottom() - 2, 0x66303030);
        Rect thumb = thumbRect(list, entries.size(), rows);
        int thumbColor = draggingThumb ? 0xFFD8D8D8 : (maxScroll > 0 ? 0xFFA0A0A0 : 0xFF555555);
        context.fill(thumb.x, thumb.y, thumb.right(), thumb.bottom(), thumbColor);

        int count = filteredMobs.size();
        String footer = count == 0
                ? "0 mobs ignored. Click any mob to stop this bot from attacking it."
                : count + " mob type" + (count == 1 ? "" : "s") + " ignored. Click to toggle.";
        context.drawCenteredTextWithShadow(this.textRenderer, Text.literal(footer), cx, list.bottom() + 6, 0xFFB0B0B0);
    }

    private record Rect(int x, int y, int w, int h) {
        int right() { return x + w; }
        int bottom() { return y + h; }
        boolean contains(double px, double py) {
            return px >= x && px < x + w && py >= y && py < y + h;
        }
    }
}
