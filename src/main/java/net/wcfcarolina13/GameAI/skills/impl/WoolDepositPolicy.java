package net.wcfcarolina13.GameAI.skills.impl;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;

/** Pure rules for when the wool skill puts things in a chest, and what goes in. */
public final class WoolDepositPolicy {

    /** Hotbar and backpack. The armour and off-hand slots after them can't hold what the bot gathers. */
    public static final int MAIN_SLOTS = 36;
    /** With fewer free slots than this the bot goes to a chest. */
    public static final int MIN_FREE_SLOTS = 5;

    /** What a main slot holds, as far as a deposit cares. */
    public enum Kind { EMPTY, WOOL, BUILDING_BLOCKS, OTHER }

    private WoolDepositPolicy() {
    }

    public static int freeSlots(IntPredicate slotEmpty) {
        int free = 0;
        for (int i = 0; i < MAIN_SLOTS; i++) {
            if (slotEmpty.test(i)) {
                free++;
            }
        }
        return free;
    }

    public static boolean isTight(int freeSlots) {
        return freeSlots < MIN_FREE_SLOTS;
    }

    /**
     * Main slots to empty into the chest, in order: all the wool, since that is what the run is for,
     * then building blocks until the bag has room again.
     */
    public static List<Integer> slotsToStore(List<Kind> mainSlots) {
        List<Integer> order = new ArrayList<>();
        int free = 0;
        for (int i = 0; i < mainSlots.size(); i++) {
            if (mainSlots.get(i) == Kind.WOOL) {
                order.add(i);
            } else if (mainSlots.get(i) == Kind.EMPTY) {
                free++;
            }
        }
        free += order.size();
        for (int i = 0; i < mainSlots.size() && isTight(free); i++) {
            if (mainSlots.get(i) == Kind.BUILDING_BLOCKS) {
                order.add(i);
                free++;
            }
        }
        return order;
    }

    /** Wool gathered so far. Wool already put in a chest during the run still counts. */
    public static int gathered(int woolCarried, int woolStored, int woolAtStart) {
        return woolCarried + woolStored - woolAtStart;
    }
}
