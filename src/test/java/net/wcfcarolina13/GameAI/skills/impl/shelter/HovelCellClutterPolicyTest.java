package net.wcfcarolina13.GameAI.skills.impl.shelter;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HovelCellClutterPolicyTest {

    @Test
    void woolCarpetCountsAsMissingAndClearableClutter() {
        assertTrue(HovelCellClutterPolicy.isMissingForBuild(false, false, false, false, true));
        assertTrue(HovelCellClutterPolicy.shouldClearClutter(false, false, false, false, true));
    }

    @Test
    void airCountsAsMissingButNotClearableClutter() {
        assertTrue(HovelCellClutterPolicy.isMissingForBuild(true, false, false, false, false));
        assertFalse(HovelCellClutterPolicy.shouldClearClutter(true, false, false, false, false));
    }

    @Test
    void replaceableLeavesAndSnowCountAsMissingAndClearable() {
        assertTrue(HovelCellClutterPolicy.isMissingForBuild(false, true, false, false, false));
        assertTrue(HovelCellClutterPolicy.shouldClearClutter(false, true, false, false, false));

        assertTrue(HovelCellClutterPolicy.isMissingForBuild(false, false, true, false, false));
        assertTrue(HovelCellClutterPolicy.shouldClearClutter(false, false, true, false, false));

        assertTrue(HovelCellClutterPolicy.isMissingForBuild(false, false, false, true, false));
        assertTrue(HovelCellClutterPolicy.shouldClearClutter(false, false, false, true, false));
    }

    @Test
    void solidWallBlockIsNeitherMissingNorClearable() {
        assertFalse(HovelCellClutterPolicy.isMissingForBuild(false, false, false, false, false));
        assertFalse(HovelCellClutterPolicy.shouldClearClutter(false, false, false, false, false));
    }
}
