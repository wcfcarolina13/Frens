package net.wcfcarolina13.GameAI.skills.impl;

import org.junit.jupiter.api.Test;

import java.util.List;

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
        assertFalse(MoatLiningPolicy.isPlaceableMoatMasonry("andesite"));
        assertFalse(MoatLiningPolicy.isPlaceableMoatMasonry("oak_planks"));
    }

    @Test
    void everyMoatLiningCandidateSatisfiesIsMasonryLinedAndExcludesNaturalFallbacks() {
        for (String type : new String[] {"MOAT_FLOOR", "MOAT_INNER_FACE", "MOAT_OVERHANG"}) {
            List<String> candidates = MoatLiningPolicy.liningCandidateIds(type);
            assertFalse(candidates.isEmpty(), type + " must have masonry candidates");
            for (String candidate : candidates) {
                assertTrue(MoatLiningPolicy.isMasonryLined(candidate),
                        type + " candidate " + candidate + " must satisfy isMasonryLined to prevent churn");
                assertTrue(MoatLiningPolicy.isPlaceableMoatMasonry(candidate),
                        type + " candidate " + candidate + " must be counted as placeable moat masonry");
            }
            assertFalse(candidates.contains("stone"), type + " must exclude natural stone");
            assertFalse(candidates.contains("andesite"), type + " must exclude andesite");
            assertFalse(candidates.contains("dirt"), type + " must exclude dirt");
        }
        assertTrue(MoatLiningPolicy.liningCandidateIds("WALL").isEmpty());
        assertTrue(MoatLiningPolicy.liningCandidateIds(null).isEmpty());
    }

    @Test
    void liningDigBudgetCapsExcavationToSpareMasonryStock() {
        assertEquals(0, MoatLiningPolicy.liningDigBudget(0, 0));
        assertEquals(1, MoatLiningPolicy.liningDigBudget(1, 0));
        assertEquals(0, MoatLiningPolicy.liningDigBudget(1, 2));
        assertEquals(15, MoatLiningPolicy.liningDigBudget(20, 5));
        assertEquals(0, MoatLiningPolicy.liningDigBudget(-3, 0));
        assertEquals(4, MoatLiningPolicy.liningDigBudget(4, -2));
    }

    @Test
    void safeLiningTargetRejectsActiveWallUndercutAndPermanentDig() {
        assertTrue(MoatLiningPolicy.isSafeLiningTarget(false, false, false));
        assertFalse(MoatLiningPolicy.isSafeLiningTarget(true, false, false),
                "cannot overlap active wall/tower/gate block");
        assertFalse(MoatLiningPolicy.isSafeLiningTarget(false, true, false),
                "cannot undercut active wall/tower/gate block at pos.up()");
        assertFalse(MoatLiningPolicy.isSafeLiningTarget(false, false, true),
                "cannot collide with permanent ditch dig cell");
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
