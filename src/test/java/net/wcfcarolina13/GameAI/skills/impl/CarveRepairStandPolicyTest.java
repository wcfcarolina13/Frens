package net.wcfcarolina13.GameAI.skills.impl;

import net.wcfcarolina13.GameAI.skills.impl.CarveRepairStandPolicy.Cell;
import net.wcfcarolina13.GameAI.skills.impl.CarveRepairStandPolicy.Choice;
import net.wcfcarolina13.GameAI.skills.impl.CarveRepairStandPolicy.Grid;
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
    private static Grid ground(Set<Cell> solid) {
        return new Grid() {
            @Override
            public boolean clear(int x, int y, int z) {
                return y > 0 && !solid.contains(new Cell(x, y, z));
            }

            @Override
            public boolean supports(int x, int y, int z) {
                return !clear(x, y, z);
            }
        };
    }

    /** A 1x1 pocket at the origin, two high and roofed, with the listed blocks carved away. */
    private static Set<Cell> pocket(int wallThickness, Cell... carved) {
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
        Choice choice = CarveRepairStandPolicy.choose(INSIDE, FEET, holes, grid);
        assertEquals(Outcome.STAND, choice.outcome());
        assertEquals(INSIDE, choice.path().get(0));
        Cell stand = choice.path().get(choice.path().size() - 1);
        assertTrue(stand.x() > 1, "stands outside the pocket: " + stand);
        assertTrue(CarveRepairStandPolicy.staysFree(stand, holes, grid));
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
        Choice choice = CarveRepairStandPolicy.choose(INSIDE, HEAD, List.of(FEET, HEAD), grid);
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
        Choice choice = CarveRepairStandPolicy.choose(INSIDE, holes.get(0), holes, grid);
        assertEquals(Outcome.STAND, choice.outcome());
        assertTrue(Math.abs(choice.path().get(choice.path().size() - 1).x()) > 3);
    }

    @Test
    void aHoleWithNoWayToItIsUnreachable() {
        Grid grid = ground(pocket(1));
        assertEquals(Outcome.UNREACHABLE,
                CarveRepairStandPolicy.choose(INSIDE, new Cell(20, 1, 0), List.of(new Cell(20, 1, 0)), grid).outcome());
    }

    @Test
    void thePathGoesUpAndDownOneBlockAtATime() {
        Set<Cell> solid = new HashSet<>();
        for (int z = -60; z <= 60; z++) {
            solid.add(new Cell(3, 1, z));
        }
        Cell hole = new Cell(8, 2, 0);
        Choice choice = CarveRepairStandPolicy.choose(INSIDE, hole, List.of(hole), ground(solid));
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
        assertNull(CarveRepairStandPolicy.report(0, 0, 0, 0, ""));
        assertEquals("Closed 2 holes I had dug to get around.", CarveRepairStandPolicy.report(2, 0, 0, 0, ""));
        assertEquals("1 hole I dug is still open near 1, 2, 3: closing it would shut me in.",
                CarveRepairStandPolicy.report(0, 1, 0, 0, "1, 2, 3"));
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
