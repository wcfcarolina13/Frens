package net.wcfcarolina13.GameAI.services;

/**
 * Tree-canopy escape rules ({@link TreeStuckEscapeService}) that need no Minecraft types.
 */
public final class TreeStuckDropPolicy {

    /** Vanilla fall damage is fall distance minus 3: a 3-block drop is the deepest that costs nothing. */
    public static final int SAFE_DROP_HEIGHT = 3;

    private TreeStuckDropPolicy() {}

    /** Whether {@code drop} open blocks under an edge cell make it a safe walk-off. */
    public static boolean isSafeDrop(int drop) {
        return drop >= 0 && drop <= SAFE_DROP_HEIGHT;
    }

    /** How far the bot's centre may be from the column centre with its whole hitbox (half-width 0.3) inside the column. */
    public static final double CLEAR_OF_LIP = 0.2D;

    /**
     * In the air on the way to the safe-drop column ({@code tx,tz} its block coordinates): once the
     * whole hitbox is inside that column and still moving sideways, the sideways momentum is
     * dropped so the bot comes down there and not over the next, deeper column. Holding as soon
     * as the centre crossed in would leave part of the hitbox over the leaf lip, and the bot would
     * land back on it.
     */
    public static boolean holdOverTarget(double x, double z, int tx, int tz, double vx, double vz) {
        return Math.abs(x - (tx + 0.5D)) <= CLEAR_OF_LIP && Math.abs(z - (tz + 0.5D)) <= CLEAR_OF_LIP
                && (vx * vx + vz * vz) > 1.0E-6D;
    }

    /** Ticks the bot may spend edging onto one hole before it gives up on that hole. */
    public static final int HOLE_NUDGE_MAX_TICKS = 40;

    /** Fastest sideways speed, in blocks per tick, used to edge onto the hole. */
    public static final double HOLE_NUDGE_MAX_SPEED = 0.1D;

    /**
     * Standing on the ground with the cell under its block position open: the hitbox is resting on
     * the lip of a neighbouring leaf, usually over the hole the bot just broke to get down. The leaf
     * break reads "below is air" and stops, and the bot stays there (sandbox 2026-11-09, 3 of 4 runs).
     * It edges onto the hole when the support is a leaf, the drop into the hole costs no health, the
     * commander is lower down (or unknown), and this hole has not already had its time.
     *
     * @param holeDrop open cells below the feet before the first block it would land on
     * @param commanderFeetY the commander's block Y, or {@code null} when there is none
     * @param maxDrop {@link #SAFE_DROP_HEIGHT}, or deeper for a hole broken as the last resort
     */
    public static boolean shouldEdgeIntoHole(boolean onGround, boolean belowOpen, boolean supportIsLeaf,
                                             int holeDrop, int botFeetY, Integer commanderFeetY,
                                             long ticksOnThisHole, int maxDrop) {
        if (!onGround || !belowOpen || !supportIsLeaf) {
            return false;
        }
        if (holeDrop < 1 || holeDrop > maxDrop) {
            return false;
        }
        if (commanderFeetY != null && commanderFeetY >= botFeetY) {
            return false;
        }
        return ticksOnThisHole <= HOLE_NUDGE_MAX_TICKS;
    }

    /** Deepest fall the 10 s last resort accepts (it costs up to 5 HP, never more). */
    public static final int LAST_RESORT_MAX_FALL = 8;

    /**
     * A cell beside the bot where it could stand on a leaf: offset from the bot's block position
     * ({@code dy} -1, 0 or 1), the worst single fall digging down that column leaf by leaf, and how many leaves (0-2) it
     * has to break first to get its feet and head into that cell.
     */
    public record SideStep(int dx, int dy, int dz, int fall, int breaks) {
        boolean diagonal() {
            return dx != 0 && dz != 0;
        }
    }

    /**
     * Where to step before breaking a leaf, when the one under the bot is not a safe fall. At a
     * tree on a terrace edge the bot ends up on the leaves over the low side, and the leaf under it
     * opens a 6-block fall, while the leaf a block toward the trunk sits over the high side
     * (sandbox 2026-11-09: 3 HP in 4 of 6 runs). Picks the shallowest fall, then the fewest leaves
     * to break, straight before diagonal, level before a step. A step that is no safe fall is taken only as the last resort,
     * and only when it falls less than breaking straight down.
     *
     * @param belowFall the worst fall digging straight down from where the bot stands ({@link Integer#MAX_VALUE} when unsafe)
     * @param health the bot's health: a costly step leaves at least a heart
     * @return the step to take, or {@code null} to stay
     */
    public static SideStep chooseSideStep(java.util.List<SideStep> steps, int belowFall, boolean lastResort, float health) {
        if (steps == null || isSafeDrop(belowFall)) {
            return null;
        }
        SideStep best = null;
        for (SideStep s : steps) {
            if (s == null || s.fall() < 1 || s.fall() > LAST_RESORT_MAX_FALL) {
                continue;
            }
            if (best == null || s.fall() < best.fall()
                    || (s.fall() == best.fall() && rank(s) < rank(best))) {
                best = s;
            }
        }
        if (best == null) {
            return null;
        }
        if (isSafeDrop(best.fall())) {
            return best;
        }
        // A costly step must leave at least a heart: a below column that never broke (too deep or a
        // bad landing) used to keep a hurt bot on the canopy (review 2026-11-09).
        boolean survivable = health - (best.fall() - SAFE_DROP_HEIGHT) >= 2.0F;
        return lastResort && best.fall() < belowFall && survivable ? best : null;
    }

    /**
     * Whether breaking the leaf at offset {@code dx,dy,dz} from the bot spoils the column of
     * {@code held}, the shallower but costly step kept for the last resort: that leaf is the one
     * the step would stand on, or one under it. The trunk strategy broke it first and left only the
     * 6-block fall (sandbox 2026-11-09); any other leaf toward the trunk is fair game.
     */
    public static boolean breakSpoilsHeldColumn(SideStep held, int dx, int dy, int dz) {
        return held != null && dx == held.dx() && dz == held.dz() && dy < held.dy();
    }

    private static int rank(SideStep s) {
        return s.breaks() * 4 + (s.diagonal() ? 2 : 0) + Math.abs(s.dy());
    }

    /** Ticks the bot may take to step onto the chosen cell before it gives that cell up. */
    public static final int SIDE_STEP_MAX_TICKS = 60;

    /**
     * Ticks the escape may keep side-stepping: each step has {@link #SIDE_STEP_MAX_TICKS}, but
     * arriving starts a new one and a leaf cleared for a step is not timed, so nothing stopped it
     * stepping on. Counted from the first step (or leaf cleared for one) on this canopy, and again
     * from the last resort: a costly step is only allowed from then, and a cap that ran from a safe
     * step at 1.5 s would close 30 ticks after it opened.
     */
    public static final int SIDE_STEP_TOTAL_MAX_TICKS = 200;

    /**
     * @param firstSideStepTick the tick of the first side step on this canopy, or {@code null} before one
     * @param lastResortTick the tick the stuck clock reaches the last resort
     */
    public static boolean sideStepTimeLeft(Long firstSideStepTick, long lastResortTick, long now) {
        if (firstSideStepTick == null) {
            return true;
        }
        long start = now >= lastResortTick ? Math.max(firstSideStepTick, lastResortTick) : firstSideStepTick;
        return now - start <= SIDE_STEP_TOTAL_MAX_TICKS;
    }

    /**
     * Whether a follow plan requested at canopy-drop count {@code epochAtRequest} was planned from
     * the canopy the tree escape has since got the bot down from (the count moved on).
     */
    public static boolean planOutlivedCanopyDrop(long epochAtRequest, long epochNow) {
        return epochNow != epochAtRequest;
    }

    /** Whether a mode change restarts the side-step cap: only entering or leaving follow. */
    public static boolean followChangeResetsSideStepCap(boolean wasFollow, boolean isFollow) {
        return wasFollow != isFollow;
    }

    /** A cell on the way down a column, as the fall sees it. */
    public enum Cell {
        /** Air, or a plant the bot falls through (grass, a flower). */
        OPEN,
        LEAF,
        /** Ground that does no harm to land on (solid, or water). */
        SAFE,
        UNSAFE
    }

    /**
     * Whether a falling bot passes through this cell to the block under it. A plant with no
     * collision and no fluid does not stop a fall, so the landing is the block it grows on: grass or
     * a flower there used to make the column read as unsafe. A plant that hurts on contact (sweet
     * berry bush, wither rose) and fire stay a stop.
     *
     * @param plantLike a plant, or a block that can be replaced by placing another (short grass, vines, snow layer)
     */
    public static boolean fallsThrough(boolean air, boolean noCollision, boolean noFluid, boolean plantLike,
                                       boolean hurtsOnContact) {
        return air || (noCollision && noFluid && plantLike && !hurtsOnContact);
    }

    /**
     * How far the bot falls when the cell at depth 0 opens: that cell plus the open cells below,
     * onto a leaf or safe ground; {@link Integer#MAX_VALUE} when the landing is unsafe or the fall is
     * deeper than {@code maxFall}. The landing is the cell at depth {@code fall}.
     *
     * @param below the cell {@code depth} blocks under the one that opens (depth 1 and down)
     */
    public static int fallDepth(java.util.function.IntFunction<Cell> below, int maxFall) {
        int fall = 1;
        while (fall <= maxFall && below.apply(fall) == Cell.OPEN) {
            fall++;
        }
        Cell landing = below.apply(fall);
        return landing == Cell.LEAF || landing == Cell.SAFE ? fall : Integer.MAX_VALUE;
    }

    /** Sideways speed on one axis that moves the centre {@code pos} toward the column centre {@code columnCentre}. */
    public static double edgeSpeed(double pos, double columnCentre) {
        double v = (columnCentre - pos) * 0.5D;
        return Math.max(-HOLE_NUDGE_MAX_SPEED, Math.min(HOLE_NUDGE_MAX_SPEED, v));
    }
}
