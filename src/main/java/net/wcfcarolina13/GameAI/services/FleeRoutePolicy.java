package net.wcfcarolina13.GameAI.services;

/** Pure part of the golem escape's route choice in {@link BotFleeService}. */
public final class FleeRoutePolicy {

    /** Deepest drop a bot can walk back up from. */
    public static final int WALK_BACK_DROP = 1;
    /** Deepest drop without fall damage. */
    public static final int NO_DAMAGE_DROP = 3;

    /** One block cell beside or under the route. */
    public enum Cell {
        OPEN, WATER,
        /** Can be stood on and stepped up to. */
        SOLID,
        /** Too tall to step up to (fence, wall). */
        TALL,
        /** Lava, magma, fire and the like. */
        DEADLY
    }

    /** The cells along one direction. */
    @FunctionalInterface
    public interface Route {
        /**
         * @param step   blocks from the bot; 0 is its own column
         * @param height blocks above the bot's feet; negative is below
         */
        Cell at(int step, int height);
    }

    private FleeRoutePolicy() {
    }

    /**
     * How many blocks the bot can run along {@code route}, up to {@code maxSteps}: up steps of one block,
     * down drops of up to {@code maxDrop}, never over a deeper one, never into or onto a deadly block.
     */
    public static int walkable(int maxSteps, int maxDrop, Route route) {
        int feet = 0;
        for (int step = 1; step <= maxSteps; step++) {
            Cell low = route.at(step, feet);
            Cell high = route.at(step, feet + 1);
            if (low == Cell.DEADLY || high == Cell.DEADLY || blocks(high) || low == Cell.TALL) {
                return step - 1;
            }
            if (low == Cell.SOLID) {
                if (blocks(route.at(step, feet + 2)) || blocks(route.at(step - 1, feet + 2))) {
                    return step - 1; // no room to jump up
                }
                feet++;
                continue;
            }
            int drop = low == Cell.WATER ? 0 : dropTo(maxDrop, step, feet, route);
            if (drop < 0) {
                return step - 1;
            }
            feet -= drop;
        }
        return maxSteps;
    }

    /** Blocks down to safe footing, or -1 when there is none within {@code maxDrop}. */
    private static int dropTo(int maxDrop, int step, int feet, Route route) {
        for (int drop = 0; drop <= maxDrop; drop++) {
            Cell ground = route.at(step, feet - drop - 1);
            if (ground != Cell.OPEN) {
                return ground == Cell.DEADLY ? -1 : drop;
            }
        }
        return -1;
    }

    private static boolean blocks(Cell cell) {
        return cell == Cell.SOLID || cell == Cell.TALL;
    }

    /**
     * The direction to run: the longest of the first {@code away} ones (they lead away or sideways),
     * the first of equals. Only when none of those is open, the longest of the rest, which lead past
     * the threat. -1 when nothing is open.
     */
    public static int pick(int[] openBlocks, int away) {
        int best = longest(openBlocks, 0, Math.min(away, openBlocks.length));
        return best >= 0 ? best : longest(openBlocks, away, openBlocks.length);
    }

    private static int longest(int[] openBlocks, int from, int to) {
        int best = -1;
        for (int i = from; i < to; i++) {
            if (openBlocks[i] > (best < 0 ? 0 : openBlocks[best])) {
                best = i;
            }
        }
        return best;
    }
}
