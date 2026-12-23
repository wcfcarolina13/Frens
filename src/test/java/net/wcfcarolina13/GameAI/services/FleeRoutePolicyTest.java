package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import static net.wcfcarolina13.GameAI.services.FleeRoutePolicy.Cell.DEADLY;
import static net.wcfcarolina13.GameAI.services.FleeRoutePolicy.Cell.OPEN;
import static net.wcfcarolina13.GameAI.services.FleeRoutePolicy.Cell.SUPPORT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FleeRoutePolicyTest {

    private static boolean safe(FleeRoutePolicy.Cell... column) {
        return safe(FleeRoutePolicy.NO_DAMAGE_DROP, column);
    }

    private static boolean safe(int maxDrop, FleeRoutePolicy.Cell... column) {
        return FleeRoutePolicy.safeFooting(maxDrop, depth -> depth < column.length ? column[depth] : OPEN);
    }

    @Test
    void aTrenchTheBotCantClimbOutOfIsOnlyASecondChoice() {
        // Sandbox, 1.1.324: a bot fled into a two-deep moat and stood there with the golem beside it.
        assertFalse(safe(FleeRoutePolicy.WALK_BACK_DROP, OPEN, OPEN, OPEN, SUPPORT));
        assertTrue(safe(FleeRoutePolicy.WALK_BACK_DROP, OPEN, OPEN, SUPPORT), "one step down");
        assertTrue(safe(FleeRoutePolicy.NO_DAMAGE_DROP, OPEN, OPEN, OPEN, SUPPORT));
    }

    @Test
    void groundAndADropWithoutFallDamageAreSafe() {
        assertTrue(safe(OPEN, SUPPORT));
        assertTrue(safe(OPEN, OPEN, OPEN, OPEN, SUPPORT), "three blocks down");
        assertTrue(safe(SUPPORT), "water at the feet");
    }

    @Test
    void aDeeperDropIsNotSafe() {
        assertFalse(safe(OPEN, OPEN, OPEN, OPEN, OPEN, SUPPORT), "four blocks down");
        assertFalse(safe(OPEN));
    }

    @Test
    void lavaIsNotSafeAtTheFeetUnderThemOrAtTheEndOfAShortDrop() {
        assertFalse(safe(DEADLY, SUPPORT));
        assertFalse(safe(OPEN, DEADLY));
        assertFalse(safe(OPEN, OPEN, DEADLY));
        assertTrue(safe(OPEN, SUPPORT, DEADLY), "lava under solid ground");
    }

    @Test
    void aCorneredBotRunsPastTheThreatOnlyWhenNoOtherWayIsOpen() {
        assertEquals(1, FleeRoutePolicy.pick(new int[]{1, 2, 2, 0, 0, 3, 3}, 5), "away first, though shorter");
        assertEquals(6, FleeRoutePolicy.pick(new int[]{0, 0, 0, 0, 0, 1, 3}, 5));
        assertEquals(-1, FleeRoutePolicy.pick(new int[]{0, 0, 0, 0, 0, 0, 0}, 5));
        assertEquals(-1, FleeRoutePolicy.pick(new int[]{0, 0, 0, 0, 0}, 5));
        assertEquals(0, FleeRoutePolicy.pick(new int[]{3, 3, 3, 3, 3}, 5), "the first of equals");
    }

    @Test
    void aRouteEndsAtAWallAndAtUnsafeFooting() {
        assertEquals(3, FleeRoutePolicy.openBlocks(3, i -> true, i -> true));
        assertEquals(1, FleeRoutePolicy.openBlocks(3, i -> i < 2, i -> true));
        assertEquals(0, FleeRoutePolicy.openBlocks(3, i -> true, i -> false));
    }
}
