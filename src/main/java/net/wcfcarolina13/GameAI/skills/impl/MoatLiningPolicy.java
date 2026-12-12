package net.wcfcarolina13.GameAI.skills.impl;

import java.util.Locale;
import java.util.Set;

/**
 * Pure moat-lining rules for {@link FortifyVillageSkill}.
 * Kept free of {@code net.minecraft.*} types so unit tests can verify natural-terrain replacement,
 * masonry preservation, and idempotent re-runs directly.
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
     * Inventory item paths the moat placement fallbacks actually place as masonry lining
     * (matches the masonry prefix of {@code STONE_BRICK_FALLBACKS} and {@code COBBLE_FALLBACKS}).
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
     * Whether a planned moat lining cell should be excavated during the moat dig phase before
     * placement starts. Solid unlined cells (natural dirt/grass/stone) are queued only when the
     * bot carries placeable masonry blocks so an empty-handed dig does not tear out the inner bank.
     */
    static boolean needsLiningDig(boolean isLining, boolean open, boolean lined, boolean hasMasonryBlocks) {
        return isLining && !open && !lined && hasMasonryBlocks;
    }

    /**
     * Whether a planned moat lining cell should be placed during the moat placement phase.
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
