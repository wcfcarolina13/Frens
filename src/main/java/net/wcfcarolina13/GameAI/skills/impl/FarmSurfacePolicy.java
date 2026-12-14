package net.wcfcarolina13.GameAI.skills.impl;

/**
 * Pure rule for which block counts as the ground surface when the farm skill grades its
 * footprint (#117).
 *
 * <p>A crop is neither air nor replaceable, so the old surface scan took a planted wheat block
 * as the ground, saw the column one block above the target height, and levelGround mined every
 * crop on an already planted farm before replanting it. Anything resting directly on farmland
 * is never the surface: the farmland under it is. That is mostly a crop or stem, but farmland
 * also survives under any non-solid block (a torch, a pressure plate, a fence gate), and those
 * are now left alone too.</p>
 *
 * <p>Deliberately free of {@code net.minecraft.*} types so it can be unit-tested.</p>
 */
public final class FarmSurfacePolicy {

    private FarmSurfacePolicy() {
    }

    /**
     * @param air             the block is air
     * @param replaceable     the block is replaceable (grass, snow layer, flowers' kin)
     * @param water           the block is water
     * @param restsOnFarmland the block directly below is farmland
     * @return whether the scan should stop here and call this block the surface
     */
    public static boolean isSurface(boolean air, boolean replaceable, boolean water, boolean restsOnFarmland) {
        if (air || replaceable || water) {
            return false;
        }
        return !restsOnFarmland;
    }
}
