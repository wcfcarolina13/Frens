package net.wcfcarolina13.network;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.List;

/**
 * Minecraft-free wire representation and [Show]/[Hide] toggle helpers for the Protected Zones list
 * sent in {@link ZoneListPayload}.
 *
 * <p>The {@code viewing} flag is computed on the server per recipient from
 * {@code ZoneVisualizerService} and pushed back after every toggle, so remote clients never read
 * their own (empty) server-side visualizer state.
 */
public final class ZoneListCodec {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Type ENTRY_LIST_TYPE = new TypeToken<List<ZoneEntry>>() {}.getType();

    public static final String LABEL_SHOW = "\u00A7a[Show]";
    public static final String LABEL_HIDE = "\u00A7e[Hide]";

    private ZoneListCodec() {
    }

    public record ZoneEntry(String label, int minX, int minY, int minZ,
                            int maxX, int maxY, int maxZ,
                            String ownerName, String accessMode,
                            boolean viewing) {
        public String toggleLabel() {
            return showHideLabel(viewing);
        }

        public boolean nextToggleEnabled() {
            return nextToggleState(viewing);
        }
    }

    public static String encode(List<ZoneEntry> zones) {
        return GSON.toJson(zones != null ? zones : List.of());
    }

    public static List<ZoneEntry> decode(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<ZoneEntry> parsed = GSON.fromJson(json, ENTRY_LIST_TYPE);
            if (parsed == null) {
                return List.of();
            }
            return parsed.stream().filter(z -> z != null).toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    public static String showHideLabel(boolean viewing) {
        return viewing ? LABEL_HIDE : LABEL_SHOW;
    }

    public static boolean nextToggleState(boolean viewing) {
        return !viewing;
    }
}
