package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FurnaceOutputOwnershipPolicyTest {

    @Test
    void playersFoodIsNotTakenWhenTheBotIsOwedNothing() {
        // #163: 5 of the player's steak in the output, a commanded cook owed nothing there.
        assertEquals(0, FurnaceOutputOwnershipPolicy.preloadTake(true, 5, 0));
    }

    @Test
    void botTakesOnlyWhatItIsOwed() {
        assertEquals(8, FurnaceOutputOwnershipPolicy.preloadTake(true, 13, 8));
        assertEquals(4, FurnaceOutputOwnershipPolicy.preloadTake(true, 4, 8));
        assertEquals(0, FurnaceOutputOwnershipPolicy.preloadTake(true, 0, 8));
    }

    @Test
    void nonFoodOutputKeepsTheOldSweep() {
        assertEquals(7, FurnaceOutputOwnershipPolicy.preloadTake(false, 7, 0));
    }

    @Test
    void foreignOutputBlocksOnlyADifferentItem() {
        assertFalse(FurnaceOutputOwnershipPolicy.foreignOutputBlocksBatch(5, true));
        assertTrue(FurnaceOutputOwnershipPolicy.foreignOutputBlocksBatch(5, false));
        assertFalse(FurnaceOutputOwnershipPolicy.foreignOutputBlocksBatch(0, false));
    }
}
