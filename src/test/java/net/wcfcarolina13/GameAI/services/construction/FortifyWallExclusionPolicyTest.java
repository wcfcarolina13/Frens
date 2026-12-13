package net.wcfcarolina13.GameAI.services.construction;

import com.google.gson.Gson;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FortifyWallExclusionPolicyTest {

    @Test
    void ccwSquareCoversTowersWallsMoatAndLeavesInteriorAndOuterHouseClear() {
        // CCW rectangle 20x12: longest edge is edge 0 (0,0)->(20,0) (gatehouse on south-side z=0)
        List<int[]> ccw = List.of(
                new int[] {0, 0},
                new int[] {20, 0},
                new int[] {20, 12},
                new int[] {0, 12}
        );

        assertTrue(FortifyWallExclusionPolicy.signedAreaDoubled(ccw) > 0L);
        Set<Long> excluded = FortifyWallExclusionPolicy.excludedColumnsForHull(ccw, 0);

        // 3x3 tower around every corner vertex
        for (int[] v : ccw) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    assertTrue(excluded.contains(FortifyWallExclusionPolicy.packXZ(v[0] + dx, v[1] + dz)),
                            "missing tower cell at (" + (v[0] + dx) + "," + (v[1] + dz) + ")");
                }
            }
        }

        // East edge (20,0)->(20,12): outward normal is (+1, 0), wall at x=20, berm x=21, lining x=22, floor x=23
        for (int off = 0; off <= 3; off++) {
            assertTrue(excluded.contains(FortifyWallExclusionPolicy.packXZ(20 + off, 6)),
                    "missing east wall/moat offset +" + off);
        }
        // Inward from east edge (x=19, z=6) must NOT be excluded with pad=0
        assertFalse(excluded.contains(FortifyWallExclusionPolicy.packXZ(19, 6)));
        // Beyond moat floor (x=24, z=6) and a new house 6 blocks outside (x=26, z=6) must NOT be excluded
        assertFalse(excluded.contains(FortifyWallExclusionPolicy.packXZ(24, 6)));
        assertFalse(excluded.contains(FortifyWallExclusionPolicy.packXZ(26, 6)));

        // North edge (20,12)->(0,12): outward normal is (0, +1) -> z=12..15 excluded, z=11 & z=16 clear
        for (int off = 0; off <= 3; off++) {
            assertTrue(excluded.contains(FortifyWallExclusionPolicy.packXZ(10, 12 + off)));
        }
        assertFalse(excluded.contains(FortifyWallExclusionPolicy.packXZ(10, 11)));
        assertFalse(excluded.contains(FortifyWallExclusionPolicy.packXZ(10, 18)));

        // West edge (0,12)->(0,0): outward normal is (-1, 0) -> x=0..-3 excluded, x=1 & x=-4 clear
        for (int off = 0; off <= 3; off++) {
            assertTrue(excluded.contains(FortifyWallExclusionPolicy.packXZ(-off, 6)));
        }
        assertFalse(excluded.contains(FortifyWallExclusionPolicy.packXZ(1, 6)));
        assertFalse(excluded.contains(FortifyWallExclusionPolicy.packXZ(-4, 6)));

        // Village interior center must never be excluded
        assertFalse(excluded.contains(FortifyWallExclusionPolicy.packXZ(10, 6)));
    }

    @Test
    void gatehouseEdgeCoversPillarsAndLintelWithoutBlockingApproachOutsideGate() {
        // Edge 0 (0,0)->(20,0) is uniquely longest: 21 traced points, mid=10, gateStart=9, gateEnd=12
        List<int[]> rect = List.of(
                new int[] {0, 0},
                new int[] {20, 0},
                new int[] {20, 12},
                new int[] {0, 12}
        );
        Set<Long> excluded = FortifyWallExclusionPolicy.excludedColumnsForHull(rect, 0);

        // Gatehouse pillars (x=9, x=12) and lintel (x=10, x=11) at z=0 are excluded
        for (int x = 9; x <= 12; x++) {
            assertTrue(excluded.contains(FortifyWallExclusionPolicy.packXZ(x, 0)),
                    "gatehouse column x=" + x + " must be excluded");
        }
        // Moat is NOT emitted in front of gatehouse pillars/gap (z=-2, z=-3 at x=9..12)
        for (int x = 9; x <= 12; x++) {
            assertFalse(excluded.contains(FortifyWallExclusionPolicy.packXZ(x, -2)),
                    "no buried moat in front of gate at x=" + x + ", z=-2");
            assertFalse(excluded.contains(FortifyWallExclusionPolicy.packXZ(x, -3)),
                    "no buried moat in front of gate at x=" + x + ", z=-3");
        }
        // Flanking wall sections on the same edge DO exclude moat offsets z=-1..-3
        for (int off = 0; off <= 3; off++) {
            assertTrue(excluded.contains(FortifyWallExclusionPolicy.packXZ(5, -off)));
            assertTrue(excluded.contains(FortifyWallExclusionPolicy.packXZ(15, -off)));
        }
    }

    @Test
    void cwAndCcwWindingProduceIdenticalOutwardExclusions() {
        // Non-square pentagon with a unique longest edge (0,0)->(22,0)
        List<int[]> ccw = List.of(
                new int[] {0, 0},
                new int[] {22, 0},
                new int[] {24, 10},
                new int[] {11, 16},
                new int[] {-2, 10}
        );
        List<int[]> cw = new ArrayList<>();
        for (int i = ccw.size() - 1; i >= 0; i--) {
            cw.add(ccw.get(i));
        }

        assertTrue(FortifyWallExclusionPolicy.signedAreaDoubled(ccw) > 0L);
        assertTrue(FortifyWallExclusionPolicy.signedAreaDoubled(cw) < 0L);

        // Verify outward normals on every edge point outward in both CW and CCW windings
        long ccwArea = FortifyWallExclusionPolicy.signedAreaDoubled(ccw);
        long cwArea = FortifyWallExclusionPolicy.signedAreaDoubled(cw);
        assertEquals(ccwArea, -cwArea);
        int[] ccwBottomNormal = FortifyWallExclusionPolicy.outwardNormal(0, 0, 22, 0, ccwArea);
        int[] cwBottomNormal = FortifyWallExclusionPolicy.outwardNormal(22, 0, 0, 0, cwArea);
        assertEquals(0, ccwBottomNormal[0]);
        assertEquals(-1, ccwBottomNormal[1]);
        assertEquals(0, cwBottomNormal[0]);
        assertEquals(-1, cwBottomNormal[1]);

        // Reversed CW pentagon and CW rectangle must produce identical excluded column sets to CCW
        Set<Long> ccwCols = FortifyWallExclusionPolicy.excludedColumnsForHull(ccw, 0);
        Set<Long> cwCols = FortifyWallExclusionPolicy.excludedColumnsForHull(cw, 0);
        assertEquals(ccwCols, cwCols);

        List<int[]> rectCcw = List.of(
                new int[] {0, 0}, new int[] {20, 0}, new int[] {20, 12}, new int[] {0, 12}
        );
        List<int[]> rectCw = List.of(
                new int[] {0, 12}, new int[] {20, 12}, new int[] {20, 0}, new int[] {0, 0}
        );
        assertEquals(
                FortifyWallExclusionPolicy.excludedColumnsForHull(rectCcw, 0),
                FortifyWallExclusionPolicy.excludedColumnsForHull(rectCw, 0)
        );
        // Interior center stays clear in both windings
        assertFalse(cwCols.contains(FortifyWallExclusionPolicy.packXZ(10, 6)));
    }

    @Test
    void diagonalGatehouseLintelSubtraceIsCovered() {
        // Longest edge is diagonal (0,0)->(20,7): test that generateGatehouse's fresh traceEdge(left, right)
        // is completely included in the excluded set.
        List<int[]> poly = List.of(
                new int[] {0, 0},
                new int[] {20, 7},
                new int[] {10, 16}
        );
        Set<Long> excluded = FortifyWallExclusionPolicy.excludedColumnsForHull(poly, 0);
        List<int[]> traced = FortifyWallExclusionPolicy.traceEdge(0, 0, 20, 7);
        int mid = traced.size() / 2;
        int[] left = traced.get(mid - 1);
        int[] right = traced.get(mid + 2);
        for (int[] lp : FortifyWallExclusionPolicy.traceEdge(left[0], left[1], right[0], right[1])) {
            assertTrue(excluded.contains(FortifyWallExclusionPolicy.packXZ(lp[0], lp[1])),
                    "missing diagonal gatehouse lintel cell (" + lp[0] + "," + lp[1] + ")");
        }
    }

    @Test
    void padZeroVsPadOneAndNegativePadClamp() {
        List<int[]> rect = List.of(
                new int[] {0, 0}, new int[] {20, 0}, new int[] {20, 12}, new int[] {0, 12}
        );
        Set<Long> pad0 = FortifyWallExclusionPolicy.excludedColumnsForHull(rect, 0);
        Set<Long> padNeg = FortifyWallExclusionPolicy.excludedColumnsForHull(rect, -3);
        Set<Long> pad1 = FortifyWallExclusionPolicy.excludedColumnsForHull(rect, 1);

        assertEquals(pad0, padNeg);
        assertTrue(pad1.containsAll(pad0));
        assertTrue(pad1.size() > pad0.size());
        // With pad=1, 1 block inward (x=19, z=6) and 1 block beyond moat floor (x=24, z=6) are covered
        assertTrue(pad1.contains(FortifyWallExclusionPolicy.packXZ(19, 6)));
        assertTrue(pad1.contains(FortifyWallExclusionPolicy.packXZ(24, 6)));
        // A new building 6 blocks outside (x=26, z=6) is still not excluded
        assertFalse(pad1.contains(FortifyWallExclusionPolicy.packXZ(26, 6)));
    }

    @Test
    void negativeCoordinatesPackWithoutCollisions() {
        long a = FortifyWallExclusionPolicy.packXZ(-100, -250);
        long b = FortifyWallExclusionPolicy.packXZ(-99, -250);
        long c = FortifyWallExclusionPolicy.packXZ(-100, -251);
        assertNotEquals(a, b);
        assertNotEquals(a, c);

        List<int[]> negRect = List.of(
                new int[] {-9200, -2400},
                new int[] {-9180, -2400},
                new int[] {-9180, -2388},
                new int[] {-9200, -2388}
        );
        Set<Long> excluded = FortifyWallExclusionPolicy.excludedColumnsForHull(negRect, 0);
        assertTrue(excluded.contains(FortifyWallExclusionPolicy.packXZ(-9180 + 3, -2394)));
        assertFalse(excluded.contains(FortifyWallExclusionPolicy.packXZ(-9190, -2394)));
    }

    @Test
    void emptyNullAndDegenerateHullsReturnEmptySafely() {
        assertTrue(FortifyWallExclusionPolicy.excludedColumnsForHull(null, 0).isEmpty());
        assertTrue(FortifyWallExclusionPolicy.excludedColumnsForHull(List.of(), 0).isEmpty());
        assertTrue(FortifyWallExclusionPolicy.excludedColumnsForHull(
                List.of(new int[] {0, 0}, new int[] {10, 0}), 0).isEmpty());
        List<int[]> withBadEntries = new ArrayList<>();
        withBadEntries.add(new int[] {0, 0});
        withBadEntries.add(null);
        withBadEntries.add(new int[] {5});
        withBadEntries.add(new int[] {10, 0});
        assertTrue(FortifyWallExclusionPolicy.excludedColumnsForHull(withBadEntries, 0).isEmpty());
        assertTrue(FortifyWallExclusionPolicy.excludedColumnsForHulls(null, 0).isEmpty());
        assertTrue(FortifyWallExclusionPolicy.excludedColumnsForHulls(List.of(), 0).isEmpty());
    }

    @Test
    void multiHullUnionCoversAllWalls() {
        List<int[]> hullA = List.of(
                new int[] {0, 0}, new int[] {12, 0}, new int[] {12, 10}, new int[] {0, 10}
        );
        List<int[]> hullB = List.of(
                new int[] {100, 100}, new int[] {112, 100}, new int[] {112, 110}, new int[] {100, 110}
        );
        Set<Long> union = FortifyWallExclusionPolicy.excludedColumnsForHulls(List.of(hullA, hullB), 0);
        assertTrue(union.contains(FortifyWallExclusionPolicy.packXZ(12 + 3, 5)));
        assertTrue(union.contains(FortifyWallExclusionPolicy.packXZ(112 + 3, 105)));
        assertFalse(union.contains(FortifyWallExclusionPolicy.packXZ(50, 50)));
    }

    @Test
    void cycleTwoExpandRetainsSupersededEdgeInsideMergedHull() {
        // Initial wall H1 has east edge A=(20,0) -> B=(20,12).
        List<int[]> initialHull = List.of(
                new int[] {0, 0},
                new int[] {20, 0},
                new int[] {20, 12},
                new int[] {0, 12}
        );
        // After expanding east around new house N=(34,6), merged hull is A-N-B; old wall A-B at
        // x=20, z=2..10 remains standing in-world inside the expanded hull.
        List<int[]> mergedHull = List.of(
                new int[] {0, 0},
                new int[] {20, 0},
                new int[] {34, 6},
                new int[] {20, 12},
                new int[] {0, 12}
        );

        // Without priorHulls, old A-B wall masonry at (20, 6) is NOT covered by mergedHull alone.
        Set<Long> mergedOnly = FortifyWallExclusionPolicy.excludedColumnsForHull(mergedHull, 0);
        assertFalse(mergedOnly.contains(FortifyWallExclusionPolicy.packXZ(20, 6)),
                "without priorHulls, superseded interior edge A-B would be scanned as village masonry");

        // With priorHulls retaining initialHull, cycle-2 scans exclude both mergedHull and old A-B.
        List<List<int[]>> priorHulls = FortifyWallExclusionPolicy.appendPriorHull(
                List.of(), initialHull, FortifyWallExclusionPolicy.MAX_PRIOR_HULLS);
        List<List<int[]>> allHulls = new ArrayList<>();
        allHulls.add(mergedHull);
        allHulls.addAll(priorHulls);
        Set<Long> cycleTwoExcluded = FortifyWallExclusionPolicy.excludedColumnsForHulls(allHulls, 0);

        // Superseded edge A-B masonry (x=20) and its old moat lining/floor (x=22..23) are excluded.
        assertTrue(cycleTwoExcluded.contains(FortifyWallExclusionPolicy.packXZ(20, 6)));
        assertTrue(cycleTwoExcluded.contains(FortifyWallExclusionPolicy.packXZ(22, 6)));
        assertTrue(cycleTwoExcluded.contains(FortifyWallExclusionPolicy.packXZ(23, 6)));
        // New outer tower at N=(34,6) is also excluded.
        assertTrue(cycleTwoExcluded.contains(FortifyWallExclusionPolicy.packXZ(34, 6)));
        // Village interior and a brand-new house 6 blocks outside N remain unexcluded.
        assertFalse(cycleTwoExcluded.contains(FortifyWallExclusionPolicy.packXZ(10, 6)));
        assertFalse(cycleTwoExcluded.contains(FortifyWallExclusionPolicy.packXZ(40, 6)));
    }

    @Test
    void appendPriorHullHandlesNullsDeduplicatesAndCapsOldest() {
        List<int[]> h1 = List.of(new int[] {0, 0}, new int[] {10, 0}, new int[] {10, 10}, new int[] {0, 10});
        List<int[]> h2 = List.of(new int[] {0, 0}, new int[] {15, 0}, new int[] {15, 10}, new int[] {0, 10});
        List<int[]> h3 = List.of(new int[] {0, 0}, new int[] {20, 0}, new int[] {20, 10}, new int[] {0, 10});
        List<int[]> h4 = List.of(new int[] {0, 0}, new int[] {25, 0}, new int[] {25, 10}, new int[] {0, 10});

        // Null and degenerate inputs never throw
        assertTrue(FortifyWallExclusionPolicy.appendPriorHull(null, null, 16).isEmpty());
        assertTrue(FortifyWallExclusionPolicy.appendPriorHull(null, List.of(new int[] {0, 0}, new int[] {1, 1}), 16).isEmpty());
        assertTrue(FortifyWallExclusionPolicy.appendPriorHull(List.of(h1), h2, 0).isEmpty());

        // Deduplicates exact repeat
        List<List<int[]>> step1 = FortifyWallExclusionPolicy.appendPriorHull(null, h1, 16);
        List<List<int[]>> step1Dup = FortifyWallExclusionPolicy.appendPriorHull(step1, h1, 16);
        assertEquals(1, step1Dup.size());

        // Defensive copy: mutating caller array does not mutate retained hull
        int[] mutableVertex = new int[] {0, 0};
        List<List<int[]>> copied = FortifyWallExclusionPolicy.appendPriorHull(
                null, List.of(mutableVertex, new int[] {10, 0}, new int[] {10, 10}), 16);
        mutableVertex[0] = 999;
        assertEquals(0, copied.get(0).get(0)[0]);

        // Cap drops oldest first (cap=2 across h1, h2, h3, h4 retains h3, h4)
        List<List<int[]>> hist = FortifyWallExclusionPolicy.appendPriorHull(null, h1, 2);
        hist = FortifyWallExclusionPolicy.appendPriorHull(hist, h2, 2);
        hist = FortifyWallExclusionPolicy.appendPriorHull(hist, h3, 2);
        hist = FortifyWallExclusionPolicy.appendPriorHull(hist, h4, 2);
        assertEquals(2, hist.size());
        assertEquals(20, hist.get(0).get(1)[0]);
        assertEquals(25, hist.get(1).get(1)[0]);

        // MAX_PRIOR_HULLS cap enforced
        List<List<int[]>> big = List.of();
        for (int i = 0; i < FortifyWallExclusionPolicy.MAX_PRIOR_HULLS + 5; i++) {
            big = FortifyWallExclusionPolicy.appendPriorHull(
                    big,
                    List.of(new int[] {0, 0}, new int[] {10 + i, 0}, new int[] {10 + i, 10}),
                    FortifyWallExclusionPolicy.MAX_PRIOR_HULLS);
        }
        assertEquals(FortifyWallExclusionPolicy.MAX_PRIOR_HULLS, big.size());
        assertEquals(15, big.get(0).get(1)[0]); // oldest 5 (10..14) evicted
    }

    @Test
    void savedFortificationJsonBackwardCompatibilityAndPriorHullsRoundTrip() {
        Gson gson = new Gson();

        // Legacy JSON with no priorHulls field must deserialize cleanly with empty list (never NPE)
        String legacyJson = """
                {
                  "name": "wall_9200_2399",
                  "worldKey": "world:minecraft:overworld",
                  "hullVertices": [[0, 0], [20, 0], [20, 12], [0, 12]],
                  "searchRadius": 64
                }
                """;
        FortificationPersistenceService.SavedFortification legacy =
                gson.fromJson(legacyJson, FortificationPersistenceService.SavedFortification.class);
        assertNotNull(legacy);
        assertNotNull(legacy.getPriorHulls());
        assertTrue(legacy.getPriorHulls().isEmpty());

        // Populate priorHulls, serialize to JSON, and verify lossless round-trip
        List<int[]> prior1 = List.of(new int[] {0, 0}, new int[] {20, 0}, new int[] {20, 12}, new int[] {0, 12});
        legacy.setPriorHulls(FortifyWallExclusionPolicy.appendPriorHull(
                legacy.getPriorHulls(), prior1, FortifyWallExclusionPolicy.MAX_PRIOR_HULLS));
        String serialized = gson.toJson(legacy);
        FortificationPersistenceService.SavedFortification reloaded =
                gson.fromJson(serialized, FortificationPersistenceService.SavedFortification.class);

        assertEquals(1, reloaded.getPriorHulls().size());
        assertEquals(4, reloaded.getPriorHulls().get(0).size());
        assertEquals(20, reloaded.getPriorHulls().get(0).get(1)[0]);
        assertEquals(12, reloaded.getPriorHulls().get(0).get(2)[1]);
    }

    @Test
    void fortifyDriftAndExpandWireWallExclusionIntoLayoutDetection() throws IOException {
        Path skillPath = Path.of("src/main/java/net/wcfcarolina13/GameAI/skills/impl/FortifyVillageSkill.java");
        String skillSrc = Files.readString(skillPath);

        int driftStart = skillSrc.indexOf("private SkillExecutionResult handleDrift(");
        int expandStart = skillSrc.indexOf("private SkillExecutionResult handleExpand(");
        int snapshotStart = skillSrc.indexOf("private FortifyProgressSnapshot snapshotFortificationProgress(");
        int exclStart = skillSrc.indexOf("private Set<Long> excludedColumnsForWorldWalls(");
        int newBuildStart = skillSrc.indexOf("private SkillExecutionResult handleNewBuild(");
        assertTrue(driftStart > 0 && expandStart > driftStart && snapshotStart > expandStart);
        assertTrue(exclStart > 0 && newBuildStart > exclStart);

        String driftBody = collapseWhitespace(skillSrc.substring(driftStart, expandStart));
        assertTrue(driftBody.contains("excludedColumnsForWorldWalls(server, worldKey, saved)"),
                "handleDrift must compute excluded wall columns");
        assertTrue(driftBody.contains("detectVillagePositions( world, saved.getCenter(), searchRadius, excludedCols)")
                        || driftBody.contains("detectVillagePositions(world, saved.getCenter(), searchRadius, excludedCols)"),
                "handleDrift must pass excludedCols to detectVillagePositions");
        assertTrue(driftBody.contains("generateLayoutFromDetectedPositions( world, saved.getCenter(), detectedAnchors, excludedCols)")
                        || driftBody.contains("generateLayoutFromDetectedPositions(world, saved.getCenter(), detectedAnchors, excludedCols)"),
                "handleDrift must pass excludedCols to layout generation");

        String expandBody = collapseWhitespace(skillSrc.substring(expandStart, snapshotStart));
        assertTrue(expandBody.contains("excludedColumnsForWorldWalls(server, worldKey, existing)"),
                "handleExpand must compute excluded wall columns");
        assertTrue(expandBody.contains("detectVillagePositions( world, existing.getCenter(), searchRadius, excludedCols)")
                        || expandBody.contains("detectVillagePositions(world, existing.getCenter(), searchRadius, excludedCols)"),
                "handleExpand must pass excludedCols to detectVillagePositions");
        assertTrue(expandBody.contains("generateLayoutFromDetectedPositions( world, existing.getCenter(), detectedAnchors, excludedCols)")
                        || expandBody.contains("generateLayoutFromDetectedPositions(world, existing.getCenter(), detectedAnchors, excludedCols)"),
                "handleExpand must pass excludedCols to current layout generation");
        assertTrue(expandBody.contains("generateLayoutFromHull( mergedHull, world, existing.getCenter(), null, excludedCols)")
                        || expandBody.contains("generateLayoutFromHull(mergedHull, world, existing.getCenter(), null, excludedCols)"),
                "handleExpand must pass excludedCols to merged generateLayoutFromHull");
        assertTrue(expandBody.contains("merged.setPriorHulls(FortifyWallExclusionPolicy.appendPriorHull("),
                "handleExpand must retain superseded hull history in merged.priorHulls");

        String exclBody = collapseWhitespace(skillSrc.substring(exclStart, newBuildStart));
        assertTrue(exclBody.contains("getPriorHulls()"),
                "excludedColumnsForWorldWalls must include priorHulls");
        assertTrue(exclBody.contains("seenWallNames"),
                "excludedColumnsForWorldWalls must deduplicate current wall against listForWorld");

        Path layoutPath = Path.of("src/main/java/net/wcfcarolina13/GameAI/services/construction/VillageFortificationLayoutService.java");
        String layoutSrc = collapseWhitespace(Files.readString(layoutPath));
        int detectStart = layoutSrc.indexOf(
                "public static List<WallPoint> detectVillagePositions(ServerWorld world, BlockPos searchCenter, int searchRadius, Set<Long> excludedStructureColumns)");
        int structureScanIdx = layoutSrc.indexOf("// Structure scan:", detectStart);
        int poiScanIdx = layoutSrc.indexOf("// Scan POI blocks", detectStart);
        int exclusionCheckIdx = layoutSrc.indexOf("excludedStructureColumns.contains(packXZ(x, z))", detectStart);
        assertTrue(detectStart > 0 && poiScanIdx > detectStart && structureScanIdx > poiScanIdx,
                "detectVillagePositions sections must be in expected order");
        assertTrue(exclusionCheckIdx > structureScanIdx,
                "exclusion check must run ONLY in the structure-block pass, never filtering villagers or POIs/beds");
    }

    private static String collapseWhitespace(String raw) {
        return raw.replaceAll("\\s+", " ").trim();
    }
}
