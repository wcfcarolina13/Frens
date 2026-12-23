package net.wcfcarolina13.GameAI.skills.impl;

import net.wcfcarolina13.GameAI.skills.impl.CarveRepairStandPolicy.Cell;
import net.wcfcarolina13.GameAI.skills.impl.CarveRepairStandPolicy.Grid;
import net.wcfcarolina13.GameAI.skills.impl.CarveRepairStandPolicy.Occupied;
import net.wcfcarolina13.GameAI.skills.impl.CarveSettleLoop.Sighting;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** The round at the end of a job, run for real on a small world with its own clock. */
class CarveSettleLoopTest {

    /** Somebody at a place for a while. Nobody here climbs. */
    private record Visit(String who, Cell at, long from, long until) {}

    private static final long FOREVER = Long.MAX_VALUE;

    private static final class World implements CarveSettleLoop.Site {
        final Set<Cell> solid;
        final List<Cell> open;
        final List<Visit> visits = new ArrayList<>();
        /** Blocks that don't go in before this time. */
        final Map<Cell, Long> stuck = new HashMap<>();
        final Map<Cell, Long> closedAt = new HashMap<>();
        Cell bot;
        long now;
        long msPerStep = 200;
        long msPerTry = 100;

        World(Set<Cell> solid, Cell bot, Cell... holes) {
            this.solid = new HashSet<>(solid);
            this.open = new ArrayList<>(List.of(holes));
            this.solid.removeAll(open);
            this.bot = bot;
        }

        Map<Cell, String> settle() {
            return new CarveSettleLoop(this).run(CarveSettleLoop.BUDGET_MS);
        }

        @Override
        public long now() {
            return now;
        }

        @Override
        public boolean aborted() {
            return false;
        }

        @Override
        public Cell bot() {
            return bot;
        }

        @Override
        public Grid grid() {
            return CarveRepairStandPolicyTest.ground(solid);
        }

        @Override
        public List<Cell> open() {
            return List.copyOf(open);
        }

        @Override
        public boolean walk(List<Cell> path, long deadline) {
            now += 100 + msPerStep * (path.size() - 1);
            bot = path.get(path.size() - 1);
            return now <= deadline;
        }

        @Override
        public Map<Cell, Sighting> closeFromHere(List<Cell> holes, List<Cell> hopeful, Grid grid) {
            if (!CarveRepairStandPolicy.staysFree(bot, holes, grid)) {
                return Map.of();
            }
            Map<Cell, Sighting> seen = new HashMap<>();
            for (Cell hole : holes) {
                if (!CarveRepairStandPolicy.reaches(bot, hole)
                        || CarveRepairStandPolicy.wallsInAnother(hole, hopeful.stream().filter(open::contains).toList(), bot, grid())) {
                    continue;
                }
                Sighting there = look(hole, holes);
                if (there.who() == Occupied.NOBODY) {
                    now += msPerTry;
                    if (now >= stuck.getOrDefault(hole, 0L)) {
                        open.remove(hole);
                        solid.add(hole);
                        closedAt.put(hole, now);
                        continue;
                    }
                }
                seen.put(hole, there);
            }
            return seen;
        }

        @Override
        public Sighting look(Cell hole, List<Cell> holes) {
            Set<String> in = new HashSet<>();
            for (Visit v : visits) {
                if (now < v.from() || now >= v.until()) {
                    continue;
                }
                if (CarveRepairStandPolicy.shutsIn(v.at(), hole, holes, grid(), false)) {
                    return new Sighting(Occupied.BEHIND_IT, Set.of());
                }
                if (v.at().equals(hole) || new Cell(v.at().x(), v.at().y() + 1, v.at().z()).equals(hole)) {
                    in.add(v.who());
                }
            }
            return in.isEmpty() ? Sighting.NOBODY : new Sighting(Occupied.IN_THE_HOLE, in);
        }

        @Override
        public void waitsAt(Cell hole, Occupied who) {}

        @Override
        public void pause(long ms) {
            now += ms;
        }
    }

    /** A free-standing wall along x=0, three high, with open ground on both sides. */
    private static Set<Cell> wall() {
        Set<Cell> solid = new HashSet<>();
        for (int z = -30; z <= 30; z++) {
            for (int y = 1; y <= 3; y++) {
                solid.add(new Cell(0, y, z));
            }
        }
        return solid;
    }

    private static final Cell A = new Cell(0, 1, 0);
    private static final Cell A_HEAD = new Cell(0, 2, 0);
    private static final Cell B = new Cell(0, 1, 3);
    private static final Cell FAR = new Cell(0, 1, 20);
    private static final Cell FAR_HEAD = new Cell(0, 2, 20);
    private static final Cell BOT = new Cell(2, 1, 0);

    @Test
    void holesNobodyIsInAreClosed() {
        World w = new World(wall(), BOT, A, A_HEAD, B, FAR);
        assertEquals(List.of(), List.copyOf(w.settle().keySet().stream().filter(w.open::contains).toList()));
        assertEquals(Set.of(A, A_HEAD, B, FAR), w.closedAt.keySet());
    }

    /** The wait is for the one who is in the way now, not for whoever was there before. */
    @Test
    void theNextOneInASecondHoleGetsTheirOwnWait() {
        World w = new World(wall(), BOT, A, B);
        w.visits.add(new Visit("stays", A, 0, FOREVER)); // the bot waits here first, with the second hole in view
        w.visits.add(new Visit("first", B, 0, 9_000));
        w.visits.add(new Visit("second", B, 9_000, 14_000));
        Map<Cell, String> left = w.settle();
        assertEquals("OCCUPIED", left.get(A));
        assertTrue(w.closedAt.containsKey(B), "left open though the second one walked on after 5 s: " + w.now);
    }

    /** Somebody seen from afar gets the whole wait once the bot is there. */
    @Test
    void theWalkToASecondHoleIsNoWaiting() {
        World w = new World(wall(), BOT, A, B);
        w.msPerStep = 4_000;
        w.visits.add(new Visit("slow", B, 0, FOREVER));
        long[] arrived = {0};
        World watching = w;
        Map<Cell, String> left = new CarveSettleLoop(new Relay(w) {
            @Override
            public boolean walk(List<Cell> path, long deadline) {
                boolean there = super.walk(path, deadline);
                if (path.size() > 1) {
                    arrived[0] = watching.now;
                }
                return there;
            }
        }).run(300_000L);
        assertEquals("OCCUPIED", left.get(B));
        assertTrue(w.now - arrived[0] >= CarveRepairStandPolicy.PASSER_BY_WAIT_MS - w.msPerStep,
                "gave up " + (w.now - arrived[0]) + " ms after getting there");
    }

    /** Whoever was out of sight for a while may have been away, so an old sighting doesn't count. */
    @Test
    void aSightingFromBeforeTheBotWasElsewhereDoesNotCount() {
        World w = new World(wall(), new Cell(2, 1, 1), A, FAR);
        w.stuck.put(FAR, FOREVER);
        w.msPerStep = 10;
        w.msPerTry = 3_000; // five tries at the far hole take 15 s
        w.visits.add(new Visit("resident", A, 0, 1_500));
        w.visits.add(new Visit("resident", A, 10_000, 20_000));
        w.settle();
        assertTrue(w.closedAt.containsKey(A), "given up at " + w.now);
    }

    /** One person in both blocks of a gap is waited for once. */
    @Test
    void oneStayerInTwoHolesIsWaitedForOnce() {
        World w = new World(wall(), BOT, A, A_HEAD);
        w.visits.add(new Visit("stays", A, 0, FOREVER));
        Map<Cell, String> left = w.settle();
        assertEquals(Map.of(A, "OCCUPIED", A_HEAD, "OCCUPIED"), left);
        assertTrue(w.now >= CarveRepairStandPolicy.PASSER_BY_WAIT_MS && w.now < 13_000, "took " + w.now);
    }

    @Test
    void anEmptyHoleStartsTheWaitAgain() {
        World w = new World(wall(), BOT, A);
        w.msPerTry = 1_000;
        w.stuck.put(A, 7_500L); // the try while it is empty fails
        w.visits.add(new Visit("villager", A, 0, 6_000));
        w.visits.add(new Visit("villager", A, 7_000, 14_000));
        w.settle();
        assertTrue(w.closedAt.containsKey(A), "the wait from before it was empty still counted: " + w.now);
    }

    /** While somebody is in one hole the others get closed. */
    @Test
    void theBotGoesOnWithTheOthersMeanwhile() {
        World w = new World(wall(), BOT, A, FAR);
        w.visits.add(new Visit("stays", A, 0, FOREVER));
        Map<Cell, String> left = w.settle();
        assertEquals("OCCUPIED", left.get(A));
        assertTrue(w.closedAt.get(FAR) < CarveRepairStandPolicy.PASSER_BY_WAIT_MS, "closed at " + w.closedAt.get(FAR));
    }

    /** When time runs out every hole is reported with what was in the way there. */
    @Test
    void theReasonIsRightWhenTimeRunsOut() {
        World w = new World(wall(), BOT, A, B, FAR);
        w.stuck.put(A, FOREVER);
        w.msPerTry = 20_000;
        w.visits.add(new Visit("stays", B, 0, FOREVER));
        Map<Cell, String> left = w.settle();
        assertTrue(w.now >= CarveSettleLoop.BUDGET_MS);
        assertEquals("FAILED", left.get(A), "it was there, and the block didn't go in");
        assertEquals("OCCUPIED", left.get(B), "seen, but never its turn");
        assertNull(left.get(FAR), "not looked at yet");
    }

    /** A hole where the bot waits when time runs out. */
    @Test
    void theReasonIsRightWhileWaiting() {
        World w = new World(wall(), BOT, A);
        w.visits.add(new Visit("stays", A, 0, FOREVER));
        assertEquals(Map.of(A, "OCCUPIED"), new CarveSettleLoop(w).run(3_000L));
    }

    /** A closed 7x7 room, no door, with a hole east. The bot has room enough to close it from inside. */
    private static Set<Cell> room() {
        Set<Cell> solid = new HashSet<>();
        for (int x = -5; x <= 5; x++) {
            for (int z = -5; z <= 5; z++) {
                for (int y = 1; y <= 3; y++) {
                    if (y == 3 || Math.abs(x) > 3 || Math.abs(z) > 3) {
                        solid.add(new Cell(x, y, z));
                    }
                }
            }
        }
        return solid;
    }

    @Test
    void somebodyInTheSameClosedRoomAsTheBotKeepsTheirWayOut() {
        Cell[] exit = {new Cell(4, 1, 0), new Cell(4, 2, 0), new Cell(5, 1, 0), new Cell(5, 2, 0)};
        World alone = new World(room(), new Cell(0, 1, 0), exit);
        alone.settle();
        assertEquals(List.of(), alone.open, "closed when nobody is inside with the bot");

        World shared = new World(room(), new Cell(0, 1, 0), exit);
        shared.visits.add(new Visit("villager", new Cell(-2, 1, 2), 0, FOREVER));
        Map<Cell, String> left = shared.settle();
        assertEquals(4, shared.open.size(), "the villager was shut in");
        assertEquals(Set.of("NEEDED"), Set.copyOf(left.values()));
    }

    @Test
    void aDeadEndInTheirRoomIsStillClosed() {
        World w = new World(room(), new Cell(0, 1, 0), new Cell(-4, 1, 0), new Cell(-4, 2, 0));
        w.visits.add(new Visit("villager", new Cell(-2, 1, 2), 0, FOREVER));
        w.settle();
        assertEquals(List.of(), w.open, "it leads nowhere, so nobody loses a way out");
    }

    /** Walks to {@code hole}'s side never arrive. */
    private static Relay blockedAt(World w, Cell hole) {
        return new Relay(w) {
            @Override
            public boolean walk(List<Cell> path, long deadline) {
                if (Math.abs(path.get(path.size() - 1).z() - hole.z()) <= 4) {
                    w.now = Math.min(deadline, w.now + 2_500);
                    return false;
                }
                return super.walk(path, deadline);
            }
        };
    }

    @Test
    void aHoleTheBotCantGetToDoesNotUseUpTheTimeOfTheOthers() {
        World w = new World(wall(), BOT, FAR);
        w.visits.add(new Visit("stays", FAR, 0, FOREVER));
        assertEquals(Map.of(FAR, "OCCUPIED"), new CarveSettleLoop(blockedAt(w, FAR)).run(CarveSettleLoop.BUDGET_MS));
        assertTrue(w.now < 15_000, "walks that get nowhere are waiting too: " + w.now);
    }

    @Test
    void aStreamOfPeopleHoldsTheBotUpForHalfAMinuteAtMost() {
        World w = new World(wall(), BOT, A, FAR, FAR_HEAD);
        w.visits.add(new Visit("slow", A, 0, 5_000)); // seen first, and then the bot goes on to the other one
        for (int i = 0; i < 20; i++) {
            w.visits.add(new Visit("passer-by " + i, FAR, i * 5_000L, (i + 1) * 5_000L));
        }
        Map<Cell, String> left = w.settle();
        assertEquals("OCCUPIED", left.get(FAR));
        assertEquals("OCCUPIED", left.get(FAR_HEAD), "the same people, so no wait of its own");
        assertTrue(w.closedAt.containsKey(A), "never came back: " + left + " at " + w.now);
    }

    /** Cut short on the way there, by the clock or by a stop, the bot doesn't know whether it could have walked there. */
    @Test
    void aWalkThatIsCutShortSaysNothingAboutTheHole() {
        World w = new World(wall(), BOT, FAR);
        assertEquals(Map.of(), new CarveSettleLoop(w).run(2_000L));

        World stopped = new World(wall(), BOT, FAR);
        assertEquals(Map.of(), new CarveSettleLoop(new Relay(stopped) {
            private boolean stop;

            @Override
            public boolean aborted() {
                return stop;
            }

            @Override
            public boolean walk(List<Cell> path, long deadline) {
                stop = true;
                return false;
            }
        }).run(CarveSettleLoop.BUDGET_MS));
    }

    @Test
    void aHoleNoWalkGetsToIsUnreachable() {
        World w = new World(wall(), BOT, FAR);
        assertEquals(Map.of(FAR, "UNREACHABLE"), new CarveSettleLoop(blockedAt(w, FAR)).run(CarveSettleLoop.BUDGET_MS));
        assertTrue(w.now < 20_000, "five tries, not the whole minute: " + w.now);
    }

    @Test
    void aSecondStandIsTriedWhenTheFirstIsNoGood() {
        World w = new World(wall(), BOT, A);
        w.stuck.put(A, 450L);
        w.settle();
        assertEquals(List.of(), w.open);
    }

    /** Gone between two looks: the same stand is good again, and none of the tries is used up. */
    @Test
    void whoeverJustLeftCostsNoTry() {
        World w = new World(wall(), BOT, A);
        int[] looks = {0};
        new CarveSettleLoop(new Relay(w) {
            @Override
            public Map<Cell, Sighting> closeFromHere(List<Cell> open, List<Cell> hopeful, Grid grid) {
                return looks[0]++ < 8 ? Map.of(A, new Sighting(Occupied.IN_THE_HOLE, Set.of("in and out")))
                        : super.closeFromHere(open, hopeful, grid);
            }
        }).run(CarveSettleLoop.BUDGET_MS);
        assertEquals(List.of(), w.open);
    }

    @Test
    void aServerThatDoesNotAnswerIsWaitedForTenSeconds() {
        World w = new World(wall(), BOT, A);
        Map<Cell, String> left = new CarveSettleLoop(new Relay(w) {
            @Override
            public Map<Cell, Sighting> closeFromHere(List<Cell> open, List<Cell> hopeful, Grid grid) {
                return Map.of(A, Sighting.NO_ANSWER);
            }

            @Override
            public Sighting look(Cell hole, List<Cell> open) {
                return Sighting.NO_ANSWER;
            }
        }).run(CarveSettleLoop.BUDGET_MS);
        assertEquals(Map.of(A, "FAILED"), left);
        assertTrue(w.now >= CarveRepairStandPolicy.PASSER_BY_WAIT_MS && w.now < 13_000, "took " + w.now);
    }

    /** A hole that was given up on and then closed from the next one's stand doesn't end the round early. */
    @Test
    void aHoleClosedAfterAllIsNoLongerCounted() {
        World w = new World(wall(), BOT, A, B, FAR);
        w.stuck.put(A, FOREVER);
        w.stuck.put(B, FOREVER);
        int[] walks = {0};
        new CarveSettleLoop(new Relay(w) {
            @Override
            public boolean walk(List<Cell> path, long deadline) {
                if (++walks[0] > CarveSettleLoop.MAX_STANDS) {
                    w.stuck.clear();
                }
                return super.walk(path, deadline);
            }
        }).run(CarveSettleLoop.BUDGET_MS);
        assertEquals(List.of(), w.open);
    }

    private static class Relay implements CarveSettleLoop.Site {
        private final CarveSettleLoop.Site to;

        Relay(CarveSettleLoop.Site to) {
            this.to = to;
        }

        @Override
        public long now() {
            return to.now();
        }

        @Override
        public boolean aborted() {
            return to.aborted();
        }

        @Override
        public Cell bot() {
            return to.bot();
        }

        @Override
        public Grid grid() {
            return to.grid();
        }

        @Override
        public List<Cell> open() {
            return to.open();
        }

        @Override
        public boolean walk(List<Cell> path, long deadline) {
            return to.walk(path, deadline);
        }

        @Override
        public Map<Cell, Sighting> closeFromHere(List<Cell> open, List<Cell> hopeful, Grid grid) {
            return to.closeFromHere(open, hopeful, grid);
        }

        @Override
        public Sighting look(Cell hole, List<Cell> open) {
            return to.look(hole, open);
        }

        @Override
        public void waitsAt(Cell hole, Occupied who) {
            to.waitsAt(hole, who);
        }

        @Override
        public void pause(long ms) {
            to.pause(ms);
        }
    }
}
