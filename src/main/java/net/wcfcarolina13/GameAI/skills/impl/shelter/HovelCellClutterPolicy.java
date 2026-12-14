package net.wcfcarolina13.GameAI.skills.impl.shelter;

/**
 * Pure classification of whether a hovel build cell is still missing (unbuilt) or holds
 * clearable surface clutter ({@code #141}).
 *
 * <p>Carpets are not replaceable in vanilla, so treating only air, replaceable blocks, leaves,
 * and snow as missing caused hovel walls to leave wool carpets in place on the ground layer and
 * build the wall above them. Mirrors {@code BotActions.placeBlockAt}'s clutter set
 * (replaceable blocks, snow/snow block, wool carpets) plus leaves.</p>
 *
 * <p>Deliberately free of {@code net.minecraft.*} types so it can be unit-tested.</p>
 */
public final class HovelCellClutterPolicy {

    private HovelCellClutterPolicy() {
    }

    /**
     * Whether a planned wall/roof/floor cell is still missing and needs a block placed.
     */
    public static boolean isMissingForBuild(boolean air, boolean replaceable, boolean leaves,
                                            boolean snow, boolean woolCarpet) {
        return air || replaceable || leaves || snow || woolCarpet;
    }

    /**
     * Whether a non-air block at a hovel site cell should be cleared as clutter before placement.
     */
    public static boolean shouldClearClutter(boolean air, boolean replaceable, boolean leaves,
                                             boolean snow, boolean woolCarpet) {
        return !air && (replaceable || leaves || snow || woolCarpet);
    }
}
