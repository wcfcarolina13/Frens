package net.wcfcarolina13.GameAI.skills.impl;

import net.wcfcarolina13.GameAI.skills.impl.CarveRepairStandPolicy.Cell;
import net.wcfcarolina13.GameAI.skills.impl.CarveRepairStandPolicy.Choice;
import net.wcfcarolina13.GameAI.skills.impl.CarveRepairStandPolicy.Grid;
import net.wcfcarolina13.GameAI.skills.impl.CarveRepairStandPolicy.Occupied;
import net.wcfcarolina13.GameAI.skills.impl.CarveRepairStandPolicy.Outcome;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The round a bot makes at the end of a fortify job to close the holes it carved: which hole is next, where to stand, how
 * long to wait for whoever is in it, and why one stays open. Everything it does to the world goes through {@link Site}.
 */
final class CarveSettleLoop {

    static final long BUDGET_MS = 60_000L;
    static final int MAX_STANDS = 5;
    static final long POLL_MS = 500L;
    /** The longest the bot stands by at one gap, all its blocks together, however many people pass through it. The others get their turn too. */
    static final long LONGEST_WAIT_MS = 3 * CarveRepairStandPolicy.PASSER_BY_WAIT_MS;
    /** Stands for somebody the server couldn't name. */
    static final Object UNKNOWN = "?";

    /** Who a hole can't be closed on, and who exactly is standing in it. */
    record Sighting(Occupied who, Set<?> inTheHole) {
        static final Sighting NOBODY = new Sighting(Occupied.NOBODY, Set.of());
        static final Sighting NO_ANSWER = new Sighting(Occupied.NO_ANSWER, Set.of(UNKNOWN));
    }

    interface Site {
        long now();

        boolean aborted();

        Cell bot();

        Grid grid();

        /** The carved holes that are still open. */
        List<Cell> open();

        /** False when the bot didn't get to the end of the path. */
        boolean walk(List<Cell> path, long deadline);

        /**
         * Closes what can be closed from where the bot stands.
         *
         * @param hopeful the open holes that may still get closed
         * @return who was seen at the holes that were looked at and are still open
         */
        Map<Cell, Sighting> closeFromHere(List<Cell> open, List<Cell> hopeful, Grid grid);

        Sighting look(Cell hole, List<Cell> open);

        void waitsAt(Cell hole, Occupied who);

        void pause(long ms);
    }

    private final Site site;
    private final Map<Cell, String> left = new HashMap<>();
    private final Map<Cell, String> soFar = new HashMap<>();
    private final Map<Cell, Set<Cell>> tried = new HashMap<>();
    private final Set<Cell> reached = new HashSet<>();
    private final Set<Cell> waiting = new HashSet<>();
    private final Set<Cell> waitLogged = new HashSet<>();
    /** Per hole, who is in it and since when the bot has watched them there without a break. */
    private final Map<Cell, Map<Object, Long>> watched = new HashMap<>();
    /** By column: a gap is two or three blocks high, and whoever walks through is in all of them. */
    private final Map<Cell, Long> stoodBy = new HashMap<>();
    /** Time spent walking from one place to another. It is no waiting. */
    private long walked;

    CarveSettleLoop(Site site) {
        this.site = site;
    }

    /** Why each hole that is still open afterwards was left. A hole that isn't in here never got its turn. */
    Map<Cell, String> run(long deadline) {
        List<Cell> open = site.open();
        while (left.size() < open.size() && site.now() < deadline && !site.aborted()) {
            Cell at = site.bot();
            Grid grid = site.grid();
            List<Cell> hopeful = hopeful(open);
            // The holes behind an exit come before the exit.
            Cell hole = open.stream().filter(h -> !left.containsKey(h))
                    .min(Comparator.<Cell, Boolean>comparing(h -> CarveRepairStandPolicy.wallsInAnother(h, hopeful, at, grid))
                            .thenComparing(waiting::contains) // whoever is in there gets time to walk on
                            .thenComparingInt(h -> distanceSq(at, h))).orElseThrow();
            Set<Cell> stands = tried.computeIfAbsent(hole, h -> new HashSet<>());
            if (CarveRepairStandPolicy.wallsInAnother(hole, hopeful, at, grid)) {
                left.put(hole, "NEEDED"); // every hole that could go first has had its turn
                continue;
            }
            Choice choice = CarveRepairStandPolicy.choose(at, hole, open, stands, grid);
            if (choice.outcome() != Outcome.STAND) {
                left.put(hole, stands.isEmpty() ? choice.outcome().name()
                        : CarveRepairStandPolicy.soFar(Occupied.NOBODY, reached.contains(hole)));
                continue;
            }
            Cell stand = choice.path().get(choice.path().size() - 1);
            stands.add(stand);
            long setsOff = site.now();
            long before = standingTime();
            boolean arrived = site.walk(choice.path(), deadline);
            if (!arrived && (site.now() >= deadline || site.aborted())) {
                break; // cut short, which says nothing about the hole
            }
            if (arrived && choice.path().size() > 1) {
                walked += site.now() - setsOff;
            }
            Map<Cell, Sighting> seen = Map.of();
            if (arrived) {
                reached.add(hole);
                seen = site.closeFromHere(open, hopeful, grid);
                open = site.open();
            }
            seen.forEach(this::note); // one person can stand in two of them
            left.keySet().retainAll(open);
            waiting.remove(hole);
            if (!open.contains(hole)) {
                watched.keySet().retainAll(seen.keySet());
                continue;
            }
            Sighting there = site.look(hole, open);
            note(hole, there);
            Set<Cell> watching = new HashSet<>(seen.keySet());
            watching.add(hole);
            watched.keySet().retainAll(watching); // whoever is seen again later may have been away
            Occupied first = seen.getOrDefault(hole, Sighting.NOBODY).who();
            boolean gone = there.who() == Occupied.NOBODY && first != Occupied.NOBODY;
            soFar.put(hole, CarveRepairStandPolicy.soFar(gone ? first : there.who(), reached.contains(hole)));
            String why = gone ? null // so it can be closed from here after all
                    : CarveRepairStandPolicy.givesUp(there.who(), soFar.get(hole), stands.size() >= MAX_STANDS, waited(hole));
            if (why != null) {
                left.put(hole, why);
            } else if (gone || there.who() != Occupied.NOBODY) {
                if (waitLogged.add(hole)) {
                    site.waitsAt(hole, gone ? first : there.who());
                }
                waiting.add(hole);
                stands.remove(stand); // nothing wrong with where the bot stood
                site.pause(POLL_MS);
                if (stoodBy.merge(new Cell(hole.x(), 0, hole.z()), standingTime() - before, Long::sum) >= LONGEST_WAIT_MS) {
                    left.put(hole, soFar.get(hole));
                }
            }
        }
        Map<Cell, String> reasons = new HashMap<>(soFar);
        reasons.putAll(left);
        return reasons;
    }

    private void note(Cell hole, Sighting seen) {
        switch (seen.who()) {
            case NOBODY -> {
                watched.remove(hole);
                if (!"FAILED".equals(soFar.get(hole)) && !"UNREACHABLE".equals(soFar.get(hole))) {
                    soFar.remove(hole);
                }
            }
            case BEHIND_IT -> {
                watched.remove(hole);
                soFar.put(hole, CarveRepairStandPolicy.soFar(Occupied.BEHIND_IT, true));
            }
            case IN_THE_HOLE -> {
                Map<Object, Long> since = watched.computeIfAbsent(hole, h -> new HashMap<>());
                since.keySet().retainAll(seen.inTheHole());
                seen.inTheHole().forEach(who -> since.putIfAbsent(who, standingTime()));
                soFar.put(hole, CarveRepairStandPolicy.soFar(Occupied.IN_THE_HOLE, true));
            }
            case NO_ANSWER -> watched.computeIfAbsent(hole, h -> new HashMap<>()).putIfAbsent(UNKNOWN, standingTime());
        }
    }

    private long standingTime() {
        return site.now() - walked;
    }

    /** How long the one who has been in {@code hole} the longest has been watched there. */
    private long waited(Cell hole) {
        long now = standingTime();
        return watched.getOrDefault(hole, Map.of()).values().stream().mapToLong(since -> now - since).max().orElse(0L);
    }

    /** The open holes that may still get closed. One that was given up on no longer keeps the exit in front of it open. */
    private List<Cell> hopeful(List<Cell> open) {
        return open.stream().filter(h -> !left.containsKey(h)
                || Set.of("WOULD_SEAL", "NEEDED", "OCCUPIED").contains(left.get(h))).toList();
    }

    private static int distanceSq(Cell a, Cell b) {
        int dx = a.x() - b.x();
        int dy = a.y() - b.y();
        int dz = a.z() - b.z();
        return dx * dx + dy * dy + dz * dz;
    }
}
