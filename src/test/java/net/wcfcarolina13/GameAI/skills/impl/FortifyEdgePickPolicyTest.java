package net.wcfcarolina13.GameAI.skills.impl;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FortifyEdgePickPolicyTest {

    // Four edges of a 10x10 square: south (0), east (1), north (2), west (3).
    private static final int[] SX = {0, 10, 10, 0};
    private static final int[] SZ = {0, 0, 10, 10};
    private static final int[] EX = {10, 10, 0, 0};
    private static final int[] EZ = {0, 10, 10, 0};

    @Test
    void picksNearestUnvisitedEdge() {
        assertEquals(0, FortifyEdgePickPolicy.pickNearest(5, -3, SX, SZ, EX, EZ, Set.of()));
        assertEquals(1, FortifyEdgePickPolicy.pickNearest(13, 5, SX, SZ, EX, EZ, Set.of()));
        assertEquals(1, FortifyEdgePickPolicy.pickNearest(5, -3, SX, SZ, EX, EZ, Set.of(0)));
    }

    @Test
    void returnsMinusOneWhenAllVisited() {
        assertEquals(-1, FortifyEdgePickPolicy.pickNearest(5, 5, SX, SZ, EX, EZ, Set.of(0, 1, 2, 3)));
        assertEquals(-1, FortifyEdgePickPolicy.pickNearest(5, 5, new int[0], new int[0], new int[0], new int[0], Set.of()));
    }

    @Test
    void markEmptyEdgeMarksCompletedAndVisited() {
        Set<Integer> completed = new HashSet<>();
        Set<Integer> visited = new HashSet<>();
        FortifyEdgePickPolicy.markEmptyEdge(completed, visited, 2);
        assertEquals(Set.of(2), completed);
        assertEquals(Set.of(2), visited);
    }

    /** Mirrors buildWall's Phase B loop: edges with no place blocks must not be picked twice (#49). */
    @Test
    void wallLoopWithEmptyEdgesTerminatesAfterEachEdgeOnce() {
        Set<Integer> emptyEdges = Set.of(0, 2);
        Set<Integer> completed = new HashSet<>();
        Set<Integer> visited = new HashSet<>(completed);
        List<Integer> picks = new ArrayList<>();
        int ei;
        int guard = 0;
        while ((ei = FortifyEdgePickPolicy.pickNearest(5, -3, SX, SZ, EX, EZ, visited)) >= 0) {
            assertTrue(++guard <= SX.length, "picker looped on edge " + ei + ", picks " + picks);
            picks.add(ei);
            if (emptyEdges.contains(ei)) {
                FortifyEdgePickPolicy.markEmptyEdge(completed, visited, ei);
                continue;
            }
            visited.add(ei);
        }
        assertEquals(4, picks.size());
        assertEquals(Set.of(0, 1, 2, 3), new HashSet<>(picks));
        assertTrue(completed.containsAll(emptyEdges));
    }
}
