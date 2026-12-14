package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UseEntityPacketPolicyTest {

    @Test
    void interactAtCopyWithHitResultIsSkipped() {
        assertTrue(UseEntityPacketPolicy.isInteractAtCopy(true));
    }

    @Test
    void interactCallWithoutHitResultIsHandled() {
        assertFalse(UseEntityPacketPolicy.isInteractAtCopy(false));
    }

    @Test
    void oneClickHandledExactlyOnce() {
        // One vanilla right-click on a bot: INTERACT_AT (hit result) then INTERACT (null).
        boolean[] calls = {true, false};
        int handled = 0;
        for (boolean hasHit : calls) {
            if (!UseEntityPacketPolicy.isInteractAtCopy(hasHit)) handled++;
        }
        org.junit.jupiter.api.Assertions.assertEquals(1, handled);
    }
}
