package net.wcfcarolina13.GraphicalUserInterface;

/**
 * Layout rules for the Protected Zones block of {@link BaseManagerScreen}.
 *
 * <p>The screen lays its controls out once in {@code init()}, but the zone list arrives by packet
 * afterwards (and changes when a zone is made, renamed or deleted while the screen is open).
 * Everything placed below the zone rows (the Close button and the Bases list) therefore moves by
 * the difference between the zone block's height at layout time and its height now. Before
 * 1.1.318 nothing moved: the first open after joining laid out for zero zones, the rows that
 * arrived then covered Close and the Bases list, and a click on a covered zone row went to the
 * Bases list instead.
 *
 * <p>No Minecraft types, so the arithmetic is unit-tested directly.
 */
public final class BaseManagerZoneLayout {

    /** Height of one zone entry: a label line plus the [Show] [Rename] [Delete] line. */
    public static final int ZONE_ROW_H = 32;
    /** Height of the "No protected zones." line. */
    public static final int EMPTY_H = 12;
    /** Offset of the [Show] [Rename] [Delete] line inside a zone row, and its clickable height. */
    public static final int ACTION_LINE_OFFSET = 14;
    public static final int ACTION_LINE_H = 10;

    private BaseManagerZoneLayout() {
    }

    /** Height of the zone block for {@code zoneCount} zones. */
    public static int listHeight(int zoneCount) {
        return zoneCount <= 0 ? EMPTY_H : zoneCount * ZONE_ROW_H;
    }

    /**
     * Where a control laid out at {@code builtRelY} sits now. Controls above the zone block never
     * move; controls below it move with the block's height change.
     */
    public static int liveRelY(int builtRelY, boolean belowZoneList, int builtZoneCount, int liveZoneCount) {
        if (!belowZoneList) {
            return builtRelY;
        }
        return builtRelY + listHeight(liveZoneCount) - listHeight(builtZoneCount);
    }

    /**
     * Index of the zone whose action line contains {@code y}, or -1. Rows outside the visible
     * content area ({@code viewTop}..{@code viewBottom}) are clipped when drawn and never take a click.
     */
    public static int actionRowAt(double y, int zonesTopY, int zoneCount, int viewTop, int viewBottom) {
        if (zoneCount <= 0 || y < viewTop || y >= viewBottom) {
            return -1;
        }
        for (int i = 0; i < zoneCount; i++) {
            int lineY = zonesTopY + i * ZONE_ROW_H + ACTION_LINE_OFFSET;
            if (y >= lineY && y <= lineY + ACTION_LINE_H) {
                return i;
            }
        }
        return -1;
    }
}
