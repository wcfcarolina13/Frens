package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ListeningKeyPolicyTest {

    @Test
    void modeParsingDefaultsToToggleAndFlipsCleanly() {
        assertEquals(ListeningKeyPolicy.Mode.TOGGLE, ListeningKeyPolicy.DEFAULT_MODE);
        assertEquals(ListeningKeyPolicy.Mode.TOGGLE, ListeningKeyPolicy.parseMode(null));
        assertEquals(ListeningKeyPolicy.Mode.TOGGLE, ListeningKeyPolicy.parseMode(""));
        assertEquals(ListeningKeyPolicy.Mode.TOGGLE, ListeningKeyPolicy.parseMode("unknown"));
        assertEquals(ListeningKeyPolicy.Mode.TOGGLE, ListeningKeyPolicy.parseMode("toggle"));
        assertEquals(ListeningKeyPolicy.Mode.HOLD, ListeningKeyPolicy.parseMode("hold"));
        assertEquals(ListeningKeyPolicy.Mode.HOLD, ListeningKeyPolicy.parseMode("  HOLD "));

        assertEquals("hold", ListeningKeyPolicy.toConfigValue(ListeningKeyPolicy.Mode.HOLD));
        assertEquals("toggle", ListeningKeyPolicy.toConfigValue(ListeningKeyPolicy.Mode.TOGGLE));
        assertEquals("HOLD", ListeningKeyPolicy.chipLabel(ListeningKeyPolicy.Mode.HOLD));
        assertEquals("TOGGLE", ListeningKeyPolicy.chipLabel(ListeningKeyPolicy.Mode.TOGGLE));
        assertEquals(ListeningKeyPolicy.Mode.HOLD, ListeningKeyPolicy.toggleMode(ListeningKeyPolicy.Mode.TOGGLE));
        assertEquals(ListeningKeyPolicy.Mode.TOGGLE, ListeningKeyPolicy.toggleMode(ListeningKeyPolicy.Mode.HOLD));
    }

    @Test
    void holdModeActiveOnlyWhileHeldAndScreenAllows() {
        assertFalse(ListeningKeyPolicy.nextActive(false, ListeningKeyPolicy.Mode.HOLD, false, false, true));
        assertTrue(ListeningKeyPolicy.nextActive(false, ListeningKeyPolicy.Mode.HOLD, true, false, true));
        assertTrue(ListeningKeyPolicy.nextActive(true, ListeningKeyPolicy.Mode.HOLD, true, false, true));
        // Releasing the key turns listening off immediately.
        assertFalse(ListeningKeyPolicy.nextActive(true, ListeningKeyPolicy.Mode.HOLD, false, false, true));
        // Disallowed screen (e.g. pause or keybinds menu) turns Hold off even if key is down.
        assertFalse(ListeningKeyPolicy.nextActive(true, ListeningKeyPolicy.Mode.HOLD, true, false, false));
    }

    @Test
    void toggleModeFlipsOnPressAndStaysStickyWhileChatIsOpen() {
        // Starts inactive; no press stays off.
        assertFalse(ListeningKeyPolicy.nextActive(false, ListeningKeyPolicy.Mode.TOGGLE, false, false, true));
        // First press turns it on.
        assertTrue(ListeningKeyPolicy.nextActive(false, ListeningKeyPolicy.Mode.TOGGLE, false, true, true));
        // Key released, no press -> stays sticky ON (including when chat screen is open).
        assertTrue(ListeningKeyPolicy.nextActive(true, ListeningKeyPolicy.Mode.TOGGLE, false, false, false));
        // Holding key without a fresh toggle press keeps state unchanged.
        assertTrue(ListeningKeyPolicy.nextActive(true, ListeningKeyPolicy.Mode.TOGGLE, true, false, true));
        // Second press turns it off.
        assertFalse(ListeningKeyPolicy.nextActive(true, ListeningKeyPolicy.Mode.TOGGLE, false, true, true));
    }

    @Test
    void routingPriorityPrefersLookedAtOverFollowingOverNearest() {
        ListeningKeyPolicy.Candidate nearest = new ListeningKeyPolicy.Candidate("NearBot", false, Double.POSITIVE_INFINITY, false, 4.0D);
        ListeningKeyPolicy.Candidate follower = new ListeningKeyPolicy.Candidate("FollowBot", false, Double.POSITIVE_INFINITY, true, 16.0D);
        ListeningKeyPolicy.Candidate lookedAt = new ListeningKeyPolicy.Candidate("LookBot", true, 25.0D, false, 36.0D);

        // 1. Looked-at wins over both follower and nearest.
        ListeningKeyPolicy.Selection sel1 = ListeningKeyPolicy.pickTarget(List.of(nearest, follower, lookedAt));
        assertEquals("LookBot", sel1.botName());
        assertEquals(ListeningKeyPolicy.Reason.LOOKED_AT, sel1.reason());

        // 2. Without looked-at, follower wins over closer non-follower.
        ListeningKeyPolicy.Selection sel2 = ListeningKeyPolicy.pickTarget(List.of(nearest, follower));
        assertEquals("FollowBot", sel2.botName());
        assertEquals(ListeningKeyPolicy.Reason.FOLLOWING, sel2.reason());

        // 3. Without looked-at or follower, nearest in range wins.
        ListeningKeyPolicy.Candidate farther = new ListeningKeyPolicy.Candidate("FarBot", false, Double.POSITIVE_INFINITY, false, 100.0D);
        ListeningKeyPolicy.Selection sel3 = ListeningKeyPolicy.pickTarget(List.of(farther, nearest));
        assertEquals("NearBot", sel3.botName());
        assertEquals(ListeningKeyPolicy.Reason.NEAREST, sel3.reason());
    }

    @Test
    void routingTieBreaksAndRangeCutoff() {
        // Two looked-at bots: closer ray intersection wins.
        ListeningKeyPolicy.Candidate lookFar = new ListeningKeyPolicy.Candidate("Jake", true, 36.0D, false, 36.0D);
        ListeningKeyPolicy.Candidate lookNear = new ListeningKeyPolicy.Candidate("Bob", true, 9.0D, false, 9.0D);
        assertEquals("Bob", ListeningKeyPolicy.pickTarget(List.of(lookFar, lookNear)).botName());

        // Two following bots: nearer follower wins.
        ListeningKeyPolicy.Candidate followFar = new ListeningKeyPolicy.Candidate("Jake", false, Double.POSITIVE_INFINITY, true, 64.0D);
        ListeningKeyPolicy.Candidate followNear = new ListeningKeyPolicy.Candidate("Ada", false, Double.POSITIVE_INFINITY, true, 9.0D);
        ListeningKeyPolicy.Selection followPick = ListeningKeyPolicy.pickTarget(List.of(followFar, followNear));
        assertEquals("Ada", followPick.botName());
        assertEquals(ListeningKeyPolicy.Reason.FOLLOWING, followPick.reason());

        // Out of range (> 32 blocks, distSq > 1024) is excluded even if following or looked-at.
        ListeningKeyPolicy.Candidate tooFar = new ListeningKeyPolicy.Candidate("TooFar", true, 1200.0D, true, 1200.0D);
        assertEquals(ListeningKeyPolicy.Selection.NONE, ListeningKeyPolicy.pickTarget(List.of(tooFar)));
        assertEquals(ListeningKeyPolicy.Selection.NONE, ListeningKeyPolicy.pickTarget(List.of()));
        assertEquals(ListeningKeyPolicy.Selection.NONE, ListeningKeyPolicy.pickTarget(null));
    }

    @Test
    void hudDisplayShowsHiddenTargetOrNoFrenNearby() {
        ListeningKeyPolicy.HudState hidden = ListeningKeyPolicy.hudDisplay(false, "Jake", ListeningKeyPolicy.Reason.LOOKED_AT);
        assertFalse(hidden.visible());
        assertEquals("", hidden.label());
        assertFalse(hidden.hasTarget());

        ListeningKeyPolicy.HudState lookedAt = ListeningKeyPolicy.hudDisplay(true, "Jake", ListeningKeyPolicy.Reason.LOOKED_AT);
        assertTrue(lookedAt.visible());
        assertTrue(lookedAt.hasTarget());
        assertEquals("Listening: Jake (looking)", lookedAt.label());

        ListeningKeyPolicy.HudState following = ListeningKeyPolicy.hudDisplay(true, "Bob", ListeningKeyPolicy.Reason.FOLLOWING);
        assertEquals("Listening: Bob (following)", following.label());

        ListeningKeyPolicy.HudState nearest = ListeningKeyPolicy.hudDisplay(true, "Wren", ListeningKeyPolicy.Reason.NEAREST);
        assertEquals("Listening: Wren (nearest)", nearest.label());

        ListeningKeyPolicy.HudState plain = ListeningKeyPolicy.hudDisplay(true, "Jake", ListeningKeyPolicy.Reason.NONE);
        assertEquals("Listening: Jake", plain.label());

        ListeningKeyPolicy.HudState none = ListeningKeyPolicy.hudDisplay(true, "", ListeningKeyPolicy.Reason.NONE);
        assertTrue(none.visible());
        assertFalse(none.hasTarget());
        assertEquals("Listening: no fren nearby", none.label());

        ListeningKeyPolicy.HudState syncing = ListeningKeyPolicy.hudDisplay(true, false, "", ListeningKeyPolicy.Reason.NONE);
        assertTrue(syncing.visible());
        assertFalse(syncing.hasTarget());
        assertEquals("Listening...", syncing.label());
    }

    @Test
    void ownershipPreferredInMultiplayerWithFallbackWhenNoOwnedBotInRange() {
        ListeningKeyPolicy.Candidate otherNear = new ListeningKeyPolicy.Candidate(
                "uuid-alice", "AliceBot", false, Double.POSITIVE_INFINITY, false, 16.0D, false);
        ListeningKeyPolicy.Candidate ownFarther = new ListeningKeyPolicy.Candidate(
                "uuid-bob", "BobBot", false, Double.POSITIVE_INFINITY, false, 64.0D, true);

        // Owned bot at 8 blocks beats another player's bot at 4 blocks.
        ListeningKeyPolicy.Selection sel = ListeningKeyPolicy.pickTarget(List.of(otherNear, ownFarther));
        assertEquals("uuid-bob", sel.botId());
        assertEquals("BobBot", sel.botName());
        assertEquals(ListeningKeyPolicy.Reason.NEAREST, sel.reason());

        // If no owned bot is in range, still falls back to the nearby bot (e.g. for Guide how-to answers).
        ListeningKeyPolicy.Selection fallback = ListeningKeyPolicy.pickTarget(List.of(otherNear));
        assertEquals("uuid-alice", fallback.botId());
        assertEquals("AliceBot", fallback.botName());

        // Looking directly at another player's bot still targets it over an unlooked-at owned bot.
        ListeningKeyPolicy.Candidate lookedOther = new ListeningKeyPolicy.Candidate(
                "uuid-alice", "AliceBot", true, 9.0D, false, 16.0D, false);
        ListeningKeyPolicy.Selection looked = ListeningKeyPolicy.pickTarget(List.of(lookedOther, ownFarther));
        assertEquals("uuid-alice", looked.botId());
        assertEquals(ListeningKeyPolicy.Reason.LOOKED_AT, looked.reason());
    }
}
