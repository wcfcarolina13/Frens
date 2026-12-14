package net.wcfcarolina13.GameAI.souls;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.entity.Entity;
import net.wcfcarolina13.GameAI.services.BotThreatService;
import net.wcfcarolina13.GameAI.services.CompanionCommunicationPolicy;
import net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorPolicy;
import net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.random.RandomGenerator;

/**
 * Deterministic local-chat scheduler (local-chat spec §5): decides whether an unaddressed line a
 * player types near a bot earns a spoken one-bot reaction; the model only ever writes the line
 * inside a scene this class already accepted.
 *
 * <p>Unlike {@link SoulBanterDirector}, which polls every {@value SoulBanterDirector#EVAL_INTERVAL_TICKS}
 * ticks looking for a quiet moment, this director is edge-triggered: {@link #noteUnaddressedChat}
 * is called once, from the chat callback, at the moment a line is typed, and that single call is
 * where earshot is computed, the line is recorded into {@link SoulLocalMemory}, and the reaction
 * decision runs. {@link #tick()} only expires reply windows and must stay a cheap no-op the rest
 * of the time.
 *
 * <p>Two related but different bot sets come out of the same earshot computation: the
 * <em>witnesses</em> (bots in range with an active soul profile — no authorization check, because
 * recording is cheap and authorization is a reaction-time concern) and the <em>eligible roster</em>
 * (witnesses further filtered through {@link SoulGroupRouter#eligibleRoster} exactly like
 * {@link SoulBanterDirector#eligibleRosterBots}, which is what may actually react).
 *
 * <p>No {@code Frens} references — enablement and the ambient-surface gates arrive as injected
 * suppliers, and the registered-bot list arrives through {@code botsProvider}, the same
 * lazy-injection pattern {@link SoulBanterDirector} uses.
 */
public final class SoulLocalDirector {

    private static final Logger LOGGER = LoggerFactory.getLogger("frens.souls");

    static final double EARSHOT_BLOCKS = 16.0;
    static final long REPLY_WINDOW_MS = 30_000L;
    static final long RETRY_AFTER_VETO_MS = 120_000L;

    private final SoulRuntime runtime;
    private final MinecraftServer server;
    private final BooleanSupplier localChatEnabled;
    private final BooleanSupplier ambientTextOpen;
    private final BooleanSupplier ambientVoiceOpen;
    private final Function<MinecraftServer, List<ServerPlayerEntity>> botsProvider;
    /** Local chime-in rate (0–100, 50 = shipped) — see DialoguePacing; injected to stay Frens-free. */
    private final IntSupplier localRate;
    private final LongSupplier clock;
    private final RandomGenerator random;

    private final Map<UUID, Long> nextEligibleAtMs = new ConcurrentHashMap<>();
    private final Map<UUID, String> lastVerdict = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> lastScore = new ConcurrentHashMap<>();
    private final Map<UUID, String> lastLineByPlayer = new ConcurrentHashMap<>();
    private final Map<UUID, ReplyWindow> replyWindows = new ConcurrentHashMap<>();

    /** One open continuation window for a player; single-use, closed by expiry or consumption. */
    private record ReplyWindow(UUID botId, long expiresAtMs, boolean used) {
    }

    private final ContinuationTracker continuationTracker = new ContinuationTracker();

    /**
     * Pure per-player bookkeeping for the fire-once-continue-once rule (amendment C): remembers
     * whether the scene most recently fired for a player was itself a continuation, so
     * {@link #noteSceneDelivered} knows not to re-open a fresh window for it — without this, a
     * continuation's own delivery would open another window and the exchange could continue
     * forever. Split into its own testable unit because this codebase's tests cannot construct or
     * mock {@code net.minecraft.server.MinecraftServer} at all (see {@code SoulMessageDeliveryTest}'s
     * class Javadoc), so anything exercised only through a full {@link SoulLocalDirector} instance
     * is untestable at the unit level.
     */
    static final class ContinuationTracker {
        private final Map<UUID, Boolean> pendingIsContinuation = new ConcurrentHashMap<>();

        /** Records, at fire time, whether the scene just submitted for {@code playerId} was a continuation. */
        void noteFired(UUID playerId, boolean isContinuation) {
            if (playerId != null) {
                pendingIsContinuation.put(playerId, isContinuation);
            }
        }

        /**
         * Consumes the pending flag for {@code playerId} (clearing it either way) and reports
         * whether a reply window should now open: {@code true} only when a fire was actually
         * recorded for this player AND it was not a continuation. Fails closed — a delivery
         * notification with nothing pending (never fired, already consumed, or forgotten) never
         * opens a window.
         */
        boolean consumeShouldOpenWindow(UUID playerId) {
            if (playerId == null) {
                return false;
            }
            Boolean wasContinuation = pendingIsContinuation.remove(playerId);
            return wasContinuation != null && !wasContinuation;
        }

        void forget(UUID playerId) {
            if (playerId != null) {
                pendingIsContinuation.remove(playerId);
            }
        }
    }

    public SoulLocalDirector(SoulRuntime runtime, MinecraftServer server,
                              BooleanSupplier localChatEnabled, BooleanSupplier ambientTextOpen,
                              BooleanSupplier ambientVoiceOpen,
                              Function<MinecraftServer, List<ServerPlayerEntity>> botsProvider,
                              IntSupplier localRate, LongSupplier clock, RandomGenerator random) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.server = Objects.requireNonNull(server, "server");
        this.localChatEnabled = Objects.requireNonNull(localChatEnabled, "localChatEnabled");
        this.ambientTextOpen = Objects.requireNonNull(ambientTextOpen, "ambientTextOpen");
        this.ambientVoiceOpen = Objects.requireNonNull(ambientVoiceOpen, "ambientVoiceOpen");
        this.botsProvider = Objects.requireNonNull(botsProvider, "botsProvider");
        this.localRate = Objects.requireNonNull(localRate, "localRate");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.random = Objects.requireNonNull(random, "random");
    }

    /**
     * Server-thread only, called from the chat callback for every unaddressed line spoken near a
     * soul-bound bot.
     *
     * <p>Two tiers, gated differently. <b>Recording</b> — the earshot pass plus
     * {@link SoulLocalMemory#note} — is cheap (a distance loop and a cached
     * {@code hasActiveProfile} lookup over the registered-bot list) and answers only to
     * {@code localChatEnabled} and the hard-reject check above it; it always runs so later DM
     * replies and banter scenes have something to reference, independent of whether a reaction
     * fires. <b>Reacting</b> is the rare, expensive half: it hides behind the cheap veto gates
     * ({@code pipeline}/{@code cooldown}/{@code busy}/{@code muted}/{@code player-not-at-ease})
     * before the roster filter and {@link SoulSnapshotBuilder#capture} — which does raycasts and
     * entity/POI scans — ever run, and only then re-checks with the real roster size and
     * salience.
     *
     * <p>The reacting half itself is two-phase, and captures <b>at most one bot per evaluation</b>:
     * phase 1 scores every eligible roster bot from the line alone (no capture) and
     * {@link #chooseCandidate} picks one; phase 2 captures only that bot and applies the salience
     * threshold and the danger veto to it. Capturing every candidate — as this once did — made a
     * chatty player standing near four bots pay four raycast/entity sweeps per typed line, on the
     * server thread, indefinitely.
     *
     * <p>The reply window's bot identity gates the continuation bypass: a window only waives
     * cooldown/salience for the specific bot that opened it, and that bot is the candidate
     * outright — it never has to out-score a sibling to keep its own window.
     */
    public void noteUnaddressedChat(ServerPlayerEntity player, String line) {
        if (player == null || !localChatEnabled.getAsBoolean()) {
            return; // disabled: no scan, nothing recorded, nothing touched.
        }
        UUID playerId = player.getUuid();
        List<ServerPlayerEntity> bots = botsProvider.apply(server);
        if (isBot(playerId, bots)) {
            return;
        }
        String previousLine = lastLineByPlayer.put(playerId, line);
        if (SoulLocalSalience.hardReject(line, previousLine)) {
            // Observability (2026-08-28 field session): the player's one unaddressed line all
            // session was "what's up" — two words, hard-rejected, and the director logged
            // nothing at all, which made "why no reaction?" undiagnosable from status. Record
            // the verdict (throttled per reason change, content never logged) so
            // /bot soul local status can say what happened to the last line.
            recordVerdict(playerId, "vetoed:hard-reject");
            lastScore.put(playerId, 0);
            return;
        }
        long now = clock.getAsLong();

        // Recording tier: cheap, and answers only to enablement + hard-reject above — never to
        // the reaction gates below, so the overheard-line memory stays useful even while the
        // reaction half is on cooldown.
        List<ServerPlayerEntity> near = botsInEarshot(player, bots);
        Set<UUID> witnessIds = new HashSet<>();
        for (ServerPlayerEntity bot : near) {
            if (runtime.hasActiveProfile(bot.getUuid())) {
                witnessIds.add(bot.getUuid());
            }
        }
        SoulLocalMemory.note(playerId, line, witnessIds, now);

        // Reacting tier: cheap veto gates first — no capture yet.
        ReplyWindow window = replyWindows.get(playerId);
        boolean windowOpen = window != null && !window.used() && now < window.expiresAtMs();

        // Cheap gates only — no capture — with permissive placeholders for the two facts that
        // require the (expensive) roster/capture pass below.
        long nextAt = nextEligibleAtMs.computeIfAbsent(playerId, id -> now + initialDelayMs(random));
        boolean pipelineAvailable = runtime.pipelineAvailable();
        boolean budgetFree = runtime.isSceneBudgetFree(playerId);
        boolean surfaceOpen = ambientTextOpen.getAsBoolean() || ambientVoiceOpen.getAsBoolean();
        boolean atEase = playerAtEase(player);
        String earlyVeto = firstVeto(true, pipelineAvailable, now >= nextAt || windowOpen,
                budgetFree, surfaceOpen, atEase, 1, true);
        if (earlyVeto != null) {
            recordVerdict(playerId, "vetoed:" + earlyVeto);
            lastScore.put(playerId, 0);
            return;
        }

        List<ServerPlayerEntity> rosterBots = eligibleRosterBots(player, near);

        UUID windowBotId = windowOpen ? window.botId() : null;

        // Phase 1 — cheap, no capture: score every eligible roster bot on the line alone and
        // pick exactly ONE candidate. activeTask overlap is deliberately absent here; it is a
        // per-bot fact that only a capture can supply, and capturing every candidate just to
        // score it is the server-thread cost this phase exists to remove (fix wave FIX 2).
        List<ScoredBot> scored = new ArrayList<>(rosterBots.size());
        int topScore = -1;
        for (ServerPlayerEntity bot : rosterBots) {
            int score = SoulLocalSalience.score(line, bot.getName().getString(), "", "");
            scored.add(new ScoredBot(bot.getUuid(), score));
            topScore = Math.max(topScore, score);
        }
        int candidateIndex = chooseCandidate(scored, windowBotId);
        ServerPlayerEntity candidateBot = candidateIndex < 0 ? null : rosterBots.get(candidateIndex);
        boolean bestIsContinuation = candidateBot != null && windowBotId != null
                && windowBotId.equals(candidateBot.getUuid());

        // Phase 1b — the cheapest reject of all: when no possible activeTask overlap could lift
        // this candidate to the threshold, skip the capture entirely. Exact, not heuristic (see
        // captureCouldReachThreshold), so the outcome is identical to capturing and re-scoring.
        int candidatePhase1Score = candidateIndex < 0 ? 0 : scored.get(candidateIndex).score();
        if (candidateBot != null && !bestIsContinuation
                && !captureCouldReachThreshold(candidatePhase1Score)) {
            recordVerdict(playerId, "vetoed:salience");
            lastScore.put(playerId, candidatePhase1Score);
            return;
        }

        // Phase 2 — the single capture, and only then the salience threshold and danger veto.
        SoulTypes.GroundingSnapshot bestSnapshot = null;
        int bestScore = -1;
        if (candidateBot != null) {
            // Finding 18 (1.1.273): the capture below grounds only the chosen speaker, so a
            // zombie 2 blocks from another bot in earshot (or from the player) never reached the
            // danger veto and the scene fired mid-fight. Check every nearby actor first, with no
            // line-of-sight requirement: a hostile behind a tree is still a hostile.
            List<ServerPlayerEntity> actors = new ArrayList<>(near.size() + 1);
            actors.add(player);
            actors.addAll(near);
            List<Integer> hostileCounts = new ArrayList<>(actors.size());
            for (ServerPlayerEntity actor : actors) {
                hostileCounts.add(hostilesWithin(actor, ACTOR_DANGER_RADIUS));
            }
            int endangered = firstEndangeredActor(hostileCounts);
            if (endangered >= 0) {
                LOGGER.info("[souls] local player={} danger seen by {} ({} hostile(s) within {})",
                        playerId, actors.get(endangered).getName().getString(),
                        hostileCounts.get(endangered), (int) ACTOR_DANGER_RADIUS);
                recordVerdict(playerId, "vetoed:danger");
                lastScore.put(playerId, candidatePhase1Score);
                nextEligibleAtMs.merge(playerId, now + RETRY_AFTER_VETO_MS, Math::max);
                return;
            }
            try {
                bestSnapshot = SoulSnapshotBuilder.capture(server, candidateBot, player,
                        SoulTypes.Reachability.LOCAL);
            } catch (RuntimeException captureFailure) {
                LOGGER.warn("[souls] local capture failed for bot {}: {}", candidateBot.getUuid(),
                        captureFailure.toString());
                // The one candidate lost its grounding — nothing left to ground on. Distinct
                // from a normal salience miss, so report it as its own reason.
                recordVerdict(playerId, "vetoed:roster-lost");
                lastScore.put(playerId, 0);
                // Back off like the danger veto does: whatever made capture throw is unlikely to
                // clear within one chat line, and without this a persistent failure re-attempts
                // (and re-throws) on every single line the player types.
                nextEligibleAtMs.merge(playerId, now + RETRY_AFTER_VETO_MS, Math::max);
                return;
            }
            // Re-score with the captured bot's active task, the one signal phase 1 could not see.
            bestScore = SoulLocalSalience.score(line, candidateBot.getName().getString(),
                    bestSnapshot.bot().activeTask(), "");
            topScore = Math.max(topScore, bestScore);
        }
        boolean salient = candidateBot != null
                && (bestScore >= SoulLocalSalience.THRESHOLD || bestIsContinuation);

        String veto = firstVeto(true, pipelineAvailable, now >= nextAt || bestIsContinuation,
                budgetFree, surfaceOpen, atEase, rosterBots.size(), salient);
        if (veto != null) {
            recordVerdict(playerId, "vetoed:" + veto);
            lastScore.put(playerId, Math.max(topScore, 0));
            return;
        }

        if (groundingDangerous(bestSnapshot.situation())) {
            recordVerdict(playerId, "vetoed:danger");
            lastScore.put(playerId, bestScore);
            // Push the cooldown out, but never shorten one already armed further out (a prior
            // fire's full cooldown must survive a subsequent danger veto).
            nextEligibleAtMs.merge(playerId, now + RETRY_AFTER_VETO_MS, Math::max);
            return;
        }

        String profileId = runtime.cachedState(candidateBot.getUuid())
                .map(SoulTypes.SoulState::profileId).orElse("");
        SoulGroupTypes.SceneParticipant participant = new SoulGroupTypes.SceneParticipant(
                candidateBot.getUuid(), profileId, candidateBot.getName().getString(), bestSnapshot);
        UUID routingId = UUID.randomUUID();
        // Online humans captured here, on the server thread: the prompt is assembled off-thread
        // and a chime-in is heard by anyone in earshot (SoulPrivacyPolicy, 1.1.224).
        SoulGroupTypes.GroupSceneTurn turn = new SoulGroupTypes.GroupSceneTurn(
                SoulGroupTypes.SceneKind.LOCAL, playerId, player.getName().getString(),
                List.of(participant), line, Instant.now(), routingId, false,
                SoulSnapshotBuilder.onlineHumanIds(server));
        long armedUntilMs = now + nextDelayMs(random, cadenceMultiplier());
        nextEligibleAtMs.put(playerId, armedUntilMs);
        if (bestIsContinuation) {
            markWindowUsed(playerId);
        }
        // The reply window itself opens on delivery (see noteSceneDelivered), not here at
        // submission — a generation that fails, or a scene muted on every surface, must not
        // grant a bypass window. This only remembers whether THIS fire was a continuation, so
        // delivery knows not to re-open one and let the exchange run forever.
        continuationTracker.noteFired(playerId, bestIsContinuation);
        recordVerdict(playerId, "fired");
        lastScore.put(playerId, bestScore);
        LOGGER.info("[souls] local player={} bot={} outcome=fired routingId={} score={}",
                playerId, candidateBot.getUuid(), routingId, bestScore);
        // 1.1.217 gap C1, same as the banter director: reserve the floor against the scripted
        // lanes for the generation window so a scripted line cannot land and then collide with
        // this reaction's line. Only scripted lanes respect the reservation; the scene's first
        // delivered line supersedes it and its ceiling bounds a lost release.
        SpeechFloorService.noteSpeech(playerId, SpeechFloorPolicy.Source.SOUL_SCENE_PENDING);
        runtime.submitGroupTurn(turn).whenComplete((submission, error) -> {
            // Same failure-refund rule as the banter director (review round, minor #1): a
            // MALFORMED generation must not burn the full 6–12 min window. Conditional replace
            // of exactly the value this fire wrote, so a deliberate re-arm meanwhile stands.
            // whenComplete, not thenAccept: an exceptional completion is treated like FAILED.
            if (error != null) {
                LOGGER.warn("[souls] local player={} routingId={} submission failed exceptionally: {}",
                        playerId, routingId, error.toString());
            }
            if (error != null || submission == SoulGroupConversationService.Submission.FAILED) {
                // No line of this scene will supersede the reservation. Released through the
                // group service's guard (#59 review), never directly: a player-asked scene still
                // generating for this owner keeps its own reservation. Map ops only, safe on the
                // provider worker that completes the future.
                runtime.releaseScenePendingFloor(playerId);
                if (nextEligibleAtMs.replace(playerId, armedUntilMs,
                        clock.getAsLong() + RETRY_AFTER_VETO_MS)) {
                    recordVerdict(playerId, "fired-but-failed");
                }
            }
        });
    }

    /**
     * Called by {@link SoulRuntime} whenever a LOCAL scene it submitted finishes, whether or not
     * it delivered anything (local-chat spec §7, amendment C, fix round 1 FIX 2): the reply
     * window opens on actual delivery, not at submission — a generation that fails, or a scene
     * muted on every output surface, never grants a bypass window. The pending-continuation flag
     * is always consumed here, even on a zero-delivery finish, so it never outlives its own
     * scene.
     *
     * <p>Exactly one continuation is allowed per reaction: if the scene that just finished was
     * itself a continuation (it consumed an already-open window), its own delivery must NOT
     * re-open a fresh window, or the exchange could continue forever. {@link #continuationTracker}
     * remembers which case this was, set at fire time in {@link #noteUnaddressedChat} — and may
     * already have been cleared by {@link #noteAddressedChat} or {@link #notePlayerScene} if the
     * player moved on before this scene finished, in which case nothing opens either.
     */
    void noteSceneDelivered(UUID playerId, UUID botId, int deliveredLines) {
        if (playerId == null || botId == null) {
            return;
        }
        // Unconditional: consumes (and clears) the pending flag even when nothing was delivered,
        // so a zero-delivery finish never leaves a stale entry behind.
        boolean shouldOpen = continuationTracker.consumeShouldOpenWindow(playerId);
        if (shouldOpen && deliveredLines > 0) {
            openReplyWindow(playerId, botId, clock.getAsLong());
        }
    }

    /**
     * Engagement handoff rule (engagement spec §5), pure: a BANTER scene the director marked
     * {@code addressPlayer} opens a reply window for its last delivered speaker. LOCAL scenes
     * are excluded — they flow through {@link #noteSceneDelivered}'s continuation tracker,
     * which deliberately fails closed for deliveries with no matching pending fire (and a
     * banter fire never registers one, which is why reusing that path could never work).
     */
    static boolean shouldOpenEngagementWindow(SoulGroupTypes.SceneKind kind,
                                               boolean addressPlayer, int deliveredLines,
                                               int lastSpeakerIndex) {
        return kind == SoulGroupTypes.SceneKind.BANTER && addressPlayer
                && deliveredLines > 0 && lastSpeakerIndex >= 0;
    }

    /** A banter scene spoke to the player — open a fresh window so their answer routes back.
     *  Gated on the local-chat toggle: with local chat off the continuation path can't route a
     *  reply anyway (documented spec §5 limitation), and opening a window would only make
     *  {@code /bot soul local status} claim a reply window that cannot work. */
    void noteEngagementDelivered(UUID playerId, UUID botId) {
        if (playerId != null && botId != null && localChatEnabled.getAsBoolean()) {
            openReplyWindow(playerId, botId, clock.getAsLong());
        }
    }

    /** Field-test lever ({@code /bot soul local now}): clears the actor's reaction cooldown so
     *  the next salient unaddressed line may fire immediately. */
    public void primeNow(UUID playerId) {
        if (playerId != null) {
            nextEligibleAtMs.put(playerId, 0L);
        }
    }

    /** Closes any open reply window — the player addressed a bot directly, so ambient yields. */
    public void noteAddressedChat(UUID playerId) {
        if (playerId != null) {
            replyWindows.remove(playerId);
            // An in-flight LOCAL scene's eventual delivery must not resurrect the window this
            // explicit address just closed (fix round 1, FIX 1).
            continuationTracker.forget(playerId);
        }
    }

    /** A player-initiated scene re-arms the full cooldown — local chat yields to real conversation. */
    public void notePlayerScene(UUID playerId) {
        if (playerId == null) {
            return;
        }
        nextEligibleAtMs.put(playerId, clock.getAsLong() + nextDelayMs(random, cadenceMultiplier()));
        replyWindows.remove(playerId);
        // Same reasoning as noteAddressedChat: a real conversation re-arming the cooldown must
        // not let a still-in-flight LOCAL scene's delivery open a window afterward.
        continuationTracker.forget(playerId);
    }

    /**
     * Server-thread only; cheap no-op except for closing reply windows — on expiry, or when the
     * player has left earshot of the window's bot (gone or in a different world) or moved beyond
     * {@link #EARSHOT_BLOCKS}, using the same same-world + radius test the witness pass uses.
     */
    public void tick() {
        if (replyWindows.isEmpty()) {
            return;
        }
        long now = clock.getAsLong();
        replyWindows.entrySet().removeIf(entry -> {
            ReplyWindow window = entry.getValue();
            if (now >= window.expiresAtMs()) {
                return true;
            }
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(entry.getKey());
            ServerPlayerEntity bot = server.getPlayerManager().getPlayer(window.botId());
            return player == null || bot == null || bot.isRemoved() || !bot.isAlive()
                    || bot.getEntityWorld() != player.getEntityWorld()
                    || bot.squaredDistanceTo(player) > EARSHOT_BLOCKS * EARSHOT_BLOCKS;
        });
    }

    /**
     * Evicts {@code playerId}'s entries from every per-player map — called on disconnect so
     * {@code lastLineByPlayer} (which retains chat text) and the rest don't linger for a player
     * who is gone.
     */
    public void forget(UUID playerId) {
        if (playerId == null) {
            return;
        }
        lastLineByPlayer.remove(playerId);
        nextEligibleAtMs.remove(playerId);
        lastVerdict.remove(playerId);
        lastScore.remove(playerId);
        replyWindows.remove(playerId);
        continuationTracker.forget(playerId);
    }

    /** For {@code /bot soul local status}-style surfaces: last verdict, score, cooldown, window. */
    public String statusFor(UUID playerId) {
        long now = clock.getAsLong();
        long nextAt = nextEligibleAtMs.getOrDefault(playerId, 0L);
        String verdict = lastVerdict.getOrDefault(playerId, "no evaluation yet");
        int score = lastScore.getOrDefault(playerId, 0);
        long remainingS = Math.max(0L, (nextAt - now) / 1000L);
        ReplyWindow window = replyWindows.get(playerId);
        boolean windowOpen = window != null && !window.used() && now < window.expiresAtMs();
        return "last verdict: " + verdict + ", last score: " + score + ", cooldown: "
                + (remainingS == 0 ? "elapsed" : remainingS + "s remaining")
                + ", reply window: " + (windowOpen ? "open" : "closed");
    }

    private void recordVerdict(UUID playerId, String verdict) {
        String previous = lastVerdict.put(playerId, verdict);
        if (!verdict.equals(previous)) {
            LOGGER.info("[souls] local player={} outcome={}", playerId, verdict);
        }
    }

    private void openReplyWindow(UUID playerId, UUID botId, long now) {
        replyWindows.put(playerId, new ReplyWindow(botId, now + REPLY_WINDOW_MS, false));
    }

    private void markWindowUsed(UUID playerId) {
        ReplyWindow window = replyWindows.get(playerId);
        if (window != null) {
            replyWindows.put(playerId, new ReplyWindow(window.botId(), window.expiresAtMs(), true));
        }
    }

    private static boolean isBot(UUID playerId, List<ServerPlayerEntity> bots) {
        for (ServerPlayerEntity bot : bots) {
            if (bot != null && bot.getUuid().equals(playerId)) {
                return true;
            }
        }
        return false;
    }

    /** Bots in the same world within {@link #EARSHOT_BLOCKS}, nearest first. */
    private List<ServerPlayerEntity> botsInEarshot(ServerPlayerEntity player, List<ServerPlayerEntity> bots) {
        List<ServerPlayerEntity> near = new ArrayList<>();
        for (ServerPlayerEntity bot : bots) {
            if (bot != null && !bot.isRemoved() && bot.isAlive()
                    && bot.getEntityWorld() == player.getEntityWorld()
                    && bot.squaredDistanceTo(player) <= EARSHOT_BLOCKS * EARSHOT_BLOCKS) {
                near.add(bot);
            }
        }
        near.sort(Comparator.comparingDouble(bot -> bot.squaredDistanceTo(player)));
        return near;
    }

    /** {@code near}, further filtered through {@link SoulGroupRouter#eligibleRoster}. */
    private List<ServerPlayerEntity> eligibleRosterBots(ServerPlayerEntity player,
                                                          List<ServerPlayerEntity> near) {
        List<SoulGroupRouter.Candidate> candidates = new ArrayList<>(near.size());
        for (ServerPlayerEntity bot : near) {
            candidates.add(new SoulGroupRouter.Candidate(bot.getUuid(),
                    runtime.hasActiveProfile(bot.getUuid()),
                    CompanionCommunicationPolicy.isPrivateSoulAuthorized(player, bot),
                    CompanionCommunicationPolicy.classifySoulReachability(bot, player)));
        }
        List<UUID> rosterIds = SoulGroupRouter.eligibleRoster(candidates);
        List<ServerPlayerEntity> roster = new ArrayList<>();
        for (ServerPlayerEntity bot : near) {
            if (rosterIds.contains(bot.getUuid())) {
                roster.add(bot);
            }
        }
        return roster;
    }

    private static boolean playerAtEase(ServerPlayerEntity player) {
        return player.isAlive() && !player.isSleeping()
                && player.hurtTime == 0 && player.getAttacker() == null;
    }

    // === Pure rules (unit-tested) ===

    static long initialDelayMs(RandomGenerator random) {
        return (long) (random.nextDouble() * 2 * 60_000L);
    }

    static long nextDelayMs(RandomGenerator random) {
        return nextDelayMs(random, 1.0);
    }

    /** 6–12 min × the Local rate multiplier (DialoguePacing math, mirrored to stay Frens-free). */
    static long nextDelayMs(RandomGenerator random, double multiplier) {
        return Math.round((6 * 60_000L + random.nextDouble() * 6 * 60_000L) * multiplier);
    }

    private double cadenceMultiplier() {
        int r = Math.max(0, Math.min(100, localRate.getAsInt()));
        return Math.pow(8.0, (50 - r) / 50.0);
    }

    /** One eligible roster bot with its phase-1 (capture-free) salience score. */
    record ScoredBot(UUID botId, int score) {
    }

    /**
     * Index of the bot that will be captured and, if the gates allow, react — chosen from
     * {@code scored} in proximity order (nearest first), or {@code -1} for an empty roster.
     *
     * <p>When a reply window is open, its bot is the candidate <em>unconditionally</em>: a
     * continuation bypasses the salience threshold and therefore usually scores 0, so on score
     * alone any sibling in earshot that happened to reach the threshold would displace it, the
     * cooldown gate would be re-applied, and the player's follow-up would die as
     * {@code vetoed:cooldown} — defeating the window (spec §7, fix wave FIX 1). Otherwise the
     * highest score wins, ties broken by proximity because the list is nearest-first.
     */
    static int chooseCandidate(List<ScoredBot> scored, UUID windowBotId) {
        int best = -1;
        for (int i = 0; i < scored.size(); i++) {
            ScoredBot bot = scored.get(i);
            if (windowBotId != null && windowBotId.equals(bot.botId())) {
                return i;
            }
            if (best < 0 || bot.score() > scored.get(best).score()) {
                best = i;
            }
        }
        return best;
    }

    /** First failed gate's name in spec §5.2 order, or {@code null} when eligible. */
    static String firstVeto(boolean enabled, boolean pipelineAvailable, boolean cooldownElapsed,
                             boolean budgetFree, boolean surfaceOpen, boolean playerAtEase,
                             int eligibleRosterSize, boolean salient) {
        if (!enabled) {
            return "disabled";
        }
        if (!pipelineAvailable) {
            return "pipeline";
        }
        if (!cooldownElapsed) {
            return "cooldown";
        }
        if (!budgetFree) {
            return "busy";
        }
        if (!surfaceOpen) {
            return "muted";
        }
        if (!playerAtEase) {
            return "player-not-at-ease";
        }
        if (eligibleRosterSize < 1) {
            return "roster";
        }
        if (!salient) {
            return "salience";
        }
        return null;
    }

    /**
     * True when capturing the candidate could still change the salience outcome. Phase 1 scores
     * a line with an empty {@code activeTask}; the ONLY signal the capture adds is that overlap,
     * worth exactly {@link SoulLocalSalience#WEIGHT_TOPIC_OVERLAP}. So a phase-1 score more than
     * that far below {@link SoulLocalSalience#THRESHOLD} provably cannot reach it, and the
     * capture — a raycast, a block sweep and three entity scans on the server thread — is pure
     * waste for the common case of ordinary chatter.
     *
     * <p>Derived from the constants rather than hardcoded, so retuning either one keeps this
     * sound. Continuations skip this check entirely: they bypass the salience gate, and their
     * grounding is needed for the scene regardless.
     */
    static boolean captureCouldReachThreshold(int phase1Score) {
        return phase1Score + SoulLocalSalience.WEIGHT_TOPIC_OVERLAP >= SoulLocalSalience.THRESHOLD;
    }

    /** Radius of the per-actor hostile scan that runs before the capture (finding 18). */
    static final double ACTOR_DANGER_RADIUS = 16.0D;

    /**
     * Index of the first actor (the player, then each bot in earshot) with at least one hostile
     * nearby, or {@code -1} when none is endangered. Any one endangered actor vetoes the scene:
     * the speaker chatting while a zombie closes on its neighbour reads as oblivious.
     */
    static int firstEndangeredActor(List<Integer> hostileCountsPerActor) {
        if (hostileCountsPerActor == null) {
            return -1;
        }
        for (int i = 0; i < hostileCountsPerActor.size(); i++) {
            Integer count = hostileCountsPerActor.get(i);
            if (count != null && count > 0) {
                return i;
            }
        }
        return -1;
    }

    /** Hostiles within a true {@code radius} sphere of {@code actor} (the helper's box is a cube). */
    private static int hostilesWithin(ServerPlayerEntity actor, double radius) {
        int count = 0;
        for (Entity hostile : BotThreatService.findHostilesAround(actor, radius)) {
            if (hostile.isAlive() && hostile.squaredDistanceTo(actor) <= radius * radius) {
                count++;
            }
        }
        return count;
    }

    /** Post-capture danger veto — identical rule to banter's. */
    static boolean groundingDangerous(SoulTypes.SituationSnapshot situation) {
        return !situation.hostiles().isEmpty() || situation.inCombat()
                || situation.breakingFree() || situation.surfaceRecoveryActive();
    }
}
