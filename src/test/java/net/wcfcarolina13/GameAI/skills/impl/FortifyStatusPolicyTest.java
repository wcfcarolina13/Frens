package net.wcfcarolina13.GameAI.skills.impl;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FortifyStatusPolicyTest {

    @Test
    void excludesMoatAndClearanceFromStatus() {
        assertTrue(FortifyStatusPolicy.includeInStatus(true));
        assertFalse(FortifyStatusPolicy.includeInStatus(false));
    }

    @Test
    void foreignSolidBlockDoesNotCountAsPresent() {
        assertFalse(FortifyStatusPolicy.isStatusBlockPresent(false, false),
                "an unsatisfied foreign block must count as missing");
        assertTrue(FortifyStatusPolicy.isStatusBlockPresent(false, true),
                "a satisfied planned or fallback block counts as present");
        assertTrue(FortifyStatusPolicy.isStatusBlockPresent(true, false),
                "an ignored cavity counts as present");
    }

    @Test
    void overallAndGroupPercentHandleZeroAndBounds() {
        assertEquals(0, FortifyStatusPolicy.overallPercent(0, 0));
        assertEquals(100, FortifyStatusPolicy.groupPercent(0, 0));
        assertEquals(85, FortifyStatusPolicy.overallPercent(85, 100));
        assertEquals(100, FortifyStatusPolicy.overallPercent(100, 100));
        assertEquals(50, FortifyStatusPolicy.groupPercent(1, 2));
        assertEquals(0, FortifyStatusPolicy.overallPercent(-5, 10));
    }

    @Test
    void airTargetChecksDesiredAirBeforeCurrentAir() {
        assertEquals(Boolean.TRUE, FortifyStatusPolicy.checkAirSatisfaction(true, true, false),
                "air target satisfied by air must return true");
        assertEquals(Boolean.TRUE, FortifyStatusPolicy.checkAirSatisfaction(true, true, true),
                "air target satisfied by replaceable air must return true");
        assertEquals(Boolean.FALSE, FortifyStatusPolicy.checkAirSatisfaction(true, false, true),
                "air target holding non-air replaceable block is not yet air");
        assertEquals(Boolean.FALSE, FortifyStatusPolicy.checkAirSatisfaction(true, false, false),
                "air target holding solid block is unsatisfied");
    }

    @Test
    void solidTargetRejectsAirAndReplaceableAndContinuesForSolid() {
        assertEquals(Boolean.FALSE, FortifyStatusPolicy.checkAirSatisfaction(false, true, false));
        assertEquals(Boolean.FALSE, FortifyStatusPolicy.checkAirSatisfaction(false, true, true));
        assertEquals(Boolean.FALSE, FortifyStatusPolicy.checkAirSatisfaction(false, false, true));
        assertNull(FortifyStatusPolicy.checkAirSatisfaction(false, false, false),
                "solid target with solid current block falls through to material check");
    }
}
