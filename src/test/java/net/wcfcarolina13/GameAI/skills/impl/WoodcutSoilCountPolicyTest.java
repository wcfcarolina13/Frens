package net.wcfcarolina13.GameAI.skills.impl;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WoodcutSoilCountPolicyTest {

    @Test
    void logOnLogIsNotASoilFailure() {
        // U5: the upper logs of every trunk used to count as soil failures.
        assertFalse(WoodcutSoilCountPolicy.soilFail(false, true));
        assertFalse(WoodcutSoilCountPolicy.soilFail(true, false));
        assertTrue(WoodcutSoilCountPolicy.soilFail(false, false));
    }

    @Test
    void relocationGateMatchesTheOldCount() {
        // A dense forest: 12 grounded trunks, 53 stacked logs. Old soilFail was 53 of 65: no relocation.
        assertFalse(WoodcutSoilCountPolicy.noLogOnSoil(0, 53, 65));
        // Only floating logs (old soilFail == total): still relocates.
        assertTrue(WoodcutSoilCountPolicy.noLogOnSoil(2, 3, 5));
        assertTrue(WoodcutSoilCountPolicy.noLogOnSoil(4, 0, 4));
        assertFalse(WoodcutSoilCountPolicy.noLogOnSoil(0, 0, 0));
    }
}
