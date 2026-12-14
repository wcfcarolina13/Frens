package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NonAggroEngagePolicyTest {

    @Test
    void nonMobAlwaysPasses() {
        assertTrue(NonAggroEngagePolicy.allows(false, false, false, false, false));
    }

    @Test
    void mobTargetingBotPassesWithMeleeOnly() {
        assertTrue(NonAggroEngagePolicy.allows(true, true, false, false, false));
    }

    @Test
    void defendedAnimalAttackerPassesWithMeleeOnly() {
        // T1: husk hitting a named wolf, melee bot six blocks away.
        assertTrue(NonAggroEngagePolicy.allows(true, false, true, true, false));
    }

    @Test
    void defendedAttackerInUnsafeSpotNeedsRangedWeapon() {
        // Pit, pitch black, mob cluster or locked gate: a melee bot does not charge in.
        assertFalse(NonAggroEngagePolicy.allows(true, false, true, false, false));
        assertTrue(NonAggroEngagePolicy.allows(true, false, true, false, true));
    }

    @Test
    void unrelatedNonAggroMobNeedsRangedWeapon() {
        assertFalse(NonAggroEngagePolicy.allows(true, false, false, false, false));
        assertTrue(NonAggroEngagePolicy.allows(true, false, false, false, true));
    }
}
