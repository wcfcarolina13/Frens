package net.wcfcarolina13.Entity;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class BotIdentityRecoveryPolicyTest {

    private static final String GUARDY = "ea41c42e-a817-4066-82e1-a9c5566cfc1a";
    private static final String LOWER = "417f31bf-25a7-4014-a876-d163245bb8aa";

    @Test
    void theExactSpellingsUuidWinsOverANewerLowerCaseOne() {
        // The sandbox after the old bug: a newer guardy_<uuid> snapshot from the lower-case player.
        assertEquals(GUARDY, BotIdentityRecoveryPolicy.pick("Guardy", List.of(
                new BotIdentityRecoveryPolicy.Candidate(LOWER, "guardy"),
                new BotIdentityRecoveryPolicy.Candidate(GUARDY, "Guardy"))));
    }

    @Test
    void anUncachedSnapshotUuidIsReused() {
        assertEquals(GUARDY, BotIdentityRecoveryPolicy.pick("Guardy", List.of(
                new BotIdentityRecoveryPolicy.Candidate(GUARDY, null))));
    }

    @Test
    void anotherBotsUuidOrNothingGivesNull() {
        assertNull(BotIdentityRecoveryPolicy.pick("Guardy", List.of(
                new BotIdentityRecoveryPolicy.Candidate(GUARDY, "Guardian"))));
        assertNull(BotIdentityRecoveryPolicy.pick("Guardy", List.of(
                new BotIdentityRecoveryPolicy.Candidate("not-a-uuid", "Guardy"))));
        assertNull(BotIdentityRecoveryPolicy.pick("Guardy", List.of()));
    }

    private static final String U1 = "11111111-1111-1111-1111-111111111111";

    private static final String ACCOUNT = "22222222-2222-3222-8222-222222222222";

    private static BotIdentityRecoveryPolicy.Candidate saved(String uuid, String name) {
        return new BotIdentityRecoveryPolicy.Candidate(uuid, name);
    }

    @Test
    void aNewBotHasNoIdentityToReuse() {
        assertNull(BotIdentityRecoveryPolicy.choose("New.Bot", List.of()));
        assertNull(BotIdentityRecoveryPolicy.choose("New.Bot", null));
        assertNull(BotIdentityRecoveryPolicy.lastLived("New.Bot", List.of(), null, List.of()));
    }

    @Test
    void onlineABotKeepsTheUuidItLastLivedUnder() {
        // U1 is an older life, from when the server was offline; the settings may still hold it.
        assertEquals(saved(ACCOUNT, "Old.Bot"), BotIdentityRecoveryPolicy.lastLived("old.bot",
                List.of(saved(ACCOUNT, "Old.Bot"), saved(U1, "old.bot")), U1, List.of(saved(U1, "old.bot"))));
        assertEquals(saved(ACCOUNT, null), BotIdentityRecoveryPolicy.lastLived("Old.Bot",
                List.of(saved(ACCOUNT, null)), null, List.of()));
    }

    @Test
    void onlineAnotherBotsSnapshotIsSkipped() {
        // "Old Bot." and "Old_Bot." share a file name prefix.
        assertEquals(saved(U1, "Old_Bot."), BotIdentityRecoveryPolicy.lastLived("Old_Bot.", List.of(
                saved(ACCOUNT, "Old Bot."), saved("not-a-uuid", null), saved(U1, "Old_Bot.")), null, List.of()));
    }

    @Test
    void onlineADeadBotKeepsTheUuidItDiedUnder() {
        assertEquals(saved(ACCOUNT, null), BotIdentityRecoveryPolicy.lastLived("Old.Bot", List.of(), ACCOUNT,
                List.of(saved(U1, "Old.Bot"))));
    }

    @Test
    void onlineABotThatDiedBeforeRecordsHadAUuidIsFoundByItsMemory() {
        assertEquals(saved(ACCOUNT, "Old.Bot"), BotIdentityRecoveryPolicy.lastLived("Old.Bot", List.of(), null,
                List.of(saved(GUARDY, "Guardy"), saved(LOWER, null), saved(ACCOUNT, "Old.Bot"), saved(U1, "Old.Bot"))));
        assertNull(BotIdentityRecoveryPolicy.lastLived("Old.Bot", List.of(), null, List.of(saved(LOWER, null))));
    }

    @Test
    void theProfileTakesTheMatchedUuidsCachedSpelling() {
        var matched = new BotIdentityRecoveryPolicy.Candidate(U1, "Bob");
        org.junit.jupiter.api.Assertions.assertEquals("Bob", BotIdentityRecoveryPolicy.profileName("bob", matched));
        org.junit.jupiter.api.Assertions.assertEquals("bob", BotIdentityRecoveryPolicy.profileName("bob",
                new BotIdentityRecoveryPolicy.Candidate(U1, null)));
        org.junit.jupiter.api.Assertions.assertEquals("bob", BotIdentityRecoveryPolicy.profileName("bob", null));
    }
}
