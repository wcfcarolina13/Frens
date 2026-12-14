package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class FirstTimeHowToTipPolicyTest {

    @Test
    void armingAllowsFirstTimeOnlyAndBlocksDuplicates() {
        assertTrue(FirstTimeHowToTipPolicy.shouldArmPending(false, false, true, true));
        assertFalse(FirstTimeHowToTipPolicy.shouldArmPending(true, false, true, true));
        assertFalse(FirstTimeHowToTipPolicy.shouldArmPending(false, true, true, true));
        assertFalse(FirstTimeHowToTipPolicy.shouldArmPending(false, false, false, true));
        assertFalse(FirstTimeHowToTipPolicy.shouldArmPending(false, false, true, false));
    }

    @Test
    void gateBlocksCombatBusyDelayAndAlreadySeen() {
        long now = 10_000L;
        long readyAt = 10_000L;

        assertEquals(FirstTimeHowToTipPolicy.GateVerdict.ALREADY_SEEN,
                FirstTimeHowToTipPolicy.evaluateGate(true, now, readyAt, true, true, false, true));
        assertEquals(FirstTimeHowToTipPolicy.GateVerdict.WAITING_DELAY,
                FirstTimeHowToTipPolicy.evaluateGate(false, now - 1, readyAt, true, true, false, true));
        assertEquals(FirstTimeHowToTipPolicy.GateVerdict.PLAYER_UNAVAILABLE,
                FirstTimeHowToTipPolicy.evaluateGate(false, now, readyAt, false, true, false, true));
        assertEquals(FirstTimeHowToTipPolicy.GateVerdict.BOT_UNAVAILABLE,
                FirstTimeHowToTipPolicy.evaluateGate(false, now, readyAt, true, false, false, true));
        assertEquals(FirstTimeHowToTipPolicy.GateVerdict.IN_COMBAT,
                FirstTimeHowToTipPolicy.evaluateGate(false, now, readyAt, true, true, true, true));
        assertEquals(FirstTimeHowToTipPolicy.GateVerdict.SPEECH_FLOOR_BUSY,
                FirstTimeHowToTipPolicy.evaluateGate(false, now, readyAt, true, true, false, false));
        assertEquals(FirstTimeHowToTipPolicy.GateVerdict.DELIVER,
                FirstTimeHowToTipPolicy.evaluateGate(false, now, readyAt, true, true, false, true));
    }

    @Test
    void tipCopyMentionsNameFastTravelBotsAndListeningKey() {
        String text = FirstTimeHowToTipPolicy.buildTipText("Jake", "V");
        assertTrue(text.startsWith("Jake: "), text);
        assertTrue(text.contains("\"Jake, how do I fast travel?\""), text);
        assertTrue(text.contains("\"Bots, ...\""), text);
        assertTrue(text.contains("listening key (V)"), text);
        assertFalse(text.contains("\u2014"), "no em dashes: " + text);
        assertFalse(text.contains(";"), "no semicolons: " + text);

        // Blank name/key fall back safely.
        String fallback = FirstTimeHowToTipPolicy.buildTipText(" ", "");
        assertTrue(fallback.startsWith("Jake: "), fallback);
        assertTrue(fallback.contains("listening key (V)"), fallback);
    }

    @Test
    void storePersistsOncePerPlayerPerWorldAcrossRestart(@TempDir Path tempDir) throws Exception {
        Path worldA = tempDir.resolve("world-a").resolve(FirstTimeHowToTipStore.FILE_RELATIVE);
        Path worldB = tempDir.resolve("world-b").resolve(FirstTimeHowToTipStore.FILE_RELATIVE);
        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();

        // Fresh worlds start empty.
        assertTrue(FirstTimeHowToTipStore.loadSeen(worldA).isEmpty());
        assertTrue(FirstTimeHowToTipStore.loadSeen(worldB).isEmpty());

        // Alice receives the tip in world A -> persisted.
        FirstTimeHowToTipStore.saveSeen(worldA, Set.of(alice));

        // Simulated restart: reload from disk.
        Set<UUID> reloadedA = FirstTimeHowToTipStore.loadSeen(worldA);
        assertTrue(reloadedA.contains(alice));
        assertFalse(reloadedA.contains(bob));
        assertEquals(FirstTimeHowToTipPolicy.GateVerdict.ALREADY_SEEN,
                FirstTimeHowToTipPolicy.evaluateGate(reloadedA.contains(alice), 10_000L, 0L, true, true, false, true));

        // World B is isolated: Alice has not seen the tip in world B yet.
        Set<UUID> reloadedB = FirstTimeHowToTipStore.loadSeen(worldB);
        assertFalse(reloadedB.contains(alice));
        assertEquals(FirstTimeHowToTipPolicy.GateVerdict.DELIVER,
                FirstTimeHowToTipPolicy.evaluateGate(reloadedB.contains(alice), 10_000L, 0L, true, true, false, true));
    }

    @Test
    void storeIgnoresMalformedLinesOnReload(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve(FirstTimeHowToTipStore.FILE_RELATIVE);
        Files.createDirectories(file.getParent());
        UUID valid = UUID.randomUUID();
        Files.writeString(file, "not-a-uuid\n\n" + valid + "\npartial-line", StandardCharsets.UTF_8);

        Set<UUID> loaded = FirstTimeHowToTipStore.loadSeen(file);
        assertEquals(Set.of(valid), loaded);
    }
}
