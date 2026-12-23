package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FurnaceOutputOwnershipPolicyTest {

    @Test
    void playersFoodIsNotTakenWhenTheBotIsOwedNothing() {
        // #163: 5 of the player's steak in the output, a commanded cook owed nothing there.
        assertEquals(0, FurnaceOutputOwnershipPolicy.ownCooked(5, 0, 0));
    }

    @Test
    void botTakesOnlyWhatItIsOwed() {
        assertEquals(8, FurnaceOutputOwnershipPolicy.ownCooked(13, 8, 0));
        assertEquals(4, FurnaceOutputOwnershipPolicy.ownCooked(4, 8, 0));
        assertEquals(0, FurnaceOutputOwnershipPolicy.ownCooked(0, 8, 0));
    }

    @Test
    void playersIngotsAreNotTakenWhenTheBotIsOwedNothing() {
        // #163 (owner ruling, 1.1.324): an ore cook swept the player's 7 ingots with its own.
        assertEquals(0, FurnaceOutputOwnershipPolicy.ownCooked(7, 0, 0));
        assertEquals(5, FurnaceOutputOwnershipPolicy.ownCooked(12, 5, 0));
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

    @Test
    void ingotsInTheOutputAreNotTheBotsWhileItsOwnOreIsStillRaw() {
        // Owed 3, all 3 still raw, 5 of the player's ingots waiting: nothing there is the bot's yet.
        assertEquals(0, FurnaceOutputOwnershipPolicy.ownCooked(5, 3, 3));
        assertEquals(1, FurnaceOutputOwnershipPolicy.ownCooked(6, 3, 2));
        assertEquals(3, FurnaceOutputOwnershipPolicy.ownCooked(8, 3, 0));
        // The player added ore on top: the bot waits longer rather than take one too many.
        assertEquals(0, FurnaceOutputOwnershipPolicy.ownCooked(6, 3, 4));
    }

    @Test
    void afterARestartTheBotTakesNothingOutOfTheFurnace() {
        java.util.UUID bot = java.util.UUID.randomUUID();
        String world = "minecraft:overworld", ore = "minecraft:raw_iron", ingot = "minecraft:iron_ingot";
        PendingCookLedger.clear();
        PendingCookLedger.record(bot, world, 7L, ore, ingot, 4, 100L);
        assertEquals(4, FurnaceOutputOwnershipPolicy.ownInput(PendingCookLedger.get(bot, world, 7L), ore, 6, ingot, 0));
        PendingCookLedger.clear(); // the ledger is in memory
        assertEquals(0, FurnaceOutputOwnershipPolicy.ownInput(PendingCookLedger.get(bot, world, 7L), ore, 6, ingot, 0));
        assertEquals(0, FurnaceOutputOwnershipPolicy.ownCooked(5, PendingCookLedger.owed(bot, world, 7L, ingot), 0));
    }

    @Test
    void theCookAsksWhatIsItsOwnBeforeItEmptiesTheInput() throws java.io.IOException {
        String src = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/net/wcfcarolina13/GameAI/services/SmeltingService.java"));
        net.wcfcarolina13.SourceText.assertBefore(src, "FurnaceOutputOwnershipPolicy.ownInput(own, itemId(input.getItem()),",
                "evacuateInput(liveBot, source, input.copyWithCount(ownInput)");
    }
}
