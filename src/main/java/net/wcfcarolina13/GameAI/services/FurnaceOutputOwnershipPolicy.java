package net.wcfcarolina13.GameAI.services;

/**
 * What a cook may take from a furnace's output before it loads its own batch. Food in the output
 * may be the player's: the bot takes only what {@link PendingCookLedger} says it is owed there and
 * leaves the rest (field row #163: a commanded cook took 5 of the player's steak). Non-food output
 * has no ledger, so it keeps the older sweep. No Minecraft imports.
 */
public final class FurnaceOutputOwnershipPolicy {

    private FurnaceOutputOwnershipPolicy() {
    }

    /**
     * How many output items the bot takes before loading.
     *
     * @param outputIsFood whether the output stack is food
     * @param outputCount  the output stack's count
     * @param owedToBot    cooked items of that exact item the ledger says the bot is owed here
     */
    public static int preloadTake(boolean outputIsFood, int outputCount, int owedToBot) {
        int count = Math.max(0, outputCount);
        return outputIsFood ? Math.min(count, Math.max(0, owedToBot)) : count;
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
