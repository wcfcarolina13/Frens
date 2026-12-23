package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FurnaceOutputOwnershipPolicyTest {

    @Test
    void playersFoodIsNotTakenWhenTheBotIsOwedNothing() {
        // #163: 5 of the player's steak in the output, a commanded cook owed nothing there.
        assertEquals(0, FurnaceOutputOwnershipPolicy.preloadTake(5, 0));
    }

    @Test
    void botTakesOnlyWhatItIsOwed() {
        assertEquals(8, FurnaceOutputOwnershipPolicy.preloadTake(13, 8));
        assertEquals(4, FurnaceOutputOwnershipPolicy.preloadTake(4, 8));
        assertEquals(0, FurnaceOutputOwnershipPolicy.preloadTake(0, 8));
    }

    @Test
    void playersIngotsAreNotTakenWhenTheBotIsOwedNothing() {
        // #163 (owner ruling, 1.1.324): an ore cook swept the player's 7 ingots with its own.
        assertEquals(0, FurnaceOutputOwnershipPolicy.preloadTake(7, 0));
        assertEquals(5, FurnaceOutputOwnershipPolicy.preloadTake(12, 5));
    }

    @Test
    void foreignOutputBlocksOnlyADifferentItem() {
        assertFalse(FurnaceOutputOwnershipPolicy.foreignOutputBlocksBatch(5, true));
        assertTrue(FurnaceOutputOwnershipPolicy.foreignOutputBlocksBatch(5, false));
        assertFalse(FurnaceOutputOwnershipPolicy.foreignOutputBlocksBatch(0, false));
    }

    @Test
    void onlyTheBotsShareOfTheInputIsItsOwn() {
        // The player's gold ore, and ore of a kind the bot loaded nothing of.
        assertEquals(0, FurnaceOutputOwnershipPolicy.ownInput(false, 8, 5, 0));
        assertEquals(0, FurnaceOutputOwnershipPolicy.ownInput(true, 8, 0, 0));
        // The player added 3 to the bot's 5.
        assertEquals(5, FurnaceOutputOwnershipPolicy.ownInput(true, 8, 5, 0));
        // 2 of the bot's 5 have cooked and are still in the output.
        assertEquals(3, FurnaceOutputOwnershipPolicy.ownInput(true, 6, 5, 2));
        assertEquals(0, FurnaceOutputOwnershipPolicy.ownInput(true, 6, 5, 9));
    }
}
