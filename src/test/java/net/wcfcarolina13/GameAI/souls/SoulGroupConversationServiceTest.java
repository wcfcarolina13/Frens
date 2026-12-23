package net.wcfcarolina13.GameAI.souls;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SoulGroupConversationServiceTest {

    private static final UUID OWNER_ID = UUID.randomUUID();
    private static final UUID JAKE_ID = UUID.randomUUID();
    private static final UUID SARA_ID = UUID.randomUUID();

    @TempDir
    Path partyRoot;

    private ExecutorService storeExecutor;
    private SoulStore partyStore;
    private FakeProvider provider;
    private FakeScenePlayer player;
    private FakeStatus status;
    private SoulGenerationScheduler scheduler;
    private SoulGroupConversationService service;
    private SoulGroupTypes.GroupSceneTurn turn;

    @BeforeEach
    void setUp() {
        storeExecutor = Executors.newSingleThreadExecutor();
        partyStore = SoulStore.openAt(partyRoot, storeExecutor);
        provider = new FakeProvider();
        provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                true, "Jake: Mining tonight.\nSara: Fishing is safer.", null, "test", "test-model",
                5L, null, null, null)));
        player = new FakeScenePlayer();
        status = new FakeStatus();
        scheduler = new SoulGenerationScheduler(1, 8);
        SoulSettings settings = new SoulSettings(true, true, "", "ollama", "test-model",
                URI.create("http://127.0.0.1:11434"), Duration.ofSeconds(60), 8);
        SoulProfileRegistry.loadBuiltIns();
        service = new SoulGroupConversationService(partyStore, new SoulGroupPromptAssembler(),
                scheduler, provider, new SoulGroupResponseValidator(), settings, player, status);
        turn = sceneTurn("what should we do tonight");
    }

    @AfterEach
    void tearDown() {
        scheduler.close();
        partyStore.close();
    }

    private static SoulTypes.GroundingSnapshot grounding(UUID botId, String name) {
        SoulTypes.BotSnapshot bot = new SoulTypes.BotSnapshot(botId, name, "overworld", "plains",
                0, 64, 0, true, "dusk", "clear", 20f, 20f, 18, 4, "", 4, 36,
                List.of(), "content", "FOLLOW", "", "", "", "Bradley", true, 0, true, Optional.empty());
        return new SoulTypes.GroundingSnapshot(SoulTypes.Reachability.LOCAL, bot,
                Optional.empty(), Instant.EPOCH);
    }

    private static SoulGroupTypes.GroupSceneTurn sceneTurn(String message) {
        return new SoulGroupTypes.GroupSceneTurn(OWNER_ID, "Bradley",
                List.of(new SoulGroupTypes.SceneParticipant(JAKE_ID, "frens:jake", "Jake", grounding(JAKE_ID, "Jake")),
                        new SoulGroupTypes.SceneParticipant(SARA_ID, "frens:jake", "Sara", grounding(SARA_ID, "Sara"))),
                message, Instant.EPOCH, UUID.randomUUID());
    }

    private List<SoulTypes.ConversationRecord> partyRecords() throws Exception {
        return partyStore.recent(turn.key(), 20, 12_000).get(2, SECONDS);
    }

    @Test
    void happyPathTagsHeardStartsSceneAndHandsLinesToThePlayer() throws Exception {
        var submission = service.submit(turn).get(2, SECONDS);
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, submission);

        assertEquals(1, player.enqueued.size());
        assertEquals(2, player.enqueued.get(0).lines().size());
        assertEquals(0, player.enqueued.get(0).lines().get(0).participantIndex());
        assertEquals(null, player.enqueued.get(0).privateSeedOwner(), "no private memory, no playback gate");

        List<SoulTypes.ConversationRecord> records = partyRecords();
        assertEquals(1, records.size());
        assertEquals(SoulTypes.TurnKind.HEARD, records.get(0).kind());
        assertEquals("Bradley: what should we do tonight", records.get(0).content());
    }

    @Test
    void rejectedEnqueueFailsTheTurnAndLeavesNothingPending() throws Exception {
        player.reject = true;
        var submission = service.submit(turn).get(2, SECONDS);
        // failTurn completes on the store writer; one empty task flushes its completion hook.
        storeExecutor.submit(() -> { }).get(2, SECONDS);

        assertEquals(SoulGroupConversationService.Submission.FAILED, submission);
        assertTrue(player.enqueued.isEmpty());
        assertFalse(service.hasPendingScene(turn.routingId()), "dropped scene must not stay pending");
        assertFalse(service.hasSceneResult(turn.routingId()), "dropped scene metadata must be released");
        assertEquals(List.of(SoulTypes.TurnKind.HEARD, SoulTypes.TurnKind.FAILURE),
                partyRecords().stream().map(SoulTypes.ConversationRecord::kind).toList());
        assertEquals(1, status.messages.size());

        // The owner is not left busy: the next scene plays.
        player.reject = false;
        provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                true, "Jake: Mining tonight.\nSara: Fishing is safer.", null, "test", "test-model",
                5L, null, null, null)));
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                service.submit(sceneTurn("again")).get(2, SECONDS));
    }

    @Test
    void activeSceneGuardRefusesWithoutTouchingTheStore() throws Exception {
        player.active = true;
        var submission = service.submit(turn).get(2, SECONDS);
        assertEquals(SoulGroupConversationService.Submission.FAILED, submission);
        assertEquals(1, status.messages.size());
        assertTrue(status.messages.get(0).contains("still talking"));
        assertTrue(partyRecords().isEmpty());
    }

    @Test
    void providerFailureAppendsFailureAndSendsPluralStatus() throws Exception {
        provider.clear();
        provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                false, "", SoulTypes.FailureCode.TIMEOUT, "test", "test-model", 5L, null, null, null)));
        var submission = service.submit(turn).get(2, SECONDS);
        assertEquals(SoulGroupConversationService.Submission.FAILED, submission);
        assertEquals(List.of(SoulTypes.TurnKind.HEARD, SoulTypes.TurnKind.FAILURE),
                partyRecords().stream().map(SoulTypes.ConversationRecord::kind).toList());
        assertTrue(status.messages.get(0).contains("companions"));
        assertTrue(player.enqueued.isEmpty());
    }

    @Test
    void deathDuringFailureAppendSuppressesLateFailureStatus() throws Exception {
        assertFailureAppendRevoked(() -> service.cancelForBot(JAKE_ID));
    }

    @Test
    void pipelineCloseDuringFailureAppendSuppressesLateFailureStatus() throws Exception {
        assertFailureAppendRevoked(() -> service.close());
    }

    private void assertFailureAppendRevoked(Runnable revoke) throws Exception {
        provider.clear();
        CompletableFuture<SoulTypes.ProviderResult> failure = new CompletableFuture<>();
        provider.enqueue(failure);
        CompletableFuture<SoulGroupConversationService.Submission> submitted = service.submit(turn);
        assertTrue(provider.started.await(2, SECONDS));

        CompletableFuture<Void> writerBlocked = new CompletableFuture<>();
        CompletableFuture<Void> releaseWriter = new CompletableFuture<>();
        storeExecutor.submit(() -> {
            writerBlocked.complete(null);
            releaseWriter.join();
        });
        writerBlocked.get(2, SECONDS);
        try {
            failure.complete(new SoulTypes.ProviderResult(false, "", SoulTypes.FailureCode.TIMEOUT,
                    "test", "test-model", 5L, null, null, null));
            revoke.run();
            assertEquals(SoulGroupConversationService.Submission.FAILED, submitted.get(2, SECONDS));
        } finally {
            releaseWriter.complete(null);
        }
        storeExecutor.submit(() -> { }).get(2, SECONDS);
        assertTrue(status.messages.isEmpty(), "revoked scenes cannot send an obsolete failure status");
        assertTrue(player.enqueued.isEmpty());
    }

    @Test
    void unparseableResponseFailsMalformed() throws Exception {
        provider.clear();
        provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                true, "no tagged lines at all", null, "test", "test-model", 5L, null, null, null)));
        var submission = service.submit(turn).get(2, SECONDS);
        assertEquals(SoulGroupConversationService.Submission.FAILED, submission);
        assertEquals(List.of(SoulTypes.TurnKind.HEARD, SoulTypes.TurnKind.FAILURE),
                partyRecords().stream().map(SoulTypes.ConversationRecord::kind).toList());
        assertTrue(player.enqueued.isEmpty());
    }

    // 1.1.309 (#59, #63, #116): a scene the player asked for holds the scripted lanes off while
    // it generates, and lets them go again when it fails.
    @Test
    void generatingSceneReservesTheFloorAndAFailedOneReleasesIt() throws Exception {
        net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService.clear(OWNER_ID);
        provider.clear();
        CompletableFuture<SoulTypes.ProviderResult> generation = new CompletableFuture<>();
        provider.enqueue(generation);
        CompletableFuture<SoulGroupConversationService.Submission> submission = service.submit(turn);
        assertTrue(provider.started.await(2, SECONDS));
        assertFalse(net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService.isFloorOpen(OWNER_ID,
                net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorPolicy.Source.SCRIPTED_AMBIENT),
                "scripted lines must hold off while the scene generates");
        assertTrue(net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService.isFloorOpen(OWNER_ID,
                net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorPolicy.Source.SOUL_SCENE_LINE),
                "the reservation never blocks the scene itself");

        generation.complete(new SoulTypes.ProviderResult(
                true, "Baddy: not in this scene", null, "test", "test-model", 5L, null, null, null));
        assertEquals(SoulGroupConversationService.Submission.FAILED, submission.get(2, SECONDS));
        long deadline = System.currentTimeMillis() + 2_000L;
        while (!net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService.isFloorOpen(OWNER_ID,
                net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorPolicy.Source.SCRIPTED_AMBIENT)
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
        assertTrue(net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService.isFloorOpen(OWNER_ID,
                net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorPolicy.Source.SCRIPTED_AMBIENT),
                "a failed scene releases its reservation");
    }

    // 1.1.309 review (#59): a director's failure release goes through the service's guard, so
    // it cannot drop the reservation of a player-asked scene that is still generating.
    @Test
    void guardedReleaseKeepsAStillGeneratingScenesReservation() throws Exception {
        net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService.clear(OWNER_ID);
        provider.clear();
        CompletableFuture<SoulTypes.ProviderResult> generation = new CompletableFuture<>();
        provider.enqueue(generation);
        CompletableFuture<SoulGroupConversationService.Submission> submission = service.submit(turn);
        assertTrue(provider.started.await(2, SECONDS));

        service.releaseFloorUnlessBusy(OWNER_ID);
        assertFalse(net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService.isFloorOpen(OWNER_ID,
                net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorPolicy.Source.SCRIPTED_AMBIENT),
                "another scene's failure must not release a generating scene's reservation");

        generation.complete(new SoulTypes.ProviderResult(
                true, "Baddy: not in this scene", null, "test", "test-model", 5L, null, null, null));
        assertEquals(SoulGroupConversationService.Submission.FAILED, submission.get(2, SECONDS));
        // The completion hook may still be removing the pending entry; poll like the test above.
        long deadline = System.currentTimeMillis() + 2_000L;
        while (service.hasPendingScene(turn.routingId()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
        service.releaseFloorUnlessBusy(OWNER_ID);
        assertTrue(net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService.isFloorOpen(OWNER_ID,
                net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorPolicy.Source.SCRIPTED_AMBIENT),
                "with nothing pending the guarded release opens the floor");
    }

    @Test
    void commitLineAppendsTaggedSpokenRecordsInOrder() throws Exception {
        service.submit(turn).get(2, SECONDS);
        SoulTypes.TurnToken token = player.enqueued.get(0).token();

        service.commitLine(token, 0, "Jake: Mining tonight.", null);
        service.commitLine(token, 1, "Sara: Fishing is safer.", null);
        service.sceneFinished(token, 2, 2);
        partyStore.state(OWNER_ID).get(2, SECONDS); // barrier: drain the writer queue

        List<SoulTypes.ConversationRecord> records = partyRecords();
        assertEquals(List.of(SoulTypes.TurnKind.HEARD, SoulTypes.TurnKind.SPOKEN, SoulTypes.TurnKind.SPOKEN),
                records.stream().map(SoulTypes.ConversationRecord::kind).toList());
        assertEquals("Jake: Mining tonight.", records.get(1).content());
        assertEquals("Sara: Fishing is safer.", records.get(2).content());
        assertTrue(records.get(2).sequence() > records.get(1).sequence());
    }

    @Test
    void commitLineMarksAPrivatelySeededLinePrivateToItsOwner() throws Exception {
        service.submit(turn).get(2, SECONDS);
        SoulTypes.TurnToken token = player.enqueued.get(0).token();

        service.commitLine(token, 0, "Jake: still scared of the dark?", OWNER_ID);
        service.commitLine(token, 1, "Sara: Fishing is safer.", null);
        service.sceneFinished(token, 2, 2);
        partyStore.state(OWNER_ID).get(2, SECONDS); // barrier: drain the writer queue

        List<SoulTypes.ConversationRecord> records = partyRecords();
        assertEquals(null, records.get(0).privateTo(), "the owner's own HEARD line is never marked");
        assertEquals(OWNER_ID, records.get(1).privateTo());
        assertEquals(null, records.get(2).privateTo());
    }

    @Test
    void unknownProfileFailsClosedWithInternalStatus() throws Exception {
        SoulGroupTypes.GroupSceneTurn badTurn = new SoulGroupTypes.GroupSceneTurn(OWNER_ID, "Bradley",
                List.of(new SoulGroupTypes.SceneParticipant(JAKE_ID, "frens:missing", "Jake", grounding(JAKE_ID, "Jake")),
                        new SoulGroupTypes.SceneParticipant(SARA_ID, "frens:jake", "Sara", grounding(SARA_ID, "Sara"))),
                "hi", Instant.EPOCH, UUID.randomUUID());
        var submission = service.submit(badTurn).get(2, SECONDS);
        assertEquals(SoulGroupConversationService.Submission.FAILED, submission);
        assertEquals(1, status.messages.size());
        assertTrue(player.enqueued.isEmpty());
    }

    // === Banter turns ===

    private static SoulGroupTypes.GroupSceneTurn banterTurn(String seed) {
        return new SoulGroupTypes.GroupSceneTurn(SoulGroupTypes.SceneKind.BANTER, OWNER_ID, "Bradley",
                List.of(new SoulGroupTypes.SceneParticipant(JAKE_ID, "frens:jake", "Jake", grounding(JAKE_ID, "Jake")),
                        new SoulGroupTypes.SceneParticipant(SARA_ID, "frens:jake", "Sara", grounding(SARA_ID, "Sara"))),
                seed, Instant.EPOCH, UUID.randomUUID());
    }

    @Test
    void banterHeardIsTaggedWithTheBanterMarkerNotThePlayerName() throws Exception {
        SoulGroupTypes.GroupSceneTurn banter = banterTurn("dusk chatter seed");
        var submission = service.submit(banter).get(2, SECONDS);
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, submission);
        List<SoulTypes.ConversationRecord> records =
                partyStore.recent(banter.key(), 20, 12_000).get(2, SECONDS);
        assertEquals(SoulGroupPromptAssembler.BANTER_HEARD_PREFIX + "dusk chatter seed",
                records.get(0).content());
    }

    @Test
    void workSeedIsTaggedWithTheBanterMarkerNotThePlayerName() throws Exception {
        // 1.1.196 field bug: WORK-lane seeds were persisted as "<Player>: <seed>" and replayed as
        // something the player said, so bots credited the player with the bots' own events.
        SoulGroupTypes.GroupSceneTurn work = new SoulGroupTypes.GroupSceneTurn(
                SoulGroupTypes.SceneKind.WORK, OWNER_ID, "Bradley",
                List.of(new SoulGroupTypes.SceneParticipant(JAKE_ID, "frens:jake", "Jake", grounding(JAKE_ID, "Jake")),
                        new SoulGroupTypes.SceneParticipant(SARA_ID, "frens:jake", "Sara", grounding(SARA_ID, "Sara"))),
                "one of you needles the other about the work", Instant.EPOCH, UUID.randomUUID());
        var submission = service.submit(work).get(2, SECONDS);
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, submission);
        List<SoulTypes.ConversationRecord> records =
                partyStore.recent(work.key(), 20, 12_000).get(2, SECONDS);
        assertEquals(SoulGroupPromptAssembler.BANTER_HEARD_PREFIX + "one of you needles the other about the work",
                records.get(0).content());
    }

    @Test
    void banterFailuresAreSilentToThePlayer() throws Exception {
        provider.clear();
        provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                false, "", SoulTypes.FailureCode.TIMEOUT, "test", "test-model", 5L, null, null, null)));
        var submission = service.submit(banterTurn("seed")).get(2, SECONDS);
        assertEquals(SoulGroupConversationService.Submission.FAILED, submission);
        assertTrue(status.messages.isEmpty(), "banter failure must not nag the player");
        assertEquals(List.of(SoulTypes.TurnKind.HEARD, SoulTypes.TurnKind.FAILURE),
                partyStore.recent(SoulGroupTypes.partyKey(OWNER_ID), 20, 12_000).get(2, SECONDS)
                        .stream().map(SoulTypes.ConversationRecord::kind).toList());
    }

    @Test
    void banterBusyGuardIsAlsoSilent() throws Exception {
        player.active = true;
        var submission = service.submit(banterTurn("seed")).get(2, SECONDS);
        assertEquals(SoulGroupConversationService.Submission.FAILED, submission);
        assertTrue(status.messages.isEmpty());
    }

    @Test
    void banterScenesAreCappedAtFourLines() throws Exception {
        // Three bots × two lines each = six lines surviving the per-bot cap; only the banter
        // scene cap (4) explains a smaller result.
        UUID thirdId = UUID.randomUUID();
        SoulGroupTypes.GroupSceneTurn banter = new SoulGroupTypes.GroupSceneTurn(
                SoulGroupTypes.SceneKind.BANTER, OWNER_ID, "Bradley",
                List.of(new SoulGroupTypes.SceneParticipant(JAKE_ID, "frens:jake", "Jake", grounding(JAKE_ID, "Jake")),
                        new SoulGroupTypes.SceneParticipant(SARA_ID, "frens:jake", "Sara", grounding(SARA_ID, "Sara")),
                        new SoulGroupTypes.SceneParticipant(thirdId, "frens:jake", "Milo", grounding(thirdId, "Milo"))),
                "seed", Instant.EPOCH, UUID.randomUUID());
        provider.clear();
        provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                true, "Jake: a\nSara: b\nMilo: c\nJake: d\nSara: e\nMilo: f", null, "test",
                "test-model", 5L, null, null, null)));
        var submission = service.submit(banter).get(2, SECONDS);
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, submission);
        assertEquals(SoulGroupTypes.BANTER_MAX_SCENE_LINES, player.enqueued.get(0).lines().size());
    }

    private SoulGroupConversationService noveltyService(String reply, int times) {
        provider.clear();
        for (int i = 0; i < times; i++) {
            provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                    true, reply, null, "test", "test-model", 5L, null, null, null)));
        }
        SoulSettings settings = new SoulSettings(true, true, "", "ollama", "test-model",
                URI.create("http://127.0.0.1:11434"), Duration.ofSeconds(60), 8);
        return new SoulGroupConversationService(partyStore, new SoulGroupPromptAssembler(), scheduler,
                provider, new SoulGroupResponseValidator(), settings, player, status, () -> true);
    }

    @Test
    void noveltyNeverEmptiesAPlayerScene() throws Exception {
        // Finding 19: the same reply twice would drop every line of the second scene. A PLAYER
        // scene keeps its first parsed line instead, so the owner is never answered by silence.
        SoulGroupConversationService novel = noveltyService("Jake: Mining tonight.\nSara: Fishing is safer.", 2);
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, novel.submit(turn).get(2, SECONDS));
        assertEquals(2, player.enqueued.get(0).lines().size());

        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                novel.submit(sceneTurn("and tomorrow?")).get(2, SECONDS));
        List<SoulGroupTypes.SceneLine> second = player.enqueued.get(1).lines();
        assertEquals(1, second.size(), "novelty floor keeps exactly one line");
        assertEquals(0, second.get(0).participantIndex());
        assertEquals("Mining tonight.", second.get(0).text());
    }

    @Test
    void noveltyMayStillEmptyABanterScene() throws Exception {
        SoulGroupConversationService novel = noveltyService("Jake: Mining tonight.\nSara: Fishing is safer.", 2);
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                novel.submit(banterTurn("seed one")).get(2, SECONDS));
        assertEquals(2, player.enqueued.get(0).lines().size());
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                novel.submit(banterTurn("seed two")).get(2, SECONDS));
        assertEquals(0, player.enqueued.get(1).lines().size(), "banter keeps the zero-delivery path");
    }

    @Test
    void noveltyDroppingTheMiddleLineMergesTheSpeakerAgain() throws Exception {
        // Finding 3: Jake, Sara, Jake with Sara's repeat dropped must play as one Jake turn.
        SoulGroupConversationService novel = noveltyService("Sara: Fishing is safer.", 1);
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                novel.submit(banterTurn("seed one")).get(2, SECONDS));
        provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(true,
                "Jake: Mining tonight.\nSara: Fishing is safer.\nJake: Bring torches.",
                null, "test", "test-model", 5L, null, null, null)));
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                novel.submit(banterTurn("seed two")).get(2, SECONDS));
        List<SoulGroupTypes.SceneLine> lines = player.enqueued.get(1).lines();
        assertEquals(1, lines.size());
        assertEquals(0, lines.get(0).participantIndex());
        assertEquals("Mining tonight. Bring torches.", lines.get(0).text());
    }

    // === 1.1.310 (#113, #67): single-voice top-ups for silent bots in a PLAYER scene ===

    private static final UUID MILO_ID = UUID.randomUUID();

    private static SoulGroupTypes.GroupSceneTurn threeBotTurn(SoulGroupTypes.SceneKind kind, String message) {
        return new SoulGroupTypes.GroupSceneTurn(kind, OWNER_ID, "Bradley",
                List.of(new SoulGroupTypes.SceneParticipant(JAKE_ID, "frens:jake", "Jake", grounding(JAKE_ID, "Jake")),
                        new SoulGroupTypes.SceneParticipant(SARA_ID, "frens:jake", "Sara", grounding(SARA_ID, "Sara")),
                        new SoulGroupTypes.SceneParticipant(MILO_ID, "frens:jake", "Milo", grounding(MILO_ID, "Milo"))),
                message, Instant.EPOCH, UUID.randomUUID());
    }

    private void replies(String... texts) {
        provider.clear();
        for (String text : texts) {
            provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                    true, text, null, "test", "test-model", 5L, null, null, null)));
        }
    }

    private static List<String> spoken(GroupScenePlayback.PlayableScene scene) {
        return scene.lines().stream().map(line -> line.participantIndex() + ":" + line.text()).toList();
    }

    @Test
    void silentBotInAPlayerSceneGetsOneTopUpLineAfterTheSceneLines() throws Exception {
        replies("Jake: Mining tonight.\nSara: Fishing is safer.", "Count me in for mining.");
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                service.submit(threeBotTurn(SoulGroupTypes.SceneKind.PLAYER, "bots, what next?")).get(2, SECONDS));

        assertEquals(List.of("0:Mining tonight.", "1:Fishing is safer.", "2:Count me in for mining."),
                spoken(player.enqueued.get(0)));
        assertEquals(2, provider.requests.size());
        List<SoulTypes.Message> topUp = provider.requests.get(1).messages();
        assertEquals(SoulGroupPromptAssembler.singleVoiceDirective(
                        List.of("Jake: Mining tonight.", "Sara: Fishing is safer."), "Milo", "Bradley"),
                topUp.get(topUp.size() - 2).content());
        assertEquals("Bradley: bots, what next?", topUp.get(topUp.size() - 1).content());
    }

    @Test
    void topUpTaggedWithAnotherBotIsDroppedAndRetriedOnce() throws Exception {
        replies("Jake: Mining tonight.\nSara: Fishing is safer.", "Jake: I said mining.", "Milo: Fishing, then.");
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                service.submit(threeBotTurn(SoulGroupTypes.SceneKind.PLAYER, "bots, what next?")).get(2, SECONDS));

        assertEquals(List.of("0:Mining tonight.", "1:Fishing is safer.", "2:Fishing, then."),
                spoken(player.enqueued.get(0)));
        assertEquals(3, provider.requests.size());
    }

    @Test
    void aBotAnsweredForTwiceStillSaysALineOfItsOwn() throws Exception {
        replies("Jake: Mining tonight.", "Jake: again", "Milo: wrong bot", "Milo: Fine.", "unused");
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                service.submit(threeBotTurn(SoulGroupTypes.SceneKind.PLAYER, "bots, what next?")).get(2, SECONDS));

        // Sara: both tries were written for another bot. Neither is given to her, and she is not silent.
        List<String> spoken = spoken(player.enqueued.get(0));
        assertEquals(3, spoken.size(), "Sara speaks too: " + spoken);
        assertEquals("0:Mining tonight.", spoken.get(0));
        assertTrue(spoken.get(1).startsWith("1:"), spoken.toString());
        assertTrue(SoulTopUpFallback.LINES.contains(spoken.get(1).substring(2)), spoken.toString());
        assertEquals("2:Fine.", spoken.get(2));
        assertEquals(4, provider.requests.size());
        assertTrue(status.messages.isEmpty());
    }

    @Test
    void aBotTheCallCapCutsOffAfterAWrongTagStillSpeaks() throws Exception {
        UUID okie = UUID.randomUUID();
        List<SoulGroupTypes.SceneParticipant> four = new ArrayList<>(threeBotTurn(SoulGroupTypes.SceneKind.PLAYER, "x").roster());
        four.add(new SoulGroupTypes.SceneParticipant(okie, "frens:jake", "Okie", grounding(okie, "Okie")));
        // Sara 1 call, Milo 2, Okie 1: the cap of four leaves no call for Okie's retry.
        replies("Jake: Mining tonight.", "Sara: Fishing is safer.", "Jake: one", "Jake: two", "Jake: three", "unused");
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                service.submit(new SoulGroupTypes.GroupSceneTurn(SoulGroupTypes.SceneKind.PLAYER, OWNER_ID, "Bradley",
                        four, "bots, what next?", Instant.EPOCH, UUID.randomUUID())).get(2, SECONDS));

        assertEquals(1 + SoulGroupConversationService.MAX_TOP_UP_CALLS, provider.requests.size());
        List<String> spoken = spoken(player.enqueued.get(0));
        assertEquals(4, spoken.size(), spoken.toString());
        assertTrue(spoken.get(3).startsWith("3:"), spoken.toString());
        assertTrue(SoulTopUpFallback.LINES.contains(spoken.get(3).substring(2)), spoken.toString());
    }

    @Test
    void theStockLineIsOneNobodyUsedYetAndNoneIsForced() {
        java.util.UUID scene = java.util.UUID.randomUUID();
        String first = SoulTopUpFallback.pick(scene, 1, line -> true).orElseThrow();
        String second = SoulTopUpFallback.pick(scene, 1, line -> !line.equals(first)).orElseThrow();
        assertFalse(first.equals(second));
        assertTrue(SoulTopUpFallback.pick(scene, 1, line -> false).isEmpty());
    }

    @Test
    void failedTopUpCallLeavesTheBotSilentAndTheSceneStillPlays() throws Exception {
        provider.clear();
        provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                true, "Jake: Mining tonight.\nSara: Fishing is safer.", null, "test", "test-model",
                5L, null, null, null)));
        provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                false, "", SoulTypes.FailureCode.TIMEOUT, "test", "test-model", 5L, null, null, null)));
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                service.submit(threeBotTurn(SoulGroupTypes.SceneKind.PLAYER, "bots, what next?")).get(2, SECONDS));

        assertEquals(List.of("0:Mining tonight.", "1:Fishing is safer."), spoken(player.enqueued.get(0)));
        assertEquals(2, provider.requests.size(), "a failed call is not retried");
        assertTrue(status.messages.isEmpty());
    }

    // 1.1.310 review I1: a top-up that comes back CANCELLED or STALE_EPOCH (party reset, owner
    // gone) means the conversation moved on: the scene from before it must not play.
    @Test
    void staleTopUpAbortsTheSceneAndReleasesTheFloor() throws Exception {
        assertTopUpAbortsTheScene(SoulTypes.FailureCode.STALE_EPOCH);
    }

    @Test
    void cancelledTopUpAbortsTheSceneAndReleasesTheFloor() throws Exception {
        assertTopUpAbortsTheScene(SoulTypes.FailureCode.CANCELLED);
    }

    private void assertTopUpAbortsTheScene(SoulTypes.FailureCode code) throws Exception {
        net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService.clear(OWNER_ID);
        provider.clear();
        provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                true, "Jake: Mining tonight.\nSara: Fishing is safer.", null, "test", "test-model",
                5L, null, null, null)));
        provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                false, "", code, "test", "test-model", 5L, null, null, null)));
        SoulGroupTypes.GroupSceneTurn threeBots = threeBotTurn(SoulGroupTypes.SceneKind.PLAYER, "bots, what next?");
        assertEquals(SoulGroupConversationService.Submission.FAILED, service.submit(threeBots).get(2, SECONDS));

        assertTrue(player.enqueued.isEmpty(), "an aborted scene is never handed to playback");
        assertEquals(2, provider.requests.size(), "no further top-up after the abort");
        assertFalse(service.hasSceneResult(threeBots.routingId()));
        long deadline = System.currentTimeMillis() + 2_000L;
        while ((service.hasPendingScene(threeBots.routingId())
                || !net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService.isFloorOpen(OWNER_ID,
                        net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorPolicy.Source.SCRIPTED_AMBIENT))
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
        assertFalse(service.hasPendingScene(threeBots.routingId()));
        assertTrue(net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService.isFloorOpen(OWNER_ID,
                net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorPolicy.Source.SCRIPTED_AMBIENT),
                "an aborted scene releases its reservation");
    }

    // 1.1.310 review M3: a scene already at MAX_SCENE_LINES makes no top-up call.
    @Test
    void sceneAtTheLineCapMakesNoTopUpCall() throws Exception {
        UUID ivyId = UUID.randomUUID();
        SoulGroupTypes.GroupSceneTurn fourBots = new SoulGroupTypes.GroupSceneTurn(
                SoulGroupTypes.SceneKind.PLAYER, OWNER_ID, "Bradley",
                List.of(new SoulGroupTypes.SceneParticipant(JAKE_ID, "frens:jake", "Jake", grounding(JAKE_ID, "Jake")),
                        new SoulGroupTypes.SceneParticipant(SARA_ID, "frens:jake", "Sara", grounding(SARA_ID, "Sara")),
                        new SoulGroupTypes.SceneParticipant(MILO_ID, "frens:jake", "Milo", grounding(MILO_ID, "Milo")),
                        new SoulGroupTypes.SceneParticipant(ivyId, "frens:jake", "Ivy", grounding(ivyId, "Ivy"))),
                "bots, what next?", Instant.EPOCH, UUID.randomUUID());
        replies("Jake: Mining tonight.\nSara: Fishing is safer.\nMilo: I want to farm.\n"
                        + "Jake: Farming is slow.\nSara: Fish are slower.\nMilo: Then mining it is.",
                "Ivy: I should not be asked.");
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, service.submit(fourBots).get(2, SECONDS));

        assertEquals(SoulGroupTypes.MAX_SCENE_LINES, player.enqueued.get(0).lines().size());
        assertEquals(1, provider.requests.size(), "a full scene makes no top-up call");
    }

    // 1.1.310 sandbox rerun: novelty dropped a repeated line AFTER the top-ups, so its bot ended
    // silent. The top-ups now see what novelty would drop.
    private SoulGroupConversationService noveltyOn() {
        SoulSettings settings = new SoulSettings(true, true, "", "ollama", "test-model",
                URI.create("http://127.0.0.1:11434"), Duration.ofSeconds(60), 8);
        return new SoulGroupConversationService(partyStore, new SoulGroupPromptAssembler(), scheduler,
                provider, new SoulGroupResponseValidator(), settings, player, status, () -> true);
    }

    private void playFullFirstScene(SoulGroupConversationService target) throws Exception {
        replies("Jake: Mining tonight.\nSara: Fishing is safer.\nMilo: Count me in.");
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                target.submit(threeBotTurn(SoulGroupTypes.SceneKind.PLAYER, "bots, what next?")).get(2, SECONDS));
        assertEquals(1, provider.requests.size(), "every bot spoke: no top-up");
    }

    @Test
    void aBotWhoseOnlyLineNoveltyWouldDropGetsATopUp() throws Exception {
        SoulGroupConversationService novel = noveltyOn();
        playFullFirstScene(novel);
        // Milo (wrote nothing) is served before Sara (her only line repeats).
        replies("Jake: Bring torches.\nSara: Fishing is safer.", "Torches it is.", "I will fish at dawn.");
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                novel.submit(threeBotTurn(SoulGroupTypes.SceneKind.PLAYER, "and tomorrow?")).get(2, SECONDS));

        assertEquals(List.of("0:Bring torches.", "2:Torches it is.", "1:I will fish at dawn."),
                spoken(player.enqueued.get(1)));
        assertEquals(4, provider.requests.size(), "Sara (repeat) and Milo (silent) each get one top-up");
    }

    @Test
    void aTopUpReplyNoveltyWouldDropIsRetried() throws Exception {
        SoulGroupConversationService novel = noveltyOn();
        playFullFirstScene(novel);
        // Milo's first reply repeats his last line; the retry also must not echo Jake in this scene.
        replies("Jake: Bring torches.\nSara: Pack food.", "Count me in.", "I'll carry the torches.");
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                novel.submit(threeBotTurn(SoulGroupTypes.SceneKind.PLAYER, "and tomorrow?")).get(2, SECONDS));

        assertEquals(List.of("0:Bring torches.", "1:Pack food.", "2:I'll carry the torches."),
                spoken(player.enqueued.get(1)));
        assertEquals(4, provider.requests.size(), "first scene, scene call, the dropped repeat and its retry");
    }

    @Test
    void aTopUpReplyRepeatingAnotherBotInTheSceneIsRetried() throws Exception {
        SoulGroupConversationService novel = noveltyOn();
        replies("Jake: Bring torches.\nSara: Pack food.", "Bring torches.", "Torches and food, then.");
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                novel.submit(threeBotTurn(SoulGroupTypes.SceneKind.PLAYER, "bots, what next?")).get(2, SECONDS));

        assertEquals(List.of("0:Bring torches.", "1:Pack food.", "2:Torches and food, then."),
                spoken(player.enqueued.get(0)));
        assertEquals(3, provider.requests.size());
    }

    @Test
    void aBotThatSaidNothingIsToppedUpBeforeBotsWhoseLinesRepeat() throws Exception {
        SoulGroupConversationService novel = noveltyOn();
        playFullFirstScene(novel);
        // Jake and Sara repeat themselves and their top-ups repeat again; Milo wrote nothing. Two
        // repeaters (call + retry each) would use up the cap if they went first.
        replies("Jake: Mining tonight.\nSara: Fishing is safer.", "I'll bring the torches.",
                "Mining tonight.", "Mining tonight.", "Fishing is safer.", "unused");
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                novel.submit(threeBotTurn(SoulGroupTypes.SceneKind.PLAYER, "and tomorrow?")).get(2, SECONDS));

        List<SoulTypes.Message> firstTopUp = provider.requests.get(2).messages();
        assertEquals(SoulGroupPromptAssembler.singleVoiceDirective(
                        List.of("Jake: Mining tonight.", "Sara: Fishing is safer."), "Milo", "Bradley"),
                firstTopUp.get(firstTopUp.size() - 2).content(), "Milo gets the first top-up");
        assertEquals(List.of("2:I'll bring the torches."), spoken(player.enqueued.get(1)));
        assertEquals(2 + SoulGroupConversationService.MAX_TOP_UP_CALLS, provider.requests.size());
    }

    @Test
    void withNoveltyOffARepeatedLineStillCountsAsSpoken() throws Exception {
        playFullFirstScene(service);
        replies("Jake: Bring torches.\nSara: Fishing is safer.", "Torches it is.");
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                service.submit(threeBotTurn(SoulGroupTypes.SceneKind.PLAYER, "and tomorrow?")).get(2, SECONDS));

        assertEquals(List.of("0:Bring torches.", "1:Fishing is safer.", "2:Torches it is."),
                spoken(player.enqueued.get(1)));
        assertEquals(3, provider.requests.size(), "only Milo gets a top-up");
    }

    @Test
    void ambientAndFullyAnsweredScenesMakeNoTopUpCall() throws Exception {
        replies("Jake: Quiet out here.");
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                service.submit(threeBotTurn(SoulGroupTypes.SceneKind.BANTER, "seed")).get(2, SECONDS));
        assertEquals(1, provider.requests.size());
        assertEquals(List.of("0:Quiet out here."), spoken(player.enqueued.get(0)));

        replies("Jake: Mining tonight.\nSara: Fishing is safer.");
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, service.submit(turn).get(2, SECONDS));
        assertEquals(2, provider.requests.size(), "every bot spoke: no top-up");
    }

    // === Fakes ===

    @Test
    void sceneWhosePromptAdmittedAPrivateMemoryIsFlaggedForTheOwner() throws Exception {
        SoulTypes.SoulMind mind = SoulMindOps.withPlayerMemories(SoulTypes.SoulMind.empty(), List.of(
                new SoulTypes.PlayerMemory(OWNER_ID, 3, "Bradley is scared of the dark", 9, -1, List.of(),
                        SoulTypes.MemoryVisibility.PRIVATE)));
        SoulSettings settings = new SoulSettings(true, true, "", "ollama", "test-model",
                URI.create("http://127.0.0.1:11434"), Duration.ofSeconds(60), 8);
        SoulGroupConversationService withMind = new SoulGroupConversationService(partyStore,
                new SoulGroupPromptAssembler(id -> Optional.of(mind)),
                scheduler, provider, new SoulGroupResponseValidator(), settings, player, status);
        SoulGroupTypes.GroupSceneTurn alone = new SoulGroupTypes.GroupSceneTurn(SoulGroupTypes.SceneKind.PLAYER,
                OWNER_ID, "Bradley", turn.roster(), "what should we do tonight", Instant.EPOCH,
                UUID.randomUUID(), false, java.util.Set.of(OWNER_ID));

        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, withMind.submit(alone).get(2, SECONDS));
        assertEquals(1, player.enqueued.size());
        assertEquals(OWNER_ID, player.enqueued.get(0).privateSeedOwner());
        assertTrue(player.enqueued.get(0).privatelySeeded());
    }

    @Test
    void privateSeedStaysPrivateWhenMindMemoryIsGoneBeforeAssembly() throws Exception {
        SoulGroupTypes.GroupSceneTurn seeded = new SoulGroupTypes.GroupSceneTurn(
                SoulGroupTypes.SceneKind.BANTER, OWNER_ID, "Bradley", turn.roster(),
                "Bradley once said: scared of the dark", Instant.EPOCH, UUID.randomUUID(),
                false, java.util.Set.of(OWNER_ID), OWNER_ID);

        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                service.submit(seeded).get(2, SECONDS));
        assertEquals(OWNER_ID, player.enqueued.get(0).privateSeedOwner());
    }

    @Test
    void conflictingPrivateOwnersRejectSceneBeforeGeneration() throws Exception {
        UUID other = UUID.randomUUID();
        SoulTypes.SoulMind mind = SoulMindOps.withPlayerMemories(SoulTypes.SoulMind.empty(), List.of(
                new SoulTypes.PlayerMemory(OWNER_ID, 3, "private fact", 9, -1, List.of(),
                        SoulTypes.MemoryVisibility.PRIVATE)));
        SoulSettings settings = new SoulSettings(true, true, "", "ollama", "test-model",
                URI.create("http://127.0.0.1:11434"), Duration.ofSeconds(60), 8);
        SoulGroupConversationService withMind = new SoulGroupConversationService(partyStore,
                new SoulGroupPromptAssembler(id -> Optional.of(mind)), scheduler, provider,
                new SoulGroupResponseValidator(), settings, player, status);
        SoulGroupTypes.GroupSceneTurn conflicting = new SoulGroupTypes.GroupSceneTurn(
                SoulGroupTypes.SceneKind.PLAYER, OWNER_ID, "Bradley", turn.roster(), "hello",
                Instant.EPOCH, UUID.randomUUID(), false, java.util.Set.of(OWNER_ID), other);

        assertEquals(SoulGroupConversationService.Submission.FAILED,
                withMind.submit(conflicting).get(2, SECONDS));
        assertTrue(player.enqueued.isEmpty());
    }

    private SoulGroupTypes.GroupSceneTurn privatelySeededTurn() {
        return new SoulGroupTypes.GroupSceneTurn(SoulGroupTypes.SceneKind.PLAYER, OWNER_ID, "Bradley",
                turn.roster(), "yeah, still scared", Instant.EPOCH, UUID.randomUUID(),
                false, java.util.Set.of(OWNER_ID), OWNER_ID);
    }

    @Test
    void privatelySeededProviderFailureMarksItsFailureSoTheHeardInherits() throws Exception {
        provider.clear();
        provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                false, "", SoulTypes.FailureCode.TIMEOUT, "test", "test-model", 5L, null, null, null)));
        SoulGroupTypes.GroupSceneTurn seeded = privatelySeededTurn();
        assertEquals(SoulGroupConversationService.Submission.FAILED, service.submit(seeded).get(2, SECONDS));

        List<SoulTypes.ConversationRecord> records = partyStore.recent(seeded.key(), 20, 12_000).get(2, SECONDS);
        assertEquals(List.of(SoulTypes.TurnKind.HEARD, SoulTypes.TurnKind.FAILURE),
                records.stream().map(SoulTypes.ConversationRecord::kind).toList());
        assertEquals(null, records.get(0).privateTo(), "the HEARD itself is written unmarked");
        assertEquals(OWNER_ID, records.get(1).privateTo());
        assertEquals(records.get(0).correlationId(), records.get(1).correlationId());
        assertEquals(OWNER_ID, SoulPrivacyPolicy.withInheritedPrivacy(records).get(0).privateTo());
    }

    @Test
    void sharedSceneFailureStaysUnmarked() throws Exception {
        provider.clear();
        provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                false, "", SoulTypes.FailureCode.TIMEOUT, "test", "test-model", 5L, null, null, null)));
        service.submit(turn).get(2, SECONDS);
        List<SoulTypes.ConversationRecord> records = partyRecords();
        assertEquals(SoulTypes.TurnKind.FAILURE, records.get(1).kind());
        assertEquals(null, records.get(1).privateTo());
    }

    @Test
    void privatelySeededSceneThatDeliveredNothingLeavesAMarkedRecord() throws Exception {
        SoulGroupTypes.GroupSceneTurn seeded = privatelySeededTurn();
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, service.submit(seeded).get(2, SECONDS));
        SoulTypes.TurnToken token = player.enqueued.get(0).token();

        service.sceneFinished(token, 0, 2); // privacy stop before line 1
        partyStore.state(OWNER_ID).get(2, SECONDS); // barrier: drain the writer queue

        List<SoulTypes.ConversationRecord> records = partyStore.recent(seeded.key(), 20, 12_000).get(2, SECONDS);
        assertEquals(List.of(SoulTypes.TurnKind.HEARD, SoulTypes.TurnKind.FAILURE),
                records.stream().map(SoulTypes.ConversationRecord::kind).toList());
        assertEquals(OWNER_ID, records.get(1).privateTo());
        assertEquals(OWNER_ID, SoulPrivacyPolicy.withInheritedPrivacy(records).get(0).privateTo());
    }

    @Test
    void sceneThatDeliveredLinesWritesNoExtraMarker() throws Exception {
        SoulGroupTypes.GroupSceneTurn seeded = privatelySeededTurn();
        service.submit(seeded).get(2, SECONDS);
        SoulTypes.TurnToken token = player.enqueued.get(0).token();
        service.commitLine(token, 0, "Jake: still scared of the dark?", OWNER_ID);
        service.sceneFinished(token, 1, 2);
        partyStore.state(OWNER_ID).get(2, SECONDS);

        assertEquals(List.of(SoulTypes.TurnKind.HEARD, SoulTypes.TurnKind.SPOKEN),
                partyStore.recent(seeded.key(), 20, 12_000).get(2, SECONDS)
                        .stream().map(SoulTypes.ConversationRecord::kind).toList());
    }

    private static final String SIDE_CHANNEL_SCENE =
            "Jake: Mining tonight.\nSara: Fishing is safer.\n##FRENS {\"stance\":{\"Sara\":{\"warmth\":1}}}";

    private SoulGroupConversationService structuredService(SoulGroupPromptAssembler prompts,
                                                           List<SoulSideChannelOps.SideEffects> applied) {
        SoulSettings settings = new SoulSettings(true, true, "", "ollama", "test-model",
                URI.create("http://127.0.0.1:11434"), Duration.ofSeconds(60), 8);
        provider.clear();
        provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                true, SIDE_CHANNEL_SCENE, null, "test", "test-model", 5L, null, null, null)));
        return new SoulGroupConversationService(partyStore, prompts, scheduler, provider,
                new SoulGroupResponseValidator(), settings, player, status,
                () -> false, () -> true, (sceneTurn, effects) -> applied.add(effects));
    }

    @Test
    void privatelySeededSceneAppliesNoSideChannelEffects() throws Exception {
        SoulTypes.SoulMind mind = SoulMindOps.withPlayerMemories(SoulTypes.SoulMind.empty(), List.of(
                new SoulTypes.PlayerMemory(OWNER_ID, 3, "Bradley is scared of the dark", 9, -1, List.of(),
                        SoulTypes.MemoryVisibility.PRIVATE)));
        List<SoulSideChannelOps.SideEffects> applied = new CopyOnWriteArrayList<>();
        SoulGroupConversationService withMind = structuredService(
                new SoulGroupPromptAssembler(id -> Optional.of(mind)), applied);
        SoulGroupTypes.GroupSceneTurn alone = new SoulGroupTypes.GroupSceneTurn(SoulGroupTypes.SceneKind.PLAYER,
                OWNER_ID, "Bradley", turn.roster(), "what should we do tonight", Instant.EPOCH,
                UUID.randomUUID(), false, java.util.Set.of(OWNER_ID));

        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, withMind.submit(alone).get(2, SECONDS));
        assertEquals(1, player.enqueued.size());
        assertEquals(OWNER_ID, player.enqueued.get(0).privateSeedOwner());
        assertEquals(2, player.enqueued.get(0).lines().size(), "the sentinel line is never spoken");
        assertTrue(applied.isEmpty(), "a privately seeded scene must not fold ##FRENS into shared minds");
    }

    @Test
    void sharedSceneStillAppliesSideChannelEffects() throws Exception {
        List<SoulSideChannelOps.SideEffects> applied = new CopyOnWriteArrayList<>();
        SoulGroupConversationService shared = structuredService(new SoulGroupPromptAssembler(), applied);

        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, shared.submit(turn).get(2, SECONDS));
        assertEquals(null, player.enqueued.get(0).privateSeedOwner());
        assertEquals(1, applied.size(), "control: the same payload applies when the scene is not private");
        assertEquals(1, applied.get(0).stanceDeltas().size());
        assertEquals("Sara", applied.get(0).stanceDeltas().get(0).peerName());
    }

    private SoulGroupConversationService lifecycleService(SoulGroupPromptAssembler prompts,
                                                         SoulGroupConversationService.SideChannelSink sink) {
        SoulSettings settings = new SoulSettings(true, true, "", "ollama", "test-model",
                URI.create("http://127.0.0.1:11434"), Duration.ofSeconds(60), 8);
        return new SoulGroupConversationService(partyStore, prompts, scheduler, provider,
                new SoulGroupResponseValidator(), settings, player, status, () -> false, () -> true, sink);
    }

    private static SoulTypes.ProviderResult sceneSuccess() {
        return new SoulTypes.ProviderResult(true, SIDE_CHANNEL_SCENE, null, "test", "test-model",
                5L, null, null, null);
    }

    @Test
    void deathBeforeHeardTokenPreventsProviderDispatch() throws Exception {
        CompletableFuture<Void> release = new CompletableFuture<>();
        storeExecutor.submit(() -> { release.join(); });
        CompletableFuture<SoulGroupConversationService.Submission> submitted = service.submit(turn);
        try {
            service.cancelForBot(JAKE_ID);
            assertEquals(SoulGroupConversationService.Submission.FAILED, submitted.get(2, SECONDS));
        } finally {
            release.complete(null);
        }
        storeExecutor.submit(() -> { }).get(2, SECONDS);
        assertTrue(provider.requests.isEmpty());
        assertTrue(player.enqueued.isEmpty());
    }

    @Test
    void deathDuringPromptAssemblyDoesNotRegisterAProviderCall() throws Exception {
        service = lifecycleService(new SoulGroupPromptAssembler(id -> {
            service.cancelForBot(JAKE_ID);
            return Optional.empty();
        }), (scene, effects) -> { });
        assertEquals(SoulGroupConversationService.Submission.FAILED, service.submit(turn).get(2, SECONDS));
        storeExecutor.submit(() -> { }).get(2, SECONDS);
        assertTrue(provider.requests.isEmpty());
        assertTrue(player.enqueued.isEmpty());
    }

    @Test
    void ignoredProviderCancellationCannotEnqueueOrApplyEffectsAndRespawnCanStartFresh() throws Exception {
        List<SoulSideChannelOps.SideEffects> applied = new CopyOnWriteArrayList<>();
        service = lifecycleService(new SoulGroupPromptAssembler(), (scene, effects) -> applied.add(effects));
        provider.clear();
        provider.ignoreCancellation = true;
        CompletableFuture<SoulTypes.ProviderResult> late = new CompletableFuture<>();
        provider.enqueue(late);
        provider.enqueue(CompletableFuture.completedFuture(sceneSuccess()));
        CompletableFuture<SoulGroupConversationService.Submission> submitted = service.submit(turn);
        assertTrue(provider.started.await(2, SECONDS));
        service.cancelForBot(JAKE_ID);
        scheduler.cancelForBot(JAKE_ID);
        assertEquals(SoulGroupConversationService.Submission.FAILED, submitted.get(2, SECONDS));
        late.complete(sceneSuccess());
        assertTrue(player.enqueued.isEmpty());
        assertTrue(applied.isEmpty());
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED,
                service.submit(sceneTurn("we returned")).get(2, SECONDS));
        assertEquals(1, player.enqueued.size());
        assertEquals(1, applied.size());
    }

    @Test
    void unrelatedBotDeathDoesNotRevokeTheRoster() throws Exception {
        provider.clear();
        CompletableFuture<SoulTypes.ProviderResult> reply = new CompletableFuture<>();
        provider.enqueue(reply);
        CompletableFuture<SoulGroupConversationService.Submission> submitted = service.submit(turn);
        assertTrue(provider.started.await(2, SECONDS));
        service.cancelForBot(UUID.randomUUID());
        reply.complete(sceneSuccess());
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, submitted.get(2, SECONDS));
    }

    @Test
    void queuedServerSideEffectsRemainRevocableAfterPlaybackCleanup() throws Exception {
        List<Runnable> serverTasks = new CopyOnWriteArrayList<>();
        List<SoulSideChannelOps.SideEffects> applied = new CopyOnWriteArrayList<>();
        service = lifecycleService(new SoulGroupPromptAssembler(), new SoulGroupConversationService.SideChannelSink() {
            @Override public void apply(SoulGroupTypes.GroupSceneTurn scene, SoulSideChannelOps.SideEffects effects) {
                throw new AssertionError("production must preserve the validity gate across the hop");
            }
            @Override public void applyIfCurrent(SoulGroupTypes.GroupSceneTurn scene,
                                                SoulSideChannelOps.SideEffects effects,
                                                java.util.function.BooleanSupplier current) {
                serverTasks.add(() -> {
                    if (current.getAsBoolean()) applied.add(effects);
                });
            }
        });
        provider.clear();
        provider.enqueue(CompletableFuture.completedFuture(sceneSuccess()));
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, service.submit(turn).get(2, SECONDS));
        assertEquals(1, serverTasks.size());
        GroupScenePlayback.PlayableScene scene = player.enqueued.get(0);
        service.sceneFinished(scene.token(), 0, scene.lines().size());
        service.cancelForBot(JAKE_ID);
        serverTasks.forEach(Runnable::run);
        assertTrue(applied.isEmpty());
    }

    @Test
    void closingReplacedPipelineRejectsLateProviderResult() throws Exception {
        provider.clear();
        provider.ignoreCancellation = true;
        CompletableFuture<SoulTypes.ProviderResult> late = new CompletableFuture<>();
        provider.enqueue(late);
        CompletableFuture<SoulGroupConversationService.Submission> submitted = service.submit(turn);
        assertTrue(provider.started.await(2, SECONDS));
        service.close();
        late.complete(sceneSuccess());
        assertEquals(SoulGroupConversationService.Submission.FAILED, submitted.get(2, SECONDS));
        assertTrue(player.enqueued.isEmpty());
        assertEquals(SoulGroupConversationService.Submission.FAILED,
                service.submit(sceneTurn("old pipeline")).get(2, SECONDS));
    }

    @Test
    void absentSideChannelSchedulesPostSceneClerkOnlyAfterPlaybackFinishes() throws Exception {
        List<SoulSideChannelOps.SideEffects> applied = new CopyOnWriteArrayList<>();
        List<List<String>> clerkDeliveries = new CopyOnWriteArrayList<>();
        SoulSettings settings = new SoulSettings(true, true, "", "ollama", "test-model",
                URI.create("http://127.0.0.1:11434"), Duration.ofSeconds(60), 8);
        SoulGroupConversationService svc = new SoulGroupConversationService(
                partyStore, new SoulGroupPromptAssembler(), scheduler, provider,
                new SoulGroupResponseValidator(), settings, player, status,
                () -> false, () -> true, (sceneTurn, fx) -> applied.add(fx),
                (sceneTurn, lines, current) -> clerkDeliveries.add(lines));

        provider.clear();
        provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                true, "Jake: Mining tonight.\nSara: Fishing is safer.", null,
                "test", "test-model", 5L, null, null, null)));

        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, svc.submit(turn).get(2, SECONDS));
        assertTrue(applied.isEmpty(), "absent inline tail applies nothing during handOff");
        assertTrue(clerkDeliveries.isEmpty(), "clerk must not fire before playback finishes (zero latency on spoken lines)");

        GroupScenePlayback.PlayableScene scene = player.enqueued.get(0);
        svc.commitLine(scene.token(), 0, "Jake: Mining tonight.", null);
        svc.commitLine(scene.token(), 1, "Sara: Fishing is safer.", null);
        assertTrue(clerkDeliveries.isEmpty(), "clerk waits for sceneFinished, not commitLine");

        svc.sceneFinished(scene.token(), 2, 2);
        partyStore.state(OWNER_ID).get(2, SECONDS);
        assertEquals(1, clerkDeliveries.size(), "clerk fires once on sceneFinished for absent outcome");
        assertEquals(List.of("Jake: Mining tonight.", "Sara: Fishing is safer."), clerkDeliveries.get(0));
    }

    @Test
    void appliedPrivateDisabledUnparsedAndZeroDeliverySkipClerkFallback() throws Exception {
        SoulSettings settings = new SoulSettings(true, true, "", "ollama", "test-model",
                URI.create("http://127.0.0.1:11434"), Duration.ofSeconds(60), 8);
        List<List<String>> clerkDeliveries = new CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicBoolean structured = new java.util.concurrent.atomic.AtomicBoolean(true);

        // 1. Inline ##FRENS applied -> skip clerk.
        SoulGroupConversationService appliedSvc = new SoulGroupConversationService(
                partyStore, new SoulGroupPromptAssembler(), scheduler, provider,
                new SoulGroupResponseValidator(), settings, player, status,
                () -> false, structured::get, (t, fx) -> { },
                (t, lines, cur) -> clerkDeliveries.add(lines));
        provider.clear();
        provider.enqueue(CompletableFuture.completedFuture(sceneSuccess()));
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, appliedSvc.submit(turn).get(2, SECONDS));
        GroupScenePlayback.PlayableScene s1 = player.enqueued.remove(0);
        appliedSvc.commitLine(s1.token(), 0, "Jake: Mining tonight.", null);
        appliedSvc.sceneFinished(s1.token(), 1, 2);
        assertTrue(clerkDeliveries.isEmpty(), "inline applied tail must skip clerk");

        // 2. Privately seeded scene with absent tail -> skip clerk.
        SoulTypes.SoulMind privateMind = SoulMindOps.withPlayerMemories(SoulTypes.SoulMind.empty(), List.of(
                new SoulTypes.PlayerMemory(OWNER_ID, 3, "Bradley is scared of the dark", 9, -1, List.of(),
                        SoulTypes.MemoryVisibility.PRIVATE)));
        SoulGroupConversationService privateSvc = new SoulGroupConversationService(
                partyStore, new SoulGroupPromptAssembler(id -> Optional.of(privateMind)), scheduler, provider,
                new SoulGroupResponseValidator(), settings, player, status,
                () -> false, () -> true, (t, fx) -> { },
                (t, lines, cur) -> clerkDeliveries.add(lines));
        SoulGroupTypes.GroupSceneTurn alone = new SoulGroupTypes.GroupSceneTurn(SoulGroupTypes.SceneKind.PLAYER,
                OWNER_ID, "Bradley", turn.roster(), "what should we do tonight", Instant.EPOCH,
                UUID.randomUUID(), false, java.util.Set.of(OWNER_ID));
        provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                true, "Jake: Stick to torches.\nSara: Good plan.", null, "test", "test-model", 5L, null, null, null)));
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, privateSvc.submit(alone).get(2, SECONDS));
        GroupScenePlayback.PlayableScene s2 = player.enqueued.remove(0);
        privateSvc.commitLine(s2.token(), 0, "Jake: Stick to torches.", OWNER_ID);
        privateSvc.sceneFinished(s2.token(), 1, 2);
        assertTrue(clerkDeliveries.isEmpty(), "privately seeded scene must skip clerk");

        // 3. Structured toggle disabled -> skip clerk.
        structured.set(false);
        provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                true, "Jake: Hi.\nSara: Hey.", null, "test", "test-model", 5L, null, null, null)));
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, appliedSvc.submit(sceneTurn("hi")).get(2, SECONDS));
        GroupScenePlayback.PlayableScene s3 = player.enqueued.remove(0);
        appliedSvc.commitLine(s3.token(), 0, "Jake: Hi.", null);
        appliedSvc.sceneFinished(s3.token(), 1, 2);
        assertTrue(clerkDeliveries.isEmpty(), "disabled toggle must skip clerk");

        // 4. Inline malformed ##FRENS tail (unparsed) -> scene still succeeds (#55), skip clerk.
        structured.set(true);
        provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                true, "Jake: Cave run.\nSara: Bring food.\n##FRENS {not json", null,
                "test", "test-model", 5L, null, null, null)));
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, appliedSvc.submit(sceneTurn("cave")).get(2, SECONDS));
        GroupScenePlayback.PlayableScene s4 = player.enqueued.remove(0);
        assertEquals(2, s4.lines().size(), "malformed ##FRENS tail must never cost a scene line");
        appliedSvc.commitLine(s4.token(), 0, "Jake: Cave run.", null);
        appliedSvc.sceneFinished(s4.token(), 1, 2);
        assertTrue(clerkDeliveries.isEmpty(), "unparsed inline tail must not trigger clerk");

        // 5. Absent tail but 0 delivered lines -> skip clerk.
        provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                true, "Jake: Quiet.\nSara: Agreed.", null, "test", "test-model", 5L, null, null, null)));
        assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, appliedSvc.submit(sceneTurn("quiet")).get(2, SECONDS));
        GroupScenePlayback.PlayableScene s5 = player.enqueued.remove(0);
        appliedSvc.sceneFinished(s5.token(), 0, 2);
        partyStore.state(OWNER_ID).get(2, SECONDS);
        assertTrue(clerkDeliveries.isEmpty(), "zero-delivery scene must skip clerk");
    }

    @Test
    void absentSideChannelWiredWithRealClerkAppliesValidAndToleratesMalformedResponses() throws Exception {
        SoulSettings settings = new SoulSettings(true, true, "", "ollama", "test-model",
                URI.create("http://127.0.0.1:11434"), Duration.ofSeconds(60), 8);
        List<SoulSideChannelOps.SideEffects> applied = new CopyOnWriteArrayList<>();
        java.util.concurrent.CountDownLatch appliedLatch = new java.util.concurrent.CountDownLatch(1);
        SoulSideChannelClerkService clerk = new SoulSideChannelClerkService(
                scheduler, provider, "test-model", Duration.ofSeconds(30), () -> true,
                (sceneTurn, fx) -> {
                    applied.add(fx);
                    appliedLatch.countDown();
                });
        try {
            SoulGroupConversationService svc = new SoulGroupConversationService(
                    partyStore, new SoulGroupPromptAssembler(), scheduler, provider,
                    new SoulGroupResponseValidator(), settings, player, status,
                    () -> false, () -> true, (sceneTurn, fx) -> applied.add(fx), clerk::schedule);

            // Scene 1: absent inline tail -> clerk returns malformed text (#55) -> scene still delivered intact.
            provider.clear();
            provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                    true, "Jake: Let's mine.\nSara: Sounds good.", null, "test", "test-model", 5L, null, null, null)));
            provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                    true, "not valid json at all", null, "test", "test-model", 5L, null, null, null)));

            assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, svc.submit(sceneTurn("mine?")).get(2, SECONDS));
            GroupScenePlayback.PlayableScene s1 = player.enqueued.remove(0);
            assertEquals(2, s1.lines().size());
            svc.commitLine(s1.token(), 0, "Jake: Let's mine.", null);
            svc.commitLine(s1.token(), 1, "Sara: Sounds good.", null);
            svc.sceneFinished(s1.token(), 2, 2);

            // Scene 2: absent inline tail -> clerk returns valid JSON with over-cap confidence and owner stance (#54/#56/#57).
            provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                    true, "Jake: Bradley hates lava.\nSara: Good to remember.", null,
                    "test", "test-model", 5L, null, null, null)));
            provider.enqueue(CompletableFuture.completedFuture(new SoulTypes.ProviderResult(
                    true, "{\"stance\":{\"Sara\":{\"curiosity\":1},\"Bradley\":{\"warmth\":1}},"
                            + "\"facts\":[[\"Bradley\",\"DISLIKES\",\"lava\",0.95]]}",
                    null, "test", "test-model", 5L, null, null, null)));

            assertEquals(SoulGroupConversationService.Submission.SCENE_STARTED, svc.submit(sceneTurn("I hate lava")).get(2, SECONDS));
            GroupScenePlayback.PlayableScene s2 = player.enqueued.remove(0);
            svc.commitLine(s2.token(), 0, "Jake: Bradley hates lava.", null);
            svc.commitLine(s2.token(), 1, "Sara: Good to remember.", null);
            svc.sceneFinished(s2.token(), 2, 2);
            partyStore.state(OWNER_ID).get(2, SECONDS);

            assertTrue(appliedLatch.await(3, SECONDS), "post-scene clerk should apply valid effects asynchronously");
            assertEquals(1, applied.size());
            assertEquals(1, applied.get(0).facts().size());
            assertEquals(0.6d, applied.get(0).facts().get(0).confidence(), 1e-9);
            assertEquals(1, applied.get(0).stanceDeltas().size());
            assertEquals("Sara", applied.get(0).stanceDeltas().get(0).peerName());
            assertEquals(1, applied.get(0).droppedStance(), "owner Bradley dropped from stance targets");
        } finally {
            clerk.close();
        }
    }

    private static final class FakeScenePlayer implements SoulGroupConversationService.ScenePlayer {
        final List<GroupScenePlayback.PlayableScene> enqueued = new CopyOnWriteArrayList<>();
        volatile boolean active;
        volatile boolean reject;

        @Override public boolean enqueue(GroupScenePlayback.PlayableScene scene) {
            if (reject) {
                return false;
            }
            enqueued.add(scene);
            return true;
        }

        @Override public boolean hasActiveScene(UUID ownerId) {
            return active;
        }
    }

    private static final class FakeStatus implements SoulGroupConversationService.StatusSink {
        final List<String> messages = new CopyOnWriteArrayList<>();

        @Override public void deliverStatus(UUID playerId, String text) {
            messages.add(text);
        }
    }

    private static final class FakeProvider implements SoulModelProvider {
        private final Deque<CompletableFuture<SoulTypes.ProviderResult>> results = new ArrayDeque<>();
        private final List<SoulTypes.ProviderRequest> requests = new CopyOnWriteArrayList<>();
        final java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        boolean ignoreCancellation;

        void enqueue(CompletableFuture<SoulTypes.ProviderResult> result) {
            results.addLast(result);
        }

        void clear() {
            results.clear();
        }

        @Override public String id() { return "test"; }

        @Override
        public Call generate(SoulTypes.ProviderRequest request) {
            requests.add(request);
            CompletableFuture<SoulTypes.ProviderResult> result = results.removeFirst();
            started.countDown();
            return new Call(result, () -> {
                if (!ignoreCancellation) result.cancel(false);
            });
        }

        @Override public CompletableFuture<Boolean> health() {
            return CompletableFuture.completedFuture(true);
        }

        @Override public void close() { }
    }
}
