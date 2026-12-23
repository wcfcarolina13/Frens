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
        return FleeRoutePolicy.safeFooting(depth -> depth < column.length ? column[depth] : OPEN);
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
    void aRouteEndsAtAWallAndAtUnsafeFooting() {
        assertEquals(3, FleeRoutePolicy.openBlocks(3, i -> true, i -> true));
        assertEquals(1, FleeRoutePolicy.openBlocks(3, i -> i < 2, i -> true));
        assertEquals(0, FleeRoutePolicy.openBlocks(3, i -> true, i -> false));
    }
}
