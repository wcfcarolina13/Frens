package net.wcfcarolina13.GameAI.souls;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorPolicy;
import net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService;

/**
 * Orchestrates one group-scene (PARTY channel) turn: heard → one capped orchestration call →
 * roster-verified parse → handoff to the scene playback machine, which then commits each line
 * back through this class only after it was actually delivered.
 *
 * <p>Mirrors {@link SoulConversationService}'s promise-chain discipline against the party store:
 * the owner's message is always recorded HEARD first (speaker-tagged, so party history replays
 * verbatim); exactly one generation is scheduled through the shared 1-slot
 * {@link SoulGenerationScheduler} under the scene's {@code partyKey}; failures append a FAILURE
 * record when the token is still current and send exactly one deterministic plural status line to
 * the owner. Unlike the DM flow, a successful validation does not deliver anything here — the
 * playback machine owns delivery pacing, and SPOKEN records are appended per line via
 * {@link #commitLine} strictly after that line's fan-out (spec: only delivered lines enter the
 * transcript).
 */
public final class SoulGroupConversationService implements GroupScenePlayback.LineCommitter {

    // Dedicated logger, never Frens.LOGGER — same package rule as the rest of the pipeline.
    private static final Logger LOGGER = LoggerFactory.getLogger("frens.souls");

    /** Outcome of {@link #submit}: the scene reached playback, or it failed before any line. */
    public enum Submission { SCENE_STARTED, FAILED }

    /** Playback boundary — production is {@link GroupScenePlayback}. */
    public interface ScenePlayer {
        /** @return true when playback accepted the scene; false when it was dropped unplayed. */
        boolean enqueue(GroupScenePlayback.PlayableScene scene);

        boolean hasActiveScene(UUID ownerId);
    }

    /**
     * Mind side-effect boundary (ontology Phase 3c). Called on the provider-future WORKER thread
     * with already-validated effects; the production implementation ({@code SoulRuntime}) hops to
     * the server thread to resolve the Minecraft day and then applies the change on the store
     * executor. Side-effects are STATE, not speech, so they apply even for an ambient-muted scene.
     */
    public interface SideChannelSink {
        void apply(SoulGroupTypes.GroupSceneTurn turn, SoulSideChannelOps.SideEffects effects);

        default void applyIfCurrent(SoulGroupTypes.GroupSceneTurn turn,
                                    SoulSideChannelOps.SideEffects effects, BooleanSupplier current) {
            if (current.getAsBoolean()) {
                apply(turn, effects);
            }
        }
    }

    /**
     * Post-scene side-channel clerk boundary (#54, item 192 ruling). Called after scene delivery
     * completes when the scene logged {@code outcome=absent} (and was neither private nor disabled).
     * Must be non-blocking: production schedules the clerk asynchronously on a bounded background
     * executor so spoken lines see zero latency.
     */
    @FunctionalInterface
    public interface SideChannelClerk {
        void schedule(SoulGroupTypes.GroupSceneTurn turn, List<String> deliveredLines,
                      BooleanSupplier current);
    }

    /** Deterministic owner-notice boundary — production forwards to the DM delivery's status path. */
    public interface StatusSink {
        void deliverStatus(UUID playerId, String text);
    }

    private final SoulStore partyStore;
    private final SoulGroupPromptAssembler prompts;
    private final SoulGenerationScheduler scheduler;
    private final SoulModelProvider provider;
    private final SoulGroupResponseValidator validator;
    private final SoulSettings settings;
    private final ScenePlayer player;
    private final StatusSink status;
    /** Scene provider metadata by correlationId, for per-line SPOKEN appends during playback. */
    private final Map<UUID, SoulTypes.ProviderResult> sceneResults = new ConcurrentHashMap<>();
    /** Private owner by correlationId for scenes handed to playback privately seeded (1.1.296). */
    private final Map<UUID, UUID> scenePrivateOwners = new ConcurrentHashMap<>();
    /**
     * Per-bot ring of recently delivered normalised lines (Phase 3d novelty rejection). Scenes for
     * different owners complete on different provider-future worker threads, so the map is
     * concurrent and each ring synchronizes internally. In-memory only — never persisted.
     */
    private final Map<UUID, SoulNoveltyPolicy.Ring> noveltyRings = new ConcurrentHashMap<>();
    /** Live read of {@code soulNoveltyRejectionEnabled}; default off keeps behaviour unchanged. */
    private final BooleanSupplier noveltyEnabled;
    /** Live read of {@code soulStructuredOutputEnabled}; default off keeps behaviour unchanged. */
    private final BooleanSupplier structuredEnabled;
    /** Where accepted side-channel effects go; the default drops them. */
    private final SideChannelSink sideChannel;
    /** Post-scene clerk fallback when a shared scene logs {@code outcome=absent}; default no-op. */
    private final SideChannelClerk sideChannelClerk;
    /** Scenes eligible for post-scene clerk fallback, keyed by correlationId until sceneFinished. */
    private final Map<UUID, PendingClerkScene> pendingClerkScenes = new ConcurrentHashMap<>();
    private final Object sceneLock = new Object();
    private final Map<UUID, Long> botRevisions = new java.util.HashMap<>();
    /** Party records read per scene, before the assembler filters and caps them (#113). */
    static final int HISTORY_FETCH_TURNS = SoulGroupPromptAssembler.MAX_HISTORY_TURNS * 4;
    static final int HISTORY_FETCH_CHARS = SoulGroupPromptAssembler.MAX_HISTORY_CHARS * 4;

    private final Map<UUID, PendingScene> pendingScenes = new java.util.HashMap<>();
    private boolean closed;

    private record PendingScene(Map<UUID, Long> revisions,
                                CompletableFuture<Submission> outcome, UUID ownerId) { }

    private record PendingClerkScene(SoulGroupTypes.GroupSceneTurn turn,
                                     PendingScene pending,
                                     UUID privateSeedOwner,
                                     List<String> deliveredLines) { }

    /** Revokes scenes even while their HEARD token or history read is still pending. */
    public void cancelForBot(UUID botId) {
        Objects.requireNonNull(botId, "botId");
        List<CompletableFuture<Submission>> cancelled = new ArrayList<>();
        synchronized (sceneLock) {
            botRevisions.merge(botId, 1L, Long::sum);
            for (PendingScene pending : pendingScenes.values()) {
                if (pending.revisions().containsKey(botId)) {
                    cancelled.add(pending.outcome());
                }
            }
        }
        cancelled.forEach(future -> future.complete(Submission.FAILED));
    }

    public void close() {
        List<CompletableFuture<Submission>> cancelled;
        synchronized (sceneLock) {
            closed = true;
            cancelled = pendingScenes.values().stream().map(PendingScene::outcome).toList();
            pendingScenes.clear();
        }
        pendingClerkScenes.clear();
        cancelled.forEach(future -> future.complete(Submission.FAILED));
    }

    private boolean isCurrent(PendingScene pending) {
        synchronized (sceneLock) {
            return pending != null && !closed && pending.revisions().entrySet().stream()
                    .allMatch(entry -> botRevisions.getOrDefault(entry.getKey(), 0L).equals(entry.getValue()));
        }
    }

    private boolean isCurrent(SoulGroupTypes.GroupSceneTurn turn, CompletableFuture<Submission> outcome) {
        synchronized (sceneLock) {
            PendingScene pending = pendingScenes.get(turn.routingId());
            return pending != null && pending.outcome() == outcome && isCurrent(pending);
        }
    }

    /** Legacy 8-arg form: novelty rejection disabled (behaviour identical to pre-1.1.211). */
    public SoulGroupConversationService(SoulStore partyStore, SoulGroupPromptAssembler prompts,
                                         SoulGenerationScheduler scheduler, SoulModelProvider provider,
                                         SoulGroupResponseValidator validator, SoulSettings settings,
                                         ScenePlayer player, StatusSink status) {
        this(partyStore, prompts, scheduler, provider, validator, settings, player, status, () -> false);
    }

    public SoulGroupConversationService(SoulStore partyStore, SoulGroupPromptAssembler prompts,
                                         SoulGenerationScheduler scheduler, SoulModelProvider provider,
                                         SoulGroupResponseValidator validator, SoulSettings settings,
                                         ScenePlayer player, StatusSink status,
                                         BooleanSupplier noveltyEnabled) {
        this(partyStore, prompts, scheduler, provider, validator, settings, player, status,
                noveltyEnabled, () -> false, (turn, effects) -> { });
    }

    /**
     * @param structuredEnabled live read of the Phase 3c {@code ##FRENS} toggle
     * @param sideChannel where accepted side-effects are applied (never on this thread)
     */
    public SoulGroupConversationService(SoulStore partyStore, SoulGroupPromptAssembler prompts,
                                         SoulGenerationScheduler scheduler, SoulModelProvider provider,
                                         SoulGroupResponseValidator validator, SoulSettings settings,
                                         ScenePlayer player, StatusSink status,
                                         BooleanSupplier noveltyEnabled, BooleanSupplier structuredEnabled,
                                         SideChannelSink sideChannel) {
        this(partyStore, prompts, scheduler, provider, validator, settings, player, status,
                noveltyEnabled, structuredEnabled, sideChannel, (turn, deliveredLines, current) -> { });
    }

    /**
     * @param structuredEnabled live read of the Phase 3c {@code ##FRENS} toggle
     * @param sideChannel where accepted side-effects are applied (never on this thread)
     * @param sideChannelClerk post-scene clerk fallback scheduled when a shared scene logs {@code outcome=absent}
     */
    public SoulGroupConversationService(SoulStore partyStore, SoulGroupPromptAssembler prompts,
                                         SoulGenerationScheduler scheduler, SoulModelProvider provider,
                                         SoulGroupResponseValidator validator, SoulSettings settings,
                                         ScenePlayer player, StatusSink status,
                                         BooleanSupplier noveltyEnabled, BooleanSupplier structuredEnabled,
                                         SideChannelSink sideChannel, SideChannelClerk sideChannelClerk) {
        this.structuredEnabled = Objects.requireNonNull(structuredEnabled, "structuredEnabled");
        this.sideChannel = Objects.requireNonNull(sideChannel, "sideChannel");
        this.sideChannelClerk = Objects.requireNonNull(sideChannelClerk, "sideChannelClerk");
        this.noveltyEnabled = Objects.requireNonNull(noveltyEnabled, "noveltyEnabled");
        this.partyStore = Objects.requireNonNull(partyStore, "partyStore");
        this.prompts = Objects.requireNonNull(prompts, "prompts");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.provider = Objects.requireNonNull(provider, "provider");
        this.validator = Objects.requireNonNull(validator, "validator");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.player = Objects.requireNonNull(player, "player");
        this.status = Objects.requireNonNull(status, "status");
    }

    /** Passthrough for party reset — invalidates queued/active scene generations. */
    public void invalidate(SoulTypes.ConversationKey key, long newEpoch) {
        scheduler.invalidate(key, newEpoch);
    }

    /**
     * The one guarded release of {@code ownerId}'s pending-scene floor reservation (#59 review):
     * kept while another scene for the same owner is still generating (it holds its own
     * reservation) or a scene is playing (its playback releases on finish). The banter and local
     * directors route their failure release through here, so a failed ambient scene cannot drop
     * a player-asked scene's reservation. Map ops only, safe off the server thread.
     */
    public void releaseFloorUnlessBusy(UUID ownerId) {
        if (ownerId == null) {
            return;
        }
        boolean otherPending;
        synchronized (sceneLock) {
            otherPending = pendingScenes.values().stream()
                    .anyMatch(other -> Objects.equals(other.ownerId(), ownerId));
        }
        if (!otherPending && !player.hasActiveScene(ownerId)) {
            SpeechFloorService.releasePending(ownerId);
        }
    }

    public CompletableFuture<Submission> submit(SoulGroupTypes.GroupSceneTurn turn) {
        Objects.requireNonNull(turn, "turn");
        UUID correlationId = turn.routingId();
        CompletableFuture<Submission> outcome = new CompletableFuture<>();

        if (player.hasActiveScene(turn.ownerId())) {
            // An autonomous ambient turn colliding with a live scene fails silently; a player
            // asking mid-scene gets told (they acted, they deserve feedback).
            statusUnlessAmbient(turn, "Your companions are still talking. Give them a moment.");
            outcome.complete(Submission.FAILED);
            return outcome;
        }

        PendingScene pending;
        synchronized (sceneLock) {
            if (closed) {
                outcome.complete(Submission.FAILED);
                return outcome;
            }
            Map<UUID, Long> revisions = new java.util.HashMap<>();
            for (SoulGroupTypes.SceneParticipant participant : turn.roster()) {
                revisions.put(participant.botId(), botRevisions.getOrDefault(participant.botId(), 0L));
            }
            pending = new PendingScene(Map.copyOf(revisions), outcome, turn.ownerId());
            pendingScenes.put(correlationId, pending);
        }
        // 1.1.309 (#59, #63, #116): reserve the owner's speech floor against the scripted lanes
        // from now until the scene's first line. The banter and local directors already did; a
        // scene the player asked for (SoulGroupRouter) did not, so ambient lines played while it
        // was generating. Every kind is covered here; a second arm only keeps the longer one.
        // The first delivered line supersedes the reservation (GroupScenePlayback), and a
        // finish releases it. Map ops only, safe off the server thread.
        SpeechFloorService.noteSpeech(turn.ownerId(), SpeechFloorPolicy.Source.SOUL_SCENE_PENDING);
        outcome.whenComplete((result, error) -> {
            if (error != null || result == Submission.FAILED) {
                synchronized (sceneLock) {
                    pendingScenes.remove(correlationId, pending);
                }
                // No line of this scene will supersede the reservation.
                releaseFloorUnlessBusy(turn.ownerId());
            }
        });
        long submitStartNanos = System.nanoTime();
        // BANTER and WORK: a synthetic narrator seed must never replay as a player utterance. A
        // LOCAL turn carries a real thing the player said in earshot, so it takes the ordinary
        // speaker-tagged form and replays normally.
        String taggedMessage = turn.kind().isNarratorSeeded()
                ? SoulGroupPromptAssembler.BANTER_HEARD_PREFIX + turn.playerMessage()
                : turn.ownerDisplayName() + ": " + turn.playerMessage();
        partyStore.beginHeardTurn(turn.key(), correlationId, taggedMessage, turn.acceptedAt(),
                turn.roster().stream().map(SoulGroupTypes.SceneParticipant::botId).toList())
                .whenComplete((token, tokenError) -> {
                    if (!isCurrent(turn, outcome)) {
                        outcome.complete(Submission.FAILED);
                        return;
                    }
                    if (tokenError != null) {
                        LOGGER.info("[souls] scene correlationId={} owner={} kind={} outcome=no-token error={}",
                                correlationId, turn.ownerId(), turn.kind(),
                                tokenError.getClass().getSimpleName());
                        statusUnlessAmbient(turn, statusFor(SoulTypes.FailureCode.INTERNAL));
                        outcome.complete(Submission.FAILED);
                        return;
                    }
                    continueAfterHeard(turn, token, correlationId, submitStartNanos, outcome);
                });
        return outcome;
    }

    /** Ambient scenes (banter, local) are system-initiated: their failures never surface to chat. */
    private void statusUnlessAmbient(SoulGroupTypes.GroupSceneTurn turn, String text) {
        if (!turn.kind().isAmbient()) {
            status.deliverStatus(turn.ownerId(), text);
        }
    }

    private void continueAfterHeard(SoulGroupTypes.GroupSceneTurn turn, SoulTypes.TurnToken token,
                                     UUID correlationId, long submitStartNanos,
                                     CompletableFuture<Submission> outcome) {
        // 1.1.309 (#113): over-fetch, because the assembler drops records before it applies its
        // own 12-turn / 4000-char caps (failures, banter seeds, lines from bots not in this
        // scene). Fetching exactly 12 left a window of one absent bot's lines and unanswered
        // questions; a replay of the sandbox prompt then gave a second speaker in 1 of 30
        // replies, against 17 of 30 with this window. The prompt stays bounded by the assembler.
        partyStore.recentBefore(token, HISTORY_FETCH_TURNS, HISTORY_FETCH_CHARS)
                .whenComplete((history, historyError) -> {
                    if (!isCurrent(turn, outcome)) {
                        outcome.complete(Submission.FAILED);
                        return;
                    }
                    if (historyError != null) {
                        failTurn(turn, token, correlationId, SoulTypes.FailureCode.INTERNAL,
                                "", "", null, outcome);
                        return;
                    }
                    dispatchProvider(turn, token, correlationId, history, submitStartNanos, outcome);
                });
    }

    private void dispatchProvider(SoulGroupTypes.GroupSceneTurn turn, SoulTypes.TurnToken token,
                                   UUID correlationId, List<SoulTypes.ConversationRecord> history,
                                   long submitStartNanos, CompletableFuture<Submission> outcome) {
        List<SoulTypes.SoulProfile> profiles = new ArrayList<>(turn.roster().size());
        try {
            for (SoulGroupTypes.SceneParticipant participant : turn.roster()) {
                profiles.add(SoulProfileRegistry.require(participant.profileId()));
            }
        } catch (RuntimeException unknownProfile) {
            failTurn(turn, token, correlationId, SoulTypes.FailureCode.INTERNAL, "", "", null, outcome);
            return;
        }

        SoulGroupPromptAssembler.Assembled assembled = prompts.assembleWithPrivacy(correlationId,
                settings.model(), turn, profiles, history, settings.timeout());
        SoulPrivacyPolicy.ScenePrivacy privacy = SoulPrivacyPolicy.strictestOwner(
                turn.privateSeedOwner(), assembled.assemblyOwner(), assembled.historyOwner());
        if (privacy.conflictingOwners()) {
            // A single-owner playback gate cannot protect material private to two people.
            LOGGER.info("[souls] scene correlationId={} outcome=privacy-conflict", correlationId);
            failTurn(turn, token, correlationId, SoulTypes.FailureCode.INTERNAL, "", "", null, outcome);
            return;
        }
        UUID privateSeedOwner = privacy.owner();
        int queueDepthAtSubmit = scheduler.queueDepth();
        scheduler.submit(turn.key(), token.epoch(), rosterIds(turn),
                        () -> guardedCall(turn, outcome, assembled.request()))
                .whenComplete((result, providerError) -> handleProviderResult(turn, token, correlationId,
                        privateSeedOwner, result, providerError, queueDepthAtSubmit, submitStartNanos, outcome,
                        history, profiles));
    }

    private static java.util.Set<UUID> rosterIds(SoulGroupTypes.GroupSceneTurn turn) {
        return turn.roster().stream().map(SoulGroupTypes.SceneParticipant::botId)
                .collect(java.util.stream.Collectors.toSet());
    }

    /** Runs on the scheduler's dispatch: a revoked scene never reaches the provider. */
    private SoulModelProvider.Call guardedCall(SoulGroupTypes.GroupSceneTurn turn,
                                               CompletableFuture<Submission> outcome,
                                               SoulTypes.ProviderRequest request) {
        return isCurrent(turn, outcome) ? provider.generate(request)
                : new SoulModelProvider.Call(CompletableFuture.completedFuture(
                        new SoulTypes.ProviderResult(false, "", SoulTypes.FailureCode.CANCELLED,
                                "", "", 0L, null, null, null)), () -> { });
    }

    private void handleProviderResult(SoulGroupTypes.GroupSceneTurn turn, SoulTypes.TurnToken token,
                                       UUID correlationId, UUID privateSeedOwner,
                                       SoulTypes.ProviderResult result,
                                       Throwable providerError, int queueDepthAtSubmit,
                                       long submitStartNanos, CompletableFuture<Submission> outcome,
                                       List<SoulTypes.ConversationRecord> history,
                                       List<SoulTypes.SoulProfile> profiles) {
        if (!isCurrent(turn, outcome)) {
            outcome.complete(Submission.FAILED);
            return;
        }
        if (providerError != null) {
            failTurn(turn, token, correlationId, SoulTypes.FailureCode.INTERNAL, "", "", null, outcome,
                    privateSeedOwner);
            return;
        }
        if (!result.success()) {
            failTurn(turn, token, correlationId, result.failureCode(), result.provider(),
                    result.model(), result.elapsedMillis(), outcome, privateSeedOwner);
            return;
        }

        List<String> rosterNames = new ArrayList<>(turn.roster().size());
        for (SoulGroupTypes.SceneParticipant participant : turn.roster()) {
            rosterNames.add(participant.displayName());
        }
        int maxSceneLines = switch (turn.kind()) {
            case BANTER, WORK -> SoulGroupTypes.BANTER_MAX_SCENE_LINES;
            case LOCAL -> SoulGroupTypes.LOCAL_MAX_SCENE_LINES;
            case PLAYER -> SoulGroupTypes.MAX_SCENE_LINES;
        };
        SoulGroupResponseValidator.SceneParse parse = validator.parse(result.text(), rosterNames, maxSceneLines,
                turn.ownerDisplayName(), turn.kind() != SoulGroupTypes.SceneKind.PLAYER);
        LOGGER.info("[souls] scene correlationId={} kind={} rosterSize={} accepted={} rawChars={} dropped={} ownerCutDropped={}",
                correlationId, turn.kind(), rosterNames.size(), parse.accepted(),
                result.text() == null ? 0 : result.text().length(), parse.dropped().size(),
                parse.ownerCutDropped());
        if (privateSeedOwner == null && LOGGER.isDebugEnabled()) {
            LOGGER.debug("[souls] scene correlationId={} kind={} rosterSize={} accepted={} raw=\"{}\"",
                    correlationId, turn.kind(), rosterNames.size(), parse.accepted(), rawForLog(result.text()));
        }
        logDrops(correlationId, turn, parse, privateSeedOwner == null);
        if (!parse.accepted()) {
            failTurn(turn, token, correlationId, parse.failureCode(), result.provider(),
                    result.model(), result.elapsedMillis(), outcome, privateSeedOwner);
            return;
        }

        if (turn.kind() == SoulGroupTypes.SceneKind.PLAYER && rosterNames.size() >= 2) {
            TopUpRun run = new TopUpRun(turn, token, correlationId, history, profiles, rosterNames,
                    parse.lines(), privateSeedOwner, outcome);
            run.done.whenComplete((ignored, error) -> {
                if (run.abortCode != null) {
                    // The conversation moved on mid top-up (party reset, owner gone): the scene
                    // from before it must not play. Close the turn like a cancelled scene call.
                    failTurn(turn, token, correlationId, run.abortCode, result.provider(), result.model(),
                            result.elapsedMillis(), outcome, run.privateOwner);
                    return;
                }
                handOff(turn, token, correlationId, run.privateOwner, result, parse, run.lines, rosterNames,
                        queueDepthAtSubmit, submitStartNanos, outcome);
            });
            run.start();
            return;
        }
        handOff(turn, token, correlationId, privateSeedOwner, result, parse, parse.lines(), rosterNames,
                queueDepthAtSubmit, submitStartNanos, outcome);
    }

    /** Most single-voice top-up calls one PLAYER scene may make, retries included. */
    static final int MAX_TOP_UP_CALLS = 4;

    /**
     * 1.1.310 (#113, #67): a PLAYER scene with two or more bots where the scene call left some of
     * them silent. Local llama3.1:8b writes one or two speakers whatever the prompt asks, so each
     * silent bot, in roster order, gets one single-voice call
     * ({@link SoulGroupPromptAssembler#assembleSingleVoice}) that sees every line accepted so far.
     * A reply that is empty or tagged with someone else is dropped, never re-attributed
     * ({@link SoulGroupResponseValidator#singleVoice}), and retried once. A bot the model only wrote
     * other bots' lines for says one of {@link SoulTopUpFallback}'s lines instead of nothing. With novelty on, a bot
     * whose every scene line novelty would drop counts as silent (served after the bots that wrote
     * no line, so repeaters cannot use up the call cap), and a reply novelty would drop
     * counts as dropped ({@link #noveltyPreview}, which never remembers). A failed provider
     * call leaves that bot silent; an overloaded one ends the top-ups. A cancelled or stale one
     * aborts the scene ({@link #abortCode}): it is closed like a cancelled scene call, never played.
     * Never more than {@link #MAX_TOP_UP_CALLS} calls, and none once the scene holds
     * {@link SoulGroupTypes#MAX_SCENE_LINES} lines. Steps run one at a time on the provider-future
     * threads, chained by completion callbacks, never blocking. Every path ends by completing
     * {@link #done}, which hands the scene to playback unless it was aborted.
     */
    private final class TopUpRun {
        final CompletableFuture<Void> done = new CompletableFuture<>();
        final List<SoulGroupTypes.SceneLine> lines;
        UUID privateOwner;
        /** CANCELLED or STALE_EPOCH from a top-up call: the scene must not be handed off. */
        volatile SoulTypes.FailureCode abortCode;
        private final SoulGroupTypes.GroupSceneTurn turn;
        private final SoulTypes.TurnToken token;
        private final UUID correlationId;
        private final List<SoulTypes.ConversationRecord> history;
        private final List<SoulTypes.SoulProfile> profiles;
        private final List<String> rosterNames;
        private final CompletableFuture<Submission> outcome;
        private final List<Integer> silent = new ArrayList<>();
        private int next;
        private boolean retried;
        /** A reply for the current bot was tagged with another bot. */
        private boolean otherTag;
        private int calls;
        private int added;

        TopUpRun(SoulGroupTypes.GroupSceneTurn turn, SoulTypes.TurnToken token, UUID correlationId,
                 List<SoulTypes.ConversationRecord> history, List<SoulTypes.SoulProfile> profiles,
                 List<String> rosterNames, List<SoulGroupTypes.SceneLine> firstLines, UUID privateOwner,
                 CompletableFuture<Submission> outcome) {
            this.turn = turn;
            this.token = token;
            this.correlationId = correlationId;
            this.history = history == null ? List.of() : history;
            this.profiles = profiles;
            this.rosterNames = rosterNames;
            this.lines = new ArrayList<>(firstLines);
            this.privateOwner = privateOwner;
            this.outcome = outcome;
            // A bot whose every first-call line novelty would drop is silent too (1.1.310 sandbox:
            // the repeat was dropped after the top-ups and the bot never spoke). Its lines stay in
            // the list; the final applyNovelty still decides.
            // Bots with no first-call line go first, then the repeaters, each in roster order: two
            // repeaters (call + retry each) could otherwise use up the call cap before a bot that
            // said nothing at all got its call.
            List<Boolean> keep = noveltyPreview(turn, firstLines);
            java.util.Set<Integer> wrote = new java.util.HashSet<>();
            java.util.Set<Integer> spoke = new java.util.HashSet<>();
            for (int i = 0; i < firstLines.size(); i++) {
                wrote.add(firstLines.get(i).participantIndex());
                if (keep == null || keep.get(i)) {
                    spoke.add(firstLines.get(i).participantIndex());
                }
            }
            for (int i = 0; i < rosterNames.size(); i++) {
                if (!wrote.contains(i)) {
                    silent.add(i);
                }
            }
            for (int i = 0; i < rosterNames.size(); i++) {
                if (wrote.contains(i) && !spoke.contains(i)) {
                    silent.add(i);
                }
            }
        }

        void start() {
            step();
        }

        private void finish() {
            if (done.isDone()) {
                return;
            }
            LOGGER.info("[souls] scene correlationId={} top-up silent={} calls={} added={}",
                    correlationId, silent.size(), calls, added);
            done.complete(null);
        }

        private void advance() {
            next++;
            retried = false;
            otherTag = false;
        }

        /** The current bot is out of tries: one of its replies was another bot's line, so it says a stock line. */
        private void speakFallback(int index) {
            if (!otherTag || playableLines() >= SoulGroupTypes.MAX_SCENE_LINES) {
                return;
            }
            SoulTopUpFallback.pick(correlationId, index,
                            line -> lines.stream().noneMatch(said -> said.text().equals(line))
                                    && noveltyDrop(index, line) == null)
                    .ifPresent(line -> {
                        lines.add(new SoulGroupTypes.SceneLine(index, line));
                        added++;
                        LOGGER.info("[souls] scene correlationId={} top-up bot={} outcome=fallback-line",
                                correlationId, rosterNames.get(index));
                    });
        }

        /** Lines the final novelty pass would keep now (all of them with novelty off). */
        private int playableLines() {
            List<Boolean> keep = noveltyPreview(turn, lines);
            return keep == null ? lines.size() : (int) keep.stream().filter(Boolean::booleanValue).count();
        }

        /** Why a validated top-up line would still be dropped: a novelty repeat, else null. */
        private String noveltyDrop(int index, String text) {
            List<SoulGroupTypes.SceneLine> candidate = new ArrayList<>(lines);
            candidate.add(new SoulGroupTypes.SceneLine(index, text));
            List<Boolean> keep = noveltyPreview(turn, candidate);
            return keep == null || keep.get(keep.size() - 1) ? null : "novelty";
        }

        private void step() {
            try {
                if (retried && calls >= MAX_TOP_UP_CALLS && isCurrent(turn, outcome)) {
                    speakFallback(silent.get(next)); // the cap leaves no call for the retry
                }
                if (next >= silent.size() || calls >= MAX_TOP_UP_CALLS
                        || playableLines() >= SoulGroupTypes.MAX_SCENE_LINES || !isCurrent(turn, outcome)) {
                    finish();
                    return;
                }
                int index = silent.get(next);
                List<String> alreadySaid = new ArrayList<>(lines.size());
                for (SoulGroupTypes.SceneLine line : lines) {
                    alreadySaid.add(rosterNames.get(line.participantIndex()) + ": " + line.text());
                }
                SoulGroupPromptAssembler.Assembled assembled = prompts.assembleSingleVoice(correlationId,
                        settings.model(), turn, index, index < profiles.size() ? profiles.get(index) : null,
                        history, alreadySaid, settings.timeout(), otherTag);
                SoulPrivacyPolicy.ScenePrivacy privacy = SoulPrivacyPolicy.strictestOwner(
                        privateOwner, assembled.assemblyOwner(), assembled.historyOwner());
                if (privacy.conflictingOwners()) {
                    // Its line could not be gated for one owner: that bot stays silent.
                    LOGGER.info("[souls] scene correlationId={} top-up bot={} outcome=privacy-conflict",
                            correlationId, rosterNames.get(index));
                    advance();
                    step();
                    return;
                }
                // Each call may take the full timeout: keep the scripted lanes off the floor. Re-arm,
                // then re-check: a cancel that landed after the check above has already run the
                // outcome hook's release, so this re-arm would hold the floor to its ceiling.
                SpeechFloorService.noteSpeech(turn.ownerId(), SpeechFloorPolicy.Source.SOUL_SCENE_PENDING);
                if (!isCurrent(turn, outcome)) {
                    releaseFloorUnlessBusy(turn.ownerId());
                    finish();
                    return;
                }
                calls++;
                scheduler.submit(turn.key(), token.epoch(), rosterIds(turn),
                                () -> guardedCall(turn, outcome, assembled.request()))
                        .whenComplete((result, error) -> onReply(index, privacy.owner(), result, error));
            } catch (RuntimeException unexpected) {
                LOGGER.warn("[souls] scene correlationId={} top-up stopped errorClass={}",
                        correlationId, unexpected.getClass().getName());
                finish();
            }
        }

        private void onReply(int index, UUID ownerIfKept, SoulTypes.ProviderResult result, Throwable error) {
            try {
                if (error != null || result == null || !result.success()) {
                    SoulTypes.FailureCode code = result == null ? null : result.failureCode();
                    LOGGER.info("[souls] scene correlationId={} top-up bot={} outcome=failed:{}",
                            correlationId, rosterNames.get(index),
                            error != null ? error.getClass().getSimpleName() : code);
                    if (code == SoulTypes.FailureCode.CANCELLED || code == SoulTypes.FailureCode.STALE_EPOCH) {
                        abortCode = code; // the conversation moved on: this scene must not play
                        finish();
                        return;
                    }
                    if (code == SoulTypes.FailureCode.OVERLOADED) {
                        next = silent.size(); // the queue is full: play what is there
                    } else {
                        advance();
                    }
                    step();
                    return;
                }
                SoulGroupResponseValidator.SingleVoice verdict = SoulGroupResponseValidator.singleVoice(
                        result.text(), rosterNames, index, turn.ownerDisplayName());
                String dropReason = verdict.line().isPresent()
                        ? noveltyDrop(index, verdict.line().get()) : verdict.drop().token();
                if (dropReason == null) {
                    lines.add(new SoulGroupTypes.SceneLine(index, verdict.line().get()));
                    privateOwner = ownerIfKept;
                    added++;
                    advance();
                } else {
                    LOGGER.info("[souls] scene correlationId={} top-up bot={} outcome=dropped retry={} reason={}",
                            correlationId, rosterNames.get(index), !retried, dropReason);
                    otherTag |= verdict.drop() == SoulGroupResponseValidator.SingleVoiceDrop.OTHER_TAG;
                    if (retried) {
                        speakFallback(index);
                        advance();
                    } else {
                        retried = true;
                    }
                }
                step();
            } catch (RuntimeException unexpected) {
                LOGGER.warn("[souls] scene correlationId={} top-up stopped errorClass={}",
                        correlationId, unexpected.getClass().getName());
                finish();
            }
        }
    }

    /**
     * Hands the validated scene (the scene call's lines, then any top-up lines) to playback. The
     * side channel and provider metadata are the scene call's.
     */
    private void handOff(SoulGroupTypes.GroupSceneTurn turn, SoulTypes.TurnToken token, UUID correlationId,
                         UUID privateSeedOwner, SoulTypes.ProviderResult result,
                         SoulGroupResponseValidator.SceneParse parse, List<SoulGroupTypes.SceneLine> sceneLines,
                         List<String> rosterNames, int queueDepthAtSubmit, long submitStartNanos,
                         CompletableFuture<Submission> outcome) {
        boolean handedOff;
        boolean dropped = false;
        synchronized (sceneLock) {
            handedOff = isCurrent(turn, outcome);
            if (handedOff) {
                PendingScene pending = pendingScenes.get(correlationId);
                // Finding 3: novelty can drop the line between two lines of one speaker; merge them
                // again so the same voice never plays twice in a row. Solo scenes keep their breaks.
                List<SoulGroupTypes.SceneLine> lines = SoulGroupResponseValidator.mergeSpeakerRuns(
                        applyNovelty(turn, sceneLines), rosterNames.size() <= 1);

                // Put before enqueue: playback may commit the first line before enqueue returns.
                sceneResults.put(correlationId, result);
                if (privateSeedOwner != null) {
                    scenePrivateOwners.put(correlationId, privateSeedOwner);
                }
                boolean maybeClerk = parse.sideChannelRaw().isEmpty()
                        && SoulPrivacyPolicy.mayDeriveSharedArtifacts(privateSeedOwner)
                        && structuredEnabled.getAsBoolean();
                if (maybeClerk) {
                    pendingClerkScenes.put(correlationId, new PendingClerkScene(
                            turn, pending, privateSeedOwner, new java.util.concurrent.CopyOnWriteArrayList<>()));
                }
                if (!player.enqueue(new GroupScenePlayback.PlayableScene(turn, token, lines, privateSeedOwner))) {
                    // Playback refused the scene (another one is live for this owner, or no
                    // playback machine). It never plays, so sceneFinished never runs: release its
                    // metadata here and close the turn through failTurn below. Its side channel is
                    // not applied: a scene nobody heard must not change anyone's mind.
                    sceneResults.remove(correlationId);
                    scenePrivateOwners.remove(correlationId);
                    pendingClerkScenes.remove(correlationId);
                    handedOff = false;
                    dropped = true;
                    LOGGER.info("[souls] scene correlationId={} owner={} kind={} lines={} outcome=scene-dropped",
                            correlationId, turn.ownerId(), turn.kind(), lines.size());
                } else {
                    boolean clerkEligible = applySideChannel(turn, correlationId, privateSeedOwner,
                            rosterNames, parse.sideChannelRaw(), () -> isCurrent(pending));
                    if (!clerkEligible) {
                        pendingClerkScenes.remove(correlationId);
                    }
                    LOGGER.info("[souls] scene correlationId={} owner={} kind={} rosterSize={} lines={} queueDepth={} "
                                + "provider={} model={} providerMs={} totalMs={} privateSeed={} outcome=scene-started",
                        correlationId, turn.ownerId(), turn.kind(), turn.roster().size(), lines.size(),
                        queueDepthAtSubmit, result.provider(), result.model(), result.elapsedMillis(),
                        elapsedMs(submitStartNanos), privateSeedOwner != null);
                }
            }
        }
        if (dropped) {
            // The established release path: appends the FAILURE record, sends the status to a
            // player-asked scene, completes FAILED, and the submit() completion hook removes the
            // pendingScenes entry.
            failTurn(turn, token, correlationId, SoulTypes.FailureCode.OVERLOADED, result.provider(),
                    result.model(), result.elapsedMillis(), outcome, privateSeedOwner);
            return;
        }
        outcome.complete(handedOff ? Submission.SCENE_STARTED : Submission.FAILED);
    }

    /** Test seam: whether a scene is still tracked as pending for this correlation id. */
    boolean hasPendingScene(UUID correlationId) {
        synchronized (sceneLock) {
            return pendingScenes.containsKey(correlationId);
        }
    }

    /** Test seam: whether provider metadata is still held for this correlation id. */
    boolean hasSceneResult(UUID correlationId) {
        return sceneResults.containsKey(correlationId);
    }

    /**
     * Phase 3c: hand the validated {@code ##FRENS} tail to the pure parser and route whatever
     * survives to the {@link SideChannelSink}. Runs on the provider-future worker thread; the sink
     * owns its own thread hop. Logs one {@code side-channel outcome=} INFO line per scene.
     *
     * <p>The logged {@code applied} counts are elements ACCEPTED FOR APPLICATION at this seam —
     * the store write is asynchronous, so a per-mind day-guard may still no-op one of them.
     *
     * <p>1.1.224 privacy: a privately seeded scene applies nothing — its facts and stance deltas
     * would land in minds every later shared prompt reads (BELIEFS, CURRENT STATE). Checked
     * before the toggle and before {@code absent} so private and disabled scenes never schedule
     * the post-scene clerk fallback (#54).
     *
     * @return true only when {@code outcome=absent} on a shared scene with structured output on,
     *     marking the scene eligible for the post-scene clerk fallback after playback finishes
     */
    private boolean applySideChannel(SoulGroupTypes.GroupSceneTurn turn, UUID correlationId,
                                     UUID privateSeedOwner, List<String> rosterNames,
                                     java.util.Optional<String> raw, BooleanSupplier current) {
        // 1.1.309 (#54 diagnostic) + 1.1.316 (clerk fallback): exactly one INFO line per started
        // scene. Privacy and toggle are checked before raw.isEmpty() so private/disabled scenes
        // log their true reason and never schedule the post-scene clerk.
        if (!SoulPrivacyPolicy.mayDeriveSharedArtifacts(privateSeedOwner)) {
            logSideChannelOutcome("private", correlationId, raw.isEmpty() ? "" : " chars=" + raw.get().length());
            return false;
        }
        if (!structuredEnabled.getAsBoolean()) {
            // The validator stripped the line regardless, so nothing was spoken either way.
            logSideChannelOutcome("disabled", correlationId, raw.isEmpty() ? "" : " chars=" + raw.get().length());
            return false;
        }
        if (raw.isEmpty()) {
            logSideChannelOutcome("absent", correlationId, "");
            return true;
        }
        SoulSideChannelOps.SideEffects effects = SoulSideChannelOps.parse(
                raw, new java.util.LinkedHashSet<>(rosterNames), turn.ownerDisplayName());
        if (effects.unparsed()) {
            logSideChannelOutcome("unparsed", correlationId, " chars=" + raw.get().length());
            return false;
        }
        if (effects.isEmpty()) {
            logSideChannelOutcome("empty", correlationId, " chars=" + raw.get().length());
            return false;
        }
        int stanceSeen = effects.stanceDeltas().size() + effects.droppedStance();
        int factsSeen = effects.facts().size() + effects.droppedFacts();
        sideChannel.applyIfCurrent(turn, effects, current);
        logSideChannelOutcome("applied", correlationId, " stance=" + effects.stanceDeltas().size() + "/" + stanceSeen
                + " facts=" + effects.facts().size() + "/" + factsSeen
                + " dropped=" + (effects.droppedStance() + effects.droppedFacts()));
        return false;
    }

    private static void logSideChannelOutcome(String outcome, UUID correlationId, String detail) {
        LOGGER.info("[souls] side-channel outcome={} correlationId={}{}", outcome, correlationId, detail);
    }

    /**
     * Phase 3d: drop scene lines that repeat what the speaker recently said (or that another bot
     * already said inside this same scene). The scene is always enqueued, even when every line is
     * dropped — the zero-delivery path is an explicit part of the {@code sceneDelivered} contract
     * and skipping the enqueue would strand the turn. Kept lines are remembered in their speaker's
     * ring only after they survive the filter. Ring snapshots are taken before filtering, so the
     * speaker's bot id is passed alongside each line and the policy also checks a candidate
     * against what that same bot already kept in this scene. With the toggle off this returns the
     * parsed lines unchanged and touches no state. A PLAYER scene is the one exception to the
     * zero-delivery path: when novelty would drop every line, the first is kept anyway
     * ({@link SoulNoveltyPolicy#floorRescueIndex}), since the owner asked and silence reads as a
     * failure. Banter and work scenes may still deliver nothing.
     */
    private List<SoulGroupTypes.SceneLine> applyNovelty(SoulGroupTypes.GroupSceneTurn turn,
                                                        List<SoulGroupTypes.SceneLine> parsed) {
        if (parsed.isEmpty() || !noveltyEnabled.getAsBoolean()) {
            return parsed;
        }
        List<SoulNoveltyPolicy.Ring> rings = new ArrayList<>(parsed.size());
        List<SoulNoveltyPolicy.Verdict> verdicts = noveltyVerdicts(turn, parsed, rings);
        List<SoulGroupTypes.SceneLine> kept = new ArrayList<>(parsed.size());
        for (SoulNoveltyPolicy.Verdict verdict : verdicts) {
            SoulGroupTypes.SceneLine line = parsed.get(verdict.index());
            if (!verdict.kept()) {
                SoulGroupTypes.SceneParticipant speaker = participantFor(turn, line.participantIndex());
                LOGGER.info("[souls] novelty dropped bot={} reason={}",
                        speaker == null ? "?" : speaker.displayName(), verdict.reason());
                continue;
            }
            SoulNoveltyPolicy.Ring ring = rings.get(verdict.index());
            if (ring != null) {
                ring.remember(verdict.normalised());
            }
            kept.add(line);
        }
        int rescue = SoulNoveltyPolicy.floorRescueIndex(
                verdicts.stream().map(SoulNoveltyPolicy.Verdict::kept).toList(),
                turn.kind() == SoulGroupTypes.SceneKind.PLAYER);
        if (rescue >= 0) {
            SoulNoveltyPolicy.Verdict verdict = verdicts.get(rescue);
            SoulGroupTypes.SceneLine line = parsed.get(verdict.index());
            SoulNoveltyPolicy.Ring ring = rings.get(verdict.index());
            if (ring != null) {
                ring.remember(verdict.normalised());
            }
            kept.add(line);
            SoulGroupTypes.SceneParticipant speaker = participantFor(turn, line.participantIndex());
            LOGGER.info("[souls] novelty floor kept bot={} reason={}",
                    speaker == null ? "?" : speaker.displayName(), verdict.reason());
        }
        return kept;
    }

    /**
     * The novelty verdicts {@link #applyNovelty} acts on, from ring snapshots. With
     * {@code ringsOut} the speakers' rings are created as needed and collected for remembering;
     * without it nothing is created or remembered (a preview).
     */
    private List<SoulNoveltyPolicy.Verdict> noveltyVerdicts(SoulGroupTypes.GroupSceneTurn turn,
                                                            List<SoulGroupTypes.SceneLine> parsed,
                                                            List<SoulNoveltyPolicy.Ring> ringsOut) {
        List<String> texts = new ArrayList<>(parsed.size());
        List<List<String>> histories = new ArrayList<>(parsed.size());
        List<Object> speakerKeys = new ArrayList<>(parsed.size());
        for (SoulGroupTypes.SceneLine line : parsed) {
            texts.add(line.text());
            SoulGroupTypes.SceneParticipant speaker = participantFor(turn, line.participantIndex());
            SoulNoveltyPolicy.Ring ring = speaker == null ? null
                    : ringsOut != null ? noveltyRings.computeIfAbsent(speaker.botId(), id -> new SoulNoveltyPolicy.Ring())
                    : noveltyRings.get(speaker.botId());
            if (ringsOut != null) {
                ringsOut.add(ring);
            }
            speakerKeys.add(speaker == null ? null : speaker.botId());
            histories.add(ring == null ? List.of() : ring.snapshot());
        }
        return SoulNoveltyPolicy.filter(texts, histories, speakerKeys);
    }

    /**
     * 1.1.310: whether {@link #applyNovelty} would keep each line if it ran now, without touching
     * any ring; null with novelty off. Ignores the PLAYER floor rescue, so the top-ups can still
     * give a silent bot a fresh line.
     */
    private List<Boolean> noveltyPreview(SoulGroupTypes.GroupSceneTurn turn, List<SoulGroupTypes.SceneLine> lines) {
        if (!noveltyEnabled.getAsBoolean()) {
            return null;
        }
        if (lines.isEmpty()) {
            return List.of();
        }
        return noveltyVerdicts(turn, lines, null).stream().map(SoulNoveltyPolicy.Verdict::kept).toList();
    }

    /** Roster participant for a validated line index, or null if the index is somehow out of range. */
    private static SoulGroupTypes.SceneParticipant participantFor(SoulGroupTypes.GroupSceneTurn turn, int index) {
        List<SoulGroupTypes.SceneParticipant> roster = turn.roster();
        return index >= 0 && index < roster.size() ? roster.get(index) : null;
    }

    private void failTurn(SoulGroupTypes.GroupSceneTurn turn, SoulTypes.TurnToken token,
                           UUID correlationId, SoulTypes.FailureCode code, String providerId,
                           String model, Long elapsedMillis, CompletableFuture<Submission> outcome) {
        failTurn(turn, token, correlationId, code, providerId, model, elapsedMillis, outcome, null);
    }

    /**
     * @param privateTo the scene's private owner once {@link SoulPrivacyPolicy#strictestOwner} has
     *     named one, else null. A marked FAILURE is the only marked record of a scene that spoke no
     *     line, so the owner's HEARD still inherits the mark at read time.
     */
    private void failTurn(SoulGroupTypes.GroupSceneTurn turn, SoulTypes.TurnToken token,
                           UUID correlationId, SoulTypes.FailureCode code, String providerId,
                           String model, Long elapsedMillis, CompletableFuture<Submission> outcome,
                           UUID privateTo) {
        if (!isCurrent(turn, outcome)) {
            outcome.complete(Submission.FAILED);
            return;
        }
        String statusText = statusFor(code);
        boolean tokenAlreadyStale =
                code == SoulTypes.FailureCode.CANCELLED || code == SoulTypes.FailureCode.STALE_EPOCH;
        if (tokenAlreadyStale) {
            // Same rule as the DM flow: a reset already bumped the epoch; the store would refuse
            // this append as stale, so skip it rather than attempt-and-fail.
            statusUnlessAmbient(turn, statusText);
            logFailure(correlationId, turn, code, providerId, model);
            outcome.complete(Submission.FAILED);
            return;
        }
        partyStore.appendFailure(token, code, providerId, model, elapsedMillis, privateTo)
                .whenComplete((v, appendError) -> {
                    if (!isCurrent(turn, outcome)) {
                        outcome.complete(Submission.FAILED);
                        return;
                    }
                    statusUnlessAmbient(turn, statusText);
                    logFailure(correlationId, turn, code, providerId, model);
                    outcome.complete(Submission.FAILED);
                });
    }

    /**
     * 1.1.223 diagnostics: every output line the validator discarded, and the owner-address cut,
     * each on its own INFO line under the scene's correlation id. These used to vanish silently,
     * so a one-line "conversation" could not be told apart from a model that wrote one line.
     * Solo-roster scaffolding ("Here is the scene:") and punctuation noise are routine and log at
     * DEBUG.
     */
    private static void logDrops(UUID correlationId, SoulGroupTypes.GroupSceneTurn turn,
                                 SoulGroupResponseValidator.SceneParse parse, boolean publicContent) {
        for (SoulGroupResponseValidator.DroppedLine drop : parse.dropped()) {
            boolean routine = drop.reason() == SoulGroupResponseValidator.DropReason.SCAFFOLD
                    || drop.reason() == SoulGroupResponseValidator.DropReason.NOISE;
            String message = "[souls] scene correlationId={} kind={} dropped rawLine={} reason={} chars={}";
            Object[] args = {correlationId, turn.kind(), drop.rawIndex(), drop.reason(),
                    drop.text() == null ? 0 : drop.text().length()};
            if (routine) {
                LOGGER.debug(message, args);
            } else {
                LOGGER.info(message, args);
            }
            if (publicContent && LOGGER.isDebugEnabled()) {
                LOGGER.debug("[souls] scene correlationId={} dropped rawLine={} text=\"{}\"",
                        correlationId, drop.rawIndex(), lineForLog(drop.text()));
            }
        }
        if (parse.ownerCutIndex() >= 0) {
            LOGGER.info("[souls] scene correlationId={} kind={} owner-address cut atLine={} dropped={} chars={}",
                    correlationId, turn.kind(), parse.ownerCutIndex(), parse.ownerCutDropped(),
                    parse.lines().get(parse.ownerCutIndex()).text().length());
            if (publicContent && LOGGER.isDebugEnabled()) {
                LOGGER.debug("[souls] scene correlationId={} owner-address cut line=\"{}\"",
                        correlationId, lineForLog(parse.lines().get(parse.ownerCutIndex()).text()));
            }
        }
    }

    /** One scene line for a log: whitespace collapsed, capped at 160 chars. */
    static String lineForLog(String line) {
        if (line == null) {
            return "";
        }
        String flat = line.replaceAll("\\s+", " ").strip();
        return flat.length() <= 160 ? flat : flat.substring(0, 160) + "…";
    }

    /** One log-safe line: newlines shown as " ⏎ ", whitespace collapsed, capped at 600 chars. */
    static String rawForLog(String raw) {
        if (raw == null) {
            return "";
        }
        String flat = raw.replace("\r", "").replace("\n", " ⏎ ").replaceAll("\\s+", " ").strip();
        return flat.length() <= 600 ? flat : flat.substring(0, 600) + "…";
    }

    private void logFailure(UUID correlationId, SoulGroupTypes.GroupSceneTurn turn,
                             SoulTypes.FailureCode code, String providerId, String model) {
        LOGGER.info("[souls] scene correlationId={} owner={} kind={} rosterSize={} provider={} model={} outcome=failed:{}",
                correlationId, turn.ownerId(), turn.kind(), turn.roster().size(), providerId, model, code);
    }

    // === LineCommitter (called by the playback machine strictly after a line's fan-out) ===

    @Override
    public void commitLine(SoulTypes.TurnToken token, int participantIndex, String taggedLine,
                           UUID privateTo) {
        PendingClerkScene clerk = pendingClerkScenes.get(token.correlationId());
        if (clerk != null && taggedLine != null && !taggedLine.isBlank()) {
            clerk.deliveredLines().add(taggedLine);
        }
        SoulTypes.ProviderResult metadata = sceneResults.getOrDefault(token.correlationId(),
                new SoulTypes.ProviderResult(true, "", null, "", "", 0L, null, null, null));
        // 1.1.224: a privately seeded scene's line is marked private to its owner, so later
        // shared prompts and the party digest treat it as that owner's PRIVATE material.
        partyStore.appendSpoken(token, taggedLine, metadata, privateTo).exceptionally(appendError -> {
            // The line was already delivered; a stale/failed append must not surface to chat.
            LOGGER.warn("[souls] scene correlationId={} spoken-append failed errorClass={}",
                    token.correlationId(), appendError.getClass().getName());
            return null;
        });
    }

    @Override
    public void sceneFinished(SoulTypes.TurnToken token, int deliveredLines, int totalLines) {
        SoulTypes.ProviderResult metadata = sceneResults.remove(token.correlationId());
        UUID privateOwner = scenePrivateOwners.remove(token.correlationId());
        PendingClerkScene clerk = pendingClerkScenes.remove(token.correlationId());
        if (deliveredLines == 0 && privateOwner != null) {
            // A privately seeded scene that spoke nothing (privacy stop, every line muted) leaves no
            // marked SPOKEN line, so write a marked FAILURE: the owner's HEARD inherits it.
            partyStore.appendFailure(token, SoulTypes.FailureCode.CANCELLED,
                    metadata == null ? "" : metadata.provider(), metadata == null ? "" : metadata.model(),
                    metadata == null ? null : metadata.elapsedMillis(), privateOwner)
                    .exceptionally(appendError -> {
                        LOGGER.warn("[souls] scene correlationId={} private-marker append failed errorClass={}",
                                token.correlationId(), appendError.getClass().getName());
                        return null;
                    });
        }
        synchronized (sceneLock) {
            pendingScenes.remove(token.correlationId());
        }
        LOGGER.info("[souls] scene correlationId={} outcome=playback-finished delivered={}/{}",
                token.correlationId(), deliveredLines, totalLines);
        if (clerk != null) {
            if (deliveredLines <= 0 || clerk.deliveredLines().isEmpty()) {
                LOGGER.info("[souls] side-channel clerk outcome=skipped-empty correlationId={}",
                        token.correlationId());
            } else if (!SoulPrivacyPolicy.mayDeriveSharedArtifacts(clerk.privateSeedOwner())) {
                LOGGER.info("[souls] side-channel clerk outcome=private correlationId={}",
                        token.correlationId());
            } else if (!structuredEnabled.getAsBoolean()) {
                LOGGER.info("[souls] side-channel clerk outcome=disabled correlationId={}",
                        token.correlationId());
            } else if (!isCurrent(clerk.pending())) {
                LOGGER.info("[souls] side-channel clerk outcome=cancelled correlationId={}",
                        token.correlationId());
            } else {
                sideChannelClerk.schedule(clerk.turn(), List.copyOf(clerk.deliveredLines()),
                        () -> isCurrent(clerk.pending()));
            }
        }
    }

    // === Deterministic, provider-detail-free plural status text ===

    private static String statusFor(SoulTypes.FailureCode code) {
        return switch (code) {
            case OVERLOADED -> "Your companions are tied up answering something else. Try again in a moment.";
            case TIMEOUT -> "Your companions didn't answer in time.";
            case UNAVAILABLE -> "The local conversation model is unavailable.";
            case MALFORMED -> "Your companions couldn't come up with anything to say.";
            case CANCELLED, STALE_EPOCH -> "The conversation changed before your companions could answer.";
            default -> "Your companions couldn't answer because Frens hit an internal error.";
        };
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
