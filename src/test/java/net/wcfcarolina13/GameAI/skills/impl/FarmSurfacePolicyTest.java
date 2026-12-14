package net.wcfcarolina13.GameAI.skills.impl;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FarmSurfacePolicyTest {

    @Test
    void solidGroundIsSurface() {
        assertTrue(FarmSurfacePolicy.isSurface(false, false, false, false));
    }

    @Test
    void cropOnFarmlandIsNotSurface() {
        // #117: a planted crop was graded as one block of excess ground and mined.
        assertFalse(FarmSurfacePolicy.isSurface(false, false, false, true));
    }

    @Test
    void airReplaceableAndWaterAreNotSurface() {
        assertFalse(FarmSurfacePolicy.isSurface(true, false, false, false));
        assertFalse(FarmSurfacePolicy.isSurface(false, true, false, false));
        assertFalse(FarmSurfacePolicy.isSurface(false, false, true, false));
    }
}
