package net.wcfcarolina13.GameAI.skills.impl;

import net.wcfcarolina13.GameAI.skills.support.WoodcutScaffoldMemoryStore;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WoodcutCleanupSkillTest {
    @Test
    void spreadSoilNeedsRememberedOrPlacedPillarEvidence() {
        assertTrue(WoodcutCleanupDiagnostics.mayMineScaffoldMaterial(false, true, true, false));
        assertTrue(WoodcutCleanupDiagnostics.mayMineScaffoldMaterial(false, true, false, true));
        assertFalse(WoodcutCleanupDiagnostics.mayMineScaffoldMaterial(false, true, false, false));
        assertFalse(WoodcutCleanupDiagnostics.mayMineScaffoldMaterial(false, false, true, true),
                "a remembered position does not permit an unrelated replacement block");
        assertTrue(WoodcutCleanupDiagnostics.mayMineScaffoldMaterial(true, false, false, false));
    }

    @Test
    void failedOrRedirectedPillarsKeepEveryActualPlacementForTeardown() throws java.io.IOException {
        String cleanup = source("WoodcutCleanupSkill.java");
        assertTrue(cleanup.contains("recordScaffoldPlacement(scaffoldMemory, placedPillar, placePos)"));
        assertTrue(cleanup.contains("recordScaffoldPlacement(scaffoldMemory, placedPillar, alt)"));
        assertTrue(cleanup.contains("recordScaffoldPlacement(scaffoldMemory, placedPillar, below)"));
        assertFalse(cleanup.contains("placedPillar.add(candidate.toImmutable())"),
                "a fallback placement is not at the requested candidate");
        assertFalse(cleanup.contains("Set<Long> tempMemory = new HashSet<>()"),
                "temporary reach pillars must survive a failed teardown in the bot's memory");
    }

    @Test
    void anotherBotsCompletedCleanupLeavesOwnScaffoldEligibleEvenOnTreeSoil() {
        var shared = new java.util.HashMap<String, Object>();
        var first = java.util.UUID.randomUUID();
        var second = java.util.UUID.randomUUID();
        String dimension = "minecraft:overworld";
        WoodcutScaffoldMemoryStore.record(shared, first, dimension, 120L, 0L);
        WoodcutScaffoldMemoryStore.record(shared, first, dimension, 121L, 0L);
        WoodcutScaffoldMemoryStore.record(shared, second, dimension, 121L, 0L);
        WoodcutScaffoldMemoryStore.forget(shared, second, dimension, 121L);
        // The upper block is gone when the first bot reaches teardown; its bottom block remains.
        WoodcutScaffoldMemoryStore.forget(shared, first, dimension, 121L);
        boolean remembered = WoodcutScaffoldMemoryStore.contains(
                shared, first, dimension, 120L);
        assertTrue(remembered);
        assertTrue(WoodcutCleanupDiagnostics.fallbackMayMinePillarBlock(true, remembered, false, true, true));
        assertFalse(WoodcutCleanupDiagnostics.fallbackMayMinePillarBlock(true, false, false, true, true));
    }

    @Test
    void fallbackSweepMinesStoneOnlyWhenTheBotPlacedIt() {
        // Natural stone under the bot: never mined.
        assertFalse(WoodcutCleanupDiagnostics.fallbackMayMinePillarBlock(false, false, false, false, false));
        // Remembered or owned scaffold stone: mined.
        assertTrue(WoodcutCleanupDiagnostics.fallbackMayMinePillarBlock(false, true, false, false, false));
        assertTrue(WoodcutCleanupDiagnostics.fallbackMayMinePillarBlock(false, false, true, false, false));
        // Dirt keeps its shape-based checks (done by the caller).
        assertTrue(WoodcutCleanupDiagnostics.fallbackMayMinePillarBlock(true, false, false, false, false));
    }

    @Test
    void fallbackSweepLeavesTheSoilUnderAFelledTrunk() {
        // Finding 38: natural dirt the trunk stood on stays, so no hole opens where the tree was.
        assertFalse(WoodcutCleanupDiagnostics.fallbackMayMinePillarBlock(true, false, false, true, false));
        assertFalse(WoodcutCleanupDiagnostics.fallbackMayMinePillarBlock(false, false, false, true, false));
        // Unless this bot placed it there.
        assertTrue(WoodcutCleanupDiagnostics.fallbackMayMinePillarBlock(true, true, false, true, false));
        assertTrue(WoodcutCleanupDiagnostics.fallbackMayMinePillarBlock(true, false, true, true, false));
    }

    @Test
    void fallbackSweepLeavesAnyTreesSoilUnlessThisBotPlacedIt() {
        // Finding 52: natural dirt under another bot's tree (ledger, live claim, log above) stays.
        assertFalse(WoodcutCleanupDiagnostics.fallbackMayMinePillarBlock(true, false, false, false, true));
        // This bot's own remembered or owned pillar on a ring cell still goes.
        assertTrue(WoodcutCleanupDiagnostics.fallbackMayMinePillarBlock(true, true, false, false, true));
        assertTrue(WoodcutCleanupDiagnostics.fallbackMayMinePillarBlock(true, false, true, false, true));
        // Natural dirt that is no tree's soil keeps the shape rule.
        assertTrue(WoodcutCleanupDiagnostics.fallbackMayMinePillarBlock(true, false, false, false, false));
        // Stone is unaffected: still only when placed.
        assertFalse(WoodcutCleanupDiagnostics.fallbackMayMinePillarBlock(false, false, false, false, true));
    }

    @Test
    void protectedSoilParameterParsesOnlyPackedPositions() {
        assertTrue(WoodcutCleanupDiagnostics.parseProtectedSoil(null).isEmpty());
        assertTrue(WoodcutCleanupDiagnostics.parseProtectedSoil("1,2,3").isEmpty());
        assertTrue(WoodcutCleanupDiagnostics.parseProtectedSoil(new long[0]).isEmpty());
        var soil = WoodcutCleanupDiagnostics.parseProtectedSoil(new long[] {5L, -9L, 5L});
        assertEquals(2, soil.size());
        assertTrue(soil.contains(5L));
        assertTrue(soil.contains(-9L));
    }

    @Test
    void blockedOrRejectedOnlySummaryIsNotReportedAsDone() {
        String summary = WoodcutCleanupDiagnostics.buildCompletionSummary(
                false,
                0,
                0,
                0,
                18,
                12,
                0,
                0,
                0,
                new WoodcutCleanupDiagnostics.CleanupScanStats(0, 2, 1, 0, 3, "protected-woodcut:base-radius=2")
        );

        assertTrue(summary.startsWith("Cleanup incomplete:"));
        assertFalse(summary.startsWith("Cleanup done:"));
        assertTrue(summary.contains("blockedProtected=2"));
        assertTrue(summary.contains("rejectedGrounded=3"));
    }

    @Test
    void zeroDetectedCandidatesCanStillReturnNoopSuccessSummary() {
        String summary = WoodcutCleanupDiagnostics.buildCompletionSummary(
                true,
                0,
                0,
                0,
                18,
                12,
                0,
                0,
                0,
                new WoodcutCleanupDiagnostics.CleanupScanStats(0, 0, 0, 0, 0, "none")
        );

        assertTrue(summary.startsWith("Cleanup done:"));
        assertTrue(summary.contains("actionable=0"));
        assertTrue(summary.contains("remainingLogs=0"));
    }

    @Test
    void elevatedCleanupTargetsChoosePillarRecovery() {
        assertTrue(WoodcutCleanupReachHeuristics.shouldAttemptElevatedRecovery(72, 76));
        assertTrue(WoodcutCleanupReachHeuristics.requiredPillarSteps(72, 76) > 0);
    }

    @Test
    void elevatedReachFailuresAreNotReportedAsGenericPathFailures() {
        assertTrue(WoodcutCleanupReachHeuristics.elevatedReachFailureReason(72, 76, false).contains("pillar"));
        assertTrue(WoodcutCleanupReachHeuristics.elevatedReachFailureReason(72, 76, true).contains("post-pillar"));
        assertFalse(WoodcutCleanupReachHeuristics.elevatedReachFailureReason(72, 76, true).equals("path-failed"));
    }

    // ── 1.1.234 #9: empty async scans finish the sweep ──────────────────────────────────────

    @Test
    void sweepKeepsGoingAfterOneEmptyScanAndStopsAfterTwo() {
        assertFalse(WoodcutCleanupDiagnostics.shouldStopEmpty(0, true));
        assertFalse(WoodcutCleanupDiagnostics.shouldStopEmpty(1, true));
        assertTrue(WoodcutCleanupDiagnostics.shouldStopEmpty(2, true));
        assertTrue(WoodcutCleanupDiagnostics.shouldStopEmpty(5, true));
        // Review I2: empty merges of truncated scans that never covered the region do not stop the run.
        assertFalse(WoodcutCleanupDiagnostics.shouldStopEmpty(2, false));
        assertFalse(WoodcutCleanupDiagnostics.shouldStopEmpty(9, false));
    }

    @Test
    void liveFullTreesAndGroundedLogsAreNothingToDoNotFailure() {
        WoodcutCleanupDiagnostics.CleanupScanStats onlyRejected =
                new WoodcutCleanupDiagnostics.CleanupScanStats(0, 0, 0, 4, 2, "none");
        boolean success = WoodcutCleanupDiagnostics.isSuccess(0, 0, 0, 0, 0, onlyRejected);
        assertTrue(success);
        assertTrue(WoodcutCleanupDiagnostics.isNothingToDo(success, 0, 0));
        assertEquals("Nothing left to clean up here.", WoodcutCleanupDiagnostics.playerLine(success, 0, 0));
    }

    @Test
    void blockedFloatersWithNothingAttemptedAreStillAFailure() {
        WoodcutCleanupDiagnostics.CleanupScanStats blocked =
                new WoodcutCleanupDiagnostics.CleanupScanStats(0, 2, 0, 0, 0, "protected-woodcut:base-radius=2");
        assertFalse(WoodcutCleanupDiagnostics.isSuccess(0, 0, 0, 0, 0, blocked));
        assertTrue(WoodcutCleanupDiagnostics.isSuccess(0, 0, 0, 3, 3, blocked));
    }

    @Test
    void leftoverLogsAreAFailure() {
        WoodcutCleanupDiagnostics.CleanupScanStats none =
                new WoodcutCleanupDiagnostics.CleanupScanStats(0, 0, 0, 0, 0, "none");
        assertFalse(WoodcutCleanupDiagnostics.isSuccess(1, 0, 0, 5, 5, none));
        assertFalse(WoodcutCleanupDiagnostics.isSuccess(0, 1, 0, 5, 5, none));
        assertFalse(WoodcutCleanupDiagnostics.isSuccess(0, 0, 1, 5, 5, none));
        assertTrue(WoodcutCleanupDiagnostics.isSuccess(0, 0, 0, 0, 0, null));
    }

    // ── 1.1.234 #10: one plain sentence for the player ──────────────────────────────────────

    @Test
    void playerLineNamesWhatWasCleanedUp() {
        assertEquals("Cleaned up 3 logs and 5 scaffold blocks.", WoodcutCleanupDiagnostics.playerLine(true, 3, 5));
        assertEquals("Cleaned up 1 log.", WoodcutCleanupDiagnostics.playerLine(true, 1, 0));
        assertEquals("Cleaned up 1 scaffold block.", WoodcutCleanupDiagnostics.playerLine(true, 0, 1));
        assertFalse(WoodcutCleanupDiagnostics.isNothingToDo(true, 0, 1));
    }

    @Test
    void playerLineOnFailureSaysWhatIsLeft() {
        assertEquals("Cleaned up what I could, a few blocks are out of reach.",
                WoodcutCleanupDiagnostics.playerLine(false, 2, 0));
        assertEquals("I couldn't reach the blocks left here.", WoodcutCleanupDiagnostics.playerLine(false, 0, 0));
        assertFalse(WoodcutCleanupDiagnostics.isNothingToDo(false, 0, 0));
    }

    @Test
    void playerLinesCarryNoStatsDashesOrSemicolons() {
        int[][] cases = {{0, 0}, {1, 0}, {0, 1}, {3, 5}, {12, 40}};
        for (boolean success : new boolean[]{true, false}) {
            for (int[] c : cases) {
                for (boolean blockedOnly : new boolean[]{false, true}) {
                    for (boolean covered : new boolean[]{false, true}) {
                        String line = WoodcutCleanupDiagnostics.playerLine(success, c[0], c[1], blockedOnly, covered);
                        assertFalse(line.contains("\u2014"), line);
                        assertFalse(line.contains("\u2013"), line);
                        assertFalse(line.contains(";"), line);
                        assertFalse(line.contains("="), line);
                        assertFalse(line.startsWith("Cleanup "), line);
                    }
                }
            }
        }
    }

    // ── 1.1.234 fix wave #9: a run held back only by protection names protection ────────────

    @Test
    void protectedOnlyRunSaysTheLogsAreProtectedNotOutOfReach() {
        WoodcutCleanupDiagnostics.CleanupScanStats blocked =
                new WoodcutCleanupDiagnostics.CleanupScanStats(0, 2, 0, 0, 0, "protected-zone");
        boolean success = WoodcutCleanupDiagnostics.isSuccess(0, 0, 0, 0, 0, blocked);
        assertFalse(success);
        assertTrue(WoodcutCleanupDiagnostics.isBlockedOnlyByProtection(success, 0, 0, 0, blocked));
        String line = WoodcutCleanupDiagnostics.playerLine(success, 0, 0, true);
        assertEquals("Some logs are in a protected area, so I left them.", line);
        assertFalse(line.contains("couldn't reach"));
        assertEquals("Cleaned up 2 scaffold blocks. Some logs are in a protected area, so I left them.",
                WoodcutCleanupDiagnostics.playerLine(false, 0, 2, true));
    }

    @Test
    void leftoverLogsAreNotBlamedOnProtection() {
        WoodcutCleanupDiagnostics.CleanupScanStats blocked =
                new WoodcutCleanupDiagnostics.CleanupScanStats(0, 2, 0, 0, 0, "protected-zone");
        assertFalse(WoodcutCleanupDiagnostics.isBlockedOnlyByProtection(false, 0, 0, 3, blocked));
        assertFalse(WoodcutCleanupDiagnostics.isBlockedOnlyByProtection(false, 1, 0, 0, blocked));
        assertFalse(WoodcutCleanupDiagnostics.isBlockedOnlyByProtection(true, 0, 0, 0, blocked));
        WoodcutCleanupDiagnostics.CleanupScanStats clean =
                new WoodcutCleanupDiagnostics.CleanupScanStats(0, 0, 0, 0, 0, "none");
        assertFalse(WoodcutCleanupDiagnostics.isBlockedOnlyByProtection(false, 0, 0, 0, clean));
        assertEquals("I couldn't reach the blocks left here.", WoodcutCleanupDiagnostics.playerLine(false, 0, 0, false));
    }

    // ── 1.1.234 fix wave #4: scaffold lists ─────────────────────────────────────────────────

    @Test
    void cleanupHeuristicListHasNoFallingBlocksAndRememberedPassUsesWoodcutsList() throws java.io.IOException {
        String cleanup = source("WoodcutCleanupSkill.java");
        String list = cleanup.substring(cleanup.indexOf("private static final List<Item> PILLAR_BLOCKS"));
        list = list.substring(0, list.indexOf(");"));
        assertFalse(list.contains("Items.SAND"), list);
        assertFalse(list.contains("Items.RED_SAND"), list);
        assertFalse(list.contains("Items.GRAVEL"), list);
        assertFalse(list.contains("_PLANKS"), "no planks in the heuristic pass");
        assertTrue(cleanup.contains("!mayMineScaffoldMaterial(state, true, false)"),
                "the remembered pass must accept everything woodcut places");
        assertTrue(cleanup.contains("isRememberedScaffoldBlock(state.getBlock().asItem()), spreadSoil, remembered, placed"));
        assertTrue(cleanup.contains("state.isOf(Blocks.GRASS_BLOCK) || state.isOf(Blocks.PODZOL)\n                || state.isOf(Blocks.MYCELIUM)"));
        assertTrue(cleanup.contains("WoodcutSkill.PILLAR_BLOCKS.contains(item)"));
        String woodcut = source("WoodcutSkill.java");
        String placed = woodcut.substring(woodcut.indexOf("static final List<Item> PILLAR_BLOCKS"));
        placed = placed.substring(0, placed.indexOf(");"));
        assertTrue(placed.contains("Items.MOSS_BLOCK") && placed.contains("Items.PALE_MOSS_BLOCK"), placed);
    }

    private static String source(String file) throws java.io.IOException {
        return sourceAt("src/main/java/net/wcfcarolina13/GameAI/skills/impl/" + file);
    }

    private static String sourceAt(String relative) throws java.io.IOException {
        java.nio.file.Path dir = java.nio.file.Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (java.nio.file.Path at = dir; at != null; at = at.getParent()) {
            java.nio.file.Path candidate = at.resolve(relative);
            if (java.nio.file.Files.isRegularFile(candidate)) {
                return java.nio.file.Files.readString(candidate, java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        throw new java.io.IOException(relative + " not found above " + dir);
    }
    @Test
    void boundedScanDeadlineUsesBudgetWhenShorterThanSkillDeadline() {
        assertEquals(15_000L, WoodcutCleanupDiagnostics.boundedScanDeadline(10_000L, 130_000L, 5_000L));
    }

    @Test
    void boundedScanDeadlineNeverPassesSkillDeadline() {
        assertEquals(12_000L, WoodcutCleanupDiagnostics.boundedScanDeadline(10_000L, 12_000L, 5_000L));
    }

    @Test
    void boundedScanDeadlineKeepsAPastSkillDeadline() {
        assertEquals(9_000L, WoodcutCleanupDiagnostics.boundedScanDeadline(10_000L, 9_000L, 5_000L));
    }

    @Test
    void boundedScanDeadlineSurvivesOverflowAndNonPositiveBudget() {
        assertEquals(Long.MAX_VALUE - 1,
                WoodcutCleanupDiagnostics.boundedScanDeadline(Long.MAX_VALUE - 10, Long.MAX_VALUE - 1, 1_000L));
        assertEquals(10_000L, WoodcutCleanupDiagnostics.boundedScanDeadline(10_000L, 130_000L, 0L));
    }

    // ── review I2: resumable scans and coverage ─────────────────────────────────────────────

    @Test
    void scanIndicesMapOneToOneOntoTheBoxAndWrap() {
        int sx = 2, sy = 3, sz = 4;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (long i = 0; i < sx * sy * sz; i++) {
            int[] o = WoodcutCleanupDiagnostics.offsetAt(i, sx, sy, sz);
            assertTrue(o[0] >= 0 && o[0] < sx && o[1] >= 0 && o[1] < sy && o[2] >= 0 && o[2] < sz);
            assertTrue(seen.add(o[0] + "," + o[1] + "," + o[2]), "index " + i + " repeats a block");
        }
        assertEquals(24, seen.size());
        assertArrayEquals(new int[]{0, 0, 0}, WoodcutCleanupDiagnostics.offsetAt(0, sx, sy, sz));
        assertArrayEquals(new int[]{1, 0, 0}, WoodcutCleanupDiagnostics.offsetAt(1, sx, sy, sz));
        assertArrayEquals(new int[]{0, 1, 0}, WoodcutCleanupDiagnostics.offsetAt(2, sx, sy, sz));
        assertArrayEquals(new int[]{0, 0, 1}, WoodcutCleanupDiagnostics.offsetAt(6, sx, sy, sz));
        assertArrayEquals(WoodcutCleanupDiagnostics.offsetAt(5, sx, sy, sz), WoodcutCleanupDiagnostics.offsetAt(29, sx, sy, sz));
    }

    @Test
    void regionVolumeTakesCornersInAnyOrder() {
        assertEquals(37L * 23 * 37, WoodcutCleanupDiagnostics.regionVolume(-18, -2, -18, 18, 20, 18));
        assertEquals(37L * 23 * 37, WoodcutCleanupDiagnostics.regionVolume(18, 20, 18, -18, -2, -18));
        assertEquals(1L, WoodcutCleanupDiagnostics.regionVolume(5, 5, 5, 5, 5, 5));
    }

    @Test
    void truncatedScansResumeAtTheCursorAndCoverTheRegionInTurn() {
        // Field case: each 5 s scan covers a third of the region. Before, every scan restarted at
        // the corner, so two empty merges covered the same third and the run said nothing was left.
        WoodcutCleanupDiagnostics.ScanCoverage c = WoodcutCleanupDiagnostics.ScanCoverage.start(300);
        c = c.afterScan(100, false);
        assertEquals(100, c.cursor());
        assertFalse(c.fullyCovered());
        assertFalse(WoodcutCleanupDiagnostics.shouldStopEmpty(2, c.coveredSinceLastFind()));
        c = c.afterScan(100, false);
        assertEquals(200, c.cursor());
        assertFalse(c.coveredSinceLastFind());
        assertEquals(2.0 / 3.0, c.fraction(), 1e-9);
        c = c.afterScan(100, false);
        assertEquals(0, c.cursor(), "the cursor wraps at the end of the region");
        assertTrue(c.fullyCovered());
        assertTrue(c.coveredSinceLastFind());
        assertEquals(1.0, c.fraction(), 1e-9);
        c = c.afterScan(250, false);
        assertEquals(250, c.cursor());
        assertEquals(1.0, c.fraction(), 1e-9, "the fraction is clamped at the whole region");
    }

    @Test
    void aFindRestartsTheEmptyCoverageButNotTheCursor() {
        WoodcutCleanupDiagnostics.ScanCoverage c = WoodcutCleanupDiagnostics.ScanCoverage.start(300)
                .afterScan(200, false)
                .afterScan(50, true);
        assertEquals(250, c.cursor());
        assertEquals(0, c.scannedSinceLastFind());
        c = c.afterScan(200, false).afterFind();
        assertEquals(150, c.cursor());
        assertEquals(0, c.scannedSinceLastFind(), "working a target means the region must be seen again");
        assertTrue(c.fullyCovered(), "total coverage keeps what was seen");
        c = c.afterScan(300, false);
        assertTrue(c.coveredSinceLastFind());
    }

    @Test
    void aRegionOneScanCoversStillStopsAfterTwoEmptyScans() {
        WoodcutCleanupDiagnostics.ScanCoverage c = WoodcutCleanupDiagnostics.ScanCoverage.start(500);
        c = c.afterScan(500, false);
        assertTrue(WoodcutCleanupDiagnostics.shouldStopEmpty(1 + 1, c.coveredSinceLastFind()));
    }

    @Test
    void aFinishedScanIsMergedBeforeAnotherLaunchesOrTheEmptyPassCounts() throws java.io.IOException {
        String cleanup = source("WoodcutCleanupSkill.java");
        assertTrue(cleanup.contains("if (asyncScan == null) {\n                        final Map<Long, Long> cooldownSnapshot"),
                "a new scan launches only once the last one merged, from its cursor");
        assertTrue(cleanup.contains("never into the empty-pass / bounded-stop lines below.\n                    if (asyncScan != null) {"),
                "a done but unmerged scan goes back to the merge, not to the bounded stop");
    }

    @Test
    void anUncoveredEmptyRunDoesNotSayNothingIsLeft() {
        assertTrue(WoodcutCleanupDiagnostics.isUncoveredNothingToDo(true, 0, 0, false));
        assertFalse(WoodcutCleanupDiagnostics.isUncoveredNothingToDo(true, 0, 0, true));
        assertFalse(WoodcutCleanupDiagnostics.isUncoveredNothingToDo(true, 2, 0, false), "it mined something");
        assertFalse(WoodcutCleanupDiagnostics.isUncoveredNothingToDo(true, 0, 3, false), "it removed scaffold");
        assertFalse(WoodcutCleanupDiagnostics.isUncoveredNothingToDo(false, 0, 0, false), "a failure keeps its own line");
        assertEquals(WoodcutCleanupDiagnostics.PARTIAL_SCAN_LINE,
                WoodcutCleanupDiagnostics.playerLine(true, 0, 0, false, false));
        assertEquals("Nothing left to clean up here.", WoodcutCleanupDiagnostics.playerLine(true, 0, 0, false, true));
        assertEquals("Cleaned up 1 log. I couldn't check the whole area, so there may be more.",
                WoodcutCleanupDiagnostics.playerLine(true, 1, 0, false, false));
        assertEquals("Cleaned up 3 logs.", WoodcutCleanupDiagnostics.playerLine(true, 3, 0, false, true));
        assertEquals("I couldn't reach the blocks left here.", WoodcutCleanupDiagnostics.playerLine(false, 0, 0, false, false));
        String line = WoodcutCleanupDiagnostics.PARTIAL_SCAN_LINE;
        assertFalse(line.contains("\u2014") || line.contains("\u2013") || line.contains(";"), line);
    }

    @Test
    void emptyRunStopsWellUnderTwentySecondsOnBudgets() {
        // Holds for a region one bounded scan covers; a bigger region needs enough scans to cover it
        // once (ScanCoverage) before the empty stop counts.
        long emptyStop = WoodcutCleanupDiagnostics.EMPTY_MERGE_STOP_STREAK
                * WoodcutCleanupDiagnostics.ASYNC_SCAN_BUDGET_MS;
        long worstTail = WoodcutCleanupDiagnostics.FALLBACK_SWEEP_BUDGET_MS
                + WoodcutCleanupDiagnostics.FINAL_SCAN_BUDGET_MS;
        assertTrue(emptyStop + worstTail < 20_000L);
    }

    // ── 1.1.267 B2: an empty run in untouched forest ends well under a minute ──────────────

    @Test
    void emptyScanPhaseEndsAtTheCapWhenNothingWasFound() {
        long cap = WoodcutCleanupDiagnostics.EMPTY_SCAN_PHASE_CAP_MS;
        assertEquals(30_000L, cap);
        assertFalse(WoodcutCleanupDiagnostics.shouldEndEmptyScanPhase(1_000L, 1_000L + cap - 1, 0, 0, 0, cap));
        assertTrue(WoodcutCleanupDiagnostics.shouldEndEmptyScanPhase(1_000L, 1_000L + cap, 0, 0, 0, cap));
        assertTrue(WoodcutCleanupDiagnostics.shouldEndEmptyScanPhase(1_000L, 1_000L + 2 * cap, 0, 0, 0, cap));
    }

    @Test
    void aRunThatFoundOrMinedAnythingNeverEndsOnTheEmptyCap() {
        long cap = WoodcutCleanupDiagnostics.EMPTY_SCAN_PHASE_CAP_MS;
        long late = 10 * cap;
        assertFalse(WoodcutCleanupDiagnostics.shouldEndEmptyScanPhase(0L, late, 1, 0, 0, cap), "mined a log");
        assertFalse(WoodcutCleanupDiagnostics.shouldEndEmptyScanPhase(0L, late, 0, 1, 0, cap), "attempted a target");
        assertFalse(WoodcutCleanupDiagnostics.shouldEndEmptyScanPhase(0L, late, 0, 0, 3, cap), "targets cached");
    }

    @Test
    void emptyScanPhaseNeverEndsBeforeItStartedOrOnAClockStep() {
        long cap = WoodcutCleanupDiagnostics.EMPTY_SCAN_PHASE_CAP_MS;
        assertFalse(WoodcutCleanupDiagnostics.shouldEndEmptyScanPhase(50_000L, 50_000L, 0, 0, 0, cap));
        assertFalse(WoodcutCleanupDiagnostics.shouldEndEmptyScanPhase(50_000L, 10_000L, 0, 0, 0, cap), "clock went back");
    }

    @Test
    void emptyRunInABigRegionEndsWellUnderAMinuteOnBudgets() {
        // The cap is checked at a merge, which comes at most about one scan budget after the cap
        // passes; then the post-loop fallback sweep and final count.
        long worst = WoodcutCleanupDiagnostics.EMPTY_SCAN_PHASE_CAP_MS
                + WoodcutCleanupDiagnostics.ASYNC_SCAN_BUDGET_MS
                + WoodcutCleanupDiagnostics.FALLBACK_SWEEP_BUDGET_MS
                + WoodcutCleanupDiagnostics.FINAL_SCAN_BUDGET_MS;
        assertTrue(worst < 45_000L, "worst=" + worst);
    }

    @Test
    void emptyCapEndsWithThePartialScanLineAndLogsAGreppableLine() throws java.io.IOException {
        String cleanup = source("WoodcutCleanupSkill.java");
        int merge = cleanup.indexOf("WoodcutCleanupDiagnostics.shouldStopEmpty(consecutiveEmptyMerges");
        int cap = cleanup.indexOf("WoodcutCleanupDiagnostics.shouldEndEmptyScanPhase(startMs");
        int rescan = cleanup.indexOf("// ── Rescan when needed");
        assertTrue(merge > 0 && cap > merge && cap < rescan, "the cap is checked at the merge point, after the covered stop");
        assertTrue(cleanup.contains("\"woodcut_cleanup empty scan phase capped after {}ms coverage={}\""));
        // The cap leaves coverage partial, so an empty run keeps the honest line.
        assertEquals(WoodcutCleanupDiagnostics.PARTIAL_SCAN_LINE,
                WoodcutCleanupDiagnostics.playerLine(true, 0, 0, false, false));
    }

    @Test
    void fastPassWaitsForTheInFlightScanAndTheWaitIsOnTheFuture() throws java.io.IOException {
        String cleanup = source("WoodcutCleanupSkill.java");
        assertTrue(cleanup.contains("if (asyncScan == null && (cachedTargets.isEmpty() || sinceLastScan >= RESCAN_INTERVAL)) {"),
                "no fast pass beside an in-flight region scan");
        assertTrue(cleanup.contains("asyncScan.get(Math.min(SCAN_WAIT_SLICE_MS, remaining), TimeUnit.MILLISECONDS);"),
                "the empty-list wait wakes on the scan future");
        assertFalse(cleanup.contains("waitAttempt < 4"), "the fixed 4 x 250 ms poll is gone");
    }

    @Test
    void cleanupFullTreeCheckSkipsTheCanopyBuildAndIsMemoisedPerTrunkBase() throws java.io.IOException {
        String detector = sourceAt("src/main/java/net/wcfcarolina13/GameAI/skills/support/TreeDetector.java");
        assertTrue(detector.contains("fullTree = isStandingTreeForWoodcut(reader, pos, memo);"));
        // Same verdict as detectTreeAtForWoodcut(...).isPresent(): the core wraps any resolved trunk
        // in Optional.of(buildTreeTarget(...)) and the woodcut filter reads only base and height.
        assertTrue(detector.contains("return Optional.of(buildTreeTarget(reader, basic));"));
        assertTrue(detector.contains(".filter(t -> !getWoodcutProtectionDecision(world, t.base(), Math.max(4, t.height())).blocked());"));
        assertTrue(detector.contains("new TreeTarget(\n                basic.base(),\n                basic.top(),\n                basic.height(),"),
                "the target's base and height are the resolved trunk's");
        // The ServerWorld entry delegates to the chunk-reader overload, which holds the check.
        assertTrue(detector.contains("return world != null && isStandingTreeForWoodcut(new ChunkBlockReader(world), logPos);"));
        String body = detector.substring(detector.indexOf("static boolean isStandingTreeForWoodcut(ChunkBlockReader reader, BlockPos logPos) {"));
        body = body.substring(0, body.indexOf("\n    }\n"));
        assertTrue(body.contains("resolveStandingTreeBasic(reader, logPos, TreeDetectionMode.STRICT_STANDING)"), body);
        assertTrue(body.contains("!getWoodcutProtectionDecision(reader.world(), basic.get().base(), Math.max(4, basic.get().height())).blocked()"), body);
        assertFalse(body.contains("buildTreeTarget"), body);
        String memo = detector.substring(detector.indexOf("public static final class CleanupScanMemo {"));
        memo = memo.substring(0, memo.indexOf("\n    }\n"));
        assertTrue(memo.contains("standingTrees.clear();"), "the verdict cache clears with the component memo");
    }

    @Test
    void aFastPassRefreshKeepsMergedTargetsAndAMergeThatAddedTargetsResetsTheRefreshCount() throws java.io.IOException {
        String cleanup = source("WoodcutCleanupSkill.java");
        assertFalse(cleanup.contains("cachedTargets = new ArrayList<>(fastCollection.targets());"),
                "the fast pass must not replace the list a merge filled");
        assertTrue(cleanup.contains("for (CleanupTarget t : fastCollection.targets()) {\n                        if (cachedKeys.add(t.pos().asLong())) {\n                            cachedTargets.add(t);"),
                "fast targets are appended with position dedupe");
        assertTrue(cleanup.contains("if (added > 0) {\n                            // Fresh targets: work them before the next refresh, not straight into one.\n                            sinceLastScan = 0;"),
                "a merge that added targets resets sinceLastScan");
    }

    @Test
    void aPlayerOnTopOfTheColumnStandsOnIt() {
        int max = WoodcutCleanupDiagnostics.STANDS_ON_COLUMN_MAX_ABOVE;
        assertTrue(WoodcutCleanupDiagnostics.standsOnColumn(10, 65, 20, 10, 64, 20, max));
        assertTrue(WoodcutCleanupDiagnostics.standsOnColumn(10, 72, 20, 10, 64, 20, max));
    }

    @Test
    void aPlayerBesideBelowOrFarAboveTheColumnDoesNot() {
        int max = WoodcutCleanupDiagnostics.STANDS_ON_COLUMN_MAX_ABOVE;
        assertFalse(WoodcutCleanupDiagnostics.standsOnColumn(11, 65, 20, 10, 64, 20, max));
        assertFalse(WoodcutCleanupDiagnostics.standsOnColumn(10, 65, 21, 10, 64, 20, max));
        assertFalse(WoodcutCleanupDiagnostics.standsOnColumn(10, 64, 20, 10, 64, 20, max));
        assertFalse(WoodcutCleanupDiagnostics.standsOnColumn(10, 60, 20, 10, 64, 20, max));
        assertFalse(WoodcutCleanupDiagnostics.standsOnColumn(10, 73, 20, 10, 64, 20, max));
    }

    @Test
    void theCleaningBotOnItsOwnPillarDoesNotBlockCleanupButAnyOtherPlayerDoes() throws java.io.IOException {
        int max = WoodcutCleanupDiagnostics.STANDS_ON_COLUMN_MAX_ABOVE;
        assertFalse(WoodcutCleanupDiagnostics.blocksColumnCleanup(true, 10, 65, 20, 10, 64, 20, max));
        assertTrue(WoodcutCleanupDiagnostics.blocksColumnCleanup(false, 10, 65, 20, 10, 64, 20, max));
        assertFalse(WoodcutCleanupDiagnostics.blocksColumnCleanup(false, 11, 65, 20, 10, 64, 20, max));
        String cleanup = source("WoodcutCleanupSkill.java");
        assertTrue(cleanup.contains("blocksColumnCleanup(\n                    player == bot,"),
                "the column guard exempts the cleaning bot itself");
        assertEquals(2, cleanup.split("isPlayerStandingOnColumn\\(world, pos, bot\\)", -1).length - 1,
                "both cleanup mine sites pass the cleaning bot");
    }
}
