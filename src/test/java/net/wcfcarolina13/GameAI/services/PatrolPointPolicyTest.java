package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PatrolPointPolicyTest {

    @Test
    void thePitFloorBesideThePatrolIsAHole() {
        // a cell of the sandbox's 2x2 pit, 3 deep: two grade sides, two pit sides
        assertTrue(PatrolPointPolicy.isHole(2, 117, 120));
        assertTrue(PatrolPointPolicy.isHole(4, 118, 120));
    }

    @Test
    void aCliffFootAndOpenGroundBelowStayAllowed() {
        assertFalse(PatrolPointPolicy.isHole(0, 116, 120));
        assertFalse(PatrolPointPolicy.isHole(1, 117, 120));
    }

    @Test
    void aTunnelOrCorridorAtTheBotsLevelStaysAllowed() {
        assertFalse(PatrolPointPolicy.isHole(2, 120, 120));
        assertFalse(PatrolPointPolicy.isHole(3, 119, 120));
        // a point above the bot is never a hole it falls into
        assertFalse(PatrolPointPolicy.isHole(2, 122, 120));
    }

    @Test
    void sixHolePointsInARowSendThePatrolToItsCentre() {
        assertFalse(PatrolPointPolicy.fallBackToCentre(5));
        assertTrue(PatrolPointPolicy.fallBackToCentre(6));
    }
}
