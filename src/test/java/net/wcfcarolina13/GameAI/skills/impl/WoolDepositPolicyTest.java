package net.wcfcarolina13.GameAI.skills.impl;

import net.wcfcarolina13.GameAI.skills.impl.WoolDepositPolicy.Kind;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WoolDepositPolicyTest {

    private static List<Kind> bag(Kind fill) {
        return new ArrayList<>(Collections.nCopies(WoolDepositPolicy.MAIN_SLOTS, fill));
    }

    /** The 1.1.319 case: a full bag, no armour. The empty armour slots counted as room, so no chest trip. */
    @Test
    void emptyArmourSlotsAreNotRoom() {
        int free = WoolDepositPolicy.freeSlots(slot -> slot >= 36);
        assertEquals(0, free);
        assertTrue(WoolDepositPolicy.isTight(free));
    }

    @Test
    void theTripStartsBelowFiveFreeSlots() {
        assertTrue(WoolDepositPolicy.isTight(4));
        assertFalse(WoolDepositPolicy.isTight(5));
    }

    @Test
    void woolGoesInBeforeAnyBlocksEvenWhenItSitsLast() {
        List<Kind> bag = bag(Kind.BUILDING_BLOCKS);
        bag.set(0, Kind.OTHER);
        bag.set(35, Kind.WOOL);
        List<Integer> order = WoolDepositPolicy.slotsToStore(bag);
        assertEquals(35, order.get(0));
        assertEquals(List.of(35, 1, 2, 3, 4), order, "then just enough blocks for five free slots");
    }

    @Test
    void allTheWoolGoesInAndBlocksStayWhenThatMakesRoom() {
        List<Kind> bag = bag(Kind.BUILDING_BLOCKS);
        for (int i = 10; i < 17; i++) {
            bag.set(i, Kind.WOOL);
        }
        assertEquals(List.of(10, 11, 12, 13, 14, 15, 16), WoolDepositPolicy.slotsToStore(bag));
    }

    @Test
    void otherThingsAreNeverStored() {
        assertTrue(WoolDepositPolicy.slotsToStore(bag(Kind.OTHER)).isEmpty());
    }

    @Test
    void storedWoolStillCountsTowardsTheTarget() {
        // Had 3, put 10 in the chest, carries 9: 16 gathered.
        assertEquals(16, WoolDepositPolicy.gathered(9, 10, 3));
    }
}
