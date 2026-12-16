package net.wcfcarolina13.Entity;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.fail;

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

    private static final BotIdentityRecoveryPolicy.Candidate KNOWN_BOB = new BotIdentityRecoveryPolicy.Candidate(U1, "Bob");

    @Test
    void aNewBotIsNeverLookedUpByNameNorGivenAKnownPlayersUuid() {
        var lookups = new AtomicInteger();
        Supplier<BotIdentityRecoveryPolicy.Candidate> lookup = () -> {
            lookups.incrementAndGet();
            return KNOWN_BOB;
        };
        assertNull(BotIdentityRecoveryPolicy.choose("Bob", List.of(), false, lookup));
        assertNull(BotIdentityRecoveryPolicy.choose("Bob", null, false, lookup));
        assertEquals(0, lookups.get());
    }

    @Test
    void anOnlineModeServerStillLooksTheNameUpForTheExactSpelling() {
        assertEquals(KNOWN_BOB, BotIdentityRecoveryPolicy.choose("Bob", List.of(), true, () -> KNOWN_BOB));
        assertNull(BotIdentityRecoveryPolicy.choose("bob", List.of(), true, () -> KNOWN_BOB));
        assertNull(BotIdentityRecoveryPolicy.choose("Bob", null, true, () -> null));
    }

    @Test
    void aSnapshotWinsWithoutALookup() {
        var snapshot = new BotIdentityRecoveryPolicy.Candidate(GUARDY, "Bob");
        assertEquals(snapshot, BotIdentityRecoveryPolicy.choose("Bob", List.of(snapshot), true,
                () -> fail("looked up by name")));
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
