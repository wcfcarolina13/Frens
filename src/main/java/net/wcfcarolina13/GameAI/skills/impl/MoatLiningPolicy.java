package net.wcfcarolina13.GameAI.skills.impl;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure moat-lining rules for {@link FortifyVillageSkill}.
 * Kept free of {@code net.minecraft.*} types so unit tests can verify natural-terrain replacement,
 * masonry-only placement candidates, budgeted excavation, and idempotent re-runs directly.
 */
final class MoatLiningPolicy {

    /**
     * Block registry paths recognized as already-laid masonry lining (kept untouched on re-run).
     * Intentionally excludes natural terrain ({@code dirt}, {@code grass_block}, {@code stone},
     * {@code deepslate}, {@code andesite}, {@code gravel}, {@code sand}) so natural ground at
     * exposed lining cells gets replaced when the bot carries masonry blocks.
     */
    private static final Set<String> MASONRY_LINING_BLOCKS = Set.of(
            "stone_bricks",
            "mossy_stone_bricks",
            "cracked_stone_bricks",
            "chiseled_stone_bricks",
            "cobblestone",
            "mossy_cobblestone",
            "cobbled_deepslate",
            "deepslate_bricks",
            "cracked_deepslate_bricks",
            "deepslate_tiles",
            "cracked_deepslate_tiles",
            "polished_deepslate"
    );

    /**
     * Masonry-only placement candidate order for {@code MOAT_FLOOR}.
     * Every candidate must satisfy {@link #isMasonryLined(String)} so placement can never
     * place natural stone/andesite/dirt that a subsequent moat run would dig back out.
     */
    static final List<String> MOAT_FLOOR_CANDIDATE_IDS = List.of(
            "cobblestone",
            "cobbled_deepslate",
            "stone_bricks"
    );

    /**
     * Masonry-only placement candidate order for {@code MOAT_INNER_FACE} and {@code MOAT_OVERHANG}.
     * Every candidate must satisfy {@link #isMasonryLined(String)}.
     */
    static final List<String> MOAT_WALL_CANDIDATE_IDS = List.of(
            "stone_bricks",
            "cobblestone",
            "cobbled_deepslate"
    );

    /**
     * Inventory item paths the moat placement fallbacks actually place as masonry lining
     * (union of {@link #MOAT_FLOOR_CANDIDATE_IDS} and {@link #MOAT_WALL_CANDIDATE_IDS}).
     */
    private static final Set<String> PLACEABLE_MOAT_MASONRY_ITEMS = Set.of(
            "stone_bricks",
            "cobblestone",
            "cobbled_deepslate"
    );

    private MoatLiningPolicy() {}

    /** Strip optional namespace (e.g. {@code minecraft:}) and lowercase. */
    static String normalizeId(String blockOrItemId) {
        if (blockOrItemId == null) {
            return "";
        }
        String trimmed = blockOrItemId.trim().toLowerCase(Locale.ROOT);
        int colon = trimmed.indexOf(':');
        return colon >= 0 ? trimmed.substring(colon + 1) : trimmed;
    }

    /** True when the world block is already a masonry lining block (not natural dirt/grass/stone). */
    static boolean isMasonryLined(String blockId) {
        return MASONRY_LINING_BLOCKS.contains(normalizeId(blockId));
    }

    /** True when an inventory item can be placed as real masonry lining by the moat fallback lists. */
    static boolean isPlaceableMoatMasonry(String itemId) {
        return PLACEABLE_MOAT_MASONRY_ITEMS.contains(normalizeId(itemId));
    }

    /**
     * Masonry-only candidate registry paths for the given moat lining type name.
     * Returns an empty list for non-lining types.
     */
    static List<String> liningCandidateIds(String wallBlockTypeName) {
        if (wallBlockTypeName == null) {
            return List.of();
        }
        return switch (wallBlockTypeName) {
            case "MOAT_FLOOR" -> MOAT_FLOOR_CANDIDATE_IDS;
            case "MOAT_INNER_FACE", "MOAT_OVERHANG" -> MOAT_WALL_CANDIDATE_IDS;
            default -> List.of();
        };
    }

    /**
     * Maximum number of solid unlined lining cells to excavate in Phase 2, budgeted by available
     * masonry stock minus already-open unlined lining cells that will consume masonry first.
     */
    static int liningDigBudget(int masonryCount, int openUnlinedLiningCount) {
        if (masonryCount <= 0) {
            return 0;
        }
        int open = Math.max(0, openUnlinedLiningCount);
        return Math.max(0, masonryCount - open);
    }

    /**
     * Guard against moat lining overlapping or undercutting active wall/tower/gate blocks
     * (including a cell directly beneath an active block at {@code pos.up()}) or colliding with
     * permanent ditch dig targets.
     */
    static boolean isSafeLiningTarget(boolean inActiveWall, boolean aboveInActiveWall, boolean inPermanentDig) {
        return !inActiveWall && !aboveInActiveWall && !inPermanentDig;
    }

    /**
     * Whether a planned moat lining cell should be excavated during Phase 2 before placement starts.
     * Solid unlined cells (natural dirt/grass/stone) are queued only when the bot carries placeable
     * masonry blocks so an empty-handed dig does not tear out the inner bank.
     */
    static boolean needsLiningDig(boolean isLining, boolean open, boolean lined, boolean hasMasonryBlocks) {
        return isLining && !open && !lined && hasMasonryBlocks;
    }

    /**
     * Whether a planned moat lining cell should be placed during Phase 3.
     * Already-open cells (either freshly dug or natural gaps) need placement unless masonry-lined.
     */
    static boolean needsLiningPlace(boolean isLining, boolean open, boolean lined) {
        return isLining && open && !lined;
    }

    /**
     * Whether {@code buildBlockList} should skip a target cell: anything that is not open
     * (air/replaceable) or is already masonry-lined is left alone.
     */
    static boolean shouldSkipPlacement(boolean open, boolean lined) {
        return !open || lined;
    }
}
