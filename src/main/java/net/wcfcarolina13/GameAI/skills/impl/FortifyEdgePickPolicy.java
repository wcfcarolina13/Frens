package net.wcfcarolina13.GameAI.skills.impl;

import java.util.Set;

/**
 * Pure edge-picking rules for the Fortify wall loop, over plain ints so they test without Minecraft.
 *
 * <p>{@code buildWall} loops on {@link #pickNearest} until it returns -1, so every pass through the
 * loop body must add the picked edge to the visited set. An edge with no planned place blocks used to
 * {@code continue} without that, which picked the same edge forever (field row #49).
 */
final class FortifyEdgePickPolicy {

    private FortifyEdgePickPolicy() {
    }

    /**
     * Greedy nearest-neighbour pick: the unvisited edge whose midpoint is closest to the bot.
     * Edge i runs from (startX[i], startZ[i]) to (endX[i], endZ[i]). Returns -1 when none remain.
     */
    static int pickNearest(int botX, int botZ,
                           int[] startX, int[] startZ, int[] endX, int[] endZ,
                           Set<Integer> visited) {
        int nearest = -1;
        double nearestDistSq = Double.MAX_VALUE;
        for (int i = 0; i < startX.length; i++) {
            if (visited.contains(i)) continue;
            double midX = (startX[i] + endX[i]) / 2.0;
            double midZ = (startZ[i] + endZ[i]) / 2.0;
            double dx = botX - midX;
            double dz = botZ - midZ;
            double distSq = dx * dx + dz * dz;
            if (distSq < nearestDistSq) {
                nearestDistSq = distSq;
                nearest = i;
            }
        }
        return nearest;
    }

    /** An edge with nothing to place is done for this run and must not be picked again. */
    static void markEmptyEdge(Set<Integer> completedEdges, Set<Integer> edgesVisited, int edgeIndex) {
        completedEdges.add(edgeIndex);
        edgesVisited.add(edgeIndex);
    }
}
