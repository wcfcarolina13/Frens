package net.wcfcarolina13.GameAI.services.follow;

/**
 * Pure-logic policy: when follow's door handling (door plans, door escape, stagnant door-open,
 * stagnant replan) stays switched on, versus when follow drops it for direct pursuit of a visible
 * commander ("skip the door magnet").
 *
 * <p>No Minecraft imports. Stagnation counts are follow ticks, and the follow loop runs every
 * 200 ms ({@code AutoFaceEntity.LOOP_INTERVAL_MS}), not every server tick: 3 stagnant ticks is
 * about 0.6 s of not changing block, which a walking or sprinting bot never does.
 *
 * <p>1.1.223: Jake stood ~9 s pushing into an oak fence beside a closed gate because the direct-route
 * probe only ran within 6 blocks of the nav goal. At 10+ blocks {@code directBlocked} was forced false,
 * the commander was visible through the fence, so every tick skipped the door magnet and cleared
 * the door plan and waypoints before any stuck handling could run.
 */
public final class FollowDoorPriorityPolicy {

    /** Nav-goal distance (squared) within which the direct route is always probed. */
    public static final double ALWAYS_PROBE_DIST_SQ = 36.0D;

    /** Previous-tick stagnation (follow ticks, 200 ms each) at which the probe runs at any range. */
    public static final int STAGNANT_PROBE_TICKS = 3;

    /** Stagnation (follow ticks) at which a visible commander no longer suppresses door handling. */
    public static final int STAGNANT_KEEP_DOORS_TICKS = 4;

    /** Squared distance from which the old rule skipped doors even without line of sight. */
    public static final double LONG_RANGE_DIST_SQ = 900.0D;

    /** Vertical separation (blocks) at which open-air LoS pursuit requires path planning (e.g. drop with stairs). */
    public static final double VERTICAL_GAP_PLAN_THRESHOLD = 3.0D;

    private FollowDoorPriorityPolicy() {
    }

    /**
     * Movement stagnation: follow ticks without closing on the nav goal or without changing block.
     * Consecutive blocked-ray ticks are deliberately NOT an input. A bot walking a planned route
     * keeps its direct ray blocked for many ticks while moving fine; folding that count in kept
     * door handling forced on for a moving bot (1.1.223 review). The distance counter is kept
     * beside the block counter because a bot pinned on a block boundary flickers between two
     * blocks (Jake at z 1284.95/1285.07), which resets the block counter alone.
     */
    public static int movementStagnant(int distanceStagnant, int blockStagnant) {
        return Math.max(Math.max(distanceStagnant, blockStagnant), 0);
    }

    /** {@link #shouldProbeDirectBlocked(double, int, boolean)} with no active door plan. */
    public static boolean shouldProbeDirectBlocked(double progressDistSq, int priorStagnant) {
        return shouldProbeDirectBlocked(progressDistSq, priorStagnant, false);
    }

    /**
     * Whether to raycast the direct route to the nav goal this tick.
     *
     * @param progressDistSq squared distance from the bot's block to the nav goal block
     * @param priorStagnant  the previous tick's movement stagnation ({@link #movementStagnant}); never
     *                       blocked-ray ticks
     * @param doorPlanActive a follow door plan is in progress; keep probing so the plan is not
     *                       cancelled the moment the bot starts walking toward the door
     */
    public static boolean shouldProbeDirectBlocked(double progressDistSq, int priorStagnant, boolean doorPlanActive) {
        return progressDistSq <= ALWAYS_PROBE_DIST_SQ
                || priorStagnant >= STAGNANT_PROBE_TICKS
                || doorPlanActive;
    }

    /**
     * Whether follow should drop door plans and waypoints and chase the commander directly.
     * Mirrors the pre-1.1.223 rule (never when either side is sealed; yes when the route is not
     * blocked and the commander is visible or 30+ blocks away) and adds: never while the bot has
     * been stagnant for {@link #STAGNANT_KEEP_DOORS_TICKS} or more, so the stuck handling runs.
     * {@code stagnant} is movement stagnation ({@link #movementStagnant}), never blocked-ray ticks.
     */
    public static boolean shouldSkipDoorMagnet(boolean canSee,
                                               boolean directBlocked,
                                               double targetDistSq,
                                               boolean botSealed,
                                               boolean commanderSealed,
                                               int stagnant) {
        if (botSealed || commanderSealed) {
            return false;
        }
        if (stagnant >= STAGNANT_KEEP_DOORS_TICKS) {
            return false;
        }
        return !directBlocked && (canSee || targetDistSq >= LONG_RANGE_DIST_SQ);
    }

    /**
     * Whether a clear direct ray to the commander ({@code canSee && !commanderRouteBlocked}) may
     * bypass obstacle and path planning and return early.
     *
     * <p>Never bypasses when either side is sealed. When no waypoints are active yet, also stops
     * bypassing once movement stagnates ({@link #STAGNANT_KEEP_DOORS_TICKS}) or when vertical
     * separation is at least {@link #VERTICAL_GAP_PLAN_THRESHOLD} blocks (where open-air diagonal
     * rays read clear while the dropoff guard blocks stepping off the edge). When waypoints are
     * already active, bypassing keeps the planned route (such as a staircase detour) intact.</p>
     */
    public static boolean shouldBypassObstaclesOnClearRoute(boolean botSealed,
                                                            boolean commanderSealed,
                                                            boolean hasWaypoints,
                                                            int movementStagnant,
                                                            double absDeltaY) {
        if (botSealed || commanderSealed) {
            return false;
        }
        if (!hasWaypoints && (movementStagnant >= STAGNANT_KEEP_DOORS_TICKS
                || absDeltaY >= VERTICAL_GAP_PLAN_THRESHOLD)) {
            return false;
        }
        return true;
    }

    /**
     * Whether skipping the door magnet should also discard active follow waypoints.
     *
     * <p>Preserves active waypoints when the direct route to the commander is blocked
     * ({@code commanderRouteBlocked}, even if the line to the current local waypoint is clear) or
     * when vertical separation is at least {@link #VERTICAL_GAP_PLAN_THRESHOLD} blocks, so a
     * freshly planned staircase or cliff detour is never wiped on tick 1.</p>
     */
    public static boolean shouldClearWaypointsOnDoorMagnetSkip(boolean hasWaypoints,
                                                               boolean commanderRouteBlocked,
                                                               double absDeltaY) {
        if (!hasWaypoints) {
            return false;
        }
        return !commanderRouteBlocked && absDeltaY < VERTICAL_GAP_PLAN_THRESHOLD;
    }

    /**
     * Whether follow pathfinding should plan a route when the commander is currently visible
     * ({@code canSee == true}).
     *
     * <p>Preserves stagnant-bot planning ({@link #STAGNANT_KEEP_DOORS_TICKS} ticks, for fences and
     * doors that still allow line of sight) and adds immediate planning when vertical separation is
     * at least {@link #VERTICAL_GAP_PLAN_THRESHOLD} blocks, so dropoff-bypass side oscillation at a
     * cliff edge cannot reset stagnation and starve staircase planning. Plain visible pursuit on
     * flat ground returns {@code false} at both close ({@code distSq <= 36}) and long range.</p>
     */
    public static boolean shouldPlanWhenVisible(double distSq, int stagnantTicks, double absDeltaY) {
        if (distSq < 0.0D || Double.isNaN(distSq)) {
            return false;
        }
        return stagnantTicks >= STAGNANT_KEEP_DOORS_TICKS
                || absDeltaY >= VERTICAL_GAP_PLAN_THRESHOLD;
    }
}
