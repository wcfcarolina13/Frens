package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FarmAnimalWatchPolicyTest {

    private static final int CAP = 12;

    /** Sheep just hit by a skeleton arrow, list has room. */
    private static boolean check(boolean listed, int hurtTime, boolean animal,
            boolean hasAttacker, boolean playerAttacker, int size) {
        return FarmAnimalWatchPolicy.shouldCheckRule4(
                listed, hurtTime, animal, hasAttacker, playerAttacker, size, CAP);
    }

    @Test
    void recentlyHitAnimalWithMobAttackerIsChecked() {
        assertTrue(check(false, 10, true, true, false, 0));
        assertTrue(check(false, 1, true, true, false, CAP - 1));
    }

    @Test
    void animalNotRecentlyHitIsNotChecked() {
        assertFalse(check(false, 0, true, true, false, 0));
        assertFalse(check(false, -1, true, true, false, 0));
    }

    @Test
    void nonAnimalIsNotChecked() {
        assertFalse(check(false, 10, false, true, false, 0));
    }

    @Test
    void entityAlreadyOnTheListIsNotCheckedAgain() {
        assertFalse(check(true, 10, true, true, false, 0));
    }

    @Test
    void fullListIsNotGrown() {
        assertFalse(check(false, 10, true, true, false, CAP));
        assertFalse(check(false, 10, true, true, false, CAP + 3));
    }

    @Test
    void hitWithNoAttackerIsNotChecked() {
        assertFalse(check(false, 10, true, false, false, 0));
    }

    @Test
    void playerAttackerIsNotChecked() {
        assertFalse(check(false, 10, true, true, true, 0));
    }
}
