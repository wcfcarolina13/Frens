package net.wcfcarolina13.GameAI.services;

import java.util.function.IntFunction;
import java.util.function.IntPredicate;

/** Pure part of the flee route probe in {@link BotFleeService}: how far one direction can be run. */
public final class FleeRoutePolicy {

    /** Deepest drop a bot can walk back up from. */
    public static final int WALK_BACK_DROP = 1;
    /** Deepest drop without fall damage. */
    public static final int NO_DAMAGE_DROP = 3;

    /** One cell of a column under the route. */
    public enum Cell { OPEN, SUPPORT, DEADLY }

    private FleeRoutePolicy() {
    }

    /** Blocks (from 1) that can be run before a wall, or before footing {@code safeFooting} refuses. */
    public static int openBlocks(int maxDist, IntPredicate bodyFits, IntPredicate safeFooting) {
        for (int i = 1; i <= maxDist; i++) {
            if (!bodyFits.test(i) || !safeFooting.test(i)) {
                return i - 1;
            }
        }
        return maxDist;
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

    /**
     * Whether a bot running over this column lands safely.
     *
     * @param maxDrop blocks the ground may lie lower than where the bot runs
     * @param column the cell {@code depth} blocks below the feet; 0 is the feet cell itself
     */
    public static boolean safeFooting(int maxDrop, IntFunction<Cell> column) {
        for (int depth = 0; depth <= maxDrop + 1; depth++) {
            Cell cell = column.apply(depth);
            if (cell != Cell.OPEN) {
                return cell == Cell.SUPPORT;
            }
        }
        return false;
    }
}
