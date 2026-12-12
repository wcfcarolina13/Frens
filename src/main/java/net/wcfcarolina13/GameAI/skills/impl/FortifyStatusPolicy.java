package net.wcfcarolina13.GameAI.skills.impl;

/**
 * Pure status and completion-percentage rules for {@link FortifyVillageSkill}.
 * Kept free of {@code net.minecraft.*} types so JUnit tests can exercise every branch directly.
 */
final class FortifyStatusPolicy {

    private FortifyStatusPolicy() {}

    /**
     * Only active wall/tower/gatehouse blocks belong in wall status totals, per-edge totals,
     * and red missing-block status overlays. Moat and exterior-clearance cells belong to
     * {@link FortifyMoatSkill}.
     */
    static boolean includeInStatus(boolean activeFortifyBlock) {
        return activeFortifyBlock;
    }

    /**
     * Whether a tracked status cell counts as present. Foreign solid blocks do not count as
     * present unless the layout helper considers them a satisfied planned/fallback block or the
     * cell is an ignored cavity.
     */
    static boolean isStatusBlockPresent(boolean ignoredCavity, boolean plannedBlockSatisfied) {
        return ignoredCavity || plannedBlockSatisfied;
    }

    /** Overall completion percentage (0 when nothing is planned). */
    static int overallPercent(int present, int planned) {
        if (planned <= 0) {
            return 0;
        }
        return (Math.max(0, present) * 100) / planned;
    }

    /** Per-type or per-edge completion percentage (100 when a bucket has no planned blocks). */
    static int groupPercent(int present, int planned) {
        if (planned <= 0) {
            return 100;
        }
        return (Math.max(0, present) * 100) / planned;
    }

    /**
     * Evaluate air/replaceable satisfaction before material-fallback checks.
     *
     * <p>Checks {@code desiredIsAir} BEFORE {@code currentIsAir || currentIsReplaceable} so an air
     * target satisfied by air (including cave/void air) returns {@link Boolean#TRUE} instead of
     * being short-circuited to {@link Boolean#FALSE}.
     *
     * @return {@link Boolean#TRUE} or {@link Boolean#FALSE} when air rules decide the outcome,
     *         or {@code null} when both desired and current are solid non-replaceable blocks
     */
    static Boolean checkAirSatisfaction(boolean desiredIsAir, boolean currentIsAir, boolean currentIsReplaceable) {
        if (desiredIsAir) {
            return currentIsAir;
        }
        if (currentIsAir || currentIsReplaceable) {
            return Boolean.FALSE;
        }
        return null;
    }
}
