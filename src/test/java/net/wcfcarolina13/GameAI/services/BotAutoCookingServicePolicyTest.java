package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BotAutoCookingServicePolicyTest {

    @Test
    void doesNotStartAutoCookAboveConfiguredThreshold() {
        assertFalse(BotAutoCookingService.shouldStartEmergencyAutoCook(11, true, true));
    }

    @Test
    void doesNotStartAutoCookWithoutCookableFood() {
        assertFalse(BotAutoCookingService.shouldStartEmergencyAutoCook(10, false, true));
    }

    @Test
    void startsAutoCookAtConfiguredThreshold() {
        assertTrue(BotAutoCookingService.shouldStartEmergencyAutoCook(10, true, true));
    }

    @Test
    void onlyCollectsReadyFoodAtOrBelowConfiguredThreshold() {
        assertFalse(BotAutoCookingService.shouldCollectReadyFood(11, true));
        assertTrue(BotAutoCookingService.shouldCollectReadyFood(10, true));
    }

    @Test
    void hungryBotTakesItsOwnCookedFoodWithoutWaitingForTheBatch() {
        assertEquals(PendingCookCollectPolicy.Decision.TAKE,
                BotAutoCookingService.pendingDecisionForHunger(PendingCookCollectPolicy.Decision.WAIT, 10, 2));
    }

    @Test
    void fedBotOrNothingCookedYetKeepsWaiting() {
        assertEquals(PendingCookCollectPolicy.Decision.WAIT,
                BotAutoCookingService.pendingDecisionForHunger(PendingCookCollectPolicy.Decision.WAIT, 11, 2));
        assertEquals(PendingCookCollectPolicy.Decision.WAIT,
                BotAutoCookingService.pendingDecisionForHunger(PendingCookCollectPolicy.Decision.WAIT, 4, 0));
    }

    @Test
    void hungerNeverRevivesADroppedEntryOrChangesATake() {
        assertEquals(PendingCookCollectPolicy.Decision.DROP,
                BotAutoCookingService.pendingDecisionForHunger(PendingCookCollectPolicy.Decision.DROP, 2, 6));
        assertEquals(PendingCookCollectPolicy.Decision.TAKE,
                BotAutoCookingService.pendingDecisionForHunger(PendingCookCollectPolicy.Decision.TAKE, 20, 6));
    }

    /** #161 field case: the player's 6 cooked porkchop with no ledger entry for the bot; it takes none. */
    @Test
    void foodTheBotIsNotOwedIsNeverTaken() {
        assertEquals(0, PendingCookCollectPolicy.take(0, 6));
        assertEquals(PendingCookCollectPolicy.Decision.DROP,
                PendingCookCollectPolicy.decide(0, true, 6, 64, false, true));
    }
}
