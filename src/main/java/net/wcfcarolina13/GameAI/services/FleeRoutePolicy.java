package net.wcfcarolina13.GameAI.services;

import java.util.function.IntFunction;
import java.util.function.IntPredicate;

/** Pure part of the flee route probe in {@link BotFleeService}: how far one direction can be run. */
public final class FleeRoutePolicy {

    /** Deepest drop a fleeing bot may run over: no fall damage up to 3 blocks. */
    public static final int MAX_DROP = 3;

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
     * Whether a bot running over this column lands safely.
     *
     * @param column the cell {@code depth} blocks below the feet; 0 is the feet cell itself
     */
    public static boolean safeFooting(IntFunction<Cell> column) {
        for (int depth = 0; depth <= MAX_DROP + 1; depth++) {
            Cell cell = column.apply(depth);
            if (cell != Cell.OPEN) {
                return cell == Cell.SUPPORT;
            }
        }
        return false;
    }
}
