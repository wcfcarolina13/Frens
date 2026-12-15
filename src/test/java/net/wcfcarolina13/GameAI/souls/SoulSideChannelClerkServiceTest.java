package net.wcfcarolina13.GameAI.souls;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Locks in the #54 post-scene side-channel clerk fallback service (item 192 ruling):
 * prompt assembly, JSON payload extraction, malformed/failed tolerance (#55), INFERRED <= 0.6
 * facts (#56), peers-only & once-per-day stance deltas (#57), bounded concurrency/queueing,
 * live toggle/privacy/cancellation gates, and clean executor shutdown with no leaked threads.
 */
class SoulSideChannelClerkServiceTest {

    private static final UUID OWNER_ID = UUID.nameUUIDFromBytes("clerk-owner".getBytes());
    private static final UUID JAKE_ID = UUID.nameUUIDFromBytes("clerk-jake".getBytes());
    private static final UUID BOB_ID = UUID.nameUUIDFromBytes("clerk-bob".getBytes());

    private final List<AutoCloseable> closeables = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (AutoCloseable closeable : closeables) {
            closeable.close();
        }
        closeables.clear();
    }

    private static SoulGroupTypes.GroupSceneTurn partyTurn(String message, UUID privateOwner) {
        return partyTurn(SoulGroupTypes.SceneKind.PLAYER, message, privateOwner,
                List.of(participant(JAKE_ID, "Jake"), participant(BOB_ID, "Bob")));
    }

    private static SoulGroupTypes.GroupSceneTurn partyTurn(SoulGroupTypes.SceneKind kind, String message,
                                                           UUID privateOwner,
                                                           List<SoulGroupTypes.SceneParticipant> roster) {
        return new SoulGroupTypes.GroupSceneTurn(kind, OWNER_ID, "Roti", roster, message,
                Instant.EPOCH, UUID.randomUUID(), false, Set.of(OWNER_ID), privateOwner, null);
    }

    private static SoulGroupTypes.SceneParticipant participant(UUID id, String name) {
        SoulTypes.BotSnapshot bot = new SoulTypes.BotSnapshot(id, name, "overworld", "plains",
                0, 64, 0, true, "day", "clear", 20f, 20f, 18, 4, "", 4, 36,
                List.of(), "content", "FOLLOW", "", "", "", "Roti", true, 0, true, Optional.empty());
        SoulTypes.GroundingSnapshot grounding = new SoulTypes.GroundingSnapshot(
                SoulTypes.Reachability.LOCAL, bot, Optional.empty(), Instant.EPOCH);
        return new SoulGroupTypes.SceneParticipant(id, "frens:jake", name, grounding);
    }

    private <T extends AutoCloseable> T track(T closeable) {
        closeables.add(closeable);
        return closeable;
    }

    @Test
    void buildRequestIncludesRosterSubjectsTriggerAndTranscript() {
        SoulGroupTypes.GroupSceneTurn turn = partyTurn("I hate the Nether", null);
        SoulTypes.ProviderRequest req = SoulSideChannelClerkService.buildRequest(
                turn.routingId(), "llama3.1:8b", turn,
                List.of("Jake: Good to know, we can stay overworld.", "Bob: I will pack extra torches."),
                Duration.ofSeconds(30));

        assertEquals(2, req.messages().size());
        assertEquals(SoulTypes.Role.SYSTEM, req.messages().get(0).role());
        assertEquals(SoulTypes.Role.USER, req.messages().get(1).role());
        assertEquals(SoulSideChannelClerkService.MAX_OUTPUT_TOKENS, req.maxOutputTokens());
        String user = req.messages().get(1).content();
        assertTrue(user.contains("Roster (legal stance targets): Jake, Bob"), user);
        assertTrue(user.contains("Allowed subjects: Jake, Bob, Roti, the world"), user);
        assertTrue(user.contains("Trigger: Roti: I hate the Nether"), user);
        assertTrue(user.contains("Jake: Good to know"), user);
        assertTrue(user.contains("Bob: I will pack extra torches."), user);

        SoulGroupTypes.GroupSceneTurn soloBanter = partyTurn(SoulGroupTypes.SceneKind.BANTER,
                "quiet afternoon", null, List.of(participant(JAKE_ID, "Jake")));
        String soloUser = SoulSideChannelClerkService.buildRequest(
                soloBanter.routingId(), "llama3.1:8b", soloBanter,
                List.of("Jake: Nice breeze today."), Duration.ofSeconds(30))
                .messages().get(1).content();
        assertTrue(soloUser.contains("Roster (legal stance targets): none (single companion)"), soloUser);
        assertTrue(soloUser.contains("Scene cue: quiet afternoon"), soloUser);
    }

    @Test
    void extractJsonPayloadHandlesPlainFencedSentinelWrappedAndMalformed() {
        assertEquals(Optional.empty(), SoulSideChannelClerkService.extractJsonPayload(null));
        assertEquals(Optional.empty(), SoulSideChannelClerkService.extractJsonPayload("   \n "));
        assertEquals(Optional.of("{\"facts\":[]}"),
                SoulSideChannelClerkService.extractJsonPayload("{\"facts\":[]}"));
        assertEquals(Optional.of("{\"facts\":[]}"),
                SoulSideChannelClerkService.extractJsonPayload("```json\n{\"facts\":[]}\n```"));
        assertEquals(Optional.of("{\"stance\":{\"Bob\":{\"warmth\":1}}}"),
                SoulSideChannelClerkService.extractJsonPayload("##FRENS {\"stance\":{\"Bob\":{\"warmth\":1}}}"));
        assertEquals(Optional.of("{\"facts\":[[\"Roti\",\"DISLIKES\",\"the {Nether}\",0.6]]}"),
                SoulSideChannelClerkService.extractJsonPayload(
                        "Here is the extraction:\n{\"facts\":[[\"Roti\",\"DISLIKES\",\"the {Nether}\",0.6]]}\nThanks."));
        assertEquals(Optional.of("Nothing changed in this scene."),
                SoulSideChannelClerkService.extractJsonPayload("Nothing changed in this scene."));
    }

    @Test
    void validClerkResponseAppliesInferredFactsClampedAndPeersOnlyOncePerDayStance() throws Exception {
        FakeProvider provider = new FakeProvider();
        SoulGenerationScheduler scheduler = track(new SoulGenerationScheduler(1, 8));
        List<SoulSideChannelOps.SideEffects> applied = new CopyOnWriteArrayList<>();
        SoulSideChannelClerkService clerk = track(new SoulSideChannelClerkService(
                scheduler, provider, "llama3.1:8b", Duration.ofSeconds(30),
                () -> true, (t, fx) -> applied.add(fx)));

        String clerkJson = "```json\n{"
                + "\"stance\":{\"Bob\":{\"curiosity\":1},\"Roti\":{\"warmth\":1},\"Ghost\":{\"friction\":1}},"
                + "\"facts\":[[\"Roti\",\"DISLIKES\",\"the Nether\",0.95],[\"Jake\",\"LIKES\",\"mining\",0.4]]"
                + "}\n```";
        provider.enqueue(CompletableFuture.completedFuture(success(clerkJson)));

        SoulGroupTypes.GroupSceneTurn turn = partyTurn("I hate the Nether", null);
        String outcome = clerk.submit(turn, List.of("Jake: Fair enough.", "Bob: Good to know."), () -> true)
                .get(3, SECONDS);

        assertEquals("applied", outcome);
        assertEquals(1, applied.size());
        SoulSideChannelOps.SideEffects fx = applied.get(0);
        // #56: model facts clamp to <= 0.6 and normalize as INFERRED.
        assertEquals(2, fx.facts().size());
        assertEquals(0.6d, fx.facts().get(0).confidence(), 1e-9);
        assertEquals(0.4d, fx.facts().get(1).confidence(), 1e-9);
        Set<String> subjects = new LinkedHashSet<>(List.of("Jake", "Bob", "Roti"));
        SoulTypes.RelationFact norm = SoulRelationOps.normalise(
                fx.facts().get(0).subject(), fx.facts().get(0).relation(), fx.facts().get(0).object(),
                fx.facts().get(0).confidence(), SoulTypes.RelationSource.INFERRED, 5,
                SoulSideChannelOps.FACT_SALIENCE, subjects).orElseThrow();
        assertEquals(SoulTypes.RelationSource.INFERRED, norm.source());
        assertTrue(norm.confidence() <= 0.6d);

        // #57: owner ("Roti") and off-roster ("Ghost") dropped; only peer "Bob" survives;
        // playerStance never changes and once-per-day guard blocks a second delta the same day.
        assertEquals(1, fx.stanceDeltas().size());
        assertEquals(2, fx.droppedStance());
        assertEquals("Bob", fx.stanceDeltas().get(0).peerName());
        assertEquals(SoulSideChannelOps.Axis.CURIOSITY, fx.stanceDeltas().get(0).axis());

        SoulTypes.SoulMind base = SoulTypes.SoulMind.empty();
        SoulTypes.SoulMind afterFirst = SoulMindOps.bumpPeerStance(base, BOB_ID,
                fx.stanceDeltas().get(0).axis(), fx.stanceDeltas().get(0).delta(), 5);
        assertEquals(base.playerStance(), afterFirst.playerStance(), "playerStance must never move");
        assertEquals(SoulTypes.Stance.BASELINE.curiosity() + 1,
                afterFirst.peerStances().get(BOB_ID).stance().curiosity());
        SoulTypes.SoulMind afterSecondSameDay = SoulMindOps.bumpPeerStance(afterFirst, BOB_ID,
                SoulSideChannelOps.Axis.CURIOSITY, 1, 5);
        assertSame(afterFirst, afterSecondSameDay, "once-per-day guard blocks second delta on day 5");
        SoulTypes.SoulMind nextDay = SoulMindOps.bumpPeerStance(afterFirst, BOB_ID,
                SoulSideChannelOps.Axis.CURIOSITY, 1, 6);
        assertEquals(SoulTypes.Stance.BASELINE.curiosity() + 2,
                nextDay.peerStances().get(BOB_ID).stance().curiosity());
    }

    @Test
    void malformedResponseAndProviderFailureNeverThrowOrApply() throws Exception {
        FakeProvider provider = new FakeProvider();
        SoulGenerationScheduler scheduler = track(new SoulGenerationScheduler(1, 8));
        List<SoulSideChannelOps.SideEffects> applied = new CopyOnWriteArrayList<>();
        SoulSideChannelClerkService clerk = track(new SoulSideChannelClerkService(
                scheduler, provider, "llama3.1:8b", Duration.ofSeconds(30),
                () -> true, (t, fx) -> applied.add(fx)));

        provider.enqueue(CompletableFuture.completedFuture(success("{\"stance\": {broken")));
        provider.enqueue(CompletableFuture.completedFuture(success("Sorry, I cannot output JSON.")));
        provider.enqueue(CompletableFuture.completedFuture(success("{\"stance\":{},\"facts\":[]}")));
        provider.enqueue(CompletableFuture.completedFuture(success("{\"stance\":{\"Roti\":{\"warmth\":1}}}")));
        provider.enqueue(CompletableFuture.completedFuture(failure(SoulTypes.FailureCode.TIMEOUT)));

        List<String> lines = List.of("Jake: Hi.", "Bob: Hey.");
        assertEquals("unparsed", clerk.submit(partyTurn("a", null), lines, () -> true).get(3, SECONDS));
        assertEquals("unparsed", clerk.submit(partyTurn("b", null), lines, () -> true).get(3, SECONDS));
        assertEquals("empty", clerk.submit(partyTurn("c", null), lines, () -> true).get(3, SECONDS));
        assertEquals("rejected", clerk.submit(partyTurn("d", null), lines, () -> true).get(3, SECONDS));
        assertEquals("provider-failed:TIMEOUT", clerk.submit(partyTurn("e", null), lines, () -> true).get(3, SECONDS));
        assertTrue(applied.isEmpty(), "malformed, empty, owner-only, and failed clerk responses must apply nothing");
    }

    @Test
    void boundedConcurrencyAndQueueDropExcessWithoutFillingMainScheduler() throws Exception {
        FakeProvider provider = new FakeProvider();
        SoulGenerationScheduler scheduler = track(new SoulGenerationScheduler(1, 4));
        List<SoulSideChannelOps.SideEffects> applied = new CopyOnWriteArrayList<>();
        // maxQueued = 1 -> at most 1 active + 1 queued; 3rd concurrent scene drops as overloaded.
        ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-clerk-bounded");
            t.setDaemon(true);
            return t;
        });
        SoulSideChannelClerkService clerk = track(new SoulSideChannelClerkService(
                scheduler, provider, "llama3.1:8b", Duration.ofSeconds(30),
                () -> true, (t, fx) -> applied.add(fx), 1, exec));

        CompletableFuture<SoulTypes.ProviderResult> firstCall = new CompletableFuture<>();
        CompletableFuture<SoulTypes.ProviderResult> secondCall = new CompletableFuture<>();
        provider.enqueue(firstCall);
        provider.enqueue(secondCall);

        List<String> lines = List.of("Jake: Ready.", "Bob: Ready.");
        CompletableFuture<String> job1 = clerk.submit(partyTurn("scene 1", null), lines, () -> true);
        assertTrue(provider.awaitCalls(1, 3, SECONDS));
        CompletableFuture<String> job2 = clerk.submit(partyTurn("scene 2", null), lines, () -> true);
        CompletableFuture<String> job3 = clerk.submit(partyTurn("scene 3", null), lines, () -> true);

        assertEquals("overloaded", job3.get(2, SECONDS), "3rd job exceeds maxQueued=1 and drops immediately");
        assertEquals(1, provider.requests.size(), "only 1 clerk call is ever in flight at a time");
        assertEquals(0, scheduler.queueDepth(),
                "waiting clerk job stays in clerk's own bounded queue, keeping main scheduler queue open for live chat");

        firstCall.complete(success("{\"facts\":[[\"Jake\",\"LIKES\",\"wood\",0.5]]}"));
        assertEquals("applied", job1.get(3, SECONDS));
        assertTrue(provider.awaitCalls(2, 3, SECONDS));
        secondCall.complete(success("{\"facts\":[[\"Bob\",\"LIKES\",\"stone\",0.5]]}"));
        assertEquals("applied", job2.get(3, SECONDS));
        assertEquals(2, applied.size());
    }

    @Test
    void privateDisabledAndCancelledScenesSkipProviderAndRevokeServerHop() throws Exception {
        FakeProvider provider = new FakeProvider();
        SoulGenerationScheduler scheduler = track(new SoulGenerationScheduler(1, 8));
        AtomicBoolean structured = new AtomicBoolean(true);
        List<Runnable> deferredServerHops = new CopyOnWriteArrayList<>();
        List<SoulSideChannelOps.SideEffects> applied = new CopyOnWriteArrayList<>();
        SoulGroupConversationService.SideChannelSink deferredSink =
                new SoulGroupConversationService.SideChannelSink() {
                    @Override public void apply(SoulGroupTypes.GroupSceneTurn turn,
                                                SoulSideChannelOps.SideEffects effects) {
                        applied.add(effects);
                    }
                    @Override public void applyIfCurrent(SoulGroupTypes.GroupSceneTurn turn,
                                                         SoulSideChannelOps.SideEffects effects,
                                                         java.util.function.BooleanSupplier current) {
                        deferredServerHops.add(() -> {
                            if (current.getAsBoolean()) {
                                applied.add(effects);
                            }
                        });
                    }
                };
        SoulSideChannelClerkService clerk = track(new SoulSideChannelClerkService(
                scheduler, provider, "llama3.1:8b", Duration.ofSeconds(30),
                structured::get, deferredSink));

        List<String> lines = List.of("Jake: Hi.", "Bob: Hey.");
        assertEquals("private", clerk.submit(partyTurn("secret", OWNER_ID), lines, () -> true).get(2, SECONDS));
        structured.set(false);
        assertEquals("disabled", clerk.submit(partyTurn("off", null), lines, () -> true).get(2, SECONDS));
        structured.set(true);
        assertEquals("cancelled", clerk.submit(partyTurn("dead", null), lines, () -> false).get(2, SECONDS));
        assertEquals("skipped-empty", clerk.submit(partyTurn("empty", null), List.of(), () -> true).get(2, SECONDS));
        assertTrue(provider.requests.isEmpty(), "skipped gates must never call provider");

        // Now verify cancelForPlayer revokes even a queued server-thread apply hop.
        provider.enqueue(CompletableFuture.completedFuture(
                success("{\"facts\":[[\"Jake\",\"LIKES\",\"iron\",0.5]]}")));
        assertEquals("applied", clerk.submit(partyTurn("live", null), lines, () -> true).get(3, SECONDS));
        assertEquals(1, deferredServerHops.size());
        clerk.cancelForPlayer(OWNER_ID);
        deferredServerHops.forEach(Runnable::run);
        assertTrue(applied.isEmpty(), "cancelForPlayer must revoke queued server-thread side-channel apply");

        // Also verify cancelForBot and cancelForPlayer cancel the underlying provider call itself,
        // freeing the scheduler slot immediately rather than stranding an in-flight Ollama request.
        CompletableFuture<SoulTypes.ProviderResult> inFlightForBot = new CompletableFuture<>();
        provider.enqueue(inFlightForBot);
        CompletableFuture<String> botJob = clerk.submit(partyTurn("bot cancel", null), lines, () -> true);
        assertTrue(provider.awaitCalls(2, 3, SECONDS));
        assertEquals(1, clerk.cancelForBot(JAKE_ID));
        assertTrue(inFlightForBot.isCancelled(), "cancelForBot must cancel the active provider Call");
        assertEquals("cancelled", botJob.get(3, SECONDS));
        assertEquals(0, scheduler.inFlightCount(), "cancelled active call must free the scheduler slot");

        CompletableFuture<SoulTypes.ProviderResult> inFlightForPlayer = new CompletableFuture<>();
        provider.enqueue(inFlightForPlayer);
        CompletableFuture<String> playerJob = clerk.submit(partyTurn("player cancel", null), lines, () -> true);
        assertTrue(provider.awaitCalls(3, 3, SECONDS));
        assertEquals(1, clerk.cancelForPlayer(OWNER_ID));
        assertTrue(inFlightForPlayer.isCancelled(), "cancelForPlayer must cancel the active provider Call");
        assertEquals("cancelled", playerJob.get(3, SECONDS));
        assertEquals(0, scheduler.inFlightCount(), "cancelled player clerk call must free the scheduler slot");
    }

    @Test
    void closeShutsDownClerkExecutorCleanlyWithNoLeakedThreads() throws Exception {
        FakeProvider provider = new FakeProvider();
        SoulGenerationScheduler scheduler = track(new SoulGenerationScheduler(1, 8));
        SoulSideChannelClerkService clerk = new SoulSideChannelClerkService(
                scheduler, provider, "llama3.1:8b", Duration.ofSeconds(30),
                () -> true, (t, fx) -> { });

        // Force the daemon thread to spawn with one quick job.
        provider.enqueue(CompletableFuture.completedFuture(success("{\"stance\":{},\"facts\":[]}")));
        assertEquals("empty", clerk.submit(partyTurn("warm", null), List.of("Jake: Hi."), () -> true).get(3, SECONDS));

        // Submit an in-flight job + queued job, then close().
        CompletableFuture<SoulTypes.ProviderResult> stuck = new CompletableFuture<>();
        provider.enqueue(stuck);
        CompletableFuture<String> inFlight = clerk.submit(partyTurn("inflight", null), List.of("Jake: Hi."), () -> true);
        assertTrue(provider.awaitCalls(2, 3, SECONDS));
        CompletableFuture<String> queued = clerk.submit(partyTurn("queued", null), List.of("Bob: Hey."), () -> true);

        clerk.close();
        assertEquals("closed", inFlight.get(2, SECONDS));
        assertEquals("closed", queued.get(2, SECONDS));
        assertEquals("closed", clerk.submit(partyTurn("after", null), List.of("Jake: Late."), () -> true).get(2, SECONDS));

        // Verify no frens-soul-clerk thread remains alive after close().
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        boolean alive = true;
        while (System.nanoTime() < deadline) {
            alive = Thread.getAllStackTraces().keySet().stream()
                    .anyMatch(t -> "frens-soul-clerk".equals(t.getName()) && t.isAlive());
            if (!alive) {
                break;
            }
            Thread.sleep(20);
        }
        assertFalse(alive, "frens-soul-clerk thread must terminate cleanly on close()");
    }

    private static SoulTypes.ProviderResult success(String text) {
        return new SoulTypes.ProviderResult(true, text, null, "test", "llama3.1:8b", 5L, null, null, null);
    }

    private static SoulTypes.ProviderResult failure(SoulTypes.FailureCode code) {
        return new SoulTypes.ProviderResult(false, "", code, "test", "llama3.1:8b", 5L, null, null, null);
    }

    private static final class FakeProvider implements SoulModelProvider {
        private final Deque<CompletableFuture<SoulTypes.ProviderResult>> results = new ArrayDeque<>();
        final List<SoulTypes.ProviderRequest> requests = new CopyOnWriteArrayList<>();
        private final Object monitor = new Object();

        void enqueue(CompletableFuture<SoulTypes.ProviderResult> future) {
            synchronized (monitor) {
                results.addLast(future);
            }
        }

        boolean awaitCalls(int expected, long timeout, TimeUnit unit) throws InterruptedException {
            long deadline = System.nanoTime() + unit.toNanos(timeout);
            synchronized (monitor) {
                while (requests.size() < expected) {
                    long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                    if (System.nanoTime() >= deadline) {
                        return false;
                    }
                    monitor.wait(remainingMs);
                }
                return true;
            }
        }

        @Override public String id() { return "test"; }

        @Override
        public Call generate(SoulTypes.ProviderRequest request) {
            CompletableFuture<SoulTypes.ProviderResult> next;
            synchronized (monitor) {
                requests.add(request);
                next = results.removeFirst();
                monitor.notifyAll();
            }
            return new Call(next, () -> next.cancel(false));
        }

        @Override public CompletableFuture<Boolean> health() {
            return CompletableFuture.completedFuture(true);
        }

        @Override public void close() { }
    }
}
