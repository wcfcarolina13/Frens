package net.wcfcarolina13.GameAI.skills.impl;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MoatLiningPolicyTest {

    @Test
    void rejectsNaturalTerrainAsUnlined() {
        for (String natural : new String[] {
                "dirt", "minecraft:grass_block", "coarse_dirt", "stone", "minecraft:stone",
                "deepslate", "andesite", "granite", "diorite", "gravel", "sand", "clay", "air", ""
        }) {
            assertFalse(MoatLiningPolicy.isMasonryLined(natural), natural + " must not count as lined");
        }
        assertFalse(MoatLiningPolicy.isMasonryLined(null));
    }

    @Test
    void acceptsMasonryVariantsAsLined() {
        for (String masonry : new String[] {
                "stone_bricks", "minecraft:stone_bricks", "mossy_stone_bricks", "cracked_stone_bricks",
                "chiseled_stone_bricks", "cobblestone", "minecraft:cobblestone", "mossy_cobblestone",
                "cobbled_deepslate", "deepslate_bricks", "deepslate_tiles", "polished_deepslate"
        }) {
            assertTrue(MoatLiningPolicy.isMasonryLined(masonry), masonry + " must count as lined");
        }
    }

    @Test
    void placeableMoatMasonryMatchesFallbackMasonryItems() {
        assertTrue(MoatLiningPolicy.isPlaceableMoatMasonry("stone_bricks"));
        assertTrue(MoatLiningPolicy.isPlaceableMoatMasonry("minecraft:cobblestone"));
        assertTrue(MoatLiningPolicy.isPlaceableMoatMasonry("cobbled_deepslate"));
        assertFalse(MoatLiningPolicy.isPlaceableMoatMasonry("dirt"));
        assertFalse(MoatLiningPolicy.isPlaceableMoatMasonry("stone"));
        assertFalse(MoatLiningPolicy.isPlaceableMoatMasonry("oak_planks"));
    }

    @Test
    void solidNaturalLiningCellIsDugOnlyWhenBotHasMasonry() {
        assertTrue(MoatLiningPolicy.needsLiningDig(true, false, false, true),
                "unlined solid terrain with masonry in pack must be dug before placement");
        assertFalse(MoatLiningPolicy.needsLiningDig(true, false, false, false),
                "without masonry blocks do not tear out natural ground");
        assertFalse(MoatLiningPolicy.needsLiningDig(false, false, false, true),
                "non-lining blocks are not queued by lining dig");
    }

    @Test
    void alreadyLinedAndAlreadyOpenCellsAreNotReDug() {
        assertFalse(MoatLiningPolicy.needsLiningDig(true, false, true, true),
                "already masonry-lined cells must stay untouched on re-run (idempotent)");
        assertFalse(MoatLiningPolicy.needsLiningDig(true, true, false, true),
                "already-open cells do not need digging");
    }

    @Test
    void placementTargetsOnlyOpenUnlinedCells() {
        assertTrue(MoatLiningPolicy.needsLiningPlace(true, true, false));
        assertFalse(MoatLiningPolicy.needsLiningPlace(true, false, false));
        assertFalse(MoatLiningPolicy.needsLiningPlace(true, false, true));
        assertFalse(MoatLiningPolicy.needsLiningPlace(false, true, false));
    }

    @Test
    void buildBlockListSkipsSolidAndAlreadyLinedCells() {
        assertFalse(MoatLiningPolicy.shouldSkipPlacement(true, false));
        assertTrue(MoatLiningPolicy.shouldSkipPlacement(false, false));
        assertTrue(MoatLiningPolicy.shouldSkipPlacement(false, true));
        assertTrue(MoatLiningPolicy.shouldSkipPlacement(true, true));
    }
}
