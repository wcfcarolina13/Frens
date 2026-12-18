package net.wcfcarolina13.GraphicalUserInterface;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Protected Zones rows in the Bases screen. The 1.1.317 two-player check saw zone rows drawn over
 * the Close button and the Bases list, and [Show]/[Rename]/[Delete] clicks on those rows going to
 * the Bases list instead: the screen was laid out before the zone list packet arrived.
 */
class BaseManagerZoneLayoutTest {

    private static final int ZONES_TOP = 300;   // zoneListStartRelY in the real layout is ~300
    private static final int GAP = 6;           // SECTION_GAP between the zone block and Close

    /** Close's relY as buildControls() computes it for {@code builtCount} zones. */
    private static int builtCloseRelY(int builtCount) {
        return ZONES_TOP + BaseManagerZoneLayout.listHeight(builtCount) + GAP;
    }

    @Test
    void closeAndBasesListSitBelowTheZoneRowsWhenZonesArriveAfterLayout() {
        // First open after joining: the cached list is empty, the server answer brings 3 zones.
        int built = 0;
        int live = 3;
        int closeNow = BaseManagerZoneLayout.liveRelY(builtCloseRelY(built), true, built, live);
        int lastZoneRowBottom = ZONES_TOP + live * BaseManagerZoneLayout.ZONE_ROW_H;
        assertEquals(lastZoneRowBottom + GAP, closeNow, "Close must start below the last zone row");
    }

    @Test
    void anyLayoutCountAndLiveCountKeepsCloseBelowTheZones() {
        for (int built = 0; built <= 6; built++) {
            for (int live = 0; live <= 6; live++) {
                int closeNow = BaseManagerZoneLayout.liveRelY(builtCloseRelY(built), true, built, live);
                assertEquals(ZONES_TOP + BaseManagerZoneLayout.listHeight(live) + GAP, closeNow,
                        "built=" + built + " live=" + live);
            }
        }
    }

    @Test
    void controlsAboveTheZonesNeverMove() {
        assertEquals(120, BaseManagerZoneLayout.liveRelY(120, false, 0, 5));
    }

    @Test
    void emptyListKeepsItsOneLineHeight() {
        assertEquals(12, BaseManagerZoneLayout.listHeight(0));
        assertEquals(64, BaseManagerZoneLayout.listHeight(2));
    }

    @Test
    void actionLineHitFindsTheRightZone() {
        int top = 100;
        assertEquals(0, BaseManagerZoneLayout.actionRowAt(top + 14, top, 3, 0, 1000));
        assertEquals(2, BaseManagerZoneLayout.actionRowAt(top + 64 + 20, top, 3, 0, 1000));
        assertEquals(-1, BaseManagerZoneLayout.actionRowAt(top + 5, top, 3, 0, 1000), "label line is not a button");
        assertEquals(-1, BaseManagerZoneLayout.actionRowAt(top + 96 + 14, top, 3, 0, 1000), "past the last zone");
    }

    @Test
    void zoneRowsScrolledOutOfViewTakeNoClick() {
        int top = 100;
        // Row 0's action line is at y=114, but the visible content area starts at 120 (it is
        // under the header), so a click there belongs to whatever is drawn on top.
        assertEquals(-1, BaseManagerZoneLayout.actionRowAt(top + 14, top, 3, 120, 400));
        assertEquals(-1, BaseManagerZoneLayout.actionRowAt(top + 32 + 14, top, 3, 0, 140));
    }
}
