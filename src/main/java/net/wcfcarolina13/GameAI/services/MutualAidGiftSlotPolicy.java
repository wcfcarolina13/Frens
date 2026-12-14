package net.wcfcarolina13.GameAI.services;

/**
 * Which inventory slots a bot may hand to another bot as a mutual-aid gift.
 *
 * <p>In 1.21.11 {@code PlayerInventory.size()} is the 36 main slots plus the equipment slots
 * (feet, legs, chest and head at 36-39, offhand at 40, body at 41, saddle at 42), and
 * {@code getStack(i)} reads those too. A gift picker that loops to {@code size()} therefore finds
 * the armour a bot is wearing and gives it away; the donor then misses that piece and is given it
 * back, over and over. Only carried pieces in the main inventory are gifts.
 *
 * <p>No Minecraft types, so it is tested without the game.
 */
public final class MutualAidGiftSlotPolicy {

    /** {@code PlayerInventory.MAIN_SIZE}: slots 0-35 are the hotbar and the pack. */
    public static final int MAIN_SIZE = 36;

    private MutualAidGiftSlotPolicy() {
    }

    /** Whether the stack in {@code slot} is carried (main inventory), not worn or held in the offhand. */
    public static boolean isGiftableSlot(int slot) {
        return slot >= 0 && slot < MAIN_SIZE;
    }

    /** Exclusive upper bound for a gift picker's slot loop over an inventory of {@code inventorySize} slots. */
    public static int giftableSlotEnd(int inventorySize) {
        return Math.max(0, Math.min(inventorySize, MAIN_SIZE));
    }
}
