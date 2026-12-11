package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TreeStuckDropPolicyTest {

    @Test
    void aSafeDropCostsNoHealth() {
        assertTrue(TreeStuckDropPolicy.isSafeDrop(0));
        assertTrue(TreeStuckDropPolicy.isSafeDrop(3));
        assertFalse(TreeStuckDropPolicy.isSafeDrop(4), "4 blocks cost a heart (sandbox 2026-11-09)");
        assertFalse(TreeStuckDropPolicy.isSafeDrop(-1));
    }

    @Test
    void sidewaysMomentumIsDroppedOnlyOverTheChosenColumn() {
        assertTrue(TreeStuckDropPolicy.holdOverTarget(5.5, 7.5, 5, 7, 0.2, 0.0));
        assertTrue(TreeStuckDropPolicy.holdOverTarget(5.32, 7.65, 5, 7, 0.2, 0.0), "hitbox inside the column");
        assertFalse(TreeStuckDropPolicy.holdOverTarget(5.1, 7.5, 5, 7, 0.2, 0.0), "centre in, hitbox still over the lip");
        assertFalse(TreeStuckDropPolicy.holdOverTarget(4.6, 7.5, 5, 7, 0.2, 0.0), "not there yet");
        assertFalse(TreeStuckDropPolicy.holdOverTarget(5.5, 7.5, 5, 7, 0.0, 0.0), "already still");
    }

    @Test
    void aBotOnTheLipOfItsHoleEdgesOntoIt() {
        // Sandbox 2026-11-09 run C: onGround over air, a leaf one block down, commander 7 below.
        assertTrue(TreeStuckDropPolicy.shouldEdgeIntoHole(true, true, true, 1, 125, 118, 0, 3));
        assertTrue(TreeStuckDropPolicy.shouldEdgeIntoHole(true, true, true, 3, 125, null, 40, 3), "no commander, last tick allowed");
    }

    @Test
    void itStaysPutWhenTheHoleIsNotASafeWayDown() {
        assertFalse(TreeStuckDropPolicy.shouldEdgeIntoHole(false, true, true, 1, 125, 118, 0, 3), "in the air");
        assertFalse(TreeStuckDropPolicy.shouldEdgeIntoHole(true, false, true, 1, 125, 118, 0, 3), "nothing open below");
        assertFalse(TreeStuckDropPolicy.shouldEdgeIntoHole(true, true, false, 1, 125, 118, 0, 3), "resting on something other than a leaf");
        assertFalse(TreeStuckDropPolicy.shouldEdgeIntoHole(true, true, true, 4, 125, 118, 0, 3), "4-block drop costs health");
        assertFalse(TreeStuckDropPolicy.shouldEdgeIntoHole(true, true, true, 1, 125, 125, 0, 3), "commander on the canopy too");
        assertFalse(TreeStuckDropPolicy.shouldEdgeIntoHole(true, true, true, 1, 125, 118, 41, 3), "this hole had its time");
    }

    @Test
    void aLastResortHoleMayBeDeeperButNotUnbounded() {
        assertTrue(TreeStuckDropPolicy.shouldEdgeIntoHole(true, true, true, 6, 125, 118, 0, 8));
        assertFalse(TreeStuckDropPolicy.shouldEdgeIntoHole(true, true, true, 9, 125, 118, 0, 8));
        assertFalse(TreeStuckDropPolicy.shouldEdgeIntoHole(true, true, true, Integer.MAX_VALUE, 125, 118, 0, 8), "unsafe landing");
    }

    @Test
    void edgingSpeedPointsAtTheColumnCentreAndIsCapped() {
        assertEquals(0.1, TreeStuckDropPolicy.edgeSpeed(44202.0, 44202.5), 1e-9);
        assertEquals(-0.1, TreeStuckDropPolicy.edgeSpeed(44203.0, 44202.5), 1e-9);
        assertEquals(0.05, TreeStuckDropPolicy.edgeSpeed(44202.4, 44202.5), 1e-9);
        assertEquals(0.0, TreeStuckDropPolicy.edgeSpeed(44202.5, 44202.5), 1e-9);
    }

    @Test
    void theEscapeBreaksALeafOnlyOverASafeFallAndLeavesABotWithItsCommanderAlone() throws Exception {
        String src = Files.readString(Paths.get("src/main/java/net/wcfcarolina13/GameAI/services/TreeStuckEscapeService.java"));
        int sameTree = src.indexOf("if (commanderOnSameTree) {");
        int strategy1 = src.indexOf("Strategy 1: Find a safe drop edge");
        assertTrue(sameTree > 0 && sameTree < strategy1, "a bot with its commander on the canopy runs no strategy");
        assertTrue(src.contains("isIn(BlockTags.LEAVES) && (belowIsSafe || lastResortBreak)"),
                "the leaf under the bot goes only over a safe fall, or after 10 s stuck");
        assertTrue(src.contains("findLeafTowardTrunk(world, bot.getBlockPos(), trunk, belowIsSafe)"),
                "the trunk strategy obeys the same rule for the leaf below");
        assertTrue(src.indexOf("dropCanopyWaypoints(bot);") < src.indexOf("Strategy 1: Find a safe drop edge"),
                "the canopy path is dropped when the bot gets down");
    }

    private static TreeStuckDropPolicy.SideStep step(int dx, int dy, int dz, int fall) {
        return new TreeStuckDropPolicy.SideStep(dx, dy, dz, fall, 0);
    }

    @Test
    void onTheOverhangOfATerraceEdgeTreeItStepsTowardTheHighSide() {
        // Sandbox 2026-11-09: leaf under the bot over the low terrace (fall 6), the leaf a block
        // toward the trunk over the high terrace (fall 3).
        var steps = java.util.List.of(step(-1, 0, 0, 3), step(0, 0, 1, 7), step(-1, 0, 1, 3));
        assertEquals(step(-1, 0, 0, 3), TreeStuckDropPolicy.chooseSideStep(steps, Integer.MAX_VALUE, false, 20F),
                "shallow, straight before diagonal");
        assertEquals(step(-1, 0, 0, 3), TreeStuckDropPolicy.chooseSideStep(steps, 6, true, 20F),
                "also at the last resort");
    }

    @Test
    void aSideStepIsTakenOnlyWhenItBeatsBreakingStraightDown() {
        assertEquals(null, TreeStuckDropPolicy.chooseSideStep(java.util.List.of(step(1, 0, 0, 1)), 2, false, 20F),
                "the leaf below is already safe");
        assertEquals(null, TreeStuckDropPolicy.chooseSideStep(java.util.List.of(step(1, 0, 0, 5)), Integer.MAX_VALUE, false, 20F),
                "an unsafe step waits for the last resort");
        assertEquals(step(1, 0, 0, 5), TreeStuckDropPolicy.chooseSideStep(java.util.List.of(step(1, 0, 0, 5)), 6, true, 20F),
                "last resort: 5 beats 6");
        assertEquals(null, TreeStuckDropPolicy.chooseSideStep(java.util.List.of(step(1, 0, 0, 6)), 6, true, 20F),
                "no better than straight down");
        assertEquals(step(1, 0, 0, 8), TreeStuckDropPolicy.chooseSideStep(java.util.List.of(step(1, 0, 0, 8)), Integer.MAX_VALUE, true, 20F),
                "unsafe landing below, a survivable fall beside");
        assertEquals(null, TreeStuckDropPolicy.chooseSideStep(java.util.List.of(step(1, 0, 0, 9)), Integer.MAX_VALUE, true, 20F),
                "never past the last-resort cap");
        assertEquals(null, TreeStuckDropPolicy.chooseSideStep(java.util.List.of(), Integer.MAX_VALUE, true, 20F));
    }

    @Test
    void aCostlyStepLeavesAtLeastAHeart() {
        var steps = java.util.List.of(step(1, 0, 0, 7));
        assertEquals(step(1, 0, 0, 7), TreeStuckDropPolicy.chooseSideStep(steps, Integer.MAX_VALUE, true, 6F), "6 HP - 4 = 2");
        assertEquals(null, TreeStuckDropPolicy.chooseSideStep(steps, Integer.MAX_VALUE, true, 5F), "would leave half a heart");
        assertEquals(step(-1, 0, 0, 2), TreeStuckDropPolicy.chooseSideStep(java.util.List.of(step(-1, 0, 0, 2)), Integer.MAX_VALUE, false, 1F),
                "a safe step costs nothing");
    }

    @Test
    void tiesGoToALevelStraightStep() {
        var steps = java.util.List.of(step(1, 1, 1, 2), step(1, 1, 0, 2), step(0, 0, -1, 2), step(1, 0, 1, 2));
        assertEquals(step(0, 0, -1, 2), TreeStuckDropPolicy.chooseSideStep(steps, Integer.MAX_VALUE, false, 20F));
    }

    @Test
    void fewerLeavesToBreakWinsAtTheSameFall() {
        var dug = new TreeStuckDropPolicy.SideStep(-1, 0, 0, 3, 2);
        var open = new TreeStuckDropPolicy.SideStep(0, 0, 1, 3, 0);
        assertEquals(open, TreeStuckDropPolicy.chooseSideStep(java.util.List.of(dug, open), Integer.MAX_VALUE, false, 20F));
        assertEquals(dug, TreeStuckDropPolicy.chooseSideStep(java.util.List.of(dug), Integer.MAX_VALUE, false, 20F),
                "in a pocket it digs sideways toward the shallow fall");
    }

    @Test
    void theEscapeTriesASideStepBeforeTheLastResortBreak() throws Exception {
        String src = Files.readString(Paths.get("src/main/java/net/wcfcarolina13/GameAI/services/TreeStuckEscapeService.java"));
        int sideStep = src.indexOf("Strategy 3a: step onto a leaf beside it");
        int lastResortBreak = src.indexOf("boolean lastResortBreak =");
        assertTrue(sideStep > 0 && sideStep < lastResortBreak, "side step is weighed before the deep break");
        assertTrue(src.indexOf("BlockPos sideStep = SIDE_STEP_TARGET.get(botId);")
                        < src.indexOf("// If not on ground and no active target, just wait to land."),
                "the step is steered before the airborne wait and the off-leaf handling");
    }

    private static int fall(int maxFall, TreeStuckDropPolicy.Cell... below) {
        // below[0] is depth 1; past the array is solid ground.
        return TreeStuckDropPolicy.fallDepth(d -> d - 1 < below.length ? below[d - 1] : TreeStuckDropPolicy.Cell.SAFE, maxFall);
    }

    @Test
    void grassOrAFlowerOnTheGroundIsFallenThroughOntoTheBlockUnderIt() {
        var open = TreeStuckDropPolicy.Cell.OPEN;
        var safe = TreeStuckDropPolicy.Cell.SAFE;
        assertEquals(3, fall(3, open, open, safe), "two air cells onto dirt");
        assertEquals(3, fall(3, open, open), "the grass cell counts as part of the fall, the dirt under it is the landing");
        assertEquals(4, fall(3, open, open, open), "one past the cap is still measured; isSafeDrop refuses it");
        assertEquals(Integer.MAX_VALUE, fall(3, open, open, open, open), "deeper than that is not measured");
        assertEquals(Integer.MAX_VALUE, fall(3, open, TreeStuckDropPolicy.Cell.UNSAFE), "lava or magma");
        assertEquals(2, fall(8, open, TreeStuckDropPolicy.Cell.LEAF), "onto the next leaf");
    }

    @Test
    void onlyHarmlessPlantsWithoutCollisionAreFallenThrough() {
        assertTrue(TreeStuckDropPolicy.fallsThrough(true, true, true, false, false), "air");
        assertTrue(TreeStuckDropPolicy.fallsThrough(false, true, true, true, false), "short grass, a dandelion");
        assertFalse(TreeStuckDropPolicy.fallsThrough(false, true, true, true, true), "sweet berry bush, wither rose, fire");
        assertFalse(TreeStuckDropPolicy.fallsThrough(false, true, false, true, false), "seagrass: water is its own landing");
        assertFalse(TreeStuckDropPolicy.fallsThrough(false, false, true, true, false), "a lily pad holds the bot up");
        assertFalse(TreeStuckDropPolicy.fallsThrough(false, true, true, false, false), "a pressure plate, a rail: not a plant");
    }

    @Test
    void aFollowPlanFromTheCanopyIsDroppedWhenTheBotGotDownWhileItWasPlanned() throws Exception {
        assertFalse(TreeStuckDropPolicy.planOutlivedCanopyDrop(0, 0));
        assertTrue(TreeStuckDropPolicy.planOutlivedCanopyDrop(0, 1));
        assertTrue(TreeStuckDropPolicy.planOutlivedCanopyDrop(1, 3), "two drops while it was planned");

        String src = Files.readString(Paths.get("src/main/java/net/wcfcarolina13/GameAI/services/FollowPlannerService.java"));
        int first = src.indexOf("FOLLOW_WAYPOINTS.put(botId");
        int second = src.indexOf("FOLLOW_WAYPOINTS.put(botId", first + 1);
        assertTrue(first > 0 && second > 0 && src.indexOf("FOLLOW_WAYPOINTS.put(botId", second + 1) < 0, "two commit sites");
        int check1 = src.indexOf("discardPlanFromCanopy(logger, liveBot, canopyEpoch)");
        int check2 = src.indexOf("discardPlanFromCanopy(logger, liveBot, canopyEpoch)", check1 + 1);
        assertTrue(check1 > 0 && check1 < first && check2 > first && check2 < second,
                "each commit checks the canopy drop count before it puts the waypoints back");
        String escape = Files.readString(Paths.get("src/main/java/net/wcfcarolina13/GameAI/services/TreeStuckEscapeService.java"));
        int drop = escape.indexOf("private static void dropCanopyWaypoints(");
        assertTrue(escape.indexOf("CANOPY_DROP_EPOCH.merge(", drop) < escape.indexOf("FOLLOW_WAYPOINTS.remove(", drop),
                "the count moves on every drop, waypoints or none");
    }

    @Test
    void sideStepsHaveAnOverallTimeLimit() throws Exception {
        long cap = TreeStuckDropPolicy.SIDE_STEP_TOTAL_MAX_TICKS;
        // Stuck since tick 0: last resort at 200.
        assertTrue(TreeStuckDropPolicy.sideStepTimeLeft(null, 200L, 5_000L), "no side step yet");
        assertTrue(TreeStuckDropPolicy.sideStepTimeLeft(30L, 200L, 150L));
        assertTrue(TreeStuckDropPolicy.sideStepTimeLeft(30L, 200L, 210L), "a safe step at 1.5 s leaves the costly step its time");
        assertTrue(TreeStuckDropPolicy.sideStepTimeLeft(30L, 200L, 200L + cap));
        assertFalse(TreeStuckDropPolicy.sideStepTimeLeft(30L, 200L, 201L + cap), "nothing after that");
        assertTrue(TreeStuckDropPolicy.sideStepTimeLeft(250L, 200L, 250L + cap), "first step after the last resort");
        assertFalse(TreeStuckDropPolicy.sideStepTimeLeft(250L, 200L, 251L + cap));
        // Stuck clock far off (it never got near the last resort) still caps from the first step.
        assertFalse(TreeStuckDropPolicy.sideStepTimeLeft(30L, 10_000L, 31L + cap));

        String src = Files.readString(Paths.get("src/main/java/net/wcfcarolina13/GameAI/services/TreeStuckEscapeService.java"));
        assertTrue(src.contains("if (arrived || leftCanopy || outOfTime ||"), "a step under way is given up when time runs out");
        assertTrue(src.contains("if (sideStepTimeLeft && !TreeStuckDropPolicy.isSafeDrop(columnWorst)"),
                "no new step, and no hold on the trunk strategy, past the cap");
        int strategy3a = src.indexOf("Strategy 3a: step onto a leaf beside it");
        int start = src.indexOf("SIDE_STEP_FIRST_TICK.putIfAbsent(botId, now);");
        assertTrue(start > strategy3a && start < src.indexOf("startLeafMine(bot, inTheWay, target);"),
                "the clock starts at the first step or leaf cleared for one");
        int clearState = src.indexOf("public static void clearState(");
        assertTrue(src.indexOf("SIDE_STEP_FIRST_TICK.remove(botId);", clearState) > clearState,
                "and resets once the bot is off the canopy");
    }

    @Test
    void theTrunkDigIsHeldBackOnlyForTheLeafUnderTheKeptColumn() throws Exception {
        var level = step(-1, 0, 0, 5);
        assertTrue(TreeStuckDropPolicy.breakSpoilsHeldColumn(level, -1, -1, 0), "the leaf the step would stand on");
        assertFalse(TreeStuckDropPolicy.breakSpoilsHeldColumn(level, -1, 0, 0), "the leaf in its feet cell is in the way anyway");
        assertFalse(TreeStuckDropPolicy.breakSpoilsHeldColumn(level, 1, -1, 0), "the trunk on the other side");
        assertFalse(TreeStuckDropPolicy.breakSpoilsHeldColumn(level, -1, -1, 1), "the diagonal beside it");
        var up = step(0, 1, 1, 5);
        assertTrue(TreeStuckDropPolicy.breakSpoilsHeldColumn(up, 0, 0, 1), "a step up stands on the leaf level with the bot's feet");
        assertTrue(TreeStuckDropPolicy.breakSpoilsHeldColumn(up, 0, -1, 1));
        assertFalse(TreeStuckDropPolicy.breakSpoilsHeldColumn(null, -1, -1, 0), "no column kept");

        String src = Files.readString(Paths.get("src/main/java/net/wcfcarolina13/GameAI/services/TreeStuckEscapeService.java"));
        assertFalse(src.contains("betterColumnBeside ? null : findNearbyTrunk"), "a kept column no longer stops the whole trunk strategy");
        assertTrue(src.indexOf("breakSpoilsHeldColumn(heldColumn,") > src.indexOf("findLeafTowardTrunk(world, bot.getBlockPos(), trunk, belowIsSafe)"));
    }

    @Test
    void theCanopyDropCountIsDroppedWhenTheBotLeavesOrTheWorldStops() throws Exception {
        String frens = Files.readString(Paths.get("src/main/java/net/wcfcarolina13/Frens.java"));
        int stopped = frens.indexOf("ServerLifecycleEvents.SERVER_STOPPED.register(");
        int disconnect = frens.indexOf("ServerPlayConnectionEvents.DISCONNECT.register(");
        int reset = frens.indexOf("TreeStuckEscapeService.resetSession();");
        int forget = frens.indexOf("TreeStuckEscapeService.forgetBot(player.getUuid());");
        assertTrue(reset > stopped && reset < disconnect, "world stop");
        assertTrue(forget > disconnect, "bot leaves");
        String escape = Files.readString(Paths.get("src/main/java/net/wcfcarolina13/GameAI/services/TreeStuckEscapeService.java"));
        int forgetBody = escape.indexOf("public static void forgetBot(");
        int resetBody = escape.indexOf("public static void resetSession(");
        assertTrue(escape.indexOf("CANOPY_DROP_EPOCH.remove(botId);", forgetBody) > forgetBody);
        assertTrue(escape.indexOf("CANOPY_DROP_EPOCH.clear();", resetBody) > resetBody);
        int clearState = escape.indexOf("public static void clearState(");
        int clearEnd = escape.indexOf("\n    }\n", clearState);
        assertFalse(escape.substring(clearState, clearEnd).contains("CANOPY_DROP_EPOCH"),
                "getting off a canopy keeps the count, or an in-flight plan would miss the drop");
    }

    @SuppressWarnings("unchecked")
    private static <T> T field(String name) throws Exception {
        var f = TreeStuckEscapeService.class.getDeclaredField(name);
        f.setAccessible(true);
        return (T) f.get(null);
    }

    private static void spendCap(java.util.UUID id) throws Exception {
        TreeStuckDropPolicyTest.<java.util.Map<java.util.UUID, Long>>field("SIDE_STEP_FIRST_TICK").put(id, 30L);
        TreeStuckDropPolicyTest.<java.util.Set<java.util.UUID>>field("SIDE_STEP_CAP_LOGGED").add(id);
    }

    private static boolean capSet(java.util.UUID id) throws Exception {
        return TreeStuckDropPolicyTest.<java.util.Map<java.util.UUID, Long>>field("SIDE_STEP_FIRST_TICK").containsKey(id)
                || TreeStuckDropPolicyTest.<java.util.Set<java.util.UUID>>field("SIDE_STEP_CAP_LOGGED").contains(id);
    }

    @Test
    void theResetPathsReallyClearTheSideStepCap() throws Exception {
        var a = java.util.UUID.randomUUID();
        var b = java.util.UUID.randomUUID();
        spendCap(a);
        spendCap(b);
        TreeStuckEscapeService.resetSideStepCap(a);
        assertFalse(capSet(a), "resetSideStepCap");
        assertTrue(capSet(b), "only that bot");
        TreeStuckEscapeService.forgetBot(b);
        assertFalse(capSet(b), "forgetBot");
        spendCap(a);
        TreeStuckEscapeService.clearState(a);
        assertFalse(capSet(a), "clearState (off the canopy)");
        spendCap(a);
        TreeStuckDropPolicyTest.<java.util.Map<java.util.UUID, Long>>field("CANOPY_DROP_EPOCH").put(a, 3L);
        TreeStuckEscapeService.resetSession();
        assertFalse(capSet(a), "resetSession");
        assertEquals(0L, TreeStuckEscapeService.canopyDropEpoch(a));
    }

    @Test
    void theCommanderOnTheSameTreeRestartsTheCapWithTheStuckClock() throws Exception {
        String src = Files.readString(Paths.get("src/main/java/net/wcfcarolina13/GameAI/services/TreeStuckEscapeService.java"));
        int branch = src.indexOf("if (commanderOnSameTree) {");
        int end = src.indexOf("return false;", branch);
        String body = src.substring(branch, end);
        assertTrue(body.contains("TREE_STUCK_SINCE_TICK.put(botId, now);") && body.contains("resetSideStepCap(botId);"),
                "a spent cap after the commander leaves would drop the hold on the trunk dig (2a315114 again)");
    }

    @Test
    void enteringOrLeavingFollowRestartsTheCapButStayingInFollowDoesNot() throws Exception {
        assertTrue(TreeStuckDropPolicy.followChangeResetsSideStepCap(false, true), "resumes follow");
        assertTrue(TreeStuckDropPolicy.followChangeResetsSideStepCap(true, false), "leaves follow");
        assertFalse(TreeStuckDropPolicy.followChangeResetsSideStepCap(true, true),
                "come/resume calls re-set FOLLOW while following: the cap must still run out");
        assertFalse(TreeStuckDropPolicy.followChangeResetsSideStepCap(false, false));

        String handler = Files.readString(Paths.get("src/main/java/net/wcfcarolina13/GameAI/BotEventHandler.java"));
        int setMode = handler.indexOf("private static void setMode(ServerPlayerEntity bot, Mode mode) {");
        int next = handler.indexOf("private static Mode getMode(", setMode);
        String body = handler.substring(setMode, next);
        assertTrue(body.indexOf("Mode previous = state != null ? state.mode : null;") < body.indexOf("state.mode = mode;"),
                "the old mode is read before it is overwritten");
        assertTrue(body.contains("followChangeResetsSideStepCap(previous == Mode.FOLLOW, mode == Mode.FOLLOW)")
                && body.contains("TreeStuckEscapeService.resetSideStepCap(bot.getUuid())"));
        assertFalse(handler.replace(body, "").contains("state.mode = Mode.FOLLOW"), "no other way into follow");
    }

    @Test
    void aLeafMineThatOutlivesAResetDoesNotMarkACellTried() throws Exception {
        String src = Files.readString(Paths.get("src/main/java/net/wcfcarolina13/GameAI/services/TreeStuckEscapeService.java"));
        assertTrue(src.contains("boolean current = LEAF_MINE_INFLIGHT.remove(botId, future);"));
        assertTrue(src.contains("if (sideStepFeet != null && current) {"));
    }
}
