package net.wcfcarolina13.GameAI.services.follow;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FollowDoorPriorityPolicyTest {

    @Test
    void stagnantBotAtTenBlocksProbesDirectRoute() {
        assertTrue(FollowDoorPriorityPolicy.shouldProbeDirectBlocked(100.0D, 4));
    }

    @Test
    void movingBotAtTenBlocksDoesNotProbe() {
        assertFalse(FollowDoorPriorityPolicy.shouldProbeDirectBlocked(100.0D, 0));
    }

    @Test
    void nearGoalAlwaysProbes() {
        assertTrue(FollowDoorPriorityPolicy.shouldProbeDirectBlocked(30.0D, 0));
        assertTrue(FollowDoorPriorityPolicy.shouldProbeDirectBlocked(36.0D, 0));
    }

    @Test
    void probeStartsAtThreeStagnantTicks() {
        assertFalse(FollowDoorPriorityPolicy.shouldProbeDirectBlocked(100.0D, 2));
        assertTrue(FollowDoorPriorityPolicy.shouldProbeDirectBlocked(100.0D, 3));
    }

    @Test
    void activeDoorPlanKeepsProbingWhileBotWalksToTheDoor() {
        assertTrue(FollowDoorPriorityPolicy.shouldProbeDirectBlocked(100.0D, 0, true));
        assertFalse(FollowDoorPriorityPolicy.shouldProbeDirectBlocked(100.0D, 0, false));
    }

    @Test
    void stagnantBotBehindFenceKeepsDoorHandling() {
        // 21:26:00 — Jake 10.02 blocks away, commander visible through the fence, pinned for 1+ s.
        assertFalse(FollowDoorPriorityPolicy.shouldSkipDoorMagnet(true, false, 100.4D, false, false, 6));
    }

    @Test
    void movingBotWithVisibleCommanderSkipsDoorMagnet() {
        assertTrue(FollowDoorPriorityPolicy.shouldSkipDoorMagnet(true, false, 100.4D, false, false, 0));
    }

    @Test
    void skipStopsAtFourStagnantTicks() {
        assertTrue(FollowDoorPriorityPolicy.shouldSkipDoorMagnet(true, false, 100.4D, false, false, 3));
        assertFalse(FollowDoorPriorityPolicy.shouldSkipDoorMagnet(true, false, 100.4D, false, false, 4));
    }

    @Test
    void directlyBlockedNeverSkips() {
        assertFalse(FollowDoorPriorityPolicy.shouldSkipDoorMagnet(true, true, 100.4D, false, false, 0));
    }

    @Test
    void sealedSpaceNeverSkips() {
        assertFalse(FollowDoorPriorityPolicy.shouldSkipDoorMagnet(true, false, 100.4D, true, false, 0));
        assertFalse(FollowDoorPriorityPolicy.shouldSkipDoorMagnet(true, false, 100.4D, false, true, 0));
    }

    @Test
    void unseenCommanderSkipsOnlyAtLongRange() {
        assertFalse(FollowDoorPriorityPolicy.shouldSkipDoorMagnet(false, false, 400.0D, false, false, 0));
        assertTrue(FollowDoorPriorityPolicy.shouldSkipDoorMagnet(false, false, 900.0D, false, false, 0));
        assertFalse(FollowDoorPriorityPolicy.shouldSkipDoorMagnet(false, false, 900.0D, false, false, 5));
    }
    // --- 1.1.223 review: stagnation that drives the probe and the skip is movement only ---

    @Test
    void movementStagnationIgnoresBlockedRayTicks() {
        // Blocked-ray ticks are not an input: only the distance and block counters are.
        assertEquals(0, FollowDoorPriorityPolicy.movementStagnant(0, 0));
        assertEquals(5, FollowDoorPriorityPolicy.movementStagnant(5, 0));
        assertEquals(4, FollowDoorPriorityPolicy.movementStagnant(1, 4));
    }

    @Test
    void movingAlongRouteWithDirectRayBlockedAllowsSkipAndNoForcedDoorMode() {
        // A bot walking a planned route 10 blocks out: it closes on each waypoint (distance counter 0)
        // and changes block every tick or two, while the ray to the commander stays blocked for 20 ticks.
        int prior = 0;
        for (int tick = 0; tick < 20; tick++) {
            int blockedRayTicks = tick + 1; // would have reached 20; must not matter
            int movement = FollowDoorPriorityPolicy.movementStagnant(0, tick % 2);
            boolean rayBlocked = blockedRayTicks > 0;
            boolean directBlocked = FollowDoorPriorityPolicy.shouldProbeDirectBlocked(100.0D, prior, false) && rayBlocked;
            assertFalse(directBlocked, "no forced door mode at tick " + tick);
            assertTrue(FollowDoorPriorityPolicy.shouldSkipDoorMagnet(true, directBlocked, 100.4D, false, false, movement),
                    "magnet skip allowed at tick " + tick);
            prior = movement;
        }
    }

    @Test
    void botPinnedAgainstFenceGetsDoorHandlingWithinPointEightSeconds() {
        // 21:26:00 — Jake pinned at the fence ~10 blocks out, not moving; follow ticks are 200 ms.
        int prior = 0;
        int firstDoorTick = -1;
        for (int tick = 0; tick < 10 && firstDoorTick < 0; tick++) {
            int movement = FollowDoorPriorityPolicy.movementStagnant(tick, tick);
            boolean directBlocked = FollowDoorPriorityPolicy.shouldProbeDirectBlocked(100.0D, prior, false);
            boolean skip = FollowDoorPriorityPolicy.shouldSkipDoorMagnet(true, directBlocked, 100.4D, false, false, movement);
            if (!skip) {
                firstDoorTick = tick;
            }
            prior = movement;
        }
        assertTrue(firstDoorTick >= 0 && firstDoorTick <= 4, "door handling at tick " + firstDoorTick);
    }

    @Test
    void blockFlickerOnABoundaryDoesNotResetMovementStagnation() {
        // Jake flickered between z 1284.95 and 1285.07: the block counter resets, the distance counter does not.
        assertEquals(6, FollowDoorPriorityPolicy.movementStagnant(6, 0));
        assertFalse(FollowDoorPriorityPolicy.shouldSkipDoorMagnet(true, false, 100.4D, false, false,
                FollowDoorPriorityPolicy.movementStagnant(6, 0)));
    }

    // --- 8-block drop with stairs beside it: clear-route bypass, waypoint retention, vertical-gap planning ---

    @Test
    void clearRouteDoesNotBypassObstaclesAtEightBlockDropWithoutWaypoints() {
        assertFalse(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(false, false, false, 0, 8.0D));
    }

    @Test
    void clearRouteBypassesObstaclesOnFlatGroundWithoutStagnation() {
        assertTrue(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(false, false, false, 0, 0.0D));
        assertTrue(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(false, false, false, 3, 2.9D));
    }

    @Test
    void clearRouteBypassVerticalBoundaryAtThreeBlocks() {
        assertTrue(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(false, false, false, 0, 2.9D));
        assertFalse(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(false, false, false, 0, 3.0D));
    }

    @Test
    void clearRouteStopsBypassingOnFlatGroundOnceStagnantWithoutWaypoints() {
        assertTrue(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(false, false, false, 3, 0.0D));
        assertFalse(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(false, false, false, 4, 0.0D));
    }

    @Test
    void clearRoutePreservesActiveStaircaseWaypointsAtTallDrop() {
        assertTrue(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(false, false, true, 0, 8.0D));
        assertTrue(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(false, false, true, 6, 8.0D));
        assertTrue(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(false, false, true, 11, 8.0D, false));
    }

    @Test
    void clearRouteStopsBypassingActiveWaypointsWhenStagnationHitsReplanCap() {
        assertTrue(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(false, false, true, 11, 8.0D, false));
        assertFalse(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(false, false, true, 12, 8.0D, false));
        assertFalse(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(false, false, true, 12, 0.0D, false));
    }

    @Test
    void clearRouteStopsBypassingActiveWaypointsWhenCommanderMovedFar() {
        assertTrue(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(false, false, true, 0, 8.0D, false));
        assertFalse(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(false, false, true, 0, 8.0D, true));
        assertFalse(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(false, false, true, 0, 0.0D, true));
    }

    @Test
    void clearRouteNeverBypassesWhenEitherSideIsSealed() {
        assertFalse(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(true, false, false, 0, 0.0D));
        assertFalse(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(false, true, false, 0, 0.0D));
        assertFalse(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(true, false, true, 0, 8.0D));
    }

    @Test
    void doorMagnetSkipPreservesWaypointsAtVerticalGapAndClearsOnFlatGround() {
        assertFalse(FollowDoorPriorityPolicy.shouldClearWaypointsOnDoorMagnetSkip(true, 8.0D));
        assertFalse(FollowDoorPriorityPolicy.shouldClearWaypointsOnDoorMagnetSkip(false, 0.0D));
        assertTrue(FollowDoorPriorityPolicy.shouldClearWaypointsOnDoorMagnetSkip(true, 0.0D));
        assertTrue(FollowDoorPriorityPolicy.shouldClearWaypointsOnDoorMagnetSkip(true, 2.9D));
        assertFalse(FollowDoorPriorityPolicy.shouldClearWaypointsOnDoorMagnetSkip(true, 3.0D));
    }

    @Test
    void doorCornerSkipPreservesWaypointsWhenCommanderRouteBlockedOrVerticalGap() {
        // Close visible commander behind fence on flat ground, or vertical stair detour: keep waypoints.
        assertFalse(FollowDoorPriorityPolicy.shouldClearWaypointsOnDoorCornerSkip(true, true, 0.0D));
        assertFalse(FollowDoorPriorityPolicy.shouldClearWaypointsOnDoorCornerSkip(true, true, 8.0D));
        assertFalse(FollowDoorPriorityPolicy.shouldClearWaypointsOnDoorCornerSkip(true, false, 8.0D));
        assertFalse(FollowDoorPriorityPolicy.shouldClearWaypointsOnDoorCornerSkip(false, false, 0.0D));
        assertTrue(FollowDoorPriorityPolicy.shouldClearWaypointsOnDoorCornerSkip(true, false, 0.0D));
        assertTrue(FollowDoorPriorityPolicy.shouldClearWaypointsOnDoorCornerSkip(true, false, 2.9D));
        assertFalse(FollowDoorPriorityPolicy.shouldClearWaypointsOnDoorCornerSkip(true, false, 3.0D));
    }

    @Test
    void doorCornerSkipFallsThroughToReplanWhenWaypointsKeptForFenceOrVerticalGap() {
        // Flat-ground fence within 8 blocks (commanderRouteBlocked == true) and tall-drop stairs
        // (absDeltaY >= 3.0) must NOT return early before maybeRequestFollowPathPlan.
        assertTrue(FollowDoorPriorityPolicy.shouldFallThroughToReplanOnDoorCornerSkip(true, true, 0.0D));
        assertTrue(FollowDoorPriorityPolicy.shouldFallThroughToReplanOnDoorCornerSkip(true, false, 3.0D));
        assertTrue(FollowDoorPriorityPolicy.shouldFallThroughToReplanOnDoorCornerSkip(true, false, 8.0D));
        assertTrue(FollowDoorPriorityPolicy.shouldFallThroughToReplanOnDoorCornerSkip(false, true, 0.0D));
        assertTrue(FollowDoorPriorityPolicy.shouldFallThroughToReplanOnDoorCornerSkip(false, false, 3.0D));
        assertTrue(FollowDoorPriorityPolicy.shouldFallThroughToReplanOnDoorCornerSkip(true, false, 0.0D));
        assertFalse(FollowDoorPriorityPolicy.shouldFallThroughToReplanOnDoorCornerSkip(false, false, 2.9D));
    }

    @Test
    void staircaseTickOneDirectClearToWaypointButCommanderBlockedDoesNotSkipOrWipe() {
        boolean directBlockedToWaypoint = false;
        boolean commanderRouteBlocked = true;
        boolean effectiveBlocked = directBlockedToWaypoint || commanderRouteBlocked;
        assertFalse(FollowDoorPriorityPolicy.shouldSkipDoorMagnet(true, effectiveBlocked, 128.0D, false, false, 0));
        assertFalse(FollowDoorPriorityPolicy.shouldClearWaypointsOnDoorCornerSkip(true, commanderRouteBlocked, 8.0D));
        assertTrue(FollowDoorPriorityPolicy.shouldFallThroughToReplanOnDoorCornerSkip(true, commanderRouteBlocked, 8.0D));
    }

    @Test
    void stalledStaircaseWaypointFallsThroughToReplanAfterTwelveStagnantTicks() {
        // Simulate a bot pushing into a blocked stair step on a clear open-air route:
        // stagnation persists across ticks 1..11 (bypass preserves waypoints), then at tick 12
        // clear-route bypass yields, door-magnet skip is suppressed (>= 4), and door-corner
        // falls through to forced replan.
        for (int tick = 0; tick < FollowDoorPriorityPolicy.MAX_WAYPOINT_CLEAR_BYPASS_STAGNANT_TICKS; tick++) {
            assertTrue(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(false, false, true, tick, 8.0D, false),
                    "tick " + tick + " should keep walking active staircase waypoints");
        }
        int cap = FollowDoorPriorityPolicy.MAX_WAYPOINT_CLEAR_BYPASS_STAGNANT_TICKS;
        assertFalse(FollowDoorPriorityPolicy.shouldBypassObstaclesOnClearRoute(false, false, true, cap, 8.0D, false));
        assertFalse(FollowDoorPriorityPolicy.shouldSkipDoorMagnet(true, false, 128.0D, false, false, cap));
        assertTrue(FollowDoorPriorityPolicy.shouldFallThroughToReplanOnDoorCornerSkip(true, false, 8.0D));
    }

    @Test
    void shouldPlanWhenVisiblePlansImmediatelyAtTallDropEvenWithZeroStagnation() {
        assertTrue(FollowDoorPriorityPolicy.shouldPlanWhenVisible(128.0D, 0, 8.0D));
        assertTrue(FollowDoorPriorityPolicy.shouldPlanWhenVisible(25.0D, 0, 4.0D));
    }

    @Test
    void shouldPlanWhenVisibleVerticalBoundaryAndFlatGroundStagnation() {
        assertFalse(FollowDoorPriorityPolicy.shouldPlanWhenVisible(25.0D, 0, 2.9D));
        assertFalse(FollowDoorPriorityPolicy.shouldPlanWhenVisible(100.0D, 0, 2.9D));
        assertTrue(FollowDoorPriorityPolicy.shouldPlanWhenVisible(25.0D, 0, 3.0D));
        assertTrue(FollowDoorPriorityPolicy.shouldPlanWhenVisible(100.0D, 0, 3.0D));
        assertFalse(FollowDoorPriorityPolicy.shouldPlanWhenVisible(25.0D, 3, 0.0D));
        assertTrue(FollowDoorPriorityPolicy.shouldPlanWhenVisible(25.0D, 4, 0.0D));
        assertTrue(FollowDoorPriorityPolicy.shouldPlanWhenVisible(100.0D, 4, 0.0D));
    }

    // --- U1 sunset walk-off: stationary fixedGoal keeps planned A* waypoints across bridges ---

    @Test
    void longRangeWaypointDropNeverFiresForStationaryFixedGoal() {
        // U1 exact failure: fixedGoal sunset return at dist=48.23 (distSq ~= 2326 >= 900).
        assertFalse(FollowDoorPriorityPolicy.shouldDropWaypointsForLongRange(true, true, 2326.0D));
        assertFalse(FollowDoorPriorityPolicy.shouldDropWaypointsForLongRange(true, true, 900.0D));

        // Moving commander catch-up keeps existing >= 900 behavior.
        assertTrue(FollowDoorPriorityPolicy.shouldDropWaypointsForLongRange(true, false, 900.0D));
        assertTrue(FollowDoorPriorityPolicy.shouldDropWaypointsForLongRange(true, false, 2326.0D));
        assertFalse(FollowDoorPriorityPolicy.shouldDropWaypointsForLongRange(true, false, 899.9D));
        assertFalse(FollowDoorPriorityPolicy.shouldDropWaypointsForLongRange(false, false, 2326.0D));
    }

    @Test
    void fixedGoalDirectClearDropsWaypointsOnlyWithinSafeFloorHorizon() {
        // Short flat ground with clear ray and safe floor: allowed.
        assertTrue(FollowDoorPriorityPolicy.shouldDropFixedGoalWaypointsOnDirectClear(
                true, true, 0.0D, 100.0D, true, true));
        assertTrue(FollowDoorPriorityPolicy.shouldDropFixedGoalWaypointsOnDirectClear(
                true, true, 2.0D, 256.0D, true, true));

        // Raised bridge / dropoff along chord (blindLineSafe=false): MUST keep waypoints!
        assertFalse(FollowDoorPriorityPolicy.shouldDropFixedGoalWaypointsOnDirectClear(
                true, true, 0.0D, 100.0D, true, false));

        // Beyond 16-block blind-line horizon (distSq > 256): MUST keep waypoints!
        assertFalse(FollowDoorPriorityPolicy.shouldDropFixedGoalWaypointsOnDirectClear(
                true, true, 0.0D, 256.1D, true, true));
        assertFalse(FollowDoorPriorityPolicy.shouldDropFixedGoalWaypointsOnDirectClear(
                true, true, 0.0D, 2326.0D, true, true));

        // Ray blocked or steep dy > 2: keep waypoints.
        assertFalse(FollowDoorPriorityPolicy.shouldDropFixedGoalWaypointsOnDirectClear(
                true, true, 0.0D, 100.0D, false, true));
        assertFalse(FollowDoorPriorityPolicy.shouldDropFixedGoalWaypointsOnDirectClear(
                true, true, 2.5D, 100.0D, true, true));
        assertFalse(FollowDoorPriorityPolicy.shouldDropFixedGoalWaypointsOnDirectClear(
                true, false, 0.0D, 100.0D, true, true));
    }
}
