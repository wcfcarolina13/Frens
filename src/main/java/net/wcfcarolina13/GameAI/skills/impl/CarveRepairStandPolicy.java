package net.wcfcarolina13.GameAI.skills.impl;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Where a bot has to stand to close a hole it carved, without shutting itself in.
 *
 * <p>A repair is refused while the bot stands in the pocket the hole leads out of, and that stays so. What this adds is
 * the way out: walk through the hole to a cell that still has open ground around it once every carved hole is closed.
 */
final class CarveRepairStandPolicy {

    /** A stand counts as open ground when at least this many cells can be walked to from it. */
    static final int OPEN_GROUND_CELLS = 40;
    static final int MAX_SEARCH_CELLS = 12_000;
    static final int MAX_SEARCH_RADIUS = 48;
    private static final double REACH_SQ = 20.25D;
    private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    private CarveRepairStandPolicy() {}

    record Cell(int x, int y, int z) {}

    /** The two facts about a block that walking needs. */
    interface Grid {
        /** A body can be in this block. */
        boolean clear(int x, int y, int z);

        /** This block can be stood on. */
        boolean supports(int x, int y, int z);
    }

    enum Outcome { STAND, WOULD_SEAL, UNREACHABLE }

    /** {@code path} runs from the start to the stand, both included, and is empty unless the outcome is STAND. */
    record Choice(Outcome outcome, List<Cell> path) {}

    /** The grid as it will be once {@code holes} are closed. */
    static Grid withClosed(Grid grid, Collection<Cell> holes) {
        Set<Cell> closed = new HashSet<>(holes);
        return new Grid() {
            @Override
            public boolean clear(int x, int y, int z) {
                return !closed.contains(new Cell(x, y, z)) && grid.clear(x, y, z);
            }

            @Override
            public boolean supports(int x, int y, int z) {
                return closed.contains(new Cell(x, y, z)) || grid.supports(x, y, z);
            }
        };
    }

    /** With every hole closed, can the bot still walk around from {@code from}? */
    static boolean staysFree(Cell from, Collection<Cell> holes, Grid grid) {
        Grid closed = withClosed(grid, holes);
        return standable(closed, from.x(), from.y(), from.z())
                && walkable(from, closed, OPEN_GROUND_CELLS).size() >= OPEN_GROUND_CELLS;
    }

    /** The nearest cell (by walking) from which {@code hole} can be closed with the bot left on open ground. */
    static Choice choose(Cell start, Cell hole, Collection<Cell> holes, Grid grid) {
        Map<Cell, Cell> cameFrom = walkable(start, grid, MAX_SEARCH_CELLS);
        Grid closed = withClosed(grid, holes);
        Set<Cell> free = new HashSet<>();
        Set<Cell> shutIn = new HashSet<>();
        boolean inReach = false;
        for (Cell cell : cameFrom.keySet()) {
            if (!reaches(cell, hole) || !standable(closed, cell.x(), cell.y(), cell.z())) {
                continue;
            }
            inReach = true;
            if (shutIn.contains(cell)) {
                continue;
            }
            if (!free.contains(cell)) {
                Set<Cell> around = walkable(cell, closed, OPEN_GROUND_CELLS).keySet();
                if (around.size() < OPEN_GROUND_CELLS) {
                    shutIn.add(cell);
                    continue;
                }
                free.add(cell);
            }
            return new Choice(Outcome.STAND, pathTo(cell, cameFrom));
        }
        return new Choice(inReach ? Outcome.WOULD_SEAL : Outcome.UNREACHABLE, List.of());
    }

    static boolean reaches(Cell stand, Cell hole) {
        double dx = hole.x() - stand.x();
        double dy = hole.y() + 0.5D - stand.y();
        double dz = hole.z() - stand.z();
        return dx * dx + dy * dy + dz * dz <= REACH_SQ;
    }

    static boolean standable(Grid grid, int x, int y, int z) {
        return grid.clear(x, y, z) && grid.clear(x, y + 1, z) && grid.supports(x, y - 1, z);
    }

    /** Cells reachable on foot (one block up or down at a time), nearest first, each with the cell it was entered from. */
    private static Map<Cell, Cell> walkable(Cell start, Grid grid, int maxCells) {
        Map<Cell, Cell> cameFrom = new LinkedHashMap<>();
        ArrayDeque<Cell> open = new ArrayDeque<>();
        cameFrom.put(start, start);
        open.add(start);
        while (!open.isEmpty() && cameFrom.size() < maxCells) {
            Cell at = open.poll();
            for (int[] side : SIDES) {
                Cell next = step(at, side, grid);
                if (next == null || cameFrom.containsKey(next)
                        || Math.abs(next.x() - start.x()) > MAX_SEARCH_RADIUS
                        || Math.abs(next.z() - start.z()) > MAX_SEARCH_RADIUS) {
                    continue;
                }
                cameFrom.put(next, at);
                open.add(next);
                if (cameFrom.size() >= maxCells) {
                    break;
                }
            }
        }
        return cameFrom;
    }

    private static Cell step(Cell at, int[] side, Grid grid) {
        int x = at.x() + side[0];
        int z = at.z() + side[1];
        int y = at.y();
        if (standable(grid, x, y, z)) {
            return new Cell(x, y, z);
        }
        if (standable(grid, x, y + 1, z) && grid.clear(at.x(), y + 2, at.z())) {
            return new Cell(x, y + 1, z);
        }
        if (standable(grid, x, y - 1, z) && grid.clear(x, y + 1, z)) {
            return new Cell(x, y - 1, z);
        }
        return null;
    }

    private static List<Cell> pathTo(Cell end, Map<Cell, Cell> cameFrom) {
        List<Cell> path = new ArrayList<>();
        Cell at = end;
        while (true) {
            path.add(at);
            Cell from = cameFrom.get(at);
            if (from == null || from.equals(at)) {
                break;
            }
            at = from;
        }
        Collections.reverse(path);
        return path;
    }

    /** What the bot says once the job is over, or null when there is nothing to say. */
    static String report(int closed, int wouldSeal, int unreachable, int failed, String where) {
        int left = wouldSeal + unreachable + failed;
        if (closed == 0 && left == 0) {
            return null;
        }
        StringBuilder said = new StringBuilder();
        if (closed > 0) {
            said.append("Closed ").append(holes(closed)).append(" I had dug to get around.");
        }
        if (left > 0) {
            if (closed > 0) {
                said.append(' ');
            }
            said.append(holes(left)).append(" I dug ").append(left == 1 ? "is" : "are").append(" still open near ")
                    .append(where).append(": ");
            List<String> why = new ArrayList<>();
            if (wouldSeal > 0) {
                why.add("closing " + (wouldSeal == 1 ? "it" : "them") + " would shut me in");
            }
            if (unreachable > 0) {
                why.add("I can't walk to where I'd close " + (unreachable == 1 ? "it" : "them"));
            }
            if (failed > 0) {
                why.add("the block wouldn't go in");
            }
            said.append(String.join(", or ", why)).append('.');
        }
        return said.toString();
    }

    private static String holes(int n) {
        return n == 1 ? "1 hole" : n + " holes";
    }
}
