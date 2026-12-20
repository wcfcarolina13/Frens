package net.wcfcarolina13.network;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Guards the server-authoritative sync of Protected Zone [Show]/[Hide] state.
 *
 * <p>Before 1.1.319, {@code BaseManagerScreen} read {@code ZoneVisualizerService.isViewing}
 * directly on the client. That worked by accident in singleplayer (shared JVM), but on a remote
 * server the client's visualizer map was always empty, so [Show] never flipped to [Hide] and a
 * second click sent {@code enabled=true} again instead of hiding the outline.
 */
class ZoneListViewSyncTest {
    private static final Path BASE_SCREEN = Path.of("src/main/java/net/wcfcarolina13/GraphicalUserInterface/BaseManagerScreen.java");
    private static final Path ZONE_NET = Path.of("src/main/java/net/wcfcarolina13/network/ZoneNetworkManager.java");
    private static final Path CLIENT = Path.of("src/main/java/net/wcfcarolina13/FrensClient.java");

    @Test
    void baseManagerScreenNeverReadsServerSideZoneVisualizerDirectly() throws IOException {
        String screen = flatten(BASE_SCREEN);
        assertFalse(screen.contains("ZoneVisualizerService"),
                "BaseManagerScreen must read viewing state from the server's ZoneListPayload, not server-side ZoneVisualizerService");
    }

    @Test
    void serverIncludesPerViewerStateAndPushesZoneListAfterToggle() throws IOException {
        String net = flatten(ZONE_NET);
        String toggle = block(net, "registerGlobalReceiver(ZoneToggleViewPayload.ID, (payload, context) ->");
        assertTrue(toggle.contains("sendZoneList(player);"),
                "ZoneToggleViewPayload receiver must echo the updated zone list back to the toggling player");

        String send = block(net, "public static void sendZoneList(ServerPlayerEntity player)");
        assertTrue(send.contains("ZoneVisualizerService.isViewing("),
                "sendZoneList must populate each zone's viewing flag from ZoneVisualizerService for the recipient");
    }

    @Test
    void clientClearsCachedZonesOnDisconnect() throws IOException {
        String client = flatten(CLIENT);
        String disconnect = block(client, "ClientPlayConnectionEvents.DISCONNECT.register((handler, client) ->");
        assertTrue(disconnect.contains("BaseManagerScreen.clearCachedZones()"),
                "Client disconnect must clear cached zones so viewing flags from one server never leak into the next");
    }

    @Test
    void codecRoundTripsViewingFlagAndFlipsLabelAndToggleDirection() {
        List<ZoneListCodec.ZoneEntry> sent = List.of(
                new ZoneListCodec.ZoneEntry("farm", 0, 60, 0, 10, 70, 10, "Alice", "OWNER_ONLY", false),
                new ZoneListCodec.ZoneEntry("base:home", -20, 50, -20, 20, 90, 20, "Bob", "ALLIES", true)
        );
        String json = ZoneListCodec.encode(sent);
        List<ZoneListCodec.ZoneEntry> received = ZoneListCodec.decode(json);

        assertEquals(2, received.size());
        ZoneListCodec.ZoneEntry hidden = received.get(0);
        assertFalse(hidden.viewing());
        assertEquals(ZoneListCodec.LABEL_SHOW, hidden.toggleLabel());
        assertTrue(hidden.nextToggleEnabled(), "clicking [Show] must send enabled=true");

        ZoneListCodec.ZoneEntry shown = received.get(1);
        assertTrue(shown.viewing());
        assertEquals(ZoneListCodec.LABEL_HIDE, shown.toggleLabel());
        assertFalse(shown.nextToggleEnabled(), "clicking [Hide] must send enabled=false");
    }

    @Test
    void olderServerJsonWithoutViewingFieldDefaultsToNotViewing() {
        String legacyJson = "[{\"label\":\"old\",\"minX\":1,\"minY\":2,\"minZ\":3,\"maxX\":4,\"maxY\":5,\"maxZ\":6,\"ownerName\":\"Steve\",\"accessMode\":\"OWNER_ONLY\"}]";
        List<ZoneListCodec.ZoneEntry> decoded = ZoneListCodec.decode(legacyJson);

        assertEquals(1, decoded.size());
        assertEquals("old", decoded.get(0).label());
        assertFalse(decoded.get(0).viewing());
        assertEquals(ZoneListCodec.LABEL_SHOW, decoded.get(0).toggleLabel());
    }

    @Test
    void blankMalformedOrNullEntriesDecodeSafely() {
        assertTrue(ZoneListCodec.decode(null).isEmpty());
        assertTrue(ZoneListCodec.decode("   ").isEmpty());
        assertTrue(ZoneListCodec.decode("{not-an-array").isEmpty());
        assertTrue(ZoneListCodec.decode("[null]").isEmpty());
    }

    private static String flatten(Path path) throws IOException {
        return Files.readString(path)
                .replaceAll("(?s)/\\*.*?\\*/", "")
                .replaceAll("(?m)//.*$", "")
                .replaceAll("\\s+", " ");
    }

    private static String block(String source, String marker) {
        int at = source.indexOf(marker);
        assertTrue(at >= 0, "Missing scope: " + marker);
        int start = source.indexOf('{', at);
        int depth = 1;
        for (int i = start + 1; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '{') depth++;
            if (c == '}' && --depth == 0) return source.substring(start + 1, i);
        }
        throw new AssertionError("Unclosed scope: " + marker);
    }
}
