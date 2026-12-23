package net.wcfcarolina13.GameAI.skills.impl;

import net.wcfcarolina13.GameAI.skills.impl.CarveRepairStandPolicy.Cell;
import net.wcfcarolina13.GameAI.skills.impl.CarveRepairStandPolicy.Choice;
import net.wcfcarolina13.GameAI.skills.impl.CarveRepairStandPolicy.Grid;
import net.wcfcarolina13.GameAI.skills.impl.CarveRepairStandPolicy.Occupied;
import net.wcfcarolina13.GameAI.skills.impl.CarveRepairStandPolicy.Outcome;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** A carved hole is closed from outside the pocket it leads out of, never from inside it. */
class CarveRepairStandPolicyTest {

    /** Flat ground at y=0, feet at y=1, with extra solid blocks on it. */
    static Grid ground(Set<Cell> solid) {
        return new Grid() {
            @Override
            public boolean clear(int x, int y, int z) {
                return y > 0 && !solid.contains(new Cell(x, y, z));
            }

            @Override
            public boolean supports(int x, int y, int z) {
                return !clear(x, y, z);
            }

            @Override
            public boolean wall(int x, int y, int z) {
                return !clear(x, y, z);
            }

            @Override
            public boolean opens(int x, int y, int z) {
                return false;
            }

            @Override
            public boolean climbs(int x, int y, int z) {
                return false;
            }
        };
    }

    /** A 1x1 pocket at the origin, two high and roofed, with the listed blocks carved away. */
    static Set<Cell> pocket(int wallThickness, Cell... carved) {
        Set<Cell> solid = new HashSet<>();
        for (int x = -wallThickness; x <= wallThickness; x++) {
            for (int z = -wallThickness; z <= wallThickness; z++) {
                for (int y = 1; y <= 3; y++) {
                    if (x != 0 || z != 0 || y == 3) {
                        solid.add(new Cell(x, y, z));
                    }
                }
            }
        }
        solid.removeAll(List.of(carved));
        return solid;
    }

    private static final Cell INSIDE = new Cell(0, 1, 0);
    private static final Cell FEET = new Cell(1, 1, 0);
    private static final Cell HEAD = new Cell(1, 2, 0);

    @Test
    void theBotWalksOutThroughTheHoleAndClosesItFromOutside() {
        Grid grid = ground(pocket(1, FEET, HEAD));
        List<Cell> holes = List.of(FEET, HEAD);
        Choice choice = CarveRepairStandPolicy.choose(INSIDE, FEET, holes, Set.of(), grid);
        assertEquals(Outcome.STAND, choice.outcome());
        assertEquals(INSIDE, choice.path().get(0));
        Cell stand = choice.path().get(choice.path().size() - 1);
        assertTrue(stand.x() > 1, "stands outside the pocket: " + stand);
        assertTrue(CarveRepairStandPolicy.staysFree(stand, holes, grid));
        assertEquals(new Cell(2, 1, 0), stand, "right in front of the hole");
        Choice next = CarveRepairStandPolicy.choose(INSIDE, FEET, holes, Set.of(stand), grid);
        assertEquals(Outcome.STAND, next.outcome());
        assertNotEquals(stand, next.path().get(next.path().size() - 1), "a stand that was no good is not tried again");
    }

    @Test
    void theBotNeverClosesTheHoleFromInsideThePocket() {
        Grid grid = ground(pocket(1, FEET, HEAD));
        assertFalse(CarveRepairStandPolicy.staysFree(INSIDE, List.of(FEET, HEAD), grid));
    }

    @Test
    void aHoleThatDoesNotLeadOutIsLeftOpen() {
        // two layers of wall, only the inner one carved: every cell the bot can stand on is inside
        Grid grid = ground(pocket(2, FEET, HEAD));
        Choice choice = CarveRepairStandPolicy.choose(INSIDE, HEAD, List.of(FEET, HEAD), Set.of(), grid);
        assertNotEquals(Outcome.STAND, choice.outcome());
        assertTrue(choice.path().isEmpty());
    }

    @Test
    void aStandThatOnlyLooksFreeBecauseAnotherHoleIsOpenDoesNotCount() {
        // a sealed 5x5 room with two carved holes: closing one leaves the other as the way out, closing both does not
        Set<Cell> solid = new HashSet<>();
        for (int x = -3; x <= 3; x++) {
            for (int z = -3; z <= 3; z++) {
                boolean wall = Math.abs(x) == 3 || Math.abs(z) == 3;
                for (int y = 1; y <= 3; y++) {
                    if (wall || y == 3) {
                        solid.add(new Cell(x, y, z));
                    }
                }
            }
        }
        List<Cell> holes = List.of(new Cell(3, 1, 0), new Cell(3, 2, 0), new Cell(-3, 1, 0), new Cell(-3, 2, 0));
        solid.removeAll(holes);
        Grid grid = ground(solid);
        assertFalse(CarveRepairStandPolicy.staysFree(INSIDE, holes, grid));
        Choice choice = CarveRepairStandPolicy.choose(INSIDE, holes.get(0), holes, Set.of(), grid);
        assertEquals(Outcome.STAND, choice.outcome());
        assertTrue(Math.abs(choice.path().get(choice.path().size() - 1).x()) > 3);
    }

    @Test
    void aHoleWithNoWayToItIsUnreachable() {
        Grid grid = ground(pocket(1));
        assertEquals(Outcome.UNREACHABLE,
                CarveRepairStandPolicy.choose(INSIDE, new Cell(20, 1, 0), List.of(new Cell(20, 1, 0)), Set.of(), grid).outcome());
    }

    @Test
    void thePathGoesUpAndDownOneBlockAtATime() {
        Set<Cell> solid = new HashSet<>();
        for (int z = -60; z <= 60; z++) {
            solid.add(new Cell(3, 1, z));
        }
        Cell hole = new Cell(8, 2, 0);
        Choice choice = CarveRepairStandPolicy.choose(INSIDE, hole, List.of(hole), Set.of(), ground(solid));
        assertEquals(Outcome.STAND, choice.outcome());
        for (int i = 1; i < choice.path().size(); i++) {
            Cell a = choice.path().get(i - 1);
            Cell b = choice.path().get(i);
            assertEquals(1, Math.abs(a.x() - b.x()) + Math.abs(a.z() - b.z()));
            assertTrue(Math.abs(a.y() - b.y()) <= 1);
        }
    }

    @Test
    void thePlayerHearsWhatWasLeftOpenAndWhy() {
        assertNull(CarveRepairStandPolicy.report(0, 0, 0, 0, 0, 0, 0, 0, ""));
        assertEquals("Closed 2 holes I had dug to get around.", CarveRepairStandPolicy.report(2, 0, 0, 0, 0, 0, 0, 0, ""));
        assertEquals("1 hole I dug is still open near 1, 2, 3: closing it would shut me in.",
                CarveRepairStandPolicy.report(0, 0, 1, 0, 0, 0, 0, 0, "1, 2, 3"));
    }

    /** The room at the origin, a hole dug west into its thick wall, and the way out dug east. Seen in the game 2026-12-22. */
    private static final List<Cell> DEAD_END = List.of(new Cell(-1, 1, 0), new Cell(-1, 2, 0));
    private static final List<Cell> WAY_OUT = List.of(FEET, HEAD, new Cell(2, 1, 0), new Cell(2, 2, 0));
    private static final Cell OUTSIDE = new Cell(3, 1, 0);

    @Test
    void theWayOutStaysOpenWhileAHoleBehindItIs() {
        Set<Cell> solid = pocket(2, WAY_OUT.toArray(new Cell[0]));
        solid.removeAll(DEAD_END);
        List<Cell> open = new java.util.ArrayList<>(DEAD_END);
        open.addAll(WAY_OUT);
        for (Cell exit : WAY_OUT) {
            assertTrue(CarveRepairStandPolicy.wallsInAnother(exit, open, OUTSIDE, ground(solid)), "closed too early: " + exit);
        }
        for (Cell deep : DEAD_END) {
            assertFalse(CarveRepairStandPolicy.wallsInAnother(deep, open, OUTSIDE, ground(solid)));
        }
        solid.addAll(DEAD_END);
        solid.addAll(List.of(FEET, HEAD));
        assertFalse(CarveRepairStandPolicy.wallsInAnother(WAY_OUT.get(2), WAY_OUT.subList(2, 4), OUTSIDE, ground(solid)),
                "with the deep holes closed the way out can be closed");
    }

    @Test
    void theStandIsWhereTheHoleCanBeSeen() {
        // the dead end is two blocks from the open ground west of it, behind a wall, and further from the way out
        Set<Cell> solid = pocket(2, WAY_OUT.toArray(new Cell[0]));
        solid.removeAll(DEAD_END);
        List<Cell> open = new java.util.ArrayList<>(DEAD_END);
        open.addAll(WAY_OUT);
        Choice choice = CarveRepairStandPolicy.choose(OUTSIDE, DEAD_END.get(0), open, Set.of(), ground(solid));
        assertEquals(Outcome.STAND, choice.outcome());
        assertEquals(OUTSIDE, choice.path().get(choice.path().size() - 1));
    }

    @Test
    void onlyAHoleInsideSolidBlocksIsGivenUp() {
        Set<Cell> solid = pocket(2, DEAD_END.toArray(new Cell[0]));
        assertTrue(CarveRepairStandPolicy.walledPocket(DEAD_END.get(0), OUTSIDE, ground(solid)).contains(INSIDE));
        assertEquals(Set.of(), CarveRepairStandPolicy.walledPocket(DEAD_END.get(0), INSIDE, ground(solid)), "the bot is in there");
        Grid door = new Grid() {
            private final Grid blocks = ground(solid);

            @Override
            public boolean clear(int x, int y, int z) {
                return blocks.clear(x, y, z);
            }

            @Override
            public boolean supports(int x, int y, int z) {
                return blocks.supports(x, y, z);
            }

            @Override
            public boolean wall(int x, int y, int z) {
                return blocks.wall(x, y, z) && !(x == 1 && z == 0);
            }

            @Override
            public boolean opens(int x, int y, int z) {
                return x == 1 && z == 0;
            }

            @Override
            public boolean climbs(int x, int y, int z) {
                return false;
            }
        };
        assertEquals(Set.of(), CarveRepairStandPolicy.walledPocket(DEAD_END.get(0), OUTSIDE, door), "a room with a door is no sealed pocket");
        assertFalse(CarveRepairStandPolicy.shutsIn(INSIDE, DEAD_END.get(0), DEAD_END, door, true), "whoever is inside has the door");
        solid.remove(FEET);
        solid.remove(new Cell(2, 1, 0));
        assertEquals(Set.of(), CarveRepairStandPolicy.walledPocket(DEAD_END.get(0), OUTSIDE, ground(solid)), "there is a way in");
        assertEquals("2 holes I dug are shut inside solid blocks where I can't get to them, so I left them.",
                CarveRepairStandPolicy.report(0, 2, 0, 0, 0, 0, 0, 0, ""));
    }

    /** All three places that close a carved hole ask first whether it would wall in another. */
    @Test
    void noRepairPathClosesTheWayOutFirst() throws IOException {
        Path dir = Path.of("src/main/java/net/wcfcarolina13/GameAI/skills/impl");
        String carve = Files.readString(dir.resolve("FortifyCarveHelper.java"));
        String cleanup = Files.readString(dir.resolve("FortifyCleanupProcessor.java"));
        assertTrue(carve.indexOf("stillNeeded(") > 0
                && carve.indexOf("stillNeeded(") < carve.indexOf("tryReplaceMinedBlock(bot, world, pos, repair.state()"));
        assertTrue(cleanup.indexOf("if (stillNeeded(") > 0
                && cleanup.indexOf("if (stillNeeded(") < cleanup.indexOf("tryReplaceMinedBlock(bot, world, pos, task.originalState"));
        assertTrue(cleanup.contains("why = \"stillNeeded\";"));
    }

    /** Closing a hole from outside must not shut in whoever is still behind it. */
    @Test
    void theSpaceBehindAHoleIsKnownBeforeItIsClosed() {
        Grid grid = ground(pocket(1, FEET, HEAD));
        List<Cell> open = List.of(FEET, HEAD);
        for (Cell hole : open) {
            assertTrue(CarveRepairStandPolicy.shutsIn(INSIDE, hole, open, grid, true));
            assertFalse(CarveRepairStandPolicy.shutsIn(new Cell(2, 1, 0), hole, open, grid, true), "in front of it");
            assertFalse(CarveRepairStandPolicy.shutsIn(FEET, hole, open, grid, true), "in the hole is not behind it");
        }
        Set<Cell> hall = new HashSet<>();
        for (int x = -6; x <= 6; x++) {
            for (int z = -6; z <= 6; z++) {
                for (int y = 1; y <= 3; y++) {
                    if (y == 3 || Math.abs(x) == 6 || Math.abs(z) == 6) {
                        hall.add(new Cell(x, y, z));
                    }
                }
            }
        }
        List<Cell> gap = List.of(new Cell(6, 1, 0), new Cell(6, 2, 0));
        hall.removeAll(gap);
        for (int x = -5; x <= 5; x++) {
            for (int z = -5; z <= 5; z++) {
                assertTrue(CarveRepairStandPolicy.shutsIn(new Cell(x, 1, z), gap.get(0), gap, ground(hall), true), "anywhere in the room");
            }
        }
        assertFalse(CarveRepairStandPolicy.shutsIn(new Cell(5, 1, 0), new Cell(5, 1, 1), List.of(), ground(Set.of()), true), "open ground");
        assertEquals("2 holes I dug are still open near 1, 2, 3: they are the only way to another hole or to someone inside.",
                CarveRepairStandPolicy.report(0, 0, 0, 2, 0, 0, 0, 0, "1, 2, 3"));
    }

    /** A cellar with a carved hole in its side and a one-block ladder shaft up through its roof. */
    private static Grid cellar(int ladderTop, Cell... carved) {
        Set<Cell> solid = pocket(1, carved);
        solid.removeIf(c -> c.x() == 0 && c.z() == 0);
        if (ladderTop < 3) {
            solid.add(new Cell(0, 3, 0));
        }
        Set<Cell> ladder = new HashSet<>();
        for (int y = 2; y <= ladderTop; y++) {
            ladder.add(new Cell(0, y, 0));
        }
        return withLadder(ground(solid), ladder);
    }

    private static Grid withLadder(Grid blocks, Set<Cell> ladder) {
        return new Grid() {
            @Override
            public boolean clear(int x, int y, int z) {
                return blocks.clear(x, y, z) && !climbs(x, y, z);
            }

            @Override
            public boolean supports(int x, int y, int z) {
                return blocks.supports(x, y, z);
            }

            @Override
            public boolean wall(int x, int y, int z) {
                return blocks.wall(x, y, z);
            }

            @Override
            public boolean opens(int x, int y, int z) {
                return false;
            }

            @Override
            public boolean climbs(int x, int y, int z) {
                return ladder.contains(new Cell(x, y, z));
            }
        };
    }

    @Test
    void aLadderIsAWayOutWhenItLeadsOut() {
        List<Cell> open = List.of(FEET, HEAD);
        assertFalse(CarveRepairStandPolicy.shutsIn(INSIDE, FEET, open, cellar(3, FEET, HEAD), true));
        assertTrue(CarveRepairStandPolicy.shutsIn(INSIDE, FEET, open, cellar(3, FEET, HEAD), false),
                "a villager or a pet doesn't take the ladder");
        for (Cell at : List.of(INSIDE, new Cell(0, 2, 0))) {
            assertTrue(CarveRepairStandPolicy.shutsIn(at, FEET, open, cellar(2, FEET, HEAD), true),
                    "this one ends at the ceiling, and whoever hangs on it is inside too");
        }
    }

    /** A ladder is thin. A villager can stand in it and walk past it, and drops down one, but doesn't climb it. */
    @Test
    void aVillagerAtOrPastALadderIsStillInside() {
        List<Cell> open = List.of(FEET, HEAD);
        Set<Cell> passage = new HashSet<>();
        for (int x = -3; x <= 0; x++) {
            passage.add(new Cell(x, 1, 0));
            passage.add(new Cell(x, 2, 0));
        }
        Set<Cell> solid = new HashSet<>();
        for (int x = -4; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) {
                for (int y = 1; y <= 3; y++) {
                    solid.add(new Cell(x, y, z));
                }
            }
        }
        solid.removeAll(passage);
        solid.removeAll(open);
        solid.remove(new Cell(-1, 3, 0));
        Grid up = withLadder(ground(solid), Set.of(new Cell(-1, 1, 0), new Cell(-1, 2, 0), new Cell(-1, 3, 0)));
        for (Cell at : passage) {
            assertTrue(CarveRepairStandPolicy.shutsIn(at, FEET, open, up, false), "a villager at " + at);
            assertFalse(CarveRepairStandPolicy.shutsIn(at, FEET, open, up, true), "a player at " + at);
        }

        Cell upstairs = new Cell(-1, 4, 0);
        for (int[] n : new int[][] {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, 0, 1}, {0, 0, -1}}) {
            solid.add(new Cell(-1 + n[0], 4 + n[1], n[2]));
        }
        Grid sealed = withLadder(ground(solid), Set.of(new Cell(-1, 1, 0), new Cell(-1, 2, 0), new Cell(-1, 3, 0)));
        assertTrue(CarveRepairStandPolicy.shutsIn(upstairs, FEET, open, sealed, false),
                "whoever is upstairs comes down the ladder and out through the hole");
    }

    /**
     * A tower without a door: ground floor with a carved hole, a closed middle floor, an open roof, and a ladder in the
     * corner past all of them. Floors are 5x5, two high.
     */
    private static Grid tower(Cell... wider) {
        Set<Cell> solid = new HashSet<>();
        for (int x = -3; x <= 3; x++) {
            for (int z = -3; z <= 3; z++) {
                boolean wall = Math.abs(x) == 3 || Math.abs(z) == 3;
                for (int y = 1; y <= 6; y++) {
                    if (wall || y % 3 == 0) {
                        solid.add(new Cell(x, y, z));
                    }
                }
            }
        }
        Set<Cell> ladder = new HashSet<>();
        for (int y = 1; y <= 6; y++) {
            solid.remove(new Cell(-2, y, -2));
            ladder.add(new Cell(-2, y, -2));
        }
        solid.removeAll(TOWER_GAP);
        solid.removeAll(List.of(wider));
        return withLadder(ground(solid), ladder);
    }

    private static final List<Cell> TOWER_GAP = List.of(new Cell(3, 1, 0), new Cell(3, 2, 0));

    @Test
    void aVillagerOnTheFloorAboveIsShutInToo() {
        Cell gap = TOWER_GAP.get(0);
        assertTrue(CarveRepairStandPolicy.shutsIn(new Cell(0, 1, 0), gap, TOWER_GAP, tower(), false), "ground floor");
        assertTrue(CarveRepairStandPolicy.shutsIn(new Cell(0, 4, 0), gap, TOWER_GAP, tower(), false),
                "middle floor: down the ladder and out through the hole is the only way");
        assertFalse(CarveRepairStandPolicy.shutsIn(new Cell(0, 7, 0), gap, TOWER_GAP, tower(), false), "on the open roof");
        for (int y : new int[] {1, 4, 7}) {
            assertFalse(CarveRepairStandPolicy.shutsIn(new Cell(0, y, 0), gap, TOWER_GAP, tower(), true), "a player climbs out");
        }
    }

    @Test
    void theOpeningBesideTheLadderIsNoWayUpEither() {
        for (Cell beside : List.of(new Cell(-1, 3, -2), new Cell(-1, 3, -1))) {
            Grid grid = tower(beside, new Cell(beside.x(), 6, beside.z()));
            for (int y : new int[] {1, 4}) {
                assertTrue(CarveRepairStandPolicy.shutsIn(new Cell(1, y, 0), TOWER_GAP.get(0), TOWER_GAP, grid, false), "from y " + y);
            }
        }
    }

    /** A passage one wide goes up two steps to the hole. A ladder to the open roof stands beside the steps. */
    @Test
    void stepsBesideALadderAreAWayUp() {
        Set<Cell> solid = new HashSet<>();
        for (int x = -3; x <= 3; x++) {
            for (int z = -2; z <= 2; z++) {
                for (int y = 1; y <= 6; y++) {
                    solid.add(new Cell(x, y, z));
                }
            }
        }
        for (int x = -2; x <= 2; x++) {
            int floor = x <= 0 ? 1 : x + 1;
            solid.removeAll(List.of(new Cell(x, floor, 0), new Cell(x, floor + 1, 0)));
        }
        solid.remove(new Cell(0, 3, 0)); // room to jump
        Set<Cell> ladder = new HashSet<>();
        for (int y = 1; y <= 6; y++) {
            solid.remove(new Cell(0, y, 1));
            ladder.add(new Cell(0, y, 1));
        }
        List<Cell> gap = List.of(new Cell(3, 3, 0), new Cell(3, 4, 0));
        solid.removeAll(gap);
        assertTrue(CarveRepairStandPolicy.shutsIn(new Cell(-2, 1, 0), gap.get(0), gap, withLadder(ground(solid), ladder), false));
    }

    /** Inside a village wall without a roof nobody is shut in, or no hole in the wall would ever be closed. */
    @Test
    void aWalledYardUnderTheSkyIsNoClosedSpace() {
        Set<Cell> solid = new HashSet<>();
        for (int x = -8; x <= 8; x++) {
            for (int z = -8; z <= 8; z++) {
                for (int y = 1; y <= 5 && (Math.abs(x) == 8 || Math.abs(z) == 8); y++) {
                    solid.add(new Cell(x, y, z));
                }
            }
        }
        List<Cell> gap = List.of(new Cell(8, 1, 0), new Cell(8, 2, 0));
        solid.removeAll(gap);
        Grid yard = withLadder(ground(solid), Set.of(new Cell(-7, 1, 0), new Cell(-7, 2, 0), new Cell(-7, 3, 0)));
        assertFalse(CarveRepairStandPolicy.shutsIn(new Cell(0, 1, 0), gap.get(0), gap, yard, false));
        assertFalse(CarveRepairStandPolicy.shutsIn(new Cell(-7, 1, 0), gap.get(0), gap, yard, false), "at the ladder");
    }

    /** A closed room keeps its other holes from being left open for somebody who can't get out through them anyway. */
    @Test
    void aHoleThatLeadsNobodyOutIsClosed() {
        Set<Cell> solid = pocket(2, DEAD_END.toArray(new Cell[0]));
        for (Cell hole : DEAD_END) {
            assertFalse(CarveRepairStandPolicy.shutsIn(INSIDE, hole, DEAD_END, ground(solid), false));
        }
        solid.removeAll(WAY_OUT);
        List<Cell> open = new java.util.ArrayList<>(DEAD_END);
        open.addAll(WAY_OUT);
        for (Cell hole : DEAD_END) {
            assertFalse(CarveRepairStandPolicy.shutsIn(INSIDE, hole, open, ground(solid), false), "the other way is still open");
        }
        for (Cell hole : WAY_OUT) {
            assertTrue(CarveRepairStandPolicy.shutsIn(INSIDE, hole, open, ground(solid), false));
        }
    }

    /** On farmland or carpet the feet are in a block nobody can walk through. The cave below is no way out. */
    @Test
    void onlyTheHeadCountsWhereTheFeetAreInABlock() {
        Set<Cell> solid = pocket(1, FEET, HEAD);
        solid.add(INSIDE);
        assertTrue(CarveRepairStandPolicy.shutsIn(INSIDE, HEAD, List.of(FEET, HEAD), ground(solid), true));
    }

    @Test
    void whatToSayWhenTimeRunsOut() {
        assertEquals("OCCUPIED", CarveRepairStandPolicy.soFar(Occupied.IN_THE_HOLE, true));
        assertEquals("NEEDED", CarveRepairStandPolicy.soFar(Occupied.BEHIND_IT, true));
        assertEquals("FAILED", CarveRepairStandPolicy.soFar(Occupied.NO_ANSWER, true), "nobody was seen, and it could walk there");
        assertEquals("UNREACHABLE", CarveRepairStandPolicy.soFar(Occupied.NO_ANSWER, false));
        assertEquals("2 holes I dug are still open near 1, 2, 3: I had to stop before I got to them.",
                CarveRepairStandPolicy.report(0, 0, 0, 0, 0, 0, 0, 2, "1, 2, 3"));
    }

    /** Somebody walking through the hole is waited for. Somebody who lives behind it isn't. */
    @Test
    void aPasserByGetsTimeToWalkOn() {
        long wait = CarveRepairStandPolicy.PASSER_BY_WAIT_MS;
        for (Occupied who : List.of(Occupied.IN_THE_HOLE, Occupied.NO_ANSWER)) {
            assertNull(CarveRepairStandPolicy.givesUp(who, "FAILED", true, 0L), "tried again: " + who);
            assertNull(CarveRepairStandPolicy.givesUp(who, "FAILED", true, wait - 1));
        }
        assertEquals("OCCUPIED", CarveRepairStandPolicy.givesUp(Occupied.IN_THE_HOLE, "FAILED", false, wait));
        assertEquals("FAILED", CarveRepairStandPolicy.givesUp(Occupied.NO_ANSWER, "FAILED", false, wait));
        assertEquals("NEEDED", CarveRepairStandPolicy.givesUp(Occupied.BEHIND_IT, "FAILED", false, 0L));
        assertNull(CarveRepairStandPolicy.givesUp(Occupied.NOBODY, "UNREACHABLE", false, 0L), "another stand");
        assertEquals("UNREACHABLE", CarveRepairStandPolicy.givesUp(Occupied.NOBODY, "UNREACHABLE", true, 0L));
    }

    @Test
    void thePlayerHearsThatSomebodyStoodInTheHole() {
        assertEquals("1 hole I dug is still open near 1, 2, 3: somebody was standing in it.",
                CarveRepairStandPolicy.report(0, 0, 0, 0, 1, 0, 0, 0, "1, 2, 3"));
        assertEquals("2 holes I dug are still open near 1, 2, 3: somebody was standing in them.",
                CarveRepairStandPolicy.report(0, 0, 0, 0, 2, 0, 0, 0, "1, 2, 3"));
    }

    /** The repair right after breaking through asks who is in the gap, like the queued ones, and never buries anybody. */
    @Test
    void theRepairRightAfterTheBreakLooksForPeopleFirst() throws IOException {
        Path dir = Path.of("src/main/java/net/wcfcarolina13/GameAI/skills/impl");
        String carve = Files.readString(dir.resolve("FortifyCarveHelper.java"));
        int from = carve.indexOf("// Walk through the gap toward a point");
        int to = carve.indexOf("Break-through success", from);
        assertTrue(from > 0 && to > from);
        assertFalse(carve.substring(from, to).contains("tryReplaceMinedBlock("), "closed without looking");
        assertFalse(Files.readString(dir.resolve("FortifyVillageSkill.java")).contains("replaceMinedBlock("), "the gate exit too");
        String cleanup = Files.readString(dir.resolve("FortifyCleanupProcessor.java"));
        String gap = cleanup.substring(cleanup.indexOf("void closeGap("));
        assertTrue(gap.indexOf("stillNeeded(") > 0 && gap.indexOf("stillNeeded(") < gap.indexOf("tryReplaceMinedBlock("));
        assertTrue(cleanup.contains("state.isIn(net.minecraft.registry.tag.BlockTags.CLIMBABLE)"), "ladders are told to the policy");
        assertTrue(cleanup.contains("e instanceof net.minecraft.entity.player.PlayerEntity, e.getBoundingBox()"), "players and frens climb");
    }

    /** Vanilla placement refuses to bury people. The forced one has to ask itself, in the same tick as it places. */
    @Test
    void theForcedPlacementSparesPeople() throws IOException {
        String actions = Files.readString(Path.of("src/main/java/net/wcfcarolina13/GameAI/BotActions.java"));
        String forced = actions.substring(actions.indexOf("PlaceResult forceReplaceBlock(ServerPlayerEntity bot, BlockPos target, List<Item> prioritizedBlocks,"));
        int asks = forced.indexOf("new net.minecraft.util.math.Box(target), spare).isEmpty()");
        assertTrue(asks > forced.indexOf("callOnServerThread(") && asks < forced.indexOf("world.setBlockState("));
        assertTrue(actions.contains("return forceReplaceBlock(bot, target, prioritizedBlocks, other -> isSomebody(other, bot));"),
                "everybody who doesn't say otherwise");
        try (var files = Files.walk(Path.of("src/main/java"))) {
            List<String> otherwise = new java.util.ArrayList<>();
            for (Path file : files.filter(p -> p.toString().endsWith(".java") && !p.endsWith("BotActions.java")).toList()) {
                String src = Files.readString(file);
                for (int at = src.indexOf("forceReplaceBlock("); at >= 0; at = src.indexOf("forceReplaceBlock(", at + 1)) {
                    if (src.substring(at, src.indexOf(';', at)).contains("->")) {
                        otherwise.add(file.getFileName().toString());
                    }
                }
            }
            assertEquals(List.of("FortifyEscapeHelper.java"), otherwise, "only the pillar under the bot's own feet");
        }
    }

    /** Every fortify job has to settle its carved holes before its layout is dropped. */
    @Test
    void everyJobClosesItsCarvedHolesBeforeItEnds() throws IOException {
        String src = Files.readString(Path.of(
                "src/main/java/net/wcfcarolina13/GameAI/skills/impl/FortifyVillageSkill.java"));
        int from = src.indexOf("public SkillExecutionResult execute(");
        int drops = 0;
        for (int at = src.indexOf("this.currentLayout = null;", from); at >= 0;
             at = src.indexOf("this.currentLayout = null;", at + 1)) {
            drops++;
            assertTrue(src.substring(0, at).stripTrailing().endsWith("settleCarveRepairs(source, bot, world);"),
                    "layout dropped without settling, job end " + drops);
        }
        assertEquals(3, drops, "wall build, patch and moat");
        assertTrue(src.contains("cleanupHelper.setWorldKey("), "the queue outlives a world");
    }
}
