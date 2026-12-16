package net.wcfcarolina13.GameAI.souls;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import net.wcfcarolina13.GameAI.services.StoreFileModePolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SoulStoreTest {

    @TempDir
    Path worldRoot;

    private ExecutorService executor;
    private SoulStore store;

    @BeforeEach
    void setUp() {
        executor = Executors.newSingleThreadExecutor();
        store = new SoulStore(worldRoot, executor);
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    @Test
    void botIdsComeNewestMemoryFirstAndSkipOtherFolders() throws Exception {
        assertEquals(List.of(), SoulStore.botIdsNewestFirst(worldRoot));
        UUID older = new UUID(0, 1);
        UUID newer = new UUID(0, 2);
        for (UUID bot : List.of(older, newer)) {
            Files.createDirectories(botDir(bot));
            Path mind = Files.writeString(botDir(bot).resolve("mind.json"), "{}");
            Files.setLastModifiedTime(mind, java.nio.file.attribute.FileTime.fromMillis(bot == older ? 1_000 : 2_000));
        }
        Files.createDirectories(worldRoot.resolve("frens/souls/v1/not-a-bot"));
        assertEquals(List.of(newer, older), SoulStore.botIdsNewestFirst(worldRoot));
    }

    private Path activeFile(UUID bot, UUID player) {
        return worldRoot.resolve("frens/souls/v1")
                .resolve(bot.toString()).resolve("conversations")
                .resolve(player.toString()).resolve("active.jsonl");
    }

    private Path botDir(UUID bot) {
        return worldRoot.resolve("frens/souls/v1").resolve(bot.toString());
    }

    @Test
    void openAtUsesTheExactRootForPartyTranscripts() throws Exception {
        Path partyRoot = worldRoot.resolve("frens/party/v1");
        ExecutorService partyExecutor = Executors.newSingleThreadExecutor();
        SoulStore partyStore = SoulStore.openAt(partyRoot, partyExecutor);
        try {
            UUID owner = UUID.randomUUID();
            var key = new SoulTypes.ConversationKey(owner, owner, SoulTypes.Channel.PARTY);
            partyStore.beginHeardTurn(key, UUID.randomUUID(), "Bradley: hello all", Instant.now())
                    .get(5, SECONDS);
            Path active = partyRoot.resolve(owner.toString())
                    .resolve("conversations").resolve(owner.toString()).resolve("active.jsonl");
            assertTrue(Files.exists(active), "party transcript should live directly under the exact root");
            assertFalse(Files.exists(partyRoot.resolve("frens")),
                    "openAt must not re-nest frens/souls/v1 under the exact root");

            long newEpoch = partyStore.archiveAndReset(key).get(5, SECONDS);
            assertEquals(1L, newEpoch);
            assertFalse(Files.exists(active), "reset should archive the active party transcript");
        } finally {
            partyStore.close();
            partyExecutor.shutdownNow();
        }
    }

    @Test
    void archivesResetEpochAndRejectsStaleSpeech() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        SoulTypes.ConversationKey key = new SoulTypes.ConversationKey(
                bot, player, SoulTypes.Channel.DIRECT);
        SoulStore store = new SoulStore(worldRoot, Executors.newSingleThreadExecutor());

        store.bindProfile(bot, "frens:jake").get(2, SECONDS);
        SoulTypes.TurnToken token = store.beginHeardTurn(key, UUID.randomUUID(), "hello", Instant.EPOCH)
                .get(2, SECONDS);
        long newEpoch = store.archiveAndReset(key).get(2, SECONDS);

        assertEquals(1L, newEpoch);
        assertThrows(ExecutionException.class, () -> store.appendSpoken(
                token, "stale reply", new SoulTypes.ProviderResult(
                        true, "stale reply", null, "ollama", "test-model",
                        10L, null, null, null)).get(2, SECONDS));
        assertTrue(Files.exists(worldRoot.resolve("frens/souls/v1")
                .resolve(bot.toString()).resolve("conversations")
                .resolve(player.toString()).resolve("archive")));

        store.close();
    }

    /** 0600 store file mode: soul.json and a new transcript are owner read/write only on POSIX. */
    @Test
    void soulFilesAreOwnerOnlyOnPosix() throws Exception {
        Assumptions.assumeTrue(StoreFileModePolicy.defaultFileSystemIsPosix(), "POSIX file system only");
        UUID bot = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        SoulTypes.ConversationKey key = new SoulTypes.ConversationKey(
                bot, player, SoulTypes.Channel.DIRECT);

        store.bindProfile(bot, "frens:jake").get(2, SECONDS);
        store.beginHeardTurn(key, UUID.randomUUID(), "hello", Instant.EPOCH).get(2, SECONDS);

        assertEquals(StoreFileModePolicy.ownerOnlyPermissions(),
                Files.getPosixFilePermissions(botDir(bot).resolve("soul.json")));
        assertEquals(StoreFileModePolicy.ownerOnlyPermissions(),
                Files.getPosixFilePermissions(activeFile(bot, player)));
    }

    /**
     * Regression test for a souls-disabled install writing soul.json on every bot death or
     * disconnect: {@code setActive(botId, false)} on a bot with no persisted state must never
     * synthesize and save a default one -- {@code frens/} must never appear on disk.
     */
    @Test
    void setActiveFalseOnAFreshBotCreatesNoStateOnDisk() throws Exception {
        UUID bot = UUID.randomUUID();

        SoulTypes.SoulState result = store.setActive(bot, false).get(2, SECONDS);

        assertFalse(result.active());
        assertEquals("", result.profileId());
        assertFalse(Files.exists(worldRoot.resolve("frens")),
                "deactivating a never-persisted bot must not create frens/ on disk");
    }

    @Test
    void bindIfNewBindsAndActivatesABotWithNoState() throws Exception {
        UUID bot = UUID.randomUUID();

        Optional<SoulTypes.SoulState> bound = store.bindIfNew(bot, "frens:jake").get(2, SECONDS);

        assertTrue(bound.isPresent());
        assertEquals("frens:jake", bound.get().profileId());
        assertTrue(bound.get().active());
        assertTrue(store.state(bot).get(2, SECONDS).active());
    }

    @Test
    void bindIfNewNeverReEnablesABotSomeoneSwitchedOff() throws Exception {
        UUID bot = UUID.randomUUID();
        store.bindProfile(bot, "frens:bob").get(2, SECONDS);
        store.setActive(bot, false).get(2, SECONDS);

        Optional<SoulTypes.SoulState> bound = store.bindIfNew(bot, "frens:jake").get(2, SECONDS);

        assertTrue(bound.isEmpty());
        SoulTypes.SoulState state = store.state(bot).get(2, SECONDS);
        assertFalse(state.active());
        assertEquals("frens:bob", state.profileId());
    }

    @Test
    void bindIfNewLeavesAnAlreadyEnabledBotAlone() throws Exception {
        UUID bot = UUID.randomUUID();
        store.bindProfile(bot, "frens:bob").get(2, SECONDS);
        store.setActive(bot, true).get(2, SECONDS);

        assertTrue(store.bindIfNew(bot, "frens:jake").get(2, SECONDS).isEmpty());
        assertEquals("frens:bob", store.state(bot).get(2, SECONDS).profileId());
    }

    @Test
    void corruptTailIsQuarantinedAndValidRecordsSurvive() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        SoulTypes.ConversationKey key = new SoulTypes.ConversationKey(
                bot, player, SoulTypes.Channel.DIRECT);

        store.bindProfile(bot, "frens:jake").get(2, SECONDS);
        store.beginHeardTurn(key, UUID.randomUUID(), "hi", Instant.EPOCH).get(2, SECONDS);

        Path active = activeFile(bot, player);
        // Simulate a crash mid-append: a truncated JSON fragment with no closing brace/newline.
        Files.writeString(active, "{\"correlationId\":\"broken-mid-write", StandardOpenOption.APPEND);

        List<SoulTypes.ConversationRecord> records = store.recent(key, 10, 10_000).get(2, SECONDS);

        assertEquals(1, records.size());
        assertEquals("hi", records.get(0).content());

        String remaining = Files.readString(active);
        assertFalse(remaining.contains("broken-mid-write"));

        boolean quarantined;
        try (var stream = Files.list(active.getParent())) {
            quarantined = stream.anyMatch(p -> p.getFileName().toString().startsWith("active.jsonl.corrupt-tail-"));
        }
        assertTrue(quarantined);
    }

    @Test
    void malformedRecordBeforeFinalLineFailsLoadVisibly() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        SoulTypes.ConversationKey key = new SoulTypes.ConversationKey(
                bot, player, SoulTypes.Channel.DIRECT);
        store.bindProfile(bot, "frens:jake").get(2, SECONDS);
        store.beginHeardTurn(key, UUID.randomUUID(), "first", Instant.EPOCH).get(2, SECONDS);
        store.beginHeardTurn(key, UUID.randomUUID(), "second", Instant.EPOCH).get(2, SECONDS);

        Path active = activeFile(bot, player);
        List<String> lines = new ArrayList<>(Files.readAllLines(active));
        assertEquals(2, lines.size());
        lines.set(0, "{this is not valid json at all");
        Files.write(active, lines);

        ExecutionException ex = assertThrows(ExecutionException.class,
                () -> store.recent(key, 10, 10_000).get(2, SECONDS));
        assertTrue(ex.getCause() instanceof IOException);
    }

    /** 1.1.224 follow-up: privateTo round-trips, is omitted when null, and a legacy line loads as not private. */
    @Test
    void privateToRoundTripsAndLegacyRecordsLoadAsNotPrivate() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        SoulTypes.ConversationKey key = new SoulTypes.ConversationKey(
                bot, player, SoulTypes.Channel.PARTY);

        // A legacy line exactly as pre-1.1.224 builds wrote it: no privateTo field at all.
        Path active = activeFile(bot, player);
        Files.createDirectories(active.getParent());
        String legacy = "{\"correlationId\":\"" + UUID.randomUUID() + "\",\"epoch\":0,\"sequence\":0,"
                + "\"kind\":\"SPOKEN\",\"content\":\"Jake: old line\",\"occurredAt\":0.0,"
                + "\"provider\":\"\",\"model\":\"\",\"elapsedMillis\":null,\"failureCode\":null,"
                + "\"participants\":[]}";
        Files.writeString(active, legacy + System.lineSeparator());

        SoulTypes.TurnToken token = store.beginHeardTurn(key, UUID.randomUUID(), "Roti: hi", Instant.EPOCH)
                .get(2, SECONDS);
        SoulTypes.ProviderResult meta = new SoulTypes.ProviderResult(
                true, "", null, "ollama", "m", 5L, null, null, null);
        store.appendSpoken(token, "Jake: still scared of the dark?", meta, player).get(2, SECONDS);
        store.appendSpoken(token, "Sara: fishing is safer.", meta).get(2, SECONDS);
        store.close();

        List<String> raw = Files.readAllLines(active);
        assertEquals(4, raw.size());
        assertFalse(raw.get(1).contains("privateTo"), "an ordinary record serializes without the field");
        assertTrue(raw.get(2).contains("\"privateTo\":\"" + player + "\""), raw.get(2));
        assertFalse(raw.get(3).contains("privateTo"), raw.get(3));

        ExecutorService executor2 = Executors.newSingleThreadExecutor();
        SoulStore restarted = new SoulStore(worldRoot, executor2);
        try {
            List<SoulTypes.ConversationRecord> records = restarted.recent(key, 10, 10_000).get(2, SECONDS);
            assertEquals(4, records.size());
            assertEquals("Jake: old line", records.get(0).content());
            assertEquals(null, records.get(0).privateTo(), "legacy record is not private");
            assertEquals(null, records.get(1).privateTo());
            assertEquals(player, records.get(2).privateTo());
            assertEquals(null, records.get(3).privateTo());
        } finally {
            restarted.close();
            executor2.shutdownNow();
        }
    }

    @Test
    void restartRecoversPersistedConversationAndState() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        SoulTypes.ConversationKey key = new SoulTypes.ConversationKey(
                bot, player, SoulTypes.Channel.DIRECT);
        store.bindProfile(bot, "frens:jake").get(2, SECONDS);
        SoulTypes.TurnToken token = store.beginHeardTurn(key, UUID.randomUUID(), "hello", Instant.EPOCH)
                .get(2, SECONDS);
        store.appendSpoken(token, "hi back", new SoulTypes.ProviderResult(
                true, "hi back", null, "ollama", "test-model", 5L, null, null, null)).get(2, SECONDS);
        store.close();

        ExecutorService executor2 = Executors.newSingleThreadExecutor();
        SoulStore restarted = new SoulStore(worldRoot, executor2);
        try {
            List<SoulTypes.ConversationRecord> records = restarted.recent(key, 10, 10_000).get(2, SECONDS);
            assertEquals(2, records.size());
            assertEquals("hello", records.get(0).content());
            assertEquals("hi back", records.get(1).content());

            SoulTypes.SoulState state = restarted.state(bot).get(2, SECONDS);
            assertEquals("frens:jake", state.profileId());
        } finally {
            restarted.close();
        }
    }

    @Test
    void usesExactWorldLocalPersistencePaths() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        SoulTypes.ConversationKey key = new SoulTypes.ConversationKey(
                bot, player, SoulTypes.Channel.DIRECT);
        store.bindProfile(bot, "frens:jake").get(2, SECONDS);
        store.beginHeardTurn(key, UUID.randomUUID(), "hello", Instant.EPOCH).get(2, SECONDS);

        Path root = worldRoot.resolve("frens").resolve("souls").resolve("v1");
        assertTrue(Files.exists(root.resolve(bot.toString()).resolve("soul.json")));
        assertTrue(Files.exists(activeFile(bot, player)));
    }

    @Test
    void recentIsBoundedByMaxTurns() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        SoulTypes.ConversationKey key = new SoulTypes.ConversationKey(
                bot, player, SoulTypes.Channel.DIRECT);
        store.bindProfile(bot, "frens:jake").get(2, SECONDS);
        for (int i = 0; i < 5; i++) {
            store.beginHeardTurn(key, UUID.randomUUID(), "msg-" + i, Instant.EPOCH).get(2, SECONDS);
        }

        List<SoulTypes.ConversationRecord> records = store.recent(key, 2, 10_000).get(2, SECONDS);

        assertEquals(2, records.size());
        assertEquals("msg-3", records.get(0).content());
        assertEquals("msg-4", records.get(1).content());
    }

    @Test
    void recentIsBoundedByMaxChars() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        SoulTypes.ConversationKey key = new SoulTypes.ConversationKey(
                bot, player, SoulTypes.Channel.DIRECT);
        store.bindProfile(bot, "frens:jake").get(2, SECONDS);
        store.beginHeardTurn(key, UUID.randomUUID(), "aaaaa", Instant.EPOCH).get(2, SECONDS);
        store.beginHeardTurn(key, UUID.randomUUID(), "bbbbb", Instant.EPOCH).get(2, SECONDS);

        List<SoulTypes.ConversationRecord> records = store.recent(key, 10, 5).get(2, SECONDS);

        assertEquals(1, records.size());
        assertEquals("bbbbb", records.get(0).content());
    }

    @Test
    void recentBeforeExcludesTurnAtOrAfterToken() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        SoulTypes.ConversationKey key = new SoulTypes.ConversationKey(
                bot, player, SoulTypes.Channel.DIRECT);
        store.bindProfile(bot, "frens:jake").get(2, SECONDS);
        store.beginHeardTurn(key, UUID.randomUUID(), "first", Instant.EPOCH).get(2, SECONDS);
        SoulTypes.TurnToken second = store.beginHeardTurn(key, UUID.randomUUID(), "second", Instant.EPOCH)
                .get(2, SECONDS);
        store.beginHeardTurn(key, UUID.randomUUID(), "third", Instant.EPOCH).get(2, SECONDS);

        List<SoulTypes.ConversationRecord> before = store.recentBefore(second, 10, 10_000).get(2, SECONDS);

        assertEquals(1, before.size());
        assertEquals("first", before.get(0).content());
    }

    @Test
    void appendFailureRecordsFailureCodeAndProvider() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        SoulTypes.ConversationKey key = new SoulTypes.ConversationKey(
                bot, player, SoulTypes.Channel.DIRECT);
        store.bindProfile(bot, "frens:jake").get(2, SECONDS);
        SoulTypes.TurnToken token = store.beginHeardTurn(key, UUID.randomUUID(), "hello", Instant.EPOCH)
                .get(2, SECONDS);
        store.appendFailure(token, SoulTypes.FailureCode.TIMEOUT, "ollama", "test-model", 250L)
                .get(2, SECONDS);

        List<SoulTypes.ConversationRecord> records = store.recent(key, 10, 10_000).get(2, SECONDS);

        assertEquals(2, records.size());
        SoulTypes.ConversationRecord failure = records.get(1);
        assertEquals(SoulTypes.TurnKind.FAILURE, failure.kind());
        assertEquals(SoulTypes.FailureCode.TIMEOUT, failure.failureCode());
        assertEquals("ollama", failure.provider());
    }

    @Test
    void bindProfileAndSetActivePersistState() throws Exception {
        UUID bot = UUID.randomUUID();
        store.bindProfile(bot, "frens:jake").get(2, SECONDS);
        store.setActive(bot, true).get(2, SECONDS);

        assertTrue(store.isActive(bot).get(2, SECONDS));
        SoulTypes.SoulState state = store.state(bot).get(2, SECONDS);
        assertEquals("frens:jake", state.profileId());
        assertTrue(state.active());
    }

    @Test
    void unknownBotReturnsInactiveDefaultState() throws Exception {
        UUID bot = UUID.randomUUID();
        SoulTypes.SoulState state = store.state(bot).get(2, SECONDS);

        assertFalse(state.active());
        assertEquals("", state.profileId());
        assertTrue(state.conversations().isEmpty());
    }

    @Test
    void appendEventAndRecentEventsRoundTrip() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        SoulTypes.SoulEvent event = new SoulTypes.SoulEvent(
                UUID.randomUUID(), SoulTypes.EventType.COMBAT_STARTED, actor,
                List.of(actor), "overworld", "plains", Map.of("target", "zombie"),
                SoulTypes.Witness.SELF, 100L, Instant.EPOCH, SoulTypes.Salience.NORMAL);

        store.appendEvent(bot, event).get(2, SECONDS);
        List<SoulTypes.SoulEvent> events = store.recentEvents(bot, 10).get(2, SECONDS);

        assertEquals(1, events.size());
        assertEquals(SoulTypes.EventType.COMBAT_STARTED, events.get(0).type());
        assertEquals("zombie", events.get(0).facts().get("target"));
    }

    @Test
    void closeShutsDownInjectedExecutorLeavingNoThreadAlive() throws Exception {
        String threadName = "soul-store-thread-leak-check";
        ExecutorService taggedExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, threadName);
            t.setDaemon(true);
            return t;
        });
        SoulStore taggedStore = new SoulStore(worldRoot, taggedExecutor);
        taggedStore.state(UUID.randomUUID()).get(2, SECONDS);
        taggedStore.close();

        // close() shuts the executor down without waiting; its worker exits a moment later, and
        // under load that moment is visible. Give it a bounded time to finish: a leaked thread
        // (one close() never stops) still fails, a slow exit no longer does.
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (threadName.equals(t.getName())) {
                t.join(5_000L);
            }
        }
        boolean stillAlive = Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> threadName.equals(t.getName()) && t.isAlive());
        assertFalse(stillAlive, "executor thread should not remain alive after close()");
    }

    // === Crash-window hardening ===

    @Test
    void beginHeardTurnReconcilesSequenceAheadOfPersistedCursor() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        SoulTypes.ConversationKey key = new SoulTypes.ConversationKey(
                bot, player, SoulTypes.Channel.DIRECT);
        store.bindProfile(bot, "frens:jake").get(2, SECONDS);
        store.beginHeardTurn(key, UUID.randomUUID(), "first", Instant.EPOCH).get(2, SECONDS);
        // soul.json cursor is now (epoch=0, nextSequence=1).

        // Simulate a real crash-then-restart: close this store (dropping its in-memory sequence
        // cache, same as a process death would) before hand-writing the "lost" second record
        // directly into active.jsonl. A second record (sequence=1) lands on disk, but soul.json
        // is never advanced past sequence=1 -- exactly the state a process death right after the
        // append, before the cursor write, would leave behind. Reopening a fresh SoulStore against
        // the same worldRoot (rather than reusing `store`, whose warm cache would otherwise trust
        // its own in-memory high-water mark over this out-of-band write) is what makes the restart
        // realistic: only a genuinely fresh store's first touch of this conversation is required to
        // re-scan the transcript.
        store.close();
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        SoulTypes.ConversationRecord crashedRecord = new SoulTypes.ConversationRecord(
                UUID.randomUUID(), 0L, 1L, SoulTypes.TurnKind.HEARD, "second-crashed",
                Instant.EPOCH, "", "", null, null);
        Files.writeString(activeFile(bot, player),
                mapper.writeValueAsString(crashedRecord) + System.lineSeparator(),
                StandardOpenOption.APPEND);
        store = new SoulStore(worldRoot, Executors.newSingleThreadExecutor());

        SoulTypes.TurnToken token = store.beginHeardTurn(key, UUID.randomUUID(), "third", Instant.EPOCH)
                .get(2, SECONDS);

        assertEquals(2L, token.sequence(), "next sequence must skip the one already on disk");

        List<SoulTypes.ConversationRecord> records = store.recent(key, 10, 10_000).get(2, SECONDS);
        List<Long> sequences = records.stream().map(SoulTypes.ConversationRecord::sequence).toList();
        assertEquals(List.of(0L, 1L, 2L), sequences, "no duplicate sequence numbers on disk");
    }

    @Test
    void reconcilesInterruptedResetFromArchiveArtifact() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        SoulTypes.ConversationKey key = new SoulTypes.ConversationKey(
                bot, player, SoulTypes.Channel.DIRECT);
        store.bindProfile(bot, "frens:jake").get(2, SECONDS);
        SoulTypes.TurnToken staleToken = store.beginHeardTurn(key, UUID.randomUUID(), "hello", Instant.EPOCH)
                .get(2, SECONDS);

        // Simulate a crash between archiveAndReset's file move and its cursor persist: move
        // active.jsonl into archive/ by hand (as the real move would), but leave soul.json's
        // cursor at epoch=0 — exactly the state a crash right after the move would leave behind.
        Path active = activeFile(bot, player);
        Path archiveDir = active.getParent().resolve("archive");
        Files.createDirectories(archiveDir);
        Files.move(active, archiveDir.resolve("epoch-0-20260101T000000000.jsonl"));

        SoulTypes.TurnToken freshToken = store.beginHeardTurn(key, UUID.randomUUID(), "after reset", Instant.EPOCH)
                .get(2, SECONDS);

        assertEquals(1L, freshToken.epoch(), "interrupted reset must resolve to the next epoch");

        assertThrows(ExecutionException.class, () -> store.appendSpoken(
                staleToken, "should be rejected", new SoulTypes.ProviderResult(
                        true, "should be rejected", null, "ollama", "test-model",
                        10L, null, null, null)).get(2, SECONDS));
    }

    // === Sequence-cache (O(1) reconciliation) ===

    /**
     * Functional check of the cached (warm) path: many sequential turns on the same store
     * instance, mixing heard/spoken/failure appends, must still produce strictly increasing,
     * duplicate-free sequence numbers -- exactly what the pre-caching full-file-scan guaranteed,
     * now backed by the in-memory high-water mark instead of a re-scan on every turn.
     */
    @Test
    void manySequentialTurnsOnSameStoreProduceStrictlyIncreasingSequencesWithNoDuplicates() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        SoulTypes.ConversationKey key = new SoulTypes.ConversationKey(
                bot, player, SoulTypes.Channel.DIRECT);
        store.bindProfile(bot, "frens:jake").get(2, SECONDS);

        for (int i = 0; i < 25; i++) {
            SoulTypes.TurnToken token = store.beginHeardTurn(key, UUID.randomUUID(), "heard-" + i, Instant.EPOCH)
                    .get(2, SECONDS);
            assertEquals(i * 2L, token.sequence(), "heard turn " + i + " landed at the wrong sequence");
            if (i % 2 == 0) {
                store.appendSpoken(token, "spoken-" + i, new SoulTypes.ProviderResult(
                        true, "spoken-" + i, null, "ollama", "test-model", 5L, null, null, null))
                        .get(2, SECONDS);
            } else {
                store.appendFailure(token, SoulTypes.FailureCode.TIMEOUT, "ollama", "test-model", 5L)
                        .get(2, SECONDS);
            }
        }

        List<SoulTypes.ConversationRecord> records = store.recent(key, 100, 1_000_000).get(2, SECONDS);
        List<Long> sequences = records.stream().map(SoulTypes.ConversationRecord::sequence).toList();

        assertEquals(50, sequences.size());
        List<Long> expected = new ArrayList<>();
        for (long i = 0; i < 50; i++) {
            expected.add(i);
        }
        assertEquals(expected, sequences, "sequences must be strictly increasing with no duplicates");
    }

    /**
     * Seed-scan check: a record hand-appended straight to {@code active.jsonl} before this
     * conversation has ever been touched by the store (no {@code bindProfile}, no prior turn --
     * so nothing is cached yet) must still be picked up on the very first {@code beginHeardTurn}
     * call. This is the cold path the sequence cache falls back to on first touch.
     */
    @Test
    void beginHeardTurnOnFreshStoreSeedsFromHandAppendedRecordBeyondCursor() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        SoulTypes.ConversationKey key = new SoulTypes.ConversationKey(
                bot, player, SoulTypes.Channel.DIRECT);

        Path active = activeFile(bot, player);
        Files.createDirectories(active.getParent());
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        SoulTypes.ConversationRecord preExisting = new SoulTypes.ConversationRecord(
                UUID.randomUUID(), 0L, 5L, SoulTypes.TurnKind.HEARD, "pre-existing",
                Instant.EPOCH, "", "", null, null);
        Files.writeString(active, mapper.writeValueAsString(preExisting) + System.lineSeparator());

        SoulTypes.TurnToken token = store.beginHeardTurn(key, UUID.randomUUID(), "first-touch", Instant.EPOCH)
                .get(2, SECONDS);

        assertEquals(6L, token.sequence(), "first touch must scan and skip the pre-existing sequence");

        List<SoulTypes.ConversationRecord> records = store.recent(key, 10, 10_000).get(2, SECONDS);
        List<Long> sequences = records.stream().map(SoulTypes.ConversationRecord::sequence).toList();
        assertEquals(List.of(5L, 6L), sequences, "no duplicate sequence numbers on disk");
    }

    /**
     * Cache-invalidation check: after {@code archiveAndReset} bumps the epoch, the next turn must
     * start back at sequence 0 in the new epoch, not continue from whatever the pre-reset epoch's
     * cached high-water mark held.
     */
    @Test
    void archiveAndResetThenNewTurnRestartsSequenceAtZeroInNewEpoch() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        SoulTypes.ConversationKey key = new SoulTypes.ConversationKey(
                bot, player, SoulTypes.Channel.DIRECT);
        store.bindProfile(bot, "frens:jake").get(2, SECONDS);
        store.beginHeardTurn(key, UUID.randomUUID(), "before-reset", Instant.EPOCH).get(2, SECONDS);
        store.beginHeardTurn(key, UUID.randomUUID(), "before-reset-2", Instant.EPOCH).get(2, SECONDS);

        long newEpoch = store.archiveAndReset(key).get(2, SECONDS);
        assertEquals(1L, newEpoch);

        SoulTypes.TurnToken token = store.beginHeardTurn(key, UUID.randomUUID(), "after-reset", Instant.EPOCH)
                .get(2, SECONDS);

        assertEquals(1L, token.epoch());
        assertEquals(0L, token.sequence(), "sequence must restart at 0 in the new epoch");
    }

    /**
     * Regression test for the review finding that {@code recordWrittenSequence} originally ran
     * AFTER {@code persistCursor}: if {@code appendRecord} succeeds but {@code persistCursor}
     * then throws (an ordinary same-process I/O failure -- the executor survives and keeps
     * serving later calls; this is not a crash/restart), the old ordering left neither the
     * persisted cursor nor the in-memory cache advanced even though the JSONL record was already
     * durably on disk, so the very next ordinary turn would recompute and write that same
     * sequence a second time.
     *
     * <p>Induces a real, same-process {@code persistCursor} failure by making the bot's
     * {@code soul.json} directory read-only: {@code loadState}'s read of the existing file still
     * succeeds (removing write permission from a directory doesn't block reading a file already
     * in it), and {@code appendRecord} still succeeds too (it writes into a sibling
     * {@code conversations/<player>/} subdirectory whose own permissions are untouched) -- but
     * {@code persistCursor}'s {@code saveState} must create a brand-new {@code soul.json.tmp-*}
     * file directly inside the now-read-only directory, which fails.
     */
    @Test
    void persistCursorFailureAfterSuccessfulAppendDoesNotProduceDuplicateSequenceOnNextTurn() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        SoulTypes.ConversationKey key = new SoulTypes.ConversationKey(
                bot, player, SoulTypes.Channel.DIRECT);
        store.bindProfile(bot, "frens:jake").get(2, SECONDS);
        store.beginHeardTurn(key, UUID.randomUUID(), "first", Instant.EPOCH).get(2, SECONDS);
        // soul.json cursor is now (epoch=0, nextSequence=1); the in-memory cache holds
        // (epoch=0, maxSequence=0).

        Path botDir = botDir(bot);
        boolean madeReadOnly = botDir.toFile().setWritable(false);
        assertTrue(madeReadOnly, "test setup: must be able to make the bot directory read-only");
        try {
            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> store.beginHeardTurn(key, UUID.randomUUID(), "second", Instant.EPOCH).get(2, SECONDS),
                    "persistCursor must actually fail for this test to exercise the bug it guards against");
            assertTrue(ex.getCause() instanceof IOException,
                    "the induced failure must be persistCursor's IOException, not some other error");
        } finally {
            assertTrue(botDir.toFile().setWritable(true), "test cleanup: must restore write permission");
        }

        // Despite the failed call above, its JSONL append already landed on disk at sequence=1.
        List<SoulTypes.ConversationRecord> afterFailure = store.recent(key, 10, 10_000).get(2, SECONDS);
        assertEquals(List.of(0L, 1L), afterFailure.stream().map(SoulTypes.ConversationRecord::sequence).toList(),
                "the failed call's own append must still have landed on disk");

        SoulTypes.TurnToken token = store.beginHeardTurn(key, UUID.randomUUID(), "third", Instant.EPOCH)
                .get(2, SECONDS);

        assertEquals(2L, token.sequence(),
                "the cache must have advanced past the record that landed during the failed call");

        List<SoulTypes.ConversationRecord> records = store.recent(key, 10, 10_000).get(2, SECONDS);
        List<Long> sequences = records.stream().map(SoulTypes.ConversationRecord::sequence).toList();
        assertEquals(List.of(0L, 1L, 2L), sequences, "no duplicate sequence numbers on disk");
    }

    // === mind.json + events journal (ontology Phase 2) ===

    private static SoulTypes.SoulEvent eventAt(Instant occurredAt) {
        UUID actor = UUID.randomUUID();
        return new SoulTypes.SoulEvent(UUID.randomUUID(), SoulTypes.EventType.MOB_KILLED, actor,
                List.of(actor), "overworld", "plains", Map.of("mob", "Zombie"),
                SoulTypes.Witness.SELF, occurredAt.toEpochMilli() / 50, occurredAt, SoulTypes.Salience.NORMAL);
    }

    @Test
    void mindRoundTripAndUpdate() throws Exception {
        UUID bot = UUID.randomUUID();
        assertEquals(SoulTypes.SoulMind.empty(), store.mind(bot).get(2, SECONDS));
        SoulTypes.SoulMind updated = store.updateMind(bot, m -> SoulMindOps.noteOwnerHurt(m)).get(2, SECONDS);
        assertEquals(4, updated.playerStance().curiosity());
        assertTrue(Files.isRegularFile(botDir(bot).resolve("mind.json")));
        assertEquals(updated, store.cachedMind(bot).orElseThrow());
        SoulStore reopened = new SoulStore(worldRoot, executor);
        assertEquals(updated, reopened.mind(bot).get(2, SECONDS));
    }

    @Test
    void mindSeenRegistryKeepsInsertionOrderAcrossReload() throws Exception {
        UUID bot = UUID.randomUUID();
        List<String> keys = List.of("zeta", "alpha", "mid", "beta");
        SoulTypes.SoulMind saved = store.updateMind(bot, m -> {
            SoulTypes.SoulMind next = m;
            for (String k : keys) {
                next = SoulMindOps.withSeen(next, java.util.Set.of(k));
            }
            return next;
        }).get(2, SECONDS);
        assertEquals(keys, new ArrayList<>(saved.seen()));
        SoulStore reopened = new SoulStore(worldRoot, executor);
        assertEquals(keys, new ArrayList<>(reopened.mind(bot).get(2, SECONDS).seen()),
                "seen keys must reload in insertion order so eviction stays oldest-first");
    }

    @Test
    void preloadIndexLoadsMindsSoFirstSightingsSurviveARelaunch() throws Exception {
        // Finding 20: cachedMind must answer after preload, not only after a mind write.
        UUID bot = UUID.randomUUID();
        SoulTypes.SoulMind saved = store.updateMind(bot,
                m -> SoulMindOps.withSeen(m, java.util.Set.of("mob:zombie"))).get(2, SECONDS);
        SoulStore relaunched = new SoulStore(worldRoot, executor);
        assertTrue(relaunched.cachedMind(bot).isEmpty(), "nothing cached before preload");
        relaunched.preloadIndex().join();
        assertEquals(saved, relaunched.cachedMind(bot).orElseThrow());
        assertTrue(relaunched.cachedMind(bot).orElseThrow().seen().contains("mob:zombie"));
    }

    @Test
    void preloadIndexToleratesMissingAndCorruptMinds() throws Exception {
        UUID noMind = UUID.randomUUID();
        UUID corrupt = UUID.randomUUID();
        store.bindProfile(noMind, "frens:jake").get(2, SECONDS);
        Files.createDirectories(botDir(corrupt));
        Files.writeString(botDir(corrupt).resolve("mind.json"), "{not json");
        SoulStore relaunched = new SoulStore(worldRoot, executor);
        relaunched.preloadIndex().get(2, SECONDS);
        assertTrue(relaunched.cachedState(noMind).isPresent(), "soul.json still loads");
        assertTrue(relaunched.cachedMind(noMind).isEmpty());
        assertTrue(relaunched.cachedMind(corrupt).isEmpty());
    }

    @Test
    void eventsSinceAndTrim() throws Exception {
        UUID bot = UUID.randomUUID();
        for (int i = 0; i < 5; i++) {
            store.appendEvent(bot, eventAt(Instant.ofEpochMilli(1000L * i))).get(2, SECONDS);
        }
        assertEquals(2, store.eventsSince(bot, Instant.ofEpochMilli(2500L)).get(2, SECONDS).size());
        assertEquals(3, store.trimEvents(bot, 2).get(2, SECONDS));
        assertEquals(2, store.recentEvents(bot, 10).get(2, SECONDS).size());
    }

    @Test
    void heardTurnPersistsParticipantsAndLegacyRecordsReadAsEmpty() throws Exception {
        UUID bot = UUID.randomUUID(), player = UUID.randomUUID(), other = UUID.randomUUID();
        SoulTypes.ConversationKey key = new SoulTypes.ConversationKey(bot, player, SoulTypes.Channel.PARTY);
        store.beginHeardTurn(key, UUID.randomUUID(), "Roti: hi", Instant.EPOCH, List.of(bot, other)).get();
        store.beginHeardTurn(key, UUID.randomUUID(), "Roti: again", Instant.EPOCH).get();
        List<SoulTypes.ConversationRecord> recs = store.recordsSince(key, new SoulTypes.ConversationCursor(0L, 0L)).get();
        assertEquals(2, recs.size());
        assertEquals(List.of(bot, other), recs.get(0).participants());
        assertTrue(recs.get(1).participants().isEmpty());
    }

    @Test
    void recordsSinceHonoursCursorAndEpochChange() throws Exception {
        UUID bot = UUID.randomUUID(), player = UUID.randomUUID();
        SoulTypes.ConversationKey key = new SoulTypes.ConversationKey(bot, player, SoulTypes.Channel.DIRECT);
        for (int i = 0; i < 3; i++) store.beginHeardTurn(key, UUID.randomUUID(), "m" + i, Instant.EPOCH).get();
        assertEquals(1, store.recordsSince(key, new SoulTypes.ConversationCursor(0L, 2L)).get().size());
        long newEpoch = store.archiveAndReset(key).get();
        store.beginHeardTurn(key, UUID.randomUUID(), "fresh", Instant.EPOCH).get();
        List<SoulTypes.ConversationRecord> after = store.recordsSince(key, new SoulTypes.ConversationCursor(0L, 2L)).get();
        assertEquals(1, after.size());
        assertEquals(newEpoch, after.get(0).epoch());
        assertEquals("fresh", after.get(0).content());
    }

    @Test
    void listsBotDirectoriesAndConversationPlayers() throws Exception {
        UUID bot = UUID.randomUUID(), p1 = UUID.randomUUID(), p2 = UUID.randomUUID();
        store.beginHeardTurn(new SoulTypes.ConversationKey(bot, p1, SoulTypes.Channel.DIRECT), UUID.randomUUID(), "a", Instant.EPOCH).get();
        store.beginHeardTurn(new SoulTypes.ConversationKey(bot, p2, SoulTypes.Channel.DIRECT), UUID.randomUUID(), "b", Instant.EPOCH).get();
        assertEquals(Set.of(p1, p2), new HashSet<>(store.conversationPlayers(bot).get()));
        assertTrue(store.botDirectories().get().contains(bot));
        assertTrue(store.conversationPlayers(UUID.randomUUID()).get().isEmpty());
    }

    @Test
    void mindJsonWithoutDigestFieldsLoadsWithEmpties() throws Exception {
        UUID bot = UUID.randomUUID();
        Path dir = worldRoot.resolve("frens/souls/v1").resolve(bot.toString());
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("mind.json"), "{\"schemaVersion\":1,\"playerStance\":{\"trust\":3,\"exasperation\":0,\"curiosity\":3},"
                + "\"threads\":[],\"memories\":[],\"seen\":[],\"lastConsolidatedAtMs\":0,\"lastDay\":-1,\"lastTaskTrustDay\":-1}");
        SoulTypes.SoulMind mind = store.mind(bot).get();
        assertTrue(mind.playerMemories().isEmpty());
        assertTrue(mind.digestCursors().isEmpty());
        assertTrue(mind.peerStances().isEmpty());
        assertTrue(mind.relations().isEmpty());
        SoulTypes.SoulMind saved = store.updateMind(bot, m -> SoulMemoryDigestOps.withCursor(m, "DIRECT:x", new SoulTypes.ConversationCursor(2L, 5L))).get();
        assertEquals(new SoulTypes.ConversationCursor(2L, 5L), saved.digestCursors().get("DIRECT:x"));
    }

    @Test
    void legacyPlayerMemoryWithoutVisibilityLoadsAsPrivateToItsPlayer() throws Exception {
        // 1.1.224 P2: mind.json written before the visibility tag existed. A missing tag must load
        // as PRIVATE (fail closed) — never as PUBLIC — and no bulk rewrite is needed.
        UUID bot = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        UUID source = UUID.randomUUID();
        Path dir = worldRoot.resolve("frens/souls/v1").resolve(bot.toString());
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("mind.json"), "{\"schemaVersion\":1,\"playerStance\":{\"trust\":3,\"exasperation\":0,\"curiosity\":3},"
                + "\"threads\":[],\"memories\":[],\"seen\":[],\"lastConsolidatedAtMs\":0,\"lastDay\":-1,\"lastTaskTrustDay\":-1,"
                + "\"playerMemories\":[{\"playerId\":\"" + player + "\",\"day\":3,\"fact\":\"Roti is scared of the dark\","
                + "\"salience\":7,\"lastRecalledDay\":-1,\"sourceCorrelationIds\":[\"" + source + "\"]}]}");
        SoulTypes.SoulMind mind = store.mind(bot).get(2, SECONDS);
        assertEquals(1, mind.playerMemories().size());
        SoulTypes.PlayerMemory loaded = mind.playerMemories().get(0);
        assertEquals(player, loaded.playerId());
        assertEquals("Roti is scared of the dark", loaded.fact());
        assertEquals(List.of(source), loaded.sourceCorrelationIds());
        assertEquals(SoulTypes.MemoryVisibility.PRIVATE, loaded.visibility());
        assertTrue(SoulPrivacyPolicy.admits(loaded, SoulPrivacyPolicy.Audience.directMessage(player)));
        assertFalse(SoulPrivacyPolicy.admits(loaded,
                SoulPrivacyPolicy.Audience.shared(player, Set.of(player, UUID.randomUUID()))));
    }

    @Test
    void playerMemoryVisibilityRoundTripsThroughMindJson() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        List<SoulTypes.PlayerMemory> memories = List.of(
                new SoulTypes.PlayerMemory(player, 3, "Roti wants a farm", 7, -1, List.of(),
                        SoulTypes.MemoryVisibility.PUBLIC),
                new SoulTypes.PlayerMemory(player, 4, "Roti is scared of the dark", 7, -1, List.of(),
                        SoulTypes.MemoryVisibility.PRIVATE));
        store.updateMind(bot, m -> SoulMindOps.withPlayerMemories(m, memories)).get(2, SECONDS);
        String json = Files.readString(botDir(bot).resolve("mind.json"));
        assertTrue(json.contains("\"visibility\":\"PUBLIC\""), json);
        SoulStore reopened = new SoulStore(worldRoot, Executors.newSingleThreadExecutor());
        assertEquals(memories, reopened.mind(bot).get(2, SECONDS).playerMemories());
    }

    @Test
    void relationsRoundTripThroughMindJson() throws Exception {
        UUID bot = UUID.randomUUID();
        List<SoulTypes.RelationFact> facts = List.of(
                new SoulTypes.RelationFact("Bob", SoulTypes.Relation.GOOD_AT, "skill", 0.4d,
                        SoulTypes.RelationSource.SEEN, 4, 6),
                new SoulTypes.RelationFact("Roti", SoulTypes.Relation.DISLIKES, "the nether", 0.8d,
                        SoulTypes.RelationSource.SAID, 5, 9));
        store.updateMind(bot, m -> SoulMindOps.withRelations(m, facts)).get();
        SoulStore reopened = new SoulStore(worldRoot, Executors.newSingleThreadExecutor());
        SoulTypes.SoulMind reloaded = reopened.mind(bot).get();
        assertEquals(facts, reloaded.relations());
    }

    @Test
    void malformedRelationFactsAreDroppedOnLoad() throws Exception {
        UUID bot = UUID.randomUUID();
        Path dir = worldRoot.resolve("frens/souls/v1").resolve(bot.toString());
        Files.createDirectories(dir);
        // Three bad rows next to one good one: a missing relation, a missing source, and a blank
        // object. Jackson passes null for the absent enum keys; the compact ctor must drop the row
        // rather than invent a LIKES/INFERRED belief the bot never held.
        Files.writeString(dir.resolve("mind.json"), "{\"schemaVersion\":1,\"playerStance\":{\"trust\":3,\"exasperation\":0,\"curiosity\":3},"
                + "\"threads\":[],\"memories\":[],\"seen\":[],\"lastConsolidatedAtMs\":0,\"lastDay\":-1,\"lastTaskTrustDay\":-1,"
                + "\"relations\":["
                + "{\"subject\":\"Bob\",\"relation\":\"GOOD_AT\",\"object\":\"mining\",\"confidence\":0.4,\"source\":\"SEEN\",\"day\":4,\"salience\":6},"
                + "{\"subject\":\"Bob\",\"object\":\"cake\",\"confidence\":0.4,\"source\":\"SAID\",\"day\":4,\"salience\":6},"
                + "{\"subject\":\"Bob\",\"relation\":\"LIKES\",\"object\":\"cake\",\"confidence\":0.4,\"day\":4,\"salience\":6},"
                + "{\"subject\":\"Bob\",\"relation\":\"LIKES\",\"object\":\"  \",\"confidence\":0.4,\"source\":\"SAID\",\"day\":4,\"salience\":6}"
                + "]}");
        SoulTypes.SoulMind mind = store.mind(bot).get();
        assertEquals(1, mind.relations().size(), mind.relations().toString());
        assertEquals(SoulTypes.Relation.GOOD_AT, mind.relations().get(0).relation());
        assertEquals("mining", mind.relations().get(0).object());
    }

    @Test
    void peerStancesRoundTripThroughMindJson() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID alfa = UUID.randomUUID(), bravo = UUID.randomUUID();
        java.util.Map<UUID, SoulTypes.PeerStance> peers = new java.util.LinkedHashMap<>();
        peers.put(alfa, new SoulTypes.PeerStance(new SoulTypes.Stance(5, 0, 4), 7));
        peers.put(bravo, new SoulTypes.PeerStance(new SoulTypes.Stance(1, 6, 3), -1));
        store.updateMind(bot, m -> SoulMindOps.withPeerStances(m, peers)).get();
        SoulStore reopened = new SoulStore(worldRoot, Executors.newSingleThreadExecutor());
        SoulTypes.SoulMind reloaded = reopened.mind(bot).get();
        assertEquals(2, reloaded.peerStances().size());
        assertEquals(new SoulTypes.PeerStance(new SoulTypes.Stance(5, 0, 4), 7), reloaded.peerStances().get(alfa));
        assertEquals(new SoulTypes.PeerStance(new SoulTypes.Stance(1, 6, 3), -1), reloaded.peerStances().get(bravo));
    }

    @Test
    void legacyPeerStanceWithoutLastAskDayLoads() throws Exception {
        UUID bot = UUID.randomUUID();
        UUID alfa = UUID.randomUUID();
        Path dir = worldRoot.resolve("frens/souls/v1").resolve(bot.toString());
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("mind.json"), "{\"schemaVersion\":1,\"playerStance\":{\"trust\":3,\"exasperation\":0,\"curiosity\":3},"
                + "\"threads\":[],\"memories\":[],\"seen\":[],\"lastConsolidatedAtMs\":0,\"lastDay\":-1,\"lastTaskTrustDay\":-1,"
                + "\"peerStances\":{\"" + alfa + "\":{\"stance\":{\"trust\":5,\"exasperation\":0,\"curiosity\":4},\"lastTrustDay\":7}}}");
        SoulTypes.SoulMind mind = store.mind(bot).get();
        SoulTypes.PeerStance loaded = mind.peerStances().get(alfa);
        assertEquals(new SoulTypes.Stance(5, 0, 4), loaded.stance());
        assertEquals(7, loaded.lastTrustDay());
        // Jackson fills a missing primitive with 0; the ask guard is "!= day" so day 0 is the only
        // day that would be (harmlessly) skipped for such a legacy pair.
        assertEquals(0, loaded.lastAskDay());
    }
}
