package net.wcfcarolina13.GameAI.souls;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * Post-scene side-channel clerk fallback (#54, item 192 ruling).
 *
 * <p>When a completed shared party scene had no inline {@code ##FRENS} tail ({@code outcome=absent})
 * and {@code soulStructuredOutputEnabled} is on, this service runs a separate, short JSON-only
 * extraction call in the background <em>after</em> scene delivery completes. Spoken lines see zero
 * added latency.
 *
 * <p>Concurrency and queueing are tightly bounded so background Ollama calls never pile up or
 * starve live player chat: at most one clerk call is ever in flight at a time, at most one slot is
 * ever submitted to the shared {@link SoulGenerationScheduler} (preserving Ollama's single-slot
 * GPU discipline and reporting to {@code SoulRuntime.activeGenerations()}), and at most
 * {@code maxQueued} additional scenes wait in this service's own FIFO queue (excess scenes drop
 * immediately as {@code overloaded}).
 *
 * <p>All responses pass through the exact same pure {@link SoulSideChannelOps#parse} rules and
 * {@link SoulGroupConversationService.SideChannelSink} as an inline tail, preserving every
 * Phase 3c invariant: malformed or failed clerk responses never affect a scene (#55), inferred
 * facts clamp to {@code <= 0.6} (#56), and stance deltas stay peers-only and once-per-day (#57).
 *
 * <p>Pure Java + {@code SoulModelProvider} — no Minecraft or Fabric classes, so every rule and
 * lifecycle edge is unit-testable directly under JUnit.
 */
public final class SoulSideChannelClerkService implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("frens.souls");

    /** Bounded so a runaway clerk response cannot monopolize Ollama behind live chat. */
    static final int MAX_OUTPUT_TOKENS = 180;
    /** Maximum waiting clerk jobs behind the single active job; excess drops as overloaded. */
    static final int DEFAULT_MAX_QUEUED = 4;
    /** Defensive caps on prompt transcript lines and lengths. */
    static final int MAX_PROMPT_LINES = 8;
    static final int MAX_LINE_CHARS = 240;
    static final int MAX_TRIGGER_CHARS = 240;

    private record PendingJob(SoulGroupTypes.GroupSceneTurn turn,
                              List<String> deliveredLines,
                              BooleanSupplier current,
                              Set<UUID> rosterIds,
                              long ownerRevision,
                              AtomicBoolean cancelled,
                              java.util.concurrent.atomic.AtomicReference<SoulModelProvider.Call> activeCall,
                              CompletableFuture<String> outcome) {
        UUID correlationId() {
            return turn.routingId();
        }
    }

    private final SoulGenerationScheduler scheduler;
    private final SoulModelProvider provider;
    private final String model;
    private final Duration timeout;
    private final BooleanSupplier structuredEnabled;
    private final SoulGroupConversationService.SideChannelSink sideChannel;
    private final int maxQueued;
    private final ExecutorService executor;

    private final Object lock = new Object();
    private final ArrayDeque<PendingJob> pending = new ArrayDeque<>();
    private final Map<UUID, Long> ownerRevisions = new java.util.HashMap<>();
    private PendingJob activeJob;
    private CompletableFuture<SoulTypes.ProviderResult> activeFuture;
    private boolean closed;

    /** Production constructor: owns a single daemon worker thread named {@code frens-soul-clerk}. */
    public SoulSideChannelClerkService(SoulGenerationScheduler scheduler, SoulModelProvider provider,
                                       String model, Duration timeout,
                                       BooleanSupplier structuredEnabled,
                                       SoulGroupConversationService.SideChannelSink sideChannel) {
        this(scheduler, provider, model, timeout, structuredEnabled, sideChannel,
                DEFAULT_MAX_QUEUED, newClerkExecutor());
    }

    /** Package-private test seam: injectable queue cap and executor for deterministic tests. */
    SoulSideChannelClerkService(SoulGenerationScheduler scheduler, SoulModelProvider provider,
                                String model, Duration timeout,
                                BooleanSupplier structuredEnabled,
                                SoulGroupConversationService.SideChannelSink sideChannel,
                                int maxQueued, ExecutorService executor) {
        if (maxQueued < 0) {
            throw new IllegalArgumentException("maxQueued must be >= 0");
        }
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.provider = Objects.requireNonNull(provider, "provider");
        this.model = model == null ? "" : model;
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        this.structuredEnabled = Objects.requireNonNull(structuredEnabled, "structuredEnabled");
        this.sideChannel = Objects.requireNonNull(sideChannel, "sideChannel");
        this.maxQueued = maxQueued;
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    private static ExecutorService newClerkExecutor() {
        return Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "frens-soul-clerk");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Scheduler key for a player's post-scene clerk: SYSTEM channel avoids PARTY/DM collisions. */
    static SoulTypes.ConversationKey clerkKey(UUID ownerId) {
        return new SoulTypes.ConversationKey(ownerId, ownerId, SoulTypes.Channel.SYSTEM);
    }

    /** Fire-and-forget entry point matching {@link SoulGroupConversationService.SideChannelClerk}. */
    public void schedule(SoulGroupTypes.GroupSceneTurn turn, List<String> deliveredLines,
                         BooleanSupplier current) {
        submit(turn, deliveredLines, current);
    }

    /**
     * Enqueues a post-scene clerk call without blocking the caller (server thread safe).
     *
     * @return a future completing with the outcome token ({@code applied}, {@code empty},
     *     {@code unparsed}, {@code rejected}, {@code overloaded}, {@code private},
     *     {@code disabled}, {@code cancelled}, {@code closed}, {@code skipped-empty},
     *     or {@code provider-failed:<CODE>})
     */
    CompletableFuture<String> submit(SoulGroupTypes.GroupSceneTurn turn, List<String> deliveredLines,
                                     BooleanSupplier current) {
        if (turn == null || deliveredLines == null || deliveredLines.isEmpty()) {
            UUID corr = turn == null ? null : turn.routingId();
            logClerkOutcome("skipped-empty", corr, "");
            return CompletableFuture.completedFuture("skipped-empty");
        }
        UUID correlationId = turn.routingId();
        if (!SoulPrivacyPolicy.mayDeriveSharedArtifacts(turn.privateSeedOwner())) {
            logClerkOutcome("private", correlationId, "");
            return CompletableFuture.completedFuture("private");
        }
        if (!structuredEnabled.getAsBoolean()) {
            logClerkOutcome("disabled", correlationId, "");
            return CompletableFuture.completedFuture("disabled");
        }
        BooleanSupplier gate = current == null ? () -> true : current;
        if (!gate.getAsBoolean()) {
            logClerkOutcome("cancelled", correlationId, "");
            return CompletableFuture.completedFuture("cancelled");
        }

        List<String> linesCopy = List.copyOf(deliveredLines);
        Set<UUID> rosterIds = turn.roster().stream()
                .map(SoulGroupTypes.SceneParticipant::botId)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        CompletableFuture<String> outcome = new CompletableFuture<>();
        PendingJob job;
        boolean startNow = false;
        boolean rejectClosed = false;
        boolean rejectOverloaded = false;
        int queuedDepth = 0;

        synchronized (lock) {
            if (closed) {
                rejectClosed = true;
                job = null;
            } else if (activeJob != null && pending.size() >= maxQueued) {
                rejectOverloaded = true;
                queuedDepth = pending.size();
                job = null;
            } else {
                long ownerRev = ownerRevisions.getOrDefault(turn.ownerId(), 0L);
                job = new PendingJob(turn, linesCopy, gate, rosterIds, ownerRev,
                        new AtomicBoolean(false), new java.util.concurrent.atomic.AtomicReference<>(), outcome);
                if (activeJob == null) {
                    activeJob = job;
                    startNow = true;
                } else {
                    pending.addLast(job);
                    queuedDepth = pending.size();
                }
            }
        }

        if (rejectClosed) {
            logClerkOutcome("closed", correlationId, "");
            outcome.complete("closed");
            return outcome;
        }
        if (rejectOverloaded) {
            logClerkOutcome("overloaded", correlationId, " queued=" + queuedDepth);
            outcome.complete("overloaded");
            return outcome;
        }
        if (startNow) {
            dispatchOnExecutor(job);
        } else {
            logClerkOutcome("queued", correlationId, " queued=" + queuedDepth);
        }
        return outcome;
    }

    /** Cancels any queued or in-flight clerk jobs whose roster includes {@code botId}. */
    public int cancelForBot(UUID botId) {
        Objects.requireNonNull(botId, "botId");
        return cancelMatching(job -> job.rosterIds().contains(botId), false, null);
    }

    /** Cancels any queued or in-flight clerk jobs owned by {@code playerId} (disconnect/reset). */
    public int cancelForPlayer(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        return cancelMatching(job -> playerId.equals(job.turn().ownerId()), true, playerId);
    }

    private int cancelMatching(java.util.function.Predicate<PendingJob> matches,
                               boolean bumpOwnerRev, UUID ownerId) {
        SoulModelProvider.Call callToCancel = null;
        CompletableFuture<SoulTypes.ProviderResult> activeToCancel = null;
        PendingJob activeCancelled = null;
        long invalidatedEpoch = -1L;
        List<PendingJob> queuedCancelled = new ArrayList<>();
        synchronized (lock) {
            if (bumpOwnerRev && ownerId != null) {
                invalidatedEpoch = ownerRevisions.merge(ownerId, 1L, Long::sum);
            }
            if (closed) {
                return 0;
            }
            if (activeJob != null && matches.test(activeJob)) {
                activeJob.cancelled().set(true);
                activeCancelled = activeJob;
                callToCancel = activeJob.activeCall().get();
                activeToCancel = activeFuture;
            }
            Iterator<PendingJob> it = pending.iterator();
            while (it.hasNext()) {
                PendingJob job = it.next();
                if (matches.test(job)) {
                    it.remove();
                    job.cancelled().set(true);
                    queuedCancelled.add(job);
                }
            }
        }
        if (bumpOwnerRev && ownerId != null && invalidatedEpoch > 0L) {
            scheduler.invalidate(clerkKey(ownerId), invalidatedEpoch);
        }
        if (callToCancel != null) {
            callToCancel.cancelNow();
        } else if (activeToCancel != null && !bumpOwnerRev) {
            activeToCancel.cancel(false);
        }
        for (PendingJob job : queuedCancelled) {
            logClerkOutcome("cancelled", job.correlationId(), "");
            job.outcome().complete("cancelled");
        }
        return (activeCancelled != null ? 1 : 0) + queuedCancelled.size();
    }

    /** Test seam: number of jobs waiting behind the active slot. */
    int pendingCount() {
        synchronized (lock) {
            return pending.size();
        }
    }

    /** Test seam: whether a clerk job currently holds the single active slot. */
    boolean hasActiveJob() {
        synchronized (lock) {
            return activeJob != null;
        }
    }

    /**
     * Stops accepting new clerk jobs, cancels any active or queued jobs, and shuts down the
     * background clerk executor cleanly with no leaked threads. Idempotent and non-blocking.
     */
    @Override
    public void close() {
        SoulModelProvider.Call callToCancel;
        CompletableFuture<SoulTypes.ProviderResult> activeToCancel;
        PendingJob retiredActive;
        List<PendingJob> drained;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            retiredActive = activeJob;
            callToCancel = retiredActive == null ? null : retiredActive.activeCall().get();
            activeToCancel = activeFuture;
            activeJob = null;
            activeFuture = null;
            drained = new ArrayList<>(pending);
            pending.clear();
            if (retiredActive != null) {
                retiredActive.cancelled().set(true);
            }
            for (PendingJob job : drained) {
                job.cancelled().set(true);
            }
        }
        if (callToCancel != null) {
            callToCancel.cancelNow();
        }
        if (activeToCancel != null) {
            activeToCancel.cancel(false);
        }
        if (retiredActive != null) {
            retiredActive.outcome().complete("closed");
        }
        for (PendingJob job : drained) {
            job.outcome().complete("closed");
        }
        executor.shutdownNow();
    }

    // === Execution pipeline (runs on the single daemon clerk executor) ===

    private void dispatchOnExecutor(PendingJob job) {
        try {
            executor.execute(() -> startJob(job));
        } catch (RejectedExecutionException rejected) {
            retireWithoutPump(job, "closed");
        }
    }

    private void startJob(PendingJob job) {
        try {
            if (!isJobStillActiveAndValid(job)) {
                String reason = isClosed() ? "closed"
                        : !structuredEnabled.getAsBoolean() ? "disabled" : "cancelled";
                logClerkOutcome(reason, job.correlationId(), "");
                finishAndPump(job, reason);
                return;
            }
            SoulTypes.ProviderRequest request = buildRequest(
                    job.correlationId(), model, job.turn(), job.deliveredLines(), timeout);
            CompletableFuture<SoulTypes.ProviderResult> future = scheduler.submit(
                    clerkKey(job.turn().ownerId()), job.ownerRevision(), job.rosterIds(),
                    () -> guardedCall(job, request));

            boolean cancelImmediately = false;
            SoulModelProvider.Call callToCancel = null;
            synchronized (lock) {
                if (closed || activeJob != job || job.cancelled().get()) {
                    cancelImmediately = true;
                    callToCancel = job.activeCall().get();
                } else {
                    activeFuture = future;
                }
            }
            if (cancelImmediately) {
                if (callToCancel != null) {
                    callToCancel.cancelNow();
                }
                future.cancel(false);
                String reason = isClosed() ? "closed" : "cancelled";
                logClerkOutcome(reason, job.correlationId(), "");
                finishAndPump(job, reason);
                return;
            }

            future.whenComplete((result, error) -> {
                try {
                    executor.execute(() -> handleResult(job, result, error));
                } catch (RejectedExecutionException closedWhileInFlight) {
                    retireWithoutPump(job, "closed");
                }
            });
        } catch (RuntimeException unexpected) {
            LOGGER.warn("[souls] side-channel clerk start failed correlationId={} errorClass={}",
                    job.correlationId(), unexpected.getClass().getName());
            finishAndPump(job, "provider-failed:INTERNAL");
        }
    }

    /** Runs on scheduler dispatch: a cancelled/disabled/closed clerk job never hits Ollama. */
    private SoulModelProvider.Call guardedCall(PendingJob job, SoulTypes.ProviderRequest request) {
        if (!isJobStillActiveAndValid(job)) {
            return new SoulModelProvider.Call(CompletableFuture.completedFuture(
                    new SoulTypes.ProviderResult(false, "", SoulTypes.FailureCode.CANCELLED,
                            "", "", 0L, null, null, null)), () -> { });
        }
        SoulModelProvider.Call call = provider.generate(request);
        job.activeCall().set(call);
        if (!isJobStillActiveAndValid(job)) {
            call.cancelNow();
        }
        return call;
    }

    private void handleResult(PendingJob job, SoulTypes.ProviderResult result, Throwable error) {
        String outcomeLabel = "provider-failed:INTERNAL";
        try {
            if (!isJobStillActiveAndValid(job)) {
                outcomeLabel = isClosed() ? "closed"
                        : !structuredEnabled.getAsBoolean() ? "disabled" : "cancelled";
                logClerkOutcome(outcomeLabel, job.correlationId(), "");
                return;
            }
            if (error != null || result == null) {
                outcomeLabel = "provider-failed:INTERNAL";
                logClerkOutcome(outcomeLabel, job.correlationId(), "");
                return;
            }
            if (!result.success()) {
                SoulTypes.FailureCode code = result.failureCode();
                if (code == SoulTypes.FailureCode.CANCELLED || code == SoulTypes.FailureCode.STALE_EPOCH) {
                    outcomeLabel = "cancelled";
                    logClerkOutcome(outcomeLabel, job.correlationId(), "");
                } else {
                    String name = code == null ? "INTERNAL" : code.name();
                    outcomeLabel = "provider-failed:" + name;
                    logClerkOutcome(outcomeLabel, job.correlationId(), "");
                }
                return;
            }

            String rawText = result.text() == null ? "" : result.text();
            Optional<String> extracted = extractJsonPayload(rawText);
            if (extracted.isEmpty()) {
                outcomeLabel = "empty";
                logClerkOutcome(outcomeLabel, job.correlationId(), " rawChars=" + rawText.length());
                return;
            }

            Set<String> rosterNames = new LinkedHashSet<>();
            for (SoulGroupTypes.SceneParticipant participant : job.turn().roster()) {
                rosterNames.add(participant.displayName());
            }
            SoulSideChannelOps.SideEffects effects = SoulSideChannelOps.parse(
                    extracted, rosterNames, job.turn().ownerDisplayName());
            if (effects.unparsed()) {
                outcomeLabel = "unparsed";
                logClerkOutcome(outcomeLabel, job.correlationId(), " rawChars=" + rawText.length());
                return;
            }
            if (effects.isEmpty()) {
                outcomeLabel = "empty";
                logClerkOutcome(outcomeLabel, job.correlationId(), " rawChars=" + rawText.length());
                return;
            }
            int stanceSeen = effects.stanceDeltas().size() + effects.droppedStance();
            int factsSeen = effects.facts().size() + effects.droppedFacts();
            int totalDropped = effects.droppedStance() + effects.droppedFacts();
            if (effects.stanceDeltas().isEmpty() && effects.facts().isEmpty()) {
                outcomeLabel = "rejected";
                logClerkOutcome(outcomeLabel, job.correlationId(),
                        " stance=0/" + stanceSeen + " facts=0/" + factsSeen + " dropped=" + totalDropped);
                return;
            }
            sideChannel.applyIfCurrent(job.turn(), effects, () -> isJobCurrentForApply(job));
            outcomeLabel = "applied";
            logClerkOutcome(outcomeLabel, job.correlationId(),
                    " stance=" + effects.stanceDeltas().size() + "/" + stanceSeen
                            + " facts=" + effects.facts().size() + "/" + factsSeen
                            + " dropped=" + totalDropped);
        } catch (RuntimeException unexpected) {
            LOGGER.warn("[souls] side-channel clerk processing failed correlationId={} errorClass={}",
                    job.correlationId(), unexpected.getClass().getName());
            outcomeLabel = "provider-failed:INTERNAL";
        } finally {
            finishAndPump(job, outcomeLabel);
        }
    }

    private void finishAndPump(PendingJob finished, String outcomeLabel) {
        PendingJob next = null;
        synchronized (lock) {
            if (activeJob == finished) {
                activeJob = null;
                activeFuture = null;
                if (!closed && !pending.isEmpty()) {
                    next = pending.removeFirst();
                    activeJob = next;
                }
            }
        }
        finished.outcome().complete(outcomeLabel);
        if (next != null) {
            dispatchOnExecutor(next);
        }
    }

    private void retireWithoutPump(PendingJob job, String outcomeLabel) {
        synchronized (lock) {
            if (activeJob == job) {
                activeJob = null;
                activeFuture = null;
            }
        }
        job.outcome().complete(outcomeLabel);
    }

    private boolean isClosed() {
        synchronized (lock) {
            return closed;
        }
    }

    private boolean isJobStillActiveAndValid(PendingJob job) {
        synchronized (lock) {
            if (closed || activeJob != job || job.cancelled().get()) {
                return false;
            }
            if (ownerRevisions.getOrDefault(job.turn().ownerId(), 0L) != job.ownerRevision()) {
                return false;
            }
        }
        return structuredEnabled.getAsBoolean() && job.current().getAsBoolean();
    }

    /**
     * Validity check used across the async hop to the server thread inside
     * {@link SoulGroupConversationService.SideChannelSink#applyIfCurrent}. Does not require
     * {@code activeJob == job} because this runs after the clerk slot has already moved on.
     */
    private boolean isJobCurrentForApply(PendingJob job) {
        synchronized (lock) {
            if (closed || job.cancelled().get()) {
                return false;
            }
            if (ownerRevisions.getOrDefault(job.turn().ownerId(), 0L) != job.ownerRevision()) {
                return false;
            }
        }
        return structuredEnabled.getAsBoolean() && job.current().getAsBoolean();
    }

    // === Pure prompt assembly and JSON extraction (unit-tested directly) ===

    /**
     * Builds the compact, non-roleplay clerk request from the completed party scene.
     * Deliberately short and JSON-only so small local models (e.g. {@code llama3.1:8b}) return
     * valid {@link SoulSideChannelOps} JSON without extra prose.
     */
    static SoulTypes.ProviderRequest buildRequest(UUID correlationId, String model,
                                                  SoulGroupTypes.GroupSceneTurn turn,
                                                  List<String> deliveredLines, Duration timeout) {
        String system = String.join("\n",
                "You are a structured memory clerk for a Minecraft companion party.",
                "Read the completed party scene and output ONLY one compact JSON object capturing clear facts or peer-attitude shifts from the scene.",
                "Schema: {\"stance\":{\"<bot>\":{\"warmth\":1,\"friction\":0,\"curiosity\":0}},\"facts\":[[\"<subject>\",\"<RELATION>\",\"<short object>\",0.6]]}",
                "Rules:",
                "- Reply with ONLY valid JSON (no markdown fences, no commentary, no extra text).",
                "- \"stance\": ONLY bots listed in Roster (NEVER the player). Keys must match exact Roster names. Allowed axes: warmth, friction, curiosity. Values must be integer -1, 0, or 1. Omit unchanged axes.",
                "- \"facts\": at most " + SoulSideChannelOps.MAX_FACTS
                        + " tuples [subject, relation, object, confidence]. Subject must be an exact name from Allowed subjects or \"the world\".",
                "- Allowed relations: LIKES, DISLIKES, FEARS, GOOD_AT, BAD_AT, PROMISED, WANTS, CALLS.",
                "- Object must be a short phrase (under 40 characters, no '|' character). Confidence must be a number from 0.1 to 0.6.",
                "- Only include facts or stance shifts clearly shown in the scene. Never invent details.",
                "- If nothing changed, reply with {\"stance\":{},\"facts\":[]}.");

        List<String> rosterNames = new ArrayList<>(turn.roster().size());
        for (SoulGroupTypes.SceneParticipant participant : turn.roster()) {
            if (participant.displayName() != null && !participant.displayName().isBlank()) {
                rosterNames.add(participant.displayName());
            }
        }
        List<String> allowedSubjects = new ArrayList<>(rosterNames);
        if (turn.ownerDisplayName() != null && !turn.ownerDisplayName().isBlank()) {
            allowedSubjects.add(turn.ownerDisplayName());
        }
        allowedSubjects.add(SoulSideChannelOps.WORLD_SUBJECT);

        StringBuilder user = new StringBuilder();
        user.append("Player: ").append(turn.ownerDisplayName()).append('\n');
        if (rosterNames.size() <= 1) {
            user.append("Roster (legal stance targets): none (single companion)\n");
        } else {
            user.append("Roster (legal stance targets): ").append(String.join(", ", rosterNames)).append('\n');
        }
        user.append("Allowed subjects: ").append(String.join(", ", allowedSubjects)).append('\n');
        String trigger = truncate(turn.playerMessage(), MAX_TRIGGER_CHARS);
        if (!trigger.isEmpty()) {
            if (turn.kind().isNarratorSeeded()) {
                user.append("Scene cue: ").append(trigger).append('\n');
            } else {
                user.append("Trigger: ").append(turn.ownerDisplayName()).append(": ").append(trigger).append('\n');
            }
        }
        user.append("Scene transcript:\n");
        int limit = Math.min(deliveredLines.size(), MAX_PROMPT_LINES);
        for (int i = 0; i < limit; i++) {
            String line = truncate(deliveredLines.get(i), MAX_LINE_CHARS);
            if (!line.isEmpty()) {
                user.append(line).append('\n');
            }
        }

        List<SoulTypes.Message> messages = List.of(
                new SoulTypes.Message(SoulTypes.Role.SYSTEM, system),
                new SoulTypes.Message(SoulTypes.Role.USER, user.toString().trim()));
        return new SoulTypes.ProviderRequest(correlationId, model, messages, timeout, MAX_OUTPUT_TOKENS);
    }

    /**
     * Extracts a candidate JSON object from raw clerk model output.
     *
     * <p>Tolerates markdown code fences ({@code ```json ... ```}), an echoed {@code ##FRENS}
     * prefix, or brief wrapper prose around one balanced {@code {...}} object. Blank input yields
     * {@link Optional#empty()}; non-blank non-JSON text is returned as-is so
     * {@link SoulSideChannelOps#parse} classifies it as {@code unparsed} rather than silently
     * treating malformed output as empty.
     */
    static Optional<String> extractJsonPayload(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String text = raw.trim();
        // Strip leading/trailing markdown code fence if the whole response is fenced.
        if (text.startsWith("```")) {
            int firstNewline = text.indexOf('\n');
            if (firstNewline >= 0) {
                text = text.substring(firstNewline + 1).trim();
                if (text.endsWith("```")) {
                    text = text.substring(0, text.length() - 3).trim();
                }
            }
        }
        // Strip an echoed ##FRENS sentinel prefix if the model copied it.
        if (text.regionMatches(true, 0, SoulGroupResponseValidator.SIDE_CHANNEL_SENTINEL, 0,
                SoulGroupResponseValidator.SIDE_CHANNEL_SENTINEL.length())) {
            text = text.substring(SoulGroupResponseValidator.SIDE_CHANNEL_SENTINEL.length()).trim();
        }
        if (text.isEmpty()) {
            return Optional.empty();
        }
        if (text.startsWith("{") && text.endsWith("}")) {
            return Optional.of(text);
        }
        String balanced = findFirstJsonObject(text);
        return Optional.of(balanced != null ? balanced : text);
    }

    /** Finds the first balanced {@code {...}} slice, respecting JSON string escapes; null if none. */
    private static String findFirstJsonObject(String text) {
        int start = text.indexOf('{');
        if (start < 0) {
            return null;
        }
        int depth = 0;
        boolean inString = false;
        boolean escape = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escape) {
                    escape = false;
                } else if (c == '\\') {
                    escape = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return text.substring(start, i + 1);
                }
            }
        }
        return null;
    }

    private static String truncate(String raw, int maxChars) {
        if (raw == null) {
            return "";
        }
        String flat = raw.replace('\r', ' ').replace('\n', ' ').trim();
        return flat.length() <= maxChars ? flat : flat.substring(0, maxChars).trim();
    }

    private static void logClerkOutcome(String outcome, UUID correlationId, String detail) {
        LOGGER.info("[souls] side-channel clerk outcome={} correlationId={}{}",
                outcome, correlationId, detail);
    }
}
