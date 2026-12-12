package net.wcfcarolina13.GameAI.skills.impl;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Issue #128: the moat skill placed none of its floor, lining or overhang; the wall build's finish
 * report counted moat cells and so always said "Partial"; and Resume skipped every side already
 * more than 40% built because the overlap check counted the wall's own blocks.
 */
class FortifyMoatAndReportTest {

    private static final Path SKILL = Path.of("src/main/java/net/wcfcarolina13/GameAI/skills/impl/FortifyVillageSkill.java");
    private static final Path LAYOUT_HELPER = Path.of("src/main/java/net/wcfcarolina13/GameAI/skills/impl/FortifyLayoutHelper.java");
    private static final Path LAYOUT_SERVICE = Path.of("src/main/java/net/wcfcarolina13/GameAI/services/construction/VillageFortificationLayoutService.java");

    @Test
    void ownBlocksNeverCountAsOverlap() {
        assertFalse(FortifyOverlapPolicy.countsAsOverlap(false, true), "the wall's own block is not overlap");
        assertFalse(FortifyOverlapPolicy.countsAsOverlap(true, false), "an open cell is not overlap");
        assertTrue(FortifyOverlapPolicy.countsAsOverlap(false, false), "a foreign solid block is overlap");
    }

    @Test
    void skipsOnlyWhenMoreThanFortyPercentIsForeign() {
        assertFalse(FortifyOverlapPolicy.shouldSkipEdge(100, 40));
        assertTrue(FortifyOverlapPolicy.shouldSkipEdge(100, 41));
        assertFalse(FortifyOverlapPolicy.shouldSkipEdge(0, 0));
    }

    @Test
    void moatPlacementDoesNotDropMoatBlocks() throws IOException {
        String src = Files.readString(SKILL);
        int at = src.indexOf("private int buildBlockList(");
        String body = src.substring(at, src.indexOf("\n    }\n", at));
        assertFalse(body.contains("isActiveFortifyBlock("),
                "buildBlockList's only caller is the moat skill; filtering out moat types places nothing");
    }

    @Test
    void finishReportCountsOnlyTheBlocksTheWallBuildPlaces() throws IOException {
        String src = Files.readString(SKILL);
        int at = src.indexOf("// Final report");
        String report = src.substring(at, src.indexOf("EDGE_COMPLETION_THRESHOLD", at));
        assertTrue(report.contains("countActiveBlocks("));
        assertFalse(report.contains("int totalPlanned = layout.allBlocks().size();"));
    }

    @Test
    void handleStatusCountsOnlyActiveWallBlocksWithPlannedSatisfaction() throws IOException {
        String src = Files.readString(SKILL);
        int at = src.indexOf("private SkillExecutionResult handleStatus(");
        String body = src.substring(at, src.indexOf("\n    }\n", at));
        assertTrue(body.contains("FortifyStatusPolicy.includeInStatus(isActiveFortifyBlock(block))"),
                "handleStatus must exclude moat and clearance cells from status totals and red overlays");
        assertTrue(body.contains("FortifyStatusPolicy.isStatusBlockPresent("),
                "handleStatus must check satisfaction via FortifyStatusPolicy");
        assertTrue(body.contains("isPlannedBlockSatisfied(block, current)"),
                "handleStatus must use isPlannedBlockSatisfied so foreign blocks do not count as present");
        assertFalse(body.contains("int totalPlanned = layout.allBlocks().size();"),
                "handleStatus must not divide by layout.allBlocks().size()");
    }

    @Test
    void handleNewBuildWarningUsesActiveWallBlockCount() throws IOException {
        String src = Files.readString(SKILL);
        int at = src.indexOf("private SkillExecutionResult handleNewBuild(");
        String body = src.substring(at, src.indexOf("\n    }\n", at));
        assertTrue(body.contains("layoutHelper.countActiveBlocks(layout.allBlocks())"),
                "handleNewBuild must compare inventory against active wall blocks only");
        assertFalse(body.contains("buildBlocks < layout.totalBlocks()"),
                "handleNewBuild must not compare inventory against moat-inflated layout.totalBlocks()");
    }

    @Test
    void layoutHelperDelegatesAirCheckBeforeSolidFallback() throws IOException {
        String src = Files.readString(LAYOUT_HELPER);
        int at = src.indexOf("boolean isPlannedBlockSatisfied(");
        String body = src.substring(at, src.indexOf("\n    }\n", at));
        assertTrue(body.contains("FortifyStatusPolicy.checkAirSatisfaction("),
                "isPlannedBlockSatisfied must delegate air check so desired.isAir() runs before current.isAir()");
    }

    @Test
    void moatGeometryExposesLiningAndNeverEmitsBuriedGateMoatBlocks() throws IOException {
        String src = Files.readString(LAYOUT_SERVICE);
        int colAt = src.indexOf("private static void generateWallColumn(");
        String colBody = src.substring(colAt, src.indexOf("\n    }\n", colAt));
        assertTrue(colBody.contains("normalX * 2") && colBody.contains("baseY - 1")
                        && colBody.contains("WallBlockType.MOAT_INNER_FACE"),
                "MOAT_INNER_FACE must sit at offset +2, Y-1 bordering the +3 ditch");
        assertTrue(colBody.contains("baseY - (MOAT_DEPTH - 1)") && colBody.contains("WallBlockType.MOAT_FLOOR"),
                "MOAT_FLOOR must sit at Y-(MOAT_DEPTH-1) (bottom of the 3-deep excavation)");
        assertFalse(colBody.contains("baseY - MOAT_DEPTH"),
                "MOAT_FLOOR must not sit buried at depth 4 (Y-MOAT_DEPTH)");

        int gateAt = src.indexOf("private static void generateGatehouse(");
        String gateBody = src.substring(gateAt, src.indexOf("\n    }\n", gateAt));
        assertFalse(gateBody.contains("WallBlockType.MOAT_INNER_FACE"),
                "gatehouse pillars must not emit buried MOAT_INNER_FACE cells in front of the gate");
    }

    @Test
    void executeMoatDigsDitchBeforeBudgetedLiningAndUsesMasonryOnlyCandidates() throws IOException {
        String src = Files.readString(SKILL);
        int at = src.indexOf("public SkillExecutionResult executeMoat(");
        String body = src.substring(at, src.indexOf("\n    private SkillExecutionResult handleList(", at));

        int ditchDoneReturn = body.indexOf("if (remainingDitchDig > 0)");
        int liningDigQuery = body.indexOf("MoatLiningPolicy.liningDigBudget(");
        assertTrue(ditchDoneReturn > 0 && liningDigQuery > ditchDoneReturn,
                "Phase 1 ditch dig must finish and exit on remainingDitchDig > 0 before Phase 2 queues solid lining cells");
        assertTrue(body.contains("MoatLiningPolicy.needsLiningDig("),
                "executeMoat must queue unlined solid lining cells via MoatLiningPolicy");
        assertTrue(body.contains("activeWallPositions.contains(pos)")
                        && body.contains("activeWallPositions.contains(pos.up())"),
                "executeMoat must guard against overlapping and undercutting active wall/tower/gate blocks");
        assertTrue(body.contains("setActiveMoatLiningDigPositions(Set.of())"),
                "executeMoat must clear activeMoatLiningDigPositions after Phase 2 and on exit");

        int bblAt = src.indexOf("private int buildBlockList(");
        String bblBody = src.substring(bblAt, src.indexOf("\n    }\n", bblAt));
        assertTrue(bblBody.contains("MoatLiningPolicy.shouldSkipPlacement("),
                "buildBlockList must skip solid and already-masonry-lined cells");
        assertTrue(bblBody.contains("buildMoatLiningCandidateList("),
                "buildBlockList must use masonry-only candidates for moat lining types");

        String helperSrc = Files.readString(LAYOUT_HELPER);
        int floorConst = helperSrc.indexOf("MOAT_FLOOR_MASONRY_FALLBACKS");
        String masonryBlock = helperSrc.substring(floorConst, helperSrc.indexOf("PLACEABLE_BUILD_ITEMS", floorConst));
        assertFalse(masonryBlock.contains("Items.STONE,") || masonryBlock.contains("Items.STONE)")
                        || masonryBlock.contains("Items.ANDESITE") || masonryBlock.contains("Items.DIRT"),
                "moat masonry fallback lists must exclude stone, andesite, and dirt");

        int pdpAt = src.indexOf("private Set<BlockPos> plannedDigPositions()");
        String pdpBody = src.substring(pdpAt, src.indexOf("\n    }\n", pdpAt));
        assertFalse(pdpBody.contains("new HashSet"),
                "plannedDigPositions() must return the cached combined set instead of allocating per call");
    }
}
