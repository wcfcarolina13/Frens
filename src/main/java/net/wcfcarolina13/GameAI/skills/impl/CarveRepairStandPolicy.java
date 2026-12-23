package net.wcfcarolina13.GameAI.skills.impl;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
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
    /** Open space bigger than this is not a pocket. */
    private static final int POCKET_CELLS = 48;
    /** Somebody can be shut in a whole room. */
    private static final int ROOM_CELLS = 1_500;
    private static final Leak NOWHERE = (x, y, z) -> false;
    private static final int AIR_RADIUS = 6;
    private static final int[][] NEIGHBOURS = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
    private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    private CarveRepairStandPolicy() {}

    record Cell(int x, int y, int z) {}

    /** What a block means to somebody who wants to get past it. */
    interface Grid {
        /** A body can be in this block. */
        boolean clear(int x, int y, int z);

        /** This block can be stood on. */
        boolean supports(int x, int y, int z);

        /** A full block nobody sees or walks through. False for doors, furniture and chunks that aren't loaded. */
        boolean wall(int x, int y, int z);

        /** A door, gate or trapdoor: a way out for whoever is behind it. */
        boolean opens(int x, int y, int z);

        /** A ladder, vine or scaffolding: a body can climb through it, but not walk. */
        boolean climbs(int x, int y, int z);
    }

    private interface Leak {
        boolean at(int x, int y, int z);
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

            @Override
            public boolean wall(int x, int y, int z) {
                return closed.contains(new Cell(x, y, z)) || grid.wall(x, y, z);
            }

            @Override
            public boolean opens(int x, int y, int z) {
                return !closed.contains(new Cell(x, y, z)) && grid.opens(x, y, z);
            }

            @Override
            public boolean climbs(int x, int y, int z) {
                return !closed.contains(new Cell(x, y, z)) && grid.climbs(x, y, z);
            }
        };
    }

    /**
     * Would closing {@code hole} wall in another open hole, so that nobody outside could close that one any more? The
     * open holes right above and below count as closed too, since they go in one after the other.
     */
    static boolean wallsInAnother(Cell hole, Collection<Cell> open, Cell bot, Grid grid) {
        Set<Cell> column = column(hole, open);
        Grid closed = withClosed(grid, column);
        for (Cell other : open) {
            if (!column.contains(other) && cutOff(other, bot, closed, NOWHERE) && !cutOff(other, bot, grid, NOWHERE)) {
                return true;
            }
        }
        return false;
    }

    private static Set<Cell> column(Cell hole, Collection<Cell> open) {
        Set<Cell> column = new HashSet<>();
        column.add(hole);
        for (Cell other : open) {
            if (other.x() == hole.x() && other.z() == hole.z() && Math.abs(other.y() - hole.y()) <= 1) {
                column.add(other);
            }
        }
        return column;
    }

    /**
     * The pocket {@code hole} is in when that is inside solid blocks: no way to it, nothing to see, and nothing but wall
     * around it. Empty otherwise.
     */
    static Set<Cell> walledPocket(Cell hole, Cell bot, Grid grid) {
        return enclosed(List.of(hole), bot, grid, (x, y, z) -> !grid.wall(x, y, z), POCKET_CELLS, true);
    }

    /**
     * Would closing {@code hole} take away somebody's way out? True when they can get to open space or a door now, and
     * can't once it is closed. Where the hole, the bot or the next floor is doesn't matter, only where they can go. If they
     * can't get out now either, closing changes nothing for them.
     *
     * @param feet the block their feet are in
     * @param climbs a ladder is a way up. True for players and frens. Villagers and pets walk past one or drop down it, but
     *               don't go up on purpose. They count as shut in as well when only a climb would have got them out.
     */
    static boolean shutsIn(Cell feet, Cell hole, Collection<Cell> open, Grid grid, boolean climbs) {
        Set<Cell> column = column(hole, open);
        Grid now = climbable(grid);
        Grid then = withClosed(now, column);
        List<Cell> body = new ArrayList<>(List.of(feet, new Cell(feet.x(), feet.y() + 1, feet.z())));
        body.removeAll(column);
        if (body.isEmpty()) {
            return false; // in the hole, not behind it
        }
        // On farmland, carpet or a bed the feet are in a block that isn't clear, and only the head counts.
        List<Cell> free = body.stream().filter(c -> then.clear(c.x(), c.y(), c.z())).toList();
        List<Cell> from = free.isEmpty() ? body : free;
        return losesWayOut(from, now, then, true) || !climbs && losesWayOut(from, now, then, false);
    }

    private static boolean losesWayOut(List<Cell> from, Grid now, Grid then, boolean upLadders) {
        return !getsOut(from, then, upLadders) && getsOut(from, now, upLadders);
    }

    private static boolean getsOut(List<Cell> from, Grid grid, boolean upLadders) {
        return from.stream().anyMatch(c -> grid.opens(c.x(), c.y(), c.z()))
                || enclosed(from, null, grid, grid::opens, ROOM_CELLS, upLadders).isEmpty();
    }

    private static Grid climbable(Grid grid) {
        return new Grid() {
            @Override
            public boolean clear(int x, int y, int z) {
                return grid.clear(x, y, z) || grid.climbs(x, y, z);
            }

            @Override
            public boolean supports(int x, int y, int z) {
                return grid.supports(x, y, z);
            }

            @Override
            public boolean wall(int x, int y, int z) {
                return grid.wall(x, y, z);
            }

            @Override
            public boolean opens(int x, int y, int z) {
                return grid.opens(x, y, z);
            }

            @Override
            public boolean climbs(int x, int y, int z) {
                return grid.climbs(x, y, z);
            }
        };
    }

    private static boolean cutOff(Cell hole, Cell bot, Grid grid, Leak leak) {
        return !enclosed(List.of(hole), bot, grid, leak, POCKET_CELLS, true).isEmpty();
    }

    /**
     * Everywhere one can go from {@code from} when that is at most {@code max} cells with no leak and no bot, otherwise
     * nothing.
     *
     * @param bot null when it doesn't matter where the bot is
     * @param upLadders whether a ladder on the way leads up
     */
    private static Set<Cell> enclosed(Collection<Cell> from, Cell bot, Grid grid, Leak leak, int max, boolean upLadders) {
        Set<Cell> seen = new HashSet<>(from);
        ArrayDeque<Cell> open = new ArrayDeque<>(from);
        while (!open.isEmpty()) {
            Cell at = open.poll();
            if (bot != null && at.x() == bot.x() && at.z() == bot.z() && (at.y() == bot.y() || at.y() == bot.y() + 1)) {
                return Set.of();
            }
            for (int[] n : NEIGHBOURS) {
                Cell next = new Cell(at.x() + n[0], at.y() + n[1], at.z() + n[2]);
                if (n[1] > 0 && !upLadders && onlyByLadder(at, next, grid)) {
                    continue;
                }
                if (grid.clear(next.x(), next.y(), next.z())) {
                    if (seen.add(next)) {
                        if (seen.size() > max) {
                            return Set.of();
                        }
                        open.add(next);
                    }
                } else if (leak.at(next.x(), next.y(), next.z())) {
                    return Set.of();
                }
            }
        }
        return seen;
    }

    /** The way up is on a ladder, or in the air of the opening right beside one. Steps next to a ladder are still steps. */
    private static boolean onlyByLadder(Cell at, Cell up, Grid grid) {
        return grid.climbs(at.x(), at.y(), at.z()) || grid.climbs(up.x(), up.y(), up.z())
                || !grid.supports(at.x(), at.y() - 1, at.z()) && (besideLadder(at, grid) || besideLadder(up, grid));
    }

    private static boolean besideLadder(Cell at, Grid grid) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (grid.climbs(at.x() + dx, at.y(), at.z() + dz)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** With every hole closed, can the bot still walk around from {@code from}? */
    static boolean staysFree(Cell from, Collection<Cell> holes, Grid grid) {
        Grid closed = withClosed(grid, holes);
        return standable(closed, from.x(), from.y(), from.z())
                && walkable(from, closed, OPEN_GROUND_CELLS).size() >= OPEN_GROUND_CELLS;
    }

    /**
     * The cell from which {@code hole} can be closed with the bot left on open ground. The one with the shortest way
     * through the air to the hole comes first: a cell just behind a wall is close too, but can't see it.
     *
     * @param tried stands that were no good
     */
    static Choice choose(Cell start, Cell hole, Collection<Cell> holes, Set<Cell> tried, Grid grid) {
        Map<Cell, Cell> cameFrom = walkable(start, grid, MAX_SEARCH_CELLS);
        Grid closed = withClosed(grid, holes);
        Map<Cell, Integer> air = airDistance(hole, grid);
        // The sort is stable, so of two equally close cells the one with the shorter walk comes first.
        List<Cell> inReach = cameFrom.keySet().stream()
                .filter(cell -> reaches(cell, hole) && standable(closed, cell.x(), cell.y(), cell.z()))
                .sorted(Comparator.<Cell>comparingInt(cell ->
                                air.getOrDefault(new Cell(cell.x(), cell.y() + 1, cell.z()), Integer.MAX_VALUE))
                        .thenComparingDouble(cell -> distanceSq(cell, hole)))
                .toList();
        for (Cell cell : inReach) {
            if (!tried.contains(cell) && staysFree(cell, holes, grid)) {
                return new Choice(Outcome.STAND, pathTo(cell, cameFrom));
            }
        }
        return new Choice(inReach.isEmpty() ? Outcome.UNREACHABLE : Outcome.WOULD_SEAL, List.of());
    }

    /** Steps through open blocks from the hole, for the blocks close enough to matter. */
    private static Map<Cell, Integer> airDistance(Cell hole, Grid grid) {
        Map<Cell, Integer> steps = new HashMap<>();
        ArrayDeque<Cell> open = new ArrayDeque<>();
        steps.put(hole, 0);
        open.add(hole);
        while (!open.isEmpty()) {
            Cell at = open.poll();
            for (int[] n : NEIGHBOURS) {
                Cell next = new Cell(at.x() + n[0], at.y() + n[1], at.z() + n[2]);
                if (Math.abs(next.x() - hole.x()) <= AIR_RADIUS && Math.abs(next.y() - hole.y()) <= AIR_RADIUS
                        && Math.abs(next.z() - hole.z()) <= AIR_RADIUS && !steps.containsKey(next)
                        && grid.clear(next.x(), next.y(), next.z())) {
                    steps.put(next, steps.get(at) + 1);
                    open.add(next);
                }
            }
        }
        return steps;
    }

    private static double distanceSq(Cell stand, Cell hole) {
        double dx = hole.x() - stand.x();
        double dy = hole.y() + 0.5D - stand.y();
        double dz = hole.z() - stand.z();
        return dx * dx + dy * dy + dz * dz;
    }

    static boolean reaches(Cell stand, Cell hole) {
        return distanceSq(stand, hole) <= REACH_SQ;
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

    /** Who a hole can't be closed on right now. NO_ANSWER: the server didn't say in time. */
    enum Occupied { NOBODY, IN_THE_HOLE, BEHIND_IT, NO_ANSWER }

    /** How long a hole is kept for people to walk on, while the bot stands by. The walk there is no waiting. */
    static final long PASSER_BY_WAIT_MS = 10_000L;

    /** What to say about a hole if time runs out now. */
    static String soFar(Occupied who, boolean reached) {
        return switch (who) {
            case IN_THE_HOLE -> "OCCUPIED";
            case BEHIND_IT -> "NEEDED";
            case NO_ANSWER, NOBODY -> reached ? "FAILED" : "UNREACHABLE";
        };
    }

    /**
     * Why the bot gives up on a hole it just failed to close, or null to try again.
     *
     * @param reason what was wrong when nobody was in the way
     * @param lastStand there is no other place left to try from
     */
    static String givesUp(Occupied who, String reason, boolean lastStand, long waitedMs) {
        return switch (who) {
            case BEHIND_IT -> "NEEDED";
            case IN_THE_HOLE -> waitedMs < PASSER_BY_WAIT_MS ? null : "OCCUPIED";
            case NO_ANSWER -> waitedMs < PASSER_BY_WAIT_MS ? null : reason;
            case NOBODY -> lastStand ? reason : null;
        };
    }

    /** What the bot says once the job is over, or null when there is nothing to say. */
    static String report(int closed, int walledIn, int wouldSeal, int needed, int occupied, int unreachable, int failed, int unfinished,
                         String where) {
        int left = wouldSeal + needed + occupied + unreachable + failed + unfinished;
        if (closed == 0 && walledIn == 0 && left == 0) {
            return null;
        }
        StringBuilder said = new StringBuilder();
        if (closed > 0) {
            said.append("Closed ").append(holes(closed)).append(" I had dug to get around.");
        }
        if (walledIn > 0) {
            if (closed > 0) {
                said.append(' ');
            }
            said.append(holes(walledIn)).append(" I dug ").append(walledIn == 1 ? "is" : "are")
                    .append(" shut inside solid blocks where I can't get to ").append(walledIn == 1 ? "it" : "them")
                    .append(", so I left ").append(walledIn == 1 ? "it." : "them.");
        }
        if (left > 0) {
            if (said.length() > 0) {
                said.append(' ');
            }
            said.append(holes(left)).append(" I dug ").append(left == 1 ? "is" : "are").append(" still open near ")
                    .append(where).append(": ");
            List<String> why = new ArrayList<>();
            if (wouldSeal > 0) {
                why.add("closing " + (wouldSeal == 1 ? "it" : "them") + " would shut me in");
            }
            if (needed > 0) {
                why.add((needed == 1 ? "it is" : "they are") + " the only way to another hole or to someone inside");
            }
            if (occupied > 0) {
                why.add("somebody was standing in " + (occupied == 1 ? "it" : "them"));
            }
            if (unreachable > 0) {
                why.add("I can't walk to where I'd close " + (unreachable == 1 ? "it" : "them"));
            }
            if (failed > 0) {
                why.add("the block wouldn't go in");
            }
            if (unfinished > 0) {
                why.add("I had to stop before I got to " + (unfinished == 1 ? "it" : "them"));
            }
            said.append(String.join(", or ", why)).append('.');
        }
        return said.toString();
    }

    private static String holes(int n) {
        return n == 1 ? "1 hole" : n + " holes";
    }
}
