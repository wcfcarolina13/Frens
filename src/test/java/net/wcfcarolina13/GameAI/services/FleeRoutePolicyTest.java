package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import static net.wcfcarolina13.GameAI.services.FleeRoutePolicy.NO_DAMAGE_DROP;
import static net.wcfcarolina13.GameAI.services.FleeRoutePolicy.WALK_BACK_DROP;
import static org.junit.jupiter.api.Assertions.assertEquals;

class FleeRoutePolicyTest {

    /**
     * Side view, top row first; the bot's column is the first character, its feet are the row marked by
     * {@code feetRow}. '#' solid, '|' fence, '~' water, 'L' lava, anything else open.
     */
    private static int run(int maxDrop, int feetRow, String... rows) {
        return FleeRoutePolicy.walkable(3, maxDrop, (step, height) -> {
            int row = feetRow - height;
            char c = row < 0 || row >= rows.length || step >= rows[row].length() ? ' ' : rows[row].charAt(step);
            return switch (c) {
                case '#' -> FleeRoutePolicy.Cell.SOLID;
                case '|' -> FleeRoutePolicy.Cell.TALL;
                case '~' -> FleeRoutePolicy.Cell.WATER;
                case 'L' -> FleeRoutePolicy.Cell.DEADLY;
                default -> FleeRoutePolicy.Cell.OPEN;
            };
        });
    }

    @Test
    void flatGroundIsOpenAndAWallEndsIt() {
        assertEquals(3, run(1, 1, "    ", "    ", "####"));
        assertEquals(1, run(1, 1, "  # ", "  # ", "####"));
        assertEquals(1, run(1, 1, "    ", "  | ", "####"), "a fence is no step");
        assertEquals(1, run(1, 1, "  # ", "    ", "####"), "head height");
    }

    @Test
    void aMinerGetsOutOfItsOwnHole() {
        // Sandbox, 1.1.324: a bot one block down in its dig hole read every side as a wall and stood there.
        assertEquals(3, run(1, 2, "    ", "    ", " ###", "####"));
        assertEquals(0, run(1, 2, "#   ", "    ", " ###", "####"), "no room to jump");
        assertEquals(0, run(1, 2, "    ", " ###", " ###", "####"), "two deep");
    }

    @Test
    void stairsUpAndDownAreRun() {
        assertEquals(3, run(1, 3, "    ", "    ", "  ##", " ###", "####"));
        assertEquals(3, run(1, 1, "    ", "    ", "#   ", "##  ", "### ", "####"));
    }

    @Test
    void aDropTheBotCantClimbOutOfIsOnlyASecondChoice() {
        // Sandbox, 1.1.324: a bot fled into a two-deep moat and stayed there with the golem beside it.
        String[] moat = {"    ", "    ", "##  ", "##  ", "####"};
        assertEquals(1, run(WALK_BACK_DROP, 1, moat));
        assertEquals(3, run(NO_DAMAGE_DROP, 1, moat));
    }

    @Test
    void aDeepDropAndLavaEndARouteAlways() {
        assertEquals(1, run(NO_DAMAGE_DROP, 1, "    ", "    ", "##  ", "##  ", "##  ", "##  ", "####"), "four down");
        assertEquals(1, run(NO_DAMAGE_DROP, 1, "    ", "    ", "##LL", "####"), "a lava lake level with the ground");
        assertEquals(1, run(NO_DAMAGE_DROP, 1, "    ", "    ", "##  ", "##LL", "####"), "lava one down");
        assertEquals(1, run(NO_DAMAGE_DROP, 1, "    ", "  L ", "####"), "lava in the way");
        assertEquals(3, run(NO_DAMAGE_DROP, 1, "    ", "    ", "##~~", "####"), "water is fine");
    }

    @Test
    void aCorneredBotRunsPastTheThreatOnlyWhenNoOtherWayIsOpen() {
        assertEquals(1, FleeRoutePolicy.pick(new int[]{1, 2, 2, 0, 0, 3, 3}, 5), "away first, though shorter");
        assertEquals(6, FleeRoutePolicy.pick(new int[]{0, 0, 0, 0, 0, 1, 3}, 5));
        assertEquals(-1, FleeRoutePolicy.pick(new int[]{0, 0, 0, 0, 0, 0, 0}, 5));
        assertEquals(-1, FleeRoutePolicy.pick(new int[]{0, 0, 0, 0, 0}, 5));
        assertEquals(0, FleeRoutePolicy.pick(new int[]{3, 3, 3, 3, 3}, 5), "the first of equals");
    }
}
