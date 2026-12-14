package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GolemFleePolicyTest {

    @Test
    void angryGolemThirteenBlocksAwayMakesBotFlee() {
        // T7: golem 13 blocks away on a pad, targeting the bot after a player_attack.
        assertTrue(GolemFleePolicy.shouldFlee(true, 13.0, 0.0, 0.0));
    }

    @Test
    void golemNotTargetingBotIsIgnored() {
        assertFalse(GolemFleePolicy.shouldFlee(false, 2.0, 0.0, 0.0));
    }

    @Test
    void angryGolemOutsideScanBoxIsIgnored() {
        assertFalse(GolemFleePolicy.shouldFlee(true, 17.0, 0.0, 0.0));
        assertFalse(GolemFleePolicy.shouldFlee(true, 0.0, 9.0, 0.0));
        assertTrue(GolemFleePolicy.shouldFlee(true, -16.0, -8.0, 16.0));
    }

    @Test
    void logLineIsThrottled() {
        assertTrue(GolemFleePolicy.shouldLog(-1L, 0L));
        assertFalse(GolemFleePolicy.shouldLog(1000L, 1050L));
        assertTrue(GolemFleePolicy.shouldLog(1000L, 1100L));
    }

    @Test
    void aTickFromAnEarlierServerIsStale() {
        // Ticks restart at 0 with each server in the JVM; a leftover entry must not mute the log.
        assertTrue(GolemFleePolicy.shouldLog(50_000L, 20L));
    }
}
