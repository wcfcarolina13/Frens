package net.wcfcarolina13.GameAI.services;

/**
 * What a cook may take out of a furnace before it loads its own batch. Whatever is in there may be
 * the player's: the bot takes only what {@link PendingCookLedger} says is its own and leaves the
 * rest (field row #163: a commanded cook took 5 of the player's steak; since 1.1.324, by owner
 * ruling, the same holds for ore and ingots, and for the raw items in the input slot). The ledger
 * is in memory: after a restart the bot owns nothing in any furnace. No Minecraft imports.
 */
public final class FurnaceOutputOwnershipPolicy {

    private FurnaceOutputOwnershipPolicy() {
    }

    /**
     * How many output items the bot takes before loading.
     *
     * @param outputCount  the output stack's count
     * @param owedToBot    cooked items of that exact item the ledger says the bot is owed here
     */
    public static int preloadTake(int outputCount, int owedToBot) {
        return Math.min(Math.max(0, outputCount), Math.max(0, owedToBot));
    }

    /**
     * How many of the raw items in the input slot are the bot's own: what it is still owed here, less
     * the part of that which has already cooked and waits in the output.
     *
     * @param inputIsBotsRaw whether the input holds the raw item of the bot's ledger entry
     * @param inputCount     the input stack's count
     * @param owedToBot      cooked items the bot is still owed here
     * @param outputCooked   how many of those cooked items are in the output now
     */
    public static int ownInput(boolean inputIsBotsRaw, int inputCount, int owedToBot, int outputCooked) {
        if (!inputIsBotsRaw) {
            return 0;
        }
        return Math.min(Math.max(0, inputCount), Math.max(0, owedToBot - Math.max(0, outputCooked)));
    }

    /**
     * True when output the bot left in place (someone else's) stops its batch from cooking: a
     * furnace only cooks into an empty output or one holding the same item.
     *
     * @param foreignLeft         output items left in the slot after the bot's take
     * @param batchCooksSameItem  the bot's batch cooks into the same item as that output
     */
    public static boolean foreignOutputBlocksBatch(int foreignLeft, boolean batchCooksSameItem) {
        return foreignLeft > 0 && !batchCooksSameItem;
    }
}
