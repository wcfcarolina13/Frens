package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MutualAidGiftSlotPolicyTest {

    @Test
    void hotbarAndPackSlotsAreGiftable() {
        for (int slot = 0; slot < 36; slot++) {
            assertTrue(MutualAidGiftSlotPolicy.isGiftableSlot(slot), "slot " + slot);
        }
    }

    @Test
    void wornArmourOffhandBodyAndSaddleSlotsAreNotGiftable() {
        // 36-39 feet/legs/chest/head, 40 offhand, 41 body, 42 saddle (PlayerInventory in 1.21.11).
        for (int slot = 36; slot <= 42; slot++) {
            assertFalse(MutualAidGiftSlotPolicy.isGiftableSlot(slot), "slot " + slot);
        }
    }

    @Test
    void notFoundSlotIsNotGiftable() {
        assertFalse(MutualAidGiftSlotPolicy.isGiftableSlot(-1));
    }

    @Test
    void loopEndStopsBeforeTheEquipmentSlots() {
        assertEquals(36, MutualAidGiftSlotPolicy.giftableSlotEnd(43));
        assertEquals(36, MutualAidGiftSlotPolicy.giftableSlotEnd(36));
        assertEquals(10, MutualAidGiftSlotPolicy.giftableSlotEnd(10));
        assertEquals(0, MutualAidGiftSlotPolicy.giftableSlotEnd(-5));
    }
}
