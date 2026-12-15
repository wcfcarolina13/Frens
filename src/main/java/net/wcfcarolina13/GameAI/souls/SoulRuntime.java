package net.wcfcarolina13.GameAI.souls;

import com.fasterxml.jackson.databind.ObjectMapper;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.WorldSavePath;
import net.wcfcarolina13.FilingSystem.ManualConfig;
import net.wcfcarolina13.GameAI.souls.voice.DreamsleeveVoiceEngine;
import net.wcfcarolina13.GameAI.souls.voice.PiperVoiceEngine;
import net.wcfcarolina13.GameAI.souls.voice.PocketVoiceEngine;
import net.wcfcarolina13.GameAI.souls.voice.SoulVoiceEngine;
import net.wcfcarolina13.GameAI.souls.voice.SoulVoiceGate;
import net.wcfcarolina13.GameAI.souls.voice.SoulVoiceService;
import net.wcfcarolina13.GameAI.souls.voice.SoulVoiceSettings;
import net.wcfcarolina13.network.SoulVoicePayload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

/**
 * One per-{@link MinecraftServer} soul-communication runtime.
 *
 * <p>Owns the world-local {@link SoulStore}, the async index preload that gates readiness, and
 * the current generation pipeline — a {@link SoulSettings} snapshot bundled with the
 * {@link SoulModelProvider}, {@link SoulGenerationScheduler}, and {@link SoulConversationService}
 * built from it. The pipeline is replaced as one atomic unit by {@link #reloadSettings}, which
 * always rebuilds it (even when the new settings are disabled or invalid) so storage/status stay
 * backed by a consistent object graph at all times; only {@link #isConversationEnabled()} gates
 * whether it is ever actually used to generate a reply. {@link #isReady()} gates a second,
 * independent concern: whether {@link #preloadIndex()} has finished warming
 * {@link SoulStore#cachedState(UUID)}, so a router built on top of this class always has a
 * deterministic "still loading" answer instead of racing a legacy fallback.
 *
 * <p>Exactly one instance is installed at a time, tracked in a static {@link AtomicReference} —
 * mirroring the rest of the mod's per-server singleton services ({@code BotRegistry},
 * {@code TaskService}, ...) rather than being threaded explicitly through every call site.
 * {@link #start} and {@link #stop} are the only production callers that touch that static slot;
 * {@link #installForTest} exists purely so a unit test can exercise {@link #stop} without a real
 * {@link MinecraftServer}.
 *
 * <p>This class takes {@link MinecraftServer} and {@link ManualConfig} only as method parameters
 * (plus the instance-scoped {@link #server} handle {@link #start} records for the Phase 2 mind
 * hooks — never static state), and never references {@code Frens} — so neither it nor its test
 * ever trips {@code Frens}'s static initializer, which fails outside a running game (see
 * {@code SoulConversationService}'s Javadoc for the same rule).
 */
public final class SoulRuntime {

    // A dedicated logger (never Frens.LOGGER) -- see the class Javadoc above.
    private static final Logger LOGGER = LoggerFactory.getLogger("frens.souls");

    private static final AtomicReference<SoulRuntime> INSTANCE = new AtomicReference<>();

    /** Inert placeholder used only by the test-seam constructor, which never has a real server. */
    private static final SoulConversationService.Delivery NO_OP_DELIVERY = new SoulConversationService.Delivery() {
        @Override
        public CompletableFuture<Boolean> deliverReply(SoulTypes.AcceptedTurn turn, SoulTypes.TurnToken token,
                                                         String text) {
            return CompletableFuture.completedFuture(false);
        }

        @Override
        public void deliverStatus(UUID playerId, String text) {
            // No real server to deliver to outside production -- intentionally inert.
        }
    };

    private record Pipeline(SoulSettings settings, SoulModelProvider provider,
                             SoulGenerationScheduler scheduler,
                             SoulConversationService conversationService,
                             SoulVoiceService voice,
                             SoulGroupConversationService groupService,
                             SoulSideChannelClerkService sideChannelClerk,
                             SoulMemoryDigestService digest) {
    }

    /** Public API contract consumed by later tasks' chat/command routing. */
    public record Status(boolean systemEnabled, boolean settingsValid, boolean ready,
                          String provider, String model, String ollamaHost, boolean providerHealthy,
                          int queueDepth, UUID botId, String profileId,
                          boolean profileActive, long conversationEpoch) {
    }

    private final SoulStore store;
    /** Party-channel transcripts — a second SoulStore rooted at {@code <world>/frens/party/v1}.
     *  The test seam aliases it to {@code store}; only {@link #start} opens the real party root. */
    private final SoulStore partyStore;
    private final SoulConversationService.Delivery delivery;
    private final SoulVoiceService.VoiceDelivery voiceDelivery;
    private final SoulPromptAssembler promptAssembler = new SoulPromptAssembler();
    private final SoulResponseValidator validator = new SoulResponseValidator();
    // Phase 3b: the BELIEFS block is gated on a live config read, so /bot soul relations on|off
    // lands at the next scene with no pipeline reload.
    private final SoulGroupPromptAssembler groupPromptAssembler = new SoulGroupPromptAssembler(
            this::cachedMind,
            () -> {
                net.wcfcarolina13.FilingSystem.ManualConfig cfg = net.wcfcarolina13.Frens.CONFIG;
                return cfg != null && cfg.isSoulRelationsEnabled();
            },
            // Phase 3c: the optional ##FRENS contract paragraph and the raised token cap.
            () -> {
                net.wcfcarolina13.FilingSystem.ManualConfig cfg = net.wcfcarolina13.Frens.CONFIG;
                return cfg != null && cfg.isSoulStructuredOutputEnabled();
            });
    private final SoulGroupResponseValidator groupValidator = new SoulGroupResponseValidator();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AtomicReference<Pipeline> pipelineRef;
    private final AtomicBoolean ready = new AtomicBoolean(false);
    private volatile SoulVoiceSettings voiceSettings = SoulVoiceSettings.from(null);
    /** Scene playback machine; production-only (created by {@link #start}), null in the test seam. */
    private volatile GroupScenePlayback scenePlayback;
    /** Autonomous banter scheduler; production-only, null in the test seam. */
    private volatile SoulBanterDirector banterDirector;
    /** Ambient/local-chat scheduler; production-only, null in the test seam. */
    private volatile SoulLocalDirector localDirector;
    /**
     * DM follow-up window (addressee rule R1). Present in both constructors; opened from the
     * {@link #submitTurn} completion hook (store executor thread, map operations only) and read by
     * the server-thread chat callback through {@link #dmFollowUp(UUID)}.
     */
    private final SoulDmFollowUpWindow dmFollowUp = new SoulDmFollowUpWindow(System::currentTimeMillis);
    /**
     * The server this runtime was started against ({@code null} under the test seam). Read only
     * on the server thread by the Phase 2 mind hooks: player names for consolidation, the bot's
     * world day, and the periodic open-thread sweep.
     */
    private volatile MinecraftServer server;
    private long mindTick;

    // Serializes every pipeline-lifecycle transition (reload, reset's invalidation read, and
    // shutdown) against this one instance's own `stopped` flag. Without it, `stop()` reading and
    // closing "the current pipeline" and `reloadSettings()` swapping in a brand-new one are two
    // unsynchronized read-modify-write sequences on the same `pipelineRef` -- either can win the
    // race to actually be "current" after the other's close, leaking whichever pipeline object
    // never gets closed. Every method that touches `pipelineRef` for anything but a plain,
    // point-in-time read (`reloadSettings`, `reset`'s invalidation, `shutdown`) takes this lock;
    // cheap, non-blocking, no I/O ever happens while holding it.
    private final Object lifecycleLock = new Object();
    private volatile boolean stopped;

    /**
     * Package-private test seam: wires a fully-formed pipeline directly instead of going through
     * {@link #buildPipeline}, so a test can inject mocks for {@code provider}/{@code scheduler}/
     * {@code conversationService}. Delivery defaults to an inert no-op since production delivery
     * is only ever built by {@link #start} against a real {@link MinecraftServer}.
     */
    SoulRuntime(SoulSettings settings, SoulStore store, SoulModelProvider provider,
                SoulGenerationScheduler scheduler, SoulConversationService conversationService) {
        this.store = Objects.requireNonNull(store, "store");
        // Test seam only: no world root exists here, so the party store aliases the DM store.
        // Group turns still fail closed in this configuration (see submitGroupTurn).
        this.partyStore = store;
        this.delivery = NO_OP_DELIVERY;
        this.voiceDelivery = (playerId, correlationId, botId, mode, sampleRate, chunks, groupId, segmentIndex) -> { };
        this.pipelineRef = new AtomicReference<>(new Pipeline(
                Objects.requireNonNull(settings, "settings"),
                Objects.requireNonNull(provider, "provider"),
                Objects.requireNonNull(scheduler, "scheduler"),
                Objects.requireNonNull(conversationService, "conversationService"),
                SoulVoiceService.disabled(),
                null,
                null,
                null));
    }

    private SoulRuntime(SoulSettings initialSettings, SoulVoiceSettings initialVoiceSettings, SoulStore store,
                         SoulStore partyStore, SoulConversationService.Delivery delivery,
                         SoulVoiceService.VoiceDelivery voiceDelivery) {
        this.store = Objects.requireNonNull(store, "store");
        this.partyStore = Objects.requireNonNull(partyStore, "partyStore");
        this.delivery = Objects.requireNonNull(delivery, "delivery");
        this.voiceDelivery = Objects.requireNonNull(voiceDelivery, "voiceDelivery");
        this.voiceSettings = Objects.requireNonNull(initialVoiceSettings, "voiceSettings");
        this.pipelineRef = new AtomicReference<>(buildPipeline(initialSettings, initialVoiceSettings));
    }

    // === Static lifecycle ===

    /**
     * Installs one runtime for {@code server}: derives {@link SoulSettings} from {@code config},
     * opens the world-local {@link SoulStore} (creating no directories yet), and kicks off an
     * async {@link #preloadIndex()}. Any previously installed runtime is stopped first, so a
     * repeated {@code start} (e.g. an integrated-server world reload re-firing
     * {@code SERVER_STARTED}) never leaks the prior session's executors.
     */
    public static void start(MinecraftServer server, ManualConfig config) {
        Objects.requireNonNull(server, "server");
        stop();
        try {
            SoulProfileRegistry.loadBuiltIns();
            SoulSettings settings = SoulSettings.from(config);
            SoulVoiceSettings voiceSettings = SoulVoiceSettings.from(config);
            Path worldRoot = server.getSavePath(WorldSavePath.ROOT);
            SoulStore store = new SoulStore(worldRoot);
            SoulStore partyStore = SoulStore.openAt(
                    worldRoot.resolve("frens").resolve("party").resolve("v1"));
            // Soul replies never consult the Scripted Text master (Bradley's ruling
            // 2026-08-25, now the lane rule): a direct conversation is SOUL-lane text and
            // Soul Chat itself is its only switch. The textEnabled seam in
            // SoulMessageDelivery stays available for a future per-category text menu.
            SoulConversationService.Delivery delivery = new SoulMessageDelivery(server,
                    new SoulMessageDelivery.ProductionDeliveryGuard(server, store,
                            () -> current().map(SoulRuntime::isMasterEnabled).orElse(false)));

            SoulVoiceService.VoiceDelivery voiceDelivery = (playerId, correlationId, botId, mode, sampleRate, chunks, groupId, segmentIndex) ->
                    server.execute(() -> {
                        net.minecraft.server.network.ServerPlayerEntity player =
                                server.getPlayerManager().getPlayer(playerId);
                        if (player == null) {
                            return;
                        }
                        byte modeByte = mode == SoulVoiceGate.Mode.POSITIONAL
                                ? SoulVoicePayload.MODE_POSITIONAL : SoulVoicePayload.MODE_RADIO;
                        for (int i = 0; i < chunks.size(); i++) {
                            ServerPlayNetworking.send(player, new SoulVoicePayload(
                                    correlationId, botId, modeByte, sampleRate, i, chunks.size(), chunks.get(i),
                                    groupId, segmentIndex));
                        }
                    });

            SoulRuntime runtime = new SoulRuntime(settings, voiceSettings, store, partyStore,
                    delivery, voiceDelivery);
            runtime.server = server;
            // Ambient surfaces for BANTER/WORK/LOCAL scenes belong to the SOUL lane only
            // (2026-08-29 lane separation, second pass): the Scripted Text/Voice masters and
            // their Adv category masks govern pre-baked lines and nothing else. Soul text is
            // open whenever Soul Chat is on; soul audio whenever Soul Voice is on. PLAYER
            // scenes ignore these (a direct conversation always shows).
            java.util.function.BooleanSupplier ambientTextOpen = () -> {
                ManualConfig cfg = net.wcfcarolina13.Frens.CONFIG;
                return cfg == null || cfg.isSoulsEnabled();
            };
            java.util.function.BooleanSupplier ambientVoiceOpen = () -> {
                ManualConfig cfg = net.wcfcarolina13.Frens.CONFIG;
                return cfg == null || cfg.isSoulVoiceEnabled();
            };

            // The playback machine reads the CURRENT pipeline's voice/group service through the
            // runtime, so a settings reload swapping the pipeline never leaves it holding a
            // closed voice engine or a displaced group service.
            runtime.scenePlayback = new GroupScenePlayback(server,
                    () -> runtime.pipelineRef.get().voice(), voiceDelivery,
                    new GroupScenePlayback.LineCommitter() {
                        @Override
                        public void commitLine(SoulTypes.TurnToken token, int participantIndex,
                                                String taggedLine, UUID privateTo) {
                            SoulGroupConversationService groupService =
                                    runtime.pipelineRef.get().groupService();
                            if (groupService != null) {
                                groupService.commitLine(token, participantIndex, taggedLine, privateTo);
                            }
                        }

                        @Override
                        public void sceneFinished(SoulTypes.TurnToken token, int deliveredLines,
                                                   int totalLines) {
                            SoulGroupConversationService groupService =
                                    runtime.pipelineRef.get().groupService();
                            if (groupService != null) {
                                groupService.sceneFinished(token, deliveredLines, totalLines);
                            }
                        }

                        @Override
                        public void sceneDelivered(SoulGroupTypes.GroupSceneTurn turn,
                                                    int deliveredLines, int lastSpeakerIndex,
                                                    List<SoulGroupTypes.SceneLine> delivered,
                                                    UUID privateSeedOwner) {
                            runtime.noteSceneDeliveredForMind(turn, lastSpeakerIndex, delivered,
                                    privateSeedOwner);
                            SoulLocalDirector local = runtime.localDirector;
                            if (local == null || turn.roster().isEmpty()) {
                                return;
                            }
                            if (turn.kind() == SoulGroupTypes.SceneKind.LOCAL) {
                                // Always notify the director for a LOCAL scene, even with zero
                                // deliveries (fix round 1 FIX 2) -- noteSceneDelivered itself decides
                                // whether to open a window; deliveredLines == 0 (generation failed, or
                                // muted on every surface) still consumes the pending-continuation flag
                                // so it never outlives its own scene, but never opens a window.
                                local.noteSceneDelivered(turn.ownerId(), turn.roster().get(0).botId(),
                                        deliveredLines);
                            } else if (SoulLocalDirector.shouldOpenEngagementWindow(turn.kind(),
                                    turn.addressPlayer(), deliveredLines, lastSpeakerIndex)) {
                                // Engagement spec §5: a banter scene that spoke to the player opens
                                // the reply window for its last delivered speaker.
                                local.noteEngagementDelivered(turn.ownerId(),
                                        turn.roster().get(lastSpeakerIndex).botId());
                            }
                        }
                    }, ambientTextOpen, ambientVoiceOpen);
            runtime.banterDirector = new SoulBanterDirector(runtime, server,
                    () -> {
                        ManualConfig cfg = net.wcfcarolina13.Frens.CONFIG;
                        return cfg != null && cfg.isSoulBanterEnabled();
                    },
                    () -> {
                        ManualConfig cfg = net.wcfcarolina13.Frens.CONFIG;
                        return cfg != null && cfg.isSoulBanterActiveEnabled();
                    },
                    () -> {
                        ManualConfig cfg = net.wcfcarolina13.Frens.CONFIG;
                        return cfg != null && cfg.isSoulRelationsEnabled();
                    },
                    ambientTextOpen, ambientVoiceOpen,
                    srv -> net.wcfcarolina13.GameAI.BotEventHandler.getRegisteredBots(srv),
                    // "Working" = a skill ticket is open, or the bot is actively following a player.
                    bot -> net.wcfcarolina13.GameAI.services.TaskService.hasActiveTask(bot.getUuid())
                            || net.wcfcarolina13.GameAI.BotEventHandler.isFollowingPlayer(bot),
                    () -> {
                        ManualConfig cfg = net.wcfcarolina13.Frens.CONFIG;
                        return cfg == null ? 50 : cfg.getSoulBanterIdleRate();
                    },
                    () -> {
                        ManualConfig cfg = net.wcfcarolina13.Frens.CONFIG;
                        return cfg == null ? 50 : cfg.getSoulBanterActiveRate();
                    },
                    System::currentTimeMillis, new java.util.Random());
            runtime.localDirector = new SoulLocalDirector(runtime, server,
                    () -> {
                        ManualConfig cfg = net.wcfcarolina13.Frens.CONFIG;
                        return cfg != null && cfg.isSoulLocalChatEnabled();
                    },
                    ambientTextOpen, ambientVoiceOpen,
                    srv -> net.wcfcarolina13.GameAI.BotEventHandler.getRegisteredBots(srv),
                    () -> {
                        ManualConfig cfg = net.wcfcarolina13.Frens.CONFIG;
                        return cfg == null ? 50 : cfg.getSoulLocalRate();
                    },
                    System::currentTimeMillis, new java.util.Random());
            INSTANCE.set(runtime);
            runtime.preloadIndex().exceptionally(ex -> {
                LOGGER.warn("[souls] index preload failed: {}", ex.toString());
                return null;
            });
            LOGGER.info("[souls] runtime started; masterEnabled={} settingsValid={}",
                    settings.enabled(), settings.valid());
        } catch (RuntimeException ex) {
            LOGGER.error("[souls] failed to start soul runtime", ex);
        }
    }

    /**
     * Cancels the current pipeline's in-flight/queued generation, closes its provider, and closes
     * the world-local store's writer -- then clears the installed runtime. Every step is
     * fire-and-forget (no {@code awaitTermination}, no blocking I/O wait), so this is always safe
     * to call from the server thread during {@code SERVER_STOPPING}. Idempotent: a second call
     * with nothing installed is a no-op.
     */
    /**
     * Player-activity notes for Option C awareness. Static facades so Frens' event hooks stay
     * one-liners; no-ops cost a map put even when souls are disabled (negligible, and keeps the
     * hooks free of runtime-presence branching).
     */
    public static void notePlayerBlockBreak(net.minecraft.server.network.ServerPlayerEntity player,
                                            net.minecraft.block.BlockState state) {
        try {
            SoulPlayerActivity.noteBlockBreak(player.getUuid(),
                    state.getBlock().getName().getString(), System.currentTimeMillis());
        } catch (Throwable ignored) {
        }
    }

    public static void notePlayerAttack(net.minecraft.server.network.ServerPlayerEntity player,
                                        net.minecraft.entity.Entity target) {
        try {
            SoulPlayerActivity.noteAttack(player.getUuid(),
                    target.getName().getString(), System.currentTimeMillis());
        } catch (Throwable ignored) {
        }
    }

    /** Capture-side peek at cached knowledge memory; empty when souls are off or not yet loaded. */
    static Optional<SoulTypes.KnowledgeMemory> peekKnowledgeMemory(UUID botId) {
        SoulRuntime runtime = INSTANCE.get();
        return runtime == null ? Optional.empty() : runtime.store.cachedKnowledgeMemory(botId);
    }

    /** Fire-and-forget removal of disproven remembered places. */
    static void disprovePlaces(UUID botId, java.util.Set<String> positionKeys) {
        SoulRuntime runtime = INSTANCE.get();
        if (runtime != null && !positionKeys.isEmpty()) {
            runtime.store.removePlaces(botId, positionKeys).exceptionally(ex -> null);
        }
    }

    public static void stop() {
        SoulRuntime runtime = INSTANCE.getAndSet(null);
        if (runtime == null) {
            return;
        }
        runtime.shutdown();
    }

    public static Optional<SoulRuntime> current() {
        return Optional.ofNullable(INSTANCE.get());
    }

    /**
     * Stable cross-mod probe: soul generation calls currently queued or active, 0 when the
     * runtime is not running. LoadGoverner reflects this exact static signature
     * ({@code com.stoneba.loadgoverner.integrations.FrensSoulProbe}) to hold a mitigation-stage
     * floor while an LLM generation contends with the game for the GPU — do not rename or change
     * the signature without updating that probe. Same plain-read discipline as
     * {@link #isMasterEnabled()}: no lock, cheap enough for a once-per-second poll.
     */
    public static int activeGenerations() {
        SoulRuntime runtime = INSTANCE.get();
        if (runtime == null) {
            return 0;
        }
        Pipeline pipeline = runtime.pipelineRef.get();
        // Include active TTS renders: the synthesis window (8-10s on Metal) starts AFTER the
        // LLM scheduler frees its slot, and it is the heaviest GPU contention of the whole
        // turn — without this the LoadGoverner floor dropped exactly when it mattered most.
        // Playing group scenes count too: their per-line renders arrive in bursts across the
        // whole playback window, and the floor must hold between lines as well.
        GroupScenePlayback playback = runtime.scenePlayback;
        int activeScenes = playback == null ? 0 : playback.activeSceneCount();
        return pipeline.scheduler().inFlightCount() + pipeline.voice().activeSyntheses() + activeScenes;
    }

    /** Package-private test seam: installs {@code runtime} without going through {@link #start}. */
    static void installForTest(SoulRuntime runtime) {
        INSTANCE.set(runtime);
    }

    private void shutdown() {
        synchronized (lifecycleLock) {
            if (stopped) {
                // Only the static stop() calls this, and it already dedupes via
                // INSTANCE.getAndSet(null) -- this guard is a defensive invariant, not a live
                // race, but keeps shutdown() itself idempotent if that ever changes.
                return;
            }
            stopped = true;
            closePipeline(pipelineRef.get());
        }
        GroupScenePlayback playback = scenePlayback;
        if (playback != null) {
            playback.cancelAll();
        }
        // Both of these are process-wide statics (unlike localDirector's per-player maps, which
        // are instance state on this runtime and are simply discarded with it), so they need an
        // explicit sweep here or they outlive the world that filled them.
        SoulLocalMemory.clear();
        SoulPlayerActivity.clear();
        store.close();
        if (partyStore != store) {
            partyStore.close();
        }
    }

    // === Readiness / status flags ===

    public boolean isMasterEnabled() {
        return pipelineRef.get().settings().enabled();
    }

    public boolean isConversationEnabled() {
        SoulSettings settings = pipelineRef.get().settings();
        return settings.enabled() && settings.valid();
    }

    /** Whether {@link #preloadIndex()} has completed at least once. */
    public boolean isReady() {
        return ready.get();
    }

    /** Whether it is currently safe to actually dispatch a generation call. */
    public boolean pipelineAvailable() {
        return isConversationEnabled() && isReady();
    }

    public String safeValidationError() {
        return pipelineRef.get().settings().validationError();
    }

    /**
     * Submits {@code turn} to the currently installed pipeline's {@link SoulConversationService}.
     *
     * <p>Reads {@link #pipelineRef} at call time, the same plain-read discipline
     * {@link #isMasterEnabled()}/{@link #safeValidationError()} already use -- this is
     * deliberately <em>not</em> taken under {@link #lifecycleLock}, since holding that lock across
     * an actual submit (which schedules async work) would serialize unrelated turns against every
     * lifecycle transition for no benefit. A submit racing a concurrent {@code stop()}/
     * {@code reloadSettings()} lands on whichever pipeline was current at the moment of this read;
     * the queued/active call itself is still safely torn down by that pipeline's own
     * {@code close()} (see {@link SoulGenerationScheduler#close()}) if it loses the race.
     *
     * <p>Fails closed with {@link SoulConversationService.Submission#FAILED} -- without touching
     * the pipeline at all -- when the runtime is stopped or the current settings are not enabled
     * and valid; a caller in either state has nothing live to submit to.
     */
    public CompletableFuture<SoulConversationService.Submission> submitTurn(SoulTypes.AcceptedTurn turn) {
        Objects.requireNonNull(turn, "turn");
        if (stopped || !isConversationEnabled()) {
            return CompletableFuture.completedFuture(SoulConversationService.Submission.FAILED);
        }
        noteThreadAnswered(turn.key().botId());
        boolean direct = turn.key().channel() == SoulTypes.Channel.DIRECT;
        if (direct) {
            dmFollowUp.noteSubmitted(turn.key().playerId(), turn.key().botId(), turn.routingId());
        }
        CompletableFuture<SoulConversationService.Submission> outcome =
                pipelineRef.get().conversationService().submit(turn);
        if (direct && outcome != null) {
            // DELIVERED completes only after the private send succeeded (SoulConversationService
            // commitSpoken), on the store executor -- map operations only from here.
            outcome.whenComplete((submission, error) -> {
                if (error == null && submission == SoulConversationService.Submission.DELIVERED
                        && dmFollowUp.noteDelivered(turn.key().playerId(), turn.key().botId(),
                                turn.routingId())) {
                    LOGGER.debug("[souls] dm follow-up window open player={} bot={} routingId={}",
                            turn.key().playerId(), turn.key().botId(), turn.routingId());
                }
            });
        }
        return outcome;
    }

    /**
     * The player's open DM follow-up window (a soul DM reply was delivered to them within the
     * last {@link SoulDmFollowUpWindow#WINDOW_MS}), or empty -- also when no runtime is running.
     */
    public static Optional<SoulDmFollowUpWindow.Open> dmFollowUp(UUID playerId) {
        SoulRuntime runtime = INSTANCE.get();
        return runtime == null ? Optional.empty() : runtime.dmFollowUp.current(playerId);
    }

    /**
     * Failure release for a director's pending-scene floor reservation. Goes through the group
     * service's guarded release so it cannot drop another scene's reservation for the same owner
     * (#59 review). With no group service there is no other scene, so it releases directly.
     */
    public void releaseScenePendingFloor(UUID ownerId) {
        SoulGroupConversationService groupService = pipelineRef.get().groupService();
        if (groupService != null) {
            groupService.releaseFloorUnlessBusy(ownerId);
        } else {
            net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService.releasePending(ownerId);
        }
    }

    /**
     * Submits a group-scene turn to the currently installed pipeline's group service. Same
     * plain-read discipline and fail-closed shape as {@link #submitTurn}; additionally fails
     * closed when no group service exists (the test-seam pipeline, or no playback machine).
     */
    public CompletableFuture<SoulGroupConversationService.Submission> submitGroupTurn(
            SoulGroupTypes.GroupSceneTurn turn) {
        Objects.requireNonNull(turn, "turn");
        if (stopped || !isConversationEnabled()) {
            return CompletableFuture.completedFuture(SoulGroupConversationService.Submission.FAILED);
        }
        SoulGroupConversationService groupService = pipelineRef.get().groupService();
        if (groupService == null || scenePlayback == null) {
            return CompletableFuture.completedFuture(SoulGroupConversationService.Submission.FAILED);
        }
        if (turn.kind() == SoulGroupTypes.SceneKind.PLAYER) {
            // The player spoke to the party: every roster bot's open threads count as answered.
            for (SoulGroupTypes.SceneParticipant participant : turn.roster()) {
                noteThreadAnswered(participant.botId());
            }
            // A real conversation re-arms both ambient cooldowns — they yield to the player.
            SoulBanterDirector banter = banterDirector;
            if (banter != null) {
                banter.notePlayerScene(turn.ownerId());
            }
            SoulLocalDirector local = localDirector;
            if (local != null) {
                local.notePlayerScene(turn.ownerId());
            }
        } else if (turn.kind() == SoulGroupTypes.SceneKind.LOCAL) {
            SoulBanterDirector banter = banterDirector;
            if (banter != null) {
                banter.notePlayerScene(turn.ownerId());
            }
        } else if (turn.kind() == SoulGroupTypes.SceneKind.BANTER
                || turn.kind() == SoulGroupTypes.SceneKind.WORK) {
            SoulLocalDirector local = localDirector;
            if (local != null) {
                local.notePlayerScene(turn.ownerId());
            }
        }
        return groupService.submit(turn);
    }

    /**
     * Banter-director budget probe: true only when no soul generation or TTS render is active
     * anywhere AND no scene is playing for {@code ownerId} — an autonomous scene never queues
     * behind anything (banter spec §3 item 3).
     */
    boolean isSceneBudgetFree(UUID ownerId) {
        if (activeGenerations() > 0) {
            return false;
        }
        GroupScenePlayback playback = scenePlayback;
        return playback == null || !playback.hasActiveScene(ownerId);
    }

    /** Banter seed input: a bot's recent witnessed events from the DM store's per-bot journal. */
    CompletableFuture<List<SoulTypes.SoulEvent>> recentEventsForBanter(UUID botId, int maxRecords) {
        return store.recentEvents(botId, maxRecords);
    }

    /**
     * Archives and bumps the actor's party-channel epoch, cancels any playing scene, and
     * invalidates queued/in-flight scene generations — the party-channel analogue of
     * {@link #reset}, with the same current-pipeline-under-lock invalidation rule.
     */
    public CompletableFuture<Long> resetParty(UUID ownerId) {
        Objects.requireNonNull(ownerId, "ownerId");
        SoulTypes.ConversationKey key = SoulGroupTypes.partyKey(ownerId);
        GroupScenePlayback playback = scenePlayback;
        if (playback != null) {
            playback.cancelOwner(ownerId);
        }
        return partyStore.archiveAndReset(key).whenComplete((newEpoch, err) -> {
            if (err == null) {
                synchronized (lifecycleLock) {
                    Pipeline pipeline = pipelineRef.get();
                    if (pipeline.sideChannelClerk() != null) {
                        pipeline.sideChannelClerk().cancelForPlayer(ownerId);
                    }
                    SoulGroupConversationService groupService = pipeline.groupService();
                    if (groupService != null) {
                        groupService.invalidate(key, newEpoch);
                    }
                }
            }
        });
    }

    /**
     * Server-tick facade for scene playback, registered on END_SERVER_TICK by {@code Frens}.
     * Cheap no-op when no runtime is installed or no scene is active.
     */
    public static void tickScenes(MinecraftServer server) {
        SoulRuntime runtime = INSTANCE.get();
        if (runtime == null) {
            return;
        }
        GroupScenePlayback playback = runtime.scenePlayback;
        if (playback != null) {
            playback.tick();
        }
        SoulBanterDirector director = runtime.banterDirector;
        if (director != null) {
            director.tick();
        }
        runtime.migrateLegacyBindings(server);
        runtime.prewarmVoices(server);
        SoulLocalDirector local = runtime.localDirector;
        if (local != null) {
            local.tick();
        }
        runtime.sweepThreads();
    }

    /**
     * Quiet-window signal for the banter director: notes a player's public chat line. Static
     * facade so the Frens chat callback stays a one-liner; safe no-op on any failure. Every
     * typed line — plain chat, DM turns, group-scene triggers — arrives through that callback,
     * so one timestamp covers all "the player is actively conversing" cases.
     */
    public static void notePlayerChat(net.minecraft.server.network.ServerPlayerEntity player) {
        try {
            if (player != null) {
                SoulPlayerActivity.noteChat(player.getUuid(), System.currentTimeMillis());
            }
        } catch (Throwable ignored) {
        }
    }

    /** Field-test levers for {@code /bot soul banter|local now}. */
    public void primeBanter(UUID playerId) {
        SoulBanterDirector director = banterDirector;
        if (director != null) {
            director.primeNow(playerId);
        }
    }

    public void primeLocal(UUID playerId) {
        SoulLocalDirector director = localDirector;
        if (director != null) {
            director.primeNow(playerId);
        }
    }

    /** For {@code /bot soul banter status}. */
    public String banterStatus(UUID playerId) {
        SoulBanterDirector director = banterDirector;
        return director == null ? "Banter director not running." : director.statusFor(playerId);
    }

    /**
     * Records one unaddressed chat line into the overhear ring and offers it to the local
     * director. Observational only — this never consumes the chat line (local-chat spec §3).
     */
    public static void noteUnaddressedChat(net.minecraft.server.network.ServerPlayerEntity player,
                                            String line) {
        try {
            SoulRuntime runtime = INSTANCE.get();
            if (runtime == null || player == null || line == null || line.isBlank()) {
                return;
            }
            ManualConfig cfg = net.wcfcarolina13.Frens.CONFIG;
            if (cfg == null || !cfg.isSoulLocalChatEnabled()) {
                return; // gated at the write: nothing recorded, nothing to read
            }
            SoulLocalDirector director = runtime.localDirector;
            if (director != null) {
                director.noteUnaddressedChat(player, line);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * An explicit address closes any open reply window (local-chat spec §7) and the DM follow-up
     * window -- a DM this address starts reopens the latter once its reply is delivered.
     */
    public static void noteAddressedChat(net.minecraft.server.network.ServerPlayerEntity player) {
        try {
            SoulRuntime runtime = INSTANCE.get();
            if (runtime != null && player != null) {
                runtime.dmFollowUp.close(player.getUuid());
                SoulLocalDirector director = runtime.localDirector;
                if (director != null) {
                    director.noteAddressedChat(player.getUuid());
                }
                // Ontology Phase 2: an addressed line answers the open threads of every
                // registered bot with an active profile (bots are not owner-keyed here).
                for (UUID botId : net.wcfcarolina13.GameAI.services.BotRegistry.ids()) {
                    if (runtime.hasActiveProfile(botId)) {
                        runtime.noteThreadAnswered(botId);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * A line addressed to another online human (addressee rule R3): closes the ambient reply
     * window and the DM follow-up window, and nothing else. Unlike {@link #noteAddressedChat} it
     * does not mark any bot's open threads answered -- the player was talking to someone else.
     */
    public static void noteOtherAddresseeChat(net.minecraft.server.network.ServerPlayerEntity player) {
        try {
            SoulRuntime runtime = INSTANCE.get();
            if (runtime != null && player != null) {
                runtime.dmFollowUp.close(player.getUuid());
                SoulLocalDirector director = runtime.localDirector;
                if (director != null) {
                    director.noteAddressedChat(player.getUuid());
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Disconnect-time cleanup for every piece of per-player soul state:
     * <ul>
     *   <li>the overheard-chat ring ({@link SoulLocalMemory#forget});</li>
     *   <li>the player's observed activity and chat recency ({@link SoulPlayerActivity#forget}) —
     *       process-wide statics that otherwise grow one entry per player forever and hand a
     *       rejoining player their own stale timestamps;</li>
     *   <li>the local director's per-player state — cooldown, verdict/score history, reply
     *       window, pending-continuation flag ({@link SoulLocalDirector#forget}) — which holds
     *       the player's last chat line and open reply window;</li>
     *   <li>the DM follow-up window and pending DM id ({@link SoulDmFollowUpWindow#close}).</li>
     * </ul>
     */
    public static void forgetPlayer(UUID playerId) {
        try {
            SoulLocalMemory.forget(playerId);
            SoulPlayerActivity.forget(playerId);
            SoulRuntime runtime = INSTANCE.get();
            if (runtime != null) {
                runtime.dmFollowUp.close(playerId);
                SoulLocalDirector director = runtime.localDirector;
                if (director != null) {
                    director.forget(playerId);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** For {@code /bot soul local status}. */
    public String localStatus(UUID playerId) {
        SoulLocalDirector director = localDirector;
        return director == null ? "Local chat director not running." : director.statusFor(playerId);
    }

    // === Store passthroughs ===

    public Optional<SoulTypes.SoulState> cachedState(UUID botId) {
        return store.cachedState(botId);
    }

    public boolean hasActiveProfile(UUID botId) {
        return store.cachedState(botId)
                .map(state -> state.active() && !state.profileId().isBlank())
                .orElse(false);
    }

    // === mind.json (ontology Phase 2) — cached reads, fire-and-forget writes ===

    /** Last loaded/saved mind for {@code botId}; empty until the store has touched it. */
    public Optional<SoulTypes.SoulMind> cachedMind(UUID botId) {
        return store.cachedMind(botId);
    }

    /**
     * One relation fact as an English clause, for {@code /bot soul beliefs}. Public passthrough
     * because {@link SoulRelationOps} is package-private by design (pure rules, no callers
     * outside this package).
     */
    public static String renderRelation(SoulTypes.RelationFact fact) {
        return SoulRelationOps.render(fact);
    }

    /** Case-insensitive (subject, relation, object) identity — the same triple {@code merge} uses. */
    private static String relationKey(SoulTypes.RelationFact fact) {
        return fact.subject().toLowerCase(java.util.Locale.ROOT) + "\u0000" + fact.relation().name()
                + "\u0000" + fact.object().toLowerCase(java.util.Locale.ROOT);
    }

    /** Cached minds for a roster, in roster order; a bot with no cached mind yields an empty one. */
    List<SoulTypes.SoulMind> mindsFor(List<UUID> botIds) {
        List<SoulTypes.SoulMind> out = new ArrayList<>(botIds.size());
        for (UUID botId : botIds) {
            out.add(store.cachedMind(botId).orElseGet(SoulTypes.SoulMind::empty));
        }
        return out;
    }

    /** Applies one pure rule to every roster bot's mind on the store thread; failures are logged. */
    void updateMinds(List<UUID> botIds, UnaryOperator<SoulTypes.SoulMind> update) {
        for (UUID botId : botIds) {
            updateMind(botId, update);
        }
    }

    private void updateMind(UUID botId, UnaryOperator<SoulTypes.SoulMind> update) {
        store.updateMind(botId, update).exceptionally(ex -> {
            LOGGER.warn("[souls] mind update failed for bot {}: {}", botId, ex.toString());
            return null;
        });
    }

    /** The player answered this bot (DM turn, party turn, or addressed chat): threads close. */
    void noteThreadAnswered(UUID botId) {
        if (botId == null || store.cachedMind(botId).map(m -> m.threads().isEmpty()).orElse(true)) {
            return; // nothing open — skip the store round-trip
        }
        updateMind(botId, SoulMindOps::markAnswered);
    }

    /**
     * Day rollover (server thread, from {@link SoulEventObserver}): consolidates the journal
     * since the last consolidation into day memories, decays the stance, then trims the journal
     * and runs the player-memory digest. Player and bot names are captured here so the store
     * thread never touches entities.
     */
    public void onNewDay(UUID botId, int day, String biome) {
        Objects.requireNonNull(botId, "botId");
        Map<UUID, String> names = new HashMap<>();
        Map<UUID, String> digestNames = new HashMap<>();
        MinecraftServer srv = server;
        String botName = "the bot";
        if (srv != null) {
            for (net.minecraft.server.network.ServerPlayerEntity online : srv.getPlayerManager().getPlayerList()) {
                names.put(online.getUuid(), online.getName().getString());
                // Bots are ServerPlayerEntities too. Mind consolidation still wants their names
                // (it narrates who did what), but the digest treats a named id as a SUBJECT to
                // remember things about, so registered bots are held out of the digest's map.
                if (!net.wcfcarolina13.GameAI.BotEventHandler.isRegisteredBot(online)) {
                    digestNames.put(online.getUuid(), online.getName().getString());
                }
            }
            net.minecraft.server.network.ServerPlayerEntity bot = srv.getPlayerManager().getPlayer(botId);
            if (bot != null) {
                botName = bot.getName().getString();
            }
        }
        String digestBotName = botName;
        // Phase 3b: relation facts are OFF unless explicitly enabled; read live so the switch
        // lands at the next day rollover with no pipeline reload.
        net.wcfcarolina13.FilingSystem.ManualConfig relationCfg = net.wcfcarolina13.Frens.CONFIG;
        boolean relationsEnabled = relationCfg != null && relationCfg.isSoulRelationsEnabled();
        // Triples held before the fold, so "added" counts facts that are actually new rather than
        // the net size change — a day that adds one belief while another decays away is still 1.
        java.util.Set<String> relationsBefore = store.cachedMind(botId)
                .map(m -> m.relations().stream().map(SoulRuntime::relationKey)
                        .collect(java.util.stream.Collectors.toCollection(HashSet::new)))
                .orElseGet(HashSet::new);
        long lastMs = store.cachedMind(botId).map(SoulTypes.SoulMind::lastConsolidatedAtMs).orElse(0L);
        Instant since = lastMs <= 0L ? Instant.EPOCH : Instant.ofEpochMilli(lastMs);
        store.eventsSince(botId, since)
                .thenCompose(events -> store.updateMind(botId, m -> SoulMindOps.consolidate(
                        m, events, day, biome, id -> names.getOrDefault(id, "someone"),
                        System.currentTimeMillis(), digestBotName, relationsEnabled)))
                .thenCompose(mind -> store.trimEvents(botId, 200).thenApply(trimmed -> mind))
                .thenCompose(mind -> {
                    SoulMemoryDigestService d = pipelineRef.get().digest();
                    return d == null ? CompletableFuture.completedFuture(mind)
                            : d.digest(botId, digestBotName, day, digestNames).thenApply(v -> mind);
                })
                .thenAccept(mind -> {
                    LOGGER.info("[souls] mind consolidated bot={} day={} memories={}",
                            botId, day, mind.memories().size());
                    int added = (int) mind.relations().stream()
                            .map(SoulRuntime::relationKey)
                            .filter(key -> !relationsBefore.contains(key))
                            .count();
                    if (added > 0) {
                        LOGGER.info("[souls] relations bot={} added={} total={}",
                                digestBotName, added, mind.relations().size());
                    }
                })
                .exceptionally(ex -> {
                    LOGGER.warn("[souls] day consolidation failed for bot {} day {}: {}",
                            botId, day, ex.toString());
                    return null;
                });
    }

    /** Every 600 ticks: open threads past their TTL flip to expired (exasperation +1 each). */
    private void sweepThreads() {
        if (++mindTick % 600 != 0) {
            return;
        }
        long now = System.currentTimeMillis();
        for (UUID botId : net.wcfcarolina13.GameAI.services.BotRegistry.ids()) {
            Optional<SoulTypes.SoulMind> mind = store.cachedMind(botId);
            if (mind.isEmpty()) {
                continue;
            }
            boolean due = mind.get().threads().stream()
                    .anyMatch(t -> !t.expired() && now - t.askedAtMs() > SoulMindOps.THREAD_TTL_MS);
            if (due) {
                updateMind(botId, m -> SoulMindOps.expireThreads(m, now));
            }
        }
    }

    /**
     * Every bot in the roster folds this scene into its peer stances (conversation ontology
     * Phase 3a). Called on the server thread; the rule itself is pure and runs on the store
     * thread inside {@code updateMind}, with the change log emitted in the completion callback.
     */
    private void notePeerStances(SoulGroupTypes.GroupSceneTurn turn, List<SoulGroupTypes.SceneLine> delivered) {
        if (delivered == null || delivered.isEmpty() || turn.roster().size() < 2) {
            return;
        }
        List<String> names = new ArrayList<>(turn.roster().size());
        List<UUID> ids = new ArrayList<>(turn.roster().size());
        for (SoulGroupTypes.SceneParticipant participant : turn.roster()) {
            names.add(participant.displayName());
            ids.add(participant.botId());
        }
        for (int i = 0; i < ids.size(); i++) {
            UUID botId = ids.get(i);
            if (botId == null) {
                continue;
            }
            final int selfIndex = i;
            final int day = currentDay(botId);
            final String selfName = names.get(i);
            // The update lambda stays pure: it only captures the mind it was handed. The R8 log
            // is hoisted into the completion callback, which runs on the store thread (never the
            // server thread) and never blocks.
            java.util.concurrent.atomic.AtomicReference<SoulTypes.SoulMind> before =
                    new java.util.concurrent.atomic.AtomicReference<>();
            store.updateMind(botId, m -> {
                before.set(m);
                return SoulMindOps.notePeerScene(m, selfIndex, names, ids, delivered, day, turn.speechAct());
            }).thenAccept(next -> {
                SoulTypes.SoulMind prev = before.get();
                if (prev != null && prev != next) {
                    logPeerStanceChanges(selfName, names, ids, prev, next);
                }
            }).exceptionally(ex -> {
                LOGGER.warn("[souls] peer stance update failed for {}", botId, ex);
                return null;
            });
        }
    }

    private void logPeerStanceChanges(String selfName, List<String> names, List<UUID> ids,
                                      SoulTypes.SoulMind before, SoulTypes.SoulMind after) {
        for (int p = 0; p < ids.size(); p++) {
            UUID peerId = ids.get(p);
            SoulTypes.PeerStance now = peerId == null ? null : after.peerStances().get(peerId);
            if (now == null || now.equals(before.peerStances().get(peerId))) {
                continue;
            }
            SoulTypes.Stance s = now.stance();
            LOGGER.info("[souls] peer stance bot={} peer={} trust={} exasperation={} curiosity={}",
                    selfName, names.get(p), s.trust(), s.exasperation(), s.curiosity());
        }
    }

    /**
     * Narrator-seeded scenes only: a closing line that asks the player something becomes an
     * open thread on its speaker (see {@link SoulMindOps#extractQuestion}).
     *
     * <p>1.1.224 privacy: a privately seeded scene derives neither threads nor peer stances —
     * both are read back by every later shared prompt (OPEN THREADS, CURRENT STATE).
     */
    private void noteSceneDeliveredForMind(SoulGroupTypes.GroupSceneTurn turn, int lastSpeakerIndex,
                                           List<SoulGroupTypes.SceneLine> delivered,
                                           UUID privateSeedOwner) {
        if (!SoulPrivacyPolicy.mayDeriveSharedArtifacts(privateSeedOwner)) {
            LOGGER.debug("[souls] private-seeded scene: skipped thread/side-channel correlationId={}",
                    turn.routingId());
            return;
        }
        notePeerStances(turn, delivered);
        if (!turn.kind().isNarratorSeeded() || lastSpeakerIndex < 0 || delivered == null
                || delivered.isEmpty() || lastSpeakerIndex >= turn.roster().size()) {
            return;
        }
        SoulGroupTypes.SceneLine last = delivered.get(delivered.size() - 1);
        Optional<String> question = SoulMindOps.extractQuestion(last.text(), turn.ownerDisplayName(),
                turn.addressPlayer());
        if (question.isEmpty()) {
            return;
        }
        UUID asker = turn.roster().get(lastSpeakerIndex).botId();
        long now = System.currentTimeMillis();
        updateMind(asker, m -> SoulMindOps.openThread(m,
                new SoulTypes.OpenThread(asker, question.get(), now, false)));
    }

    /**
     * Phase 3c: fold one scene's structured side channel into the roster's minds.
     *
     * <p>Called on a provider-future WORKER thread, so it hops to the server thread first — that
     * is where {@link #currentDay} may read the player manager — and the mind write itself then
     * runs on the store executor inside {@code updateMind}, exactly like {@code notePeerStances}.
     *
     * <p>Every accepted fact goes to EVERY roster bot (all of them heard the scene) as
     * {@code INFERRED}; a stance delta goes to every roster bot OTHER than its target, so no bot
     * ever forms a stance toward itself and {@code playerStance} is never touched.
     */
    private void applySideChannel(SoulGroupTypes.GroupSceneTurn turn,
                                  SoulSideChannelOps.SideEffects effects) {
        applySideChannel(turn, effects, () -> true);
    }

    private void applySideChannel(SoulGroupTypes.GroupSceneTurn turn,
                                  SoulSideChannelOps.SideEffects effects,
                                  java.util.function.BooleanSupplier current) {
        MinecraftServer srv = server;
        if (srv == null || effects == null || turn == null) {
            return;
        }
        srv.execute(() -> {
            if (current.getAsBoolean()) {
                applySideChannelOnServer(turn, effects);
            }
        });
    }

    private void applySideChannelOnServer(SoulGroupTypes.GroupSceneTurn turn,
                                          SoulSideChannelOps.SideEffects effects) {
        List<String> names = new ArrayList<>(turn.roster().size());
        List<UUID> ids = new ArrayList<>(turn.roster().size());
        for (SoulGroupTypes.SceneParticipant participant : turn.roster()) {
            names.add(participant.displayName());
            ids.add(participant.botId());
        }
        // normalise() re-checks the subject against the same allow-list the parser used; the
        // owner is a legal fact subject even though they are never a stance target.
        java.util.Set<String> allowedSubjects = new java.util.LinkedHashSet<>(names);
        if (turn.ownerDisplayName() != null && !turn.ownerDisplayName().isBlank()) {
            allowedSubjects.add(turn.ownerDisplayName());
        }
        // Facts are RELATION storage — the same gate the deterministic producers respect. Stance
        // deltas are plain peer-stance state and stay ungated (1.1.214 review #2).
        net.wcfcarolina13.FilingSystem.ManualConfig relCfg = net.wcfcarolina13.Frens.CONFIG;
        boolean relationsEnabled = relCfg != null && relCfg.isSoulRelationsEnabled();
        int factsSkipped = 0;
        for (int i = 0; i < ids.size(); i++) {
            UUID botId = ids.get(i);
            if (botId == null) {
                continue;
            }
            final int day = currentDay(botId);
            if (day < 0) {
                // Bot despawned between the worker parse and this hop: a fact merged at day=-1
                // would poison recency scoring, and the stance per-day guard is meaningless.
                LOGGER.debug("[souls] side-channel skipped bot={} reason=day-unresolved", botId);
                continue;
            }
            List<SoulTypes.RelationFact> facts = new ArrayList<>();
            if (relationsEnabled) {
                for (SoulSideChannelOps.FactCandidate candidate : effects.facts()) {
                    SoulRelationOps.normalise(candidate.subject(), candidate.relation(), candidate.object(),
                                    candidate.confidence(), SoulTypes.RelationSource.INFERRED, day,
                                    SoulSideChannelOps.FACT_SALIENCE, allowedSubjects)
                            .ifPresent(facts::add);
                }
            } else {
                factsSkipped += effects.facts().size();
            }
            List<SoulSideChannelOps.StanceDelta> deltas = new ArrayList<>();
            List<UUID> targets = new ArrayList<>();
            for (SoulSideChannelOps.StanceDelta delta : effects.stanceDeltas()) {
                int peerIndex = indexOfName(names, delta.peerName());
                if (peerIndex < 0 || peerIndex == i || ids.get(peerIndex) == null) {
                    continue; // never a stance toward yourself, never toward a non-participant
                }
                deltas.add(delta);
                targets.add(ids.get(peerIndex));
            }
            if (facts.isEmpty() && deltas.isEmpty()) {
                continue;
            }
            final String selfName = names.get(i);
            java.util.concurrent.atomic.AtomicReference<SoulTypes.SoulMind> before =
                    new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.atomic.AtomicInteger stanceApplied =
                    new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger stanceDayGuarded =
                    new java.util.concurrent.atomic.AtomicInteger();
            store.updateMind(botId, m -> {
                before.set(m);
                SoulTypes.SoulMind next = m;
                for (SoulTypes.RelationFact fact : facts) {
                    next = SoulMindOps.withRelations(next, SoulRelationOps.merge(next.relations(), fact));
                }
                int applied = 0;
                int guarded = 0;
                for (int d = 0; d < deltas.size(); d++) {
                    SoulTypes.SoulMind bumped = SoulMindOps.bumpPeerStance(next, targets.get(d),
                            deltas.get(d).axis(), deltas.get(d).delta(), day);
                    if (bumped != next) {
                        applied++;
                    } else {
                        guarded++;
                    }
                    next = bumped;
                }
                stanceApplied.set(applied);
                stanceDayGuarded.set(guarded);
                return next;
            }).thenAccept(next -> {
                SoulTypes.SoulMind prev = before.get();
                if (prev != null && prev != next) {
                    logPeerStanceChanges(selfName, names, ids, prev, next);
                }
                LOGGER.info("[souls] side-channel mind-updated bot={} day={} facts={} stanceApplied={} stanceDayGuarded={}",
                        selfName, day, facts.size(), stanceApplied.get(), stanceDayGuarded.get());
                for (SoulTypes.RelationFact fact : facts) {
                    if (next != null && next.relations().stream().anyMatch(r ->
                            r.subject().equalsIgnoreCase(fact.subject())
                                    && r.relation() == fact.relation()
                                    && r.object().equalsIgnoreCase(fact.object()))) {
                        LOGGER.info("[souls] side-channel belief bot={} subject={} relation={} confidence={} source={} day={}",
                                selfName, fact.subject(), fact.relation(), fact.confidence(), fact.source(), fact.day());
                    }
                }
            }).exceptionally(ex -> {
                LOGGER.warn("[souls] side-channel mind update failed for {}", botId, ex);
                return null;
            });
        }
        if (factsSkipped > 0) {
            // Counted, not silent: an install with structured output on but relations off would
            // otherwise see "facts=n/n" in the service log and no trace of them being discarded.
            LOGGER.info("[souls] side-channel factsSkipped={} reason=soulRelationsEnabled=false",
                    factsSkipped);
        }
    }

    /** Case-insensitive display-name lookup, the same match {@code notePeerStances} relies on. */
    private static int indexOfName(List<String> names, String candidate) {
        if (candidate == null) {
            return -1;
        }
        for (int i = 0; i < names.size(); i++) {
            if (names.get(i) != null && names.get(i).equalsIgnoreCase(candidate)) {
                return i;
            }
        }
        return -1;
    }

    /** The bot's Minecraft day from its world (server thread), else the mind's last known day. */
    private int currentDay(UUID botId) {
        MinecraftServer srv = server;
        if (srv != null) {
            net.minecraft.server.network.ServerPlayerEntity bot = srv.getPlayerManager().getPlayer(botId);
            if (bot != null) {
                return (int) (bot.getEntityWorld().getTimeOfDay() / 24000L);
            }
        }
        return store.cachedMind(botId).map(SoulTypes.SoulMind::lastDay).orElse(-1);
    }

    public CompletableFuture<Void> preloadIndex() {
        return store.preloadIndex().whenComplete((v, err) -> {
            if (err != null) {
                LOGGER.warn("[souls] preloadIndex failed: {}", err.toString());
            }
            ready.set(true);
        });
    }

    // === Settings reload ===

    /**
     * Rebuilds the pipeline from {@code config} and atomically swaps it in, then cancels/closes
     * the previous scheduler and provider. Runs the same way regardless of whether the new
     * settings are enabled/valid -- only {@link #isConversationEnabled()} gates whether the new
     * pipeline is ever actually used to generate a reply.
     *
     * <p>Reload and shutdown share {@link #lifecycleLock}, including construction, so unchanged
     * voice services can be transferred without shutdown closing them in between. Model-only
     * changes keep the voice worker and engine warm. Construction does not run inference.
     */
    public CompletableFuture<Void> reloadSettings(ManualConfig config) {
        SoulSettings newSettings = SoulSettings.from(config);
        SoulVoiceSettings newVoiceSettings = SoulVoiceSettings.from(config);
        synchronized (lifecycleLock) {
            if (stopped) {
                return CompletableFuture.completedFuture(null);
            }
            Pipeline previous = pipelineRef.get();
            SoulVoiceService voice = voiceSettings.equals(newVoiceSettings)
                    && previous.voice().engineAlive()
                    ? previous.voice() : buildVoiceService(newVoiceSettings);
            Pipeline built = buildPipeline(newSettings, voice);
            voiceSettings = newVoiceSettings;
            closePipeline(pipelineRef.getAndSet(built), voice);
        }
        return CompletableFuture.completedFuture(null);
    }

    private Pipeline buildPipeline(SoulSettings settings, SoulVoiceSettings voiceSettings) {
        return buildPipeline(settings, buildVoiceService(voiceSettings));
    }

    private Pipeline buildPipeline(SoulSettings settings, SoulVoiceService voice) {
        warnIfNonLocalOllamaHost(settings);
        SoulModelProvider provider =
                new OllamaSoulProvider(settings.ollamaBaseUri(), settings.model(), objectMapper);
        SoulGenerationScheduler scheduler = new SoulGenerationScheduler(1, settings.queueCapacity());
        SoulConversationService conversationService = new SoulConversationService(
                store, promptAssembler, scheduler, provider, validator, delivery, settings, voice);
        java.util.function.BooleanSupplier structuredSupplier = () -> {
            ManualConfig cfg = net.wcfcarolina13.Frens.CONFIG;
            return cfg != null && cfg.isSoulStructuredOutputEnabled();
        };
        SoulGroupConversationService.SideChannelSink sideChannelSink =
                new SoulGroupConversationService.SideChannelSink() {
                    @Override
                    public void apply(SoulGroupTypes.GroupSceneTurn turn, SoulSideChannelOps.SideEffects effects) {
                        applySideChannel(turn, effects);
                    }

                    @Override
                    public void applyIfCurrent(SoulGroupTypes.GroupSceneTurn turn,
                                               SoulSideChannelOps.SideEffects effects,
                                               java.util.function.BooleanSupplier current) {
                        applySideChannel(turn, effects, current);
                    }
                };
        SoulSideChannelClerkService sideChannelClerk = new SoulSideChannelClerkService(
                scheduler, provider, settings.model(), settings.timeout(),
                structuredSupplier, sideChannelSink);
        SoulGroupConversationService groupService = new SoulGroupConversationService(
                partyStore, groupPromptAssembler, scheduler, provider, groupValidator, settings,
                new SoulGroupConversationService.ScenePlayer() {
                    @Override
                    public boolean enqueue(GroupScenePlayback.PlayableScene scene) {
                        GroupScenePlayback playback = scenePlayback;
                        return playback != null && playback.enqueue(scene);
                    }

                    @Override
                    public boolean hasActiveScene(UUID ownerId) {
                        GroupScenePlayback playback = scenePlayback;
                        return playback != null && playback.hasActiveScene(ownerId);
                    }
                },
                delivery::deliverStatus,
                // Phase 3d novelty rejection: live read, OFF unless explicitly enabled.
                () -> {
                    ManualConfig cfg = net.wcfcarolina13.Frens.CONFIG;
                    return cfg != null && cfg.isSoulNoveltyRejectionEnabled();
                },
                // Phase 3c structured side channel: live read, OFF unless explicitly enabled.
                structuredSupplier,
                sideChannelSink,
                sideChannelClerk::schedule);
        // Live supplier like the banter switch above: /bot soul digest on|off takes effect on the
        // next day rollover with no pipeline reload. Absent config = on (the field default).
        SoulMemoryDigestService digest = new SoulMemoryDigestService(
                store, partyStore, scheduler, provider, settings.model(), settings.timeout(),
                () -> {
                    ManualConfig cfg = net.wcfcarolina13.Frens.CONFIG;
                    return cfg == null || cfg.isSoulMemoryDigestEnabled();
                });
        return new Pipeline(settings, provider, scheduler, conversationService, voice, groupService,
                sideChannelClerk, digest);
    }

    /** Case-insensitive lookup of a non-empty voice assignment keyed by bot name or profile id. */
    public static ManualConfig.SoulVoiceAssignment assignmentFor(ManualConfig cfg, String key) {
        if (cfg == null || key == null || key.isBlank()) {
            return null;
        }
        for (Map.Entry<String, ManualConfig.SoulVoiceAssignment> e : cfg.getSoulProfileVoices().entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key.trim())
                    && e.getValue() != null && !e.getValue().isEmpty()) {
                return e.getValue();
            }
        }
        return null;
    }

    public static SoulTypes.VoiceSpec toSpec(ManualConfig.SoulVoiceAssignment a) {
        return new SoulTypes.VoiceSpec(a.getVoice(), a.getSpeaker(), a.getRefAudio(), a.getRefText());
    }

    private SoulVoiceService buildVoiceService(SoulVoiceSettings voiceSettings) {
        if (!voiceSettings.enabled() || !voiceSettings.valid()) {
            return SoulVoiceService.disabled();
        }
        try {
            // Per-bot voices: a config assignment wins, then the profile's authored "voice"
            // block, then the global settings the engine was built with.
            java.util.function.Function<SoulTypes.VoiceKey, SoulTypes.VoiceSpec> voiceResolver = key -> {
                ManualConfig cfg = net.wcfcarolina13.Frens.CONFIG;
                if (cfg != null) {
                    ManualConfig.SoulVoiceAssignment byBot = assignmentFor(cfg, key.botName());
                    if (byBot != null) {
                        return toSpec(byBot);
                    }
                    ManualConfig.SoulVoiceAssignment byProfile = assignmentFor(cfg, key.profileId());
                    if (byProfile != null) {
                        return toSpec(byProfile);
                    }
                }
                return SoulProfileRegistry.voiceFor(key.profileId());
            };
            SoulVoiceEngine engine = switch (voiceSettings.engine()) {
                case SoulVoiceSettings.ENGINE_DREAMSLEEVE -> new DreamsleeveVoiceEngine(
                        voiceSettings.dreamsleeveDir(), voiceSettings.refAudio(),
                        voiceSettings.refText(), voiceSettings.synthTimeoutMs(), voiceResolver);
                case SoulVoiceSettings.ENGINE_POCKET -> new PocketVoiceEngine(
                        voiceSettings.pocketDir(), voiceSettings.pocketVoice(),
                        voiceSettings.synthTimeoutMs(), voiceResolver);
                case SoulVoiceSettings.ENGINE_PIPER -> new PiperVoiceEngine(voiceSettings.piperBinary(),
                        voiceSettings.voiceModel(), voiceSettings.synthTimeoutMs(), voiceResolver);
                default -> throw new IllegalStateException("unknown soul voice engine: " + voiceSettings.engine());
            };
            // Soul Voice is the only master over soul TTS (the Scripted Voice master governs
            // pre-baked audio only — lane separation, 2026-08-29). Read live so a toggle flip
            // applies to the next line without a pipeline rebuild.
            return new SoulVoiceService(voiceSettings, engine, voiceDelivery, () -> {
                ManualConfig cfg = net.wcfcarolina13.Frens.CONFIG;
                return cfg == null || cfg.isSoulVoiceEnabled();
            });
        } catch (Exception ex) {
            LOGGER.warn("[souls] tts engine unavailable, voice disabled: {}", ex.toString());
            return SoulVoiceService.disabled();
        }
    }

    /**
     * Logs one warning when {@code settings} are enabled and valid but the configured Ollama host
     * is not local -- soul turns (private player chat plus game-context facts) would then leave
     * this machine over the network. Silent for disabled/invalid settings, since nothing is ever
     * dispatched in that case regardless of host.
     */
    private static void warnIfNonLocalOllamaHost(SoulSettings settings) {
        if (!settings.enabled() || !settings.valid()) {
            return;
        }
        String hostPort = formatHostPort(settings.ollamaBaseUri());
        if (!isLoopbackHost(settings.ollamaBaseUri().getHost())) {
            LOGGER.warn("[souls] Soul conversations will be sent to non-local Ollama host {} -- "
                    + "private chat and game context leave this machine.", hostPort);
        }
    }

    private static boolean isLoopbackHost(String host) {
        if (host == null) {
            return false;
        }
        String normalized = host.toLowerCase(Locale.ROOT);
        return normalized.equals("127.0.0.1") || normalized.equals("localhost")
                || normalized.equals("::1") || normalized.equals("[::1]");
    }

    /** {@code host[:port]} only -- never the scheme, path, or any credentials. */
    private static String formatHostPort(URI uri) {
        if (uri == null || uri.getHost() == null) {
            return "";
        }
        return uri.getPort() >= 0 ? uri.getHost() + ":" + uri.getPort() : uri.getHost();
    }

    private void closePipeline(Pipeline pipeline) {
        closePipeline(pipeline, null);
    }

    private void closePipeline(Pipeline pipeline, SoulVoiceService retainedVoice) {
        if (pipeline == null) {
            return;
        }
        if (pipeline.groupService() != null) {
            pipeline.groupService().close();
        }
        if (pipeline.sideChannelClerk() != null) {
            try {
                pipeline.sideChannelClerk().close();
            } catch (RuntimeException ex) {
                LOGGER.warn("[souls] side-channel clerk close failed: {}", ex.toString());
            }
        }
        try {
            pipeline.scheduler().close();
        } catch (RuntimeException ex) {
            LOGGER.warn("[souls] scheduler close failed: {}", ex.toString());
        }
        try {
            pipeline.provider().close();
        } catch (RuntimeException ex) {
            LOGGER.warn("[souls] provider close failed: {}", ex.toString());
        }
        try {
            if (pipeline.voice() != retainedVoice) {
                pipeline.voice().close();
            }
        } catch (RuntimeException ex) {
            LOGGER.warn("[souls] voice close failed: {}", ex.toString());
        }
    }

    // === Profile / activation / reset ===

    public CompletableFuture<SoulTypes.SoulState> bindJake(UUID botId) {
        return bindProfile(botId, "frens:jake");
    }

    private final java.util.Set<UUID> bindingChecked = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private long bindingTick;

    /**
     * Once per bot per runtime: a bot whose name has its OWN registered profile but whose
     * persisted state still says {@code frens:jake} (bound before bob.json shipped in 1.1.184)
     * is rebound. Field 2026-08-29: Bob kept Jake's persona AND Jake's voice for that reason.
     */
    void migrateLegacyBindings(MinecraftServer server) {
        if (++bindingTick % 100 != 0 || server == null) {
            return;
        }
        for (net.minecraft.server.network.ServerPlayerEntity bot
                : net.wcfcarolina13.GameAI.BotEventHandler.getRegisteredBots(server)) {
            if (bot == null || !bindingChecked.add(bot.getUuid())) {
                continue;
            }
            String name = bot.getName().getString();
            Optional<String> own = SoulProfileRegistry.profileIdForBotName(name);
            Optional<SoulTypes.SoulState> state = cachedState(bot.getUuid());
            // A Jake binding picked on purpose (AI setup persona picker) is not legacy.
            if (own.isEmpty() || state.isEmpty() || !PersonaBindingPolicy.shouldMigrateLegacy(
                    isPickedBinding(bot.getUuid()), state.get().profileId(), own.get(), "frens:jake")) {
                continue;
            }
            UUID botId = bot.getUuid();
            bindProfile(botId, own.get()).whenComplete((bound, err) -> {
                if (err != null) {
                    LOGGER.warn("[souls] legacy binding migration failed for {}: {}", name, err.toString());
                } else {
                    LOGGER.info("[souls] rebound {} from frens:jake to its own profile {}", name, own.get());
                }
            });
        }
    }

    /** Server-thread only: voice keys already handed to {@link #prewarmedFor}'s engine. */
    private final java.util.Set<SoulTypes.VoiceKey> prewarmedVoices = new HashSet<>();
    /** The voice service {@link #prewarmedVoices} belongs to; a replaced service starts empty. */
    private SoulVoiceService prewarmedFor;
    private long prewarmTick;

    /**
     * TTS pre-warm sweep (1.1.217), every 100 ticks on the server thread: asks the current voice
     * service to start the engine for every online bot with an active soul profile, so the first
     * scene line does not pay the cold start (field 1.1.216: ~1.3 s on line 1). This thread only
     * reads bot names and cached soul state, then enqueues; the engine spawns processes on its
     * own thread. Keys are remembered per voice-service instance — a retained service (model-only
     * reload) stays warm, a rebuilt one is warmed afresh. Runs on the half-interval so a legacy
     * rebinding from {@link #migrateLegacyBindings} has landed before its key is computed.
     */
    void prewarmVoices(MinecraftServer server) {
        if (++prewarmTick % 100 != 50 || server == null || stopped || !isReady()
                || !isConversationEnabled()) {
            return;
        }
        try {
            SoulVoiceService voice = pipelineRef.get().voice();
            if (voice != prewarmedFor) {
                prewarmedVoices.clear();
                prewarmedFor = voice;
            }
            if (!voice.engineAlive()) {
                return;
            }
            List<VoicePrewarmPolicy.Candidate> candidates = new ArrayList<>();
            for (net.minecraft.server.network.ServerPlayerEntity bot
                    : net.wcfcarolina13.GameAI.BotEventHandler.getRegisteredBots(server)) {
                if (bot == null) {
                    continue;
                }
                UUID botId = bot.getUuid();
                candidates.add(new VoicePrewarmPolicy.Candidate(bot.getName().getString(),
                        cachedState(botId).map(SoulTypes.SoulState::profileId).orElse(""),
                        !bot.isRemoved(), hasActiveProfile(botId)));
            }
            List<SoulTypes.VoiceKey> keys = VoicePrewarmPolicy.select(candidates, prewarmedVoices);
            if (keys.isEmpty()) {
                return;
            }
            List<SoulTypes.VoiceKey> scheduled = voice.warm(keys);
            if (!scheduled.isEmpty()) {
                prewarmedVoices.addAll(scheduled);
                LOGGER.info("[souls] tts prewarm voices={} keys={}", scheduled.size(), scheduled);
            }
        } catch (RuntimeException ex) {
            LOGGER.debug("[souls] tts prewarm sweep failed: {}", ex.toString());
        }
    }

    /** Binds {@code botId} to any registered profile — since 2026-08-29 a bot named after a
     *  registered profile (Bob → frens:bob) gets its OWN persona instead of Jake's. The id is
     *  validated against the registry up front so a typo fails HERE with a clear message,
     *  not later at prompt assembly (review minor). */
    public CompletableFuture<SoulTypes.SoulState> bindProfile(UUID botId, String profileId) {
        Objects.requireNonNull(botId, "botId");
        Objects.requireNonNull(profileId, "profileId");
        try {
            SoulProfileRegistry.require(profileId);
        } catch (RuntimeException unknownProfile) {
            return CompletableFuture.failedFuture(new IllegalArgumentException(
                    "Unknown soul profile id: " + profileId, unknownProfile));
        }
        return store.bindProfile(botId, profileId);
    }

    /**
     * Binds {@code botId} to {@code profileId} as a pick made on purpose (AI setup persona
     * picker): re-enabling the bot and {@link #migrateLegacyBindings} keep it. Validated like
     * {@link #bindProfile}; the active flag is untouched.
     */
    public CompletableFuture<SoulTypes.SoulState> bindPickedProfile(UUID botId, String profileId) {
        Objects.requireNonNull(botId, "botId");
        Objects.requireNonNull(profileId, "profileId");
        try {
            SoulProfileRegistry.require(profileId);
        } catch (RuntimeException unknownProfile) {
            return CompletableFuture.failedFuture(new IllegalArgumentException(
                    "Unknown soul profile id: " + profileId, unknownProfile));
        }
        return store.bindPickedProfile(botId, profileId);
    }

    /** Whether the bot's current binding was picked on purpose (and is still the current one). */
    public boolean isPickedBinding(UUID botId) {
        String current = store.cachedState(botId).map(SoulTypes.SoulState::profileId).orElse("");
        return PersonaBindingPolicy.isPicked(store.cachedPickedProfile(botId).orElse(null), current);
    }

    /**
     * What an enable binds for {@code botId}: its picked binding when it has one to a registered
     * profile ({@code keep}), else {@code nameMatchedProfileId}, as before the picker.
     */
    public PersonaBindingPolicy.EnableBinding enableBinding(UUID botId, String nameMatchedProfileId) {
        String current = store.cachedState(botId).map(SoulTypes.SoulState::profileId).orElse("");
        boolean registered = !current.isBlank() && SoulProfileRegistry.registeredIds().contains(current);
        return PersonaBindingPolicy.onEnable(isPickedBinding(botId), current, registered, nameMatchedProfileId);
    }

    /** Applies {@link #enableBinding}: a kept binding writes nothing, otherwise a plain {@link #bindProfile}. */
    public CompletableFuture<SoulTypes.SoulState> bindForEnable(UUID botId, PersonaBindingPolicy.EnableBinding binding) {
        if (binding.keep()) {
            return CompletableFuture.completedFuture(store.cachedState(botId).orElse(null));
        }
        return bindProfile(botId, binding.profileId());
    }

    /**
     * Gives a newly joined bot a soul: binds {@code profileId} and activates it only when the bot
     * has no soul state yet ({@link SoulStore#bindIfNew}). Completes true when it was bound.
     */
    public CompletableFuture<Boolean> enableIfNew(UUID botId, String profileId) {
        Objects.requireNonNull(botId, "botId");
        Objects.requireNonNull(profileId, "profileId");
        try {
            SoulProfileRegistry.require(profileId);
        } catch (RuntimeException unknownProfile) {
            return CompletableFuture.failedFuture(new IllegalArgumentException(
                    "Unknown soul profile id: " + profileId, unknownProfile));
        }
        return store.bindIfNew(botId, profileId).thenApply(Optional::isPresent);
    }

    public CompletableFuture<SoulTypes.SoulState> setActive(UUID botId, boolean active) {
        Objects.requireNonNull(botId, "botId");
        if (!active) {
            cancelBot(botId);
        }
        return store.setActive(botId, active);
    }

    /**
     * Archives and bumps {@code key}'s epoch, then invalidates whatever conversation service is
     * <em>currently</em> installed at that moment -- not whichever one happened to be installed
     * when {@code reset} was first called. The archive itself can take a while (filesystem I/O on
     * the store's writer thread) and a live {@code reloadSettings} can swap the pipeline out from
     * under an in-flight reset; reading {@code pipelineRef} inside {@code whenComplete}, under the
     * same {@link #lifecycleLock} {@code reloadSettings}/{@code stop} use, guarantees the
     * invalidation always lands on whichever service is actually live for {@code key} right now,
     * never a stale one a concurrent reload already displaced (and closed).
     */
    public CompletableFuture<Long> reset(SoulTypes.ConversationKey key) {
        Objects.requireNonNull(key, "key");
        return store.archiveAndReset(key).whenComplete((newEpoch, err) -> {
            if (err == null) {
                synchronized (lifecycleLock) {
                    pipelineRef.get().conversationService().invalidate(key, newEpoch);
                }
                // Fire-and-forget: the reset's epoch is already the caller's answer, so nothing
                // here may fail the future this callback runs on -- hence the try/catch around
                // the submission itself as well as the exceptionally on its result.
                //
                // #176: the reset also clears pending digest input. A DM reset never archives the
                // party transcript, so the player's PARTY digest cursor moves to that transcript's
                // current end instead of being deleted (a deleted cursor re-read it all and
                // brought the archived memories straight back), and the DM cursor to the new
                // epoch's start. Neither can equal a pre-reset digest's start cursor, so a digest
                // in flight across the reset is discarded at its write.
                try {
                    UUID playerId = key.playerId();
                    CompletableFuture<SoulTypes.SoulMind> archived = partyStore
                            .recordsSince(SoulGroupTypes.partyKey(playerId),
                                    new SoulTypes.ConversationCursor(0L, 0L))
                            .handle((records, readErr) -> {
                                if (readErr != null) {
                                    LOGGER.warn("[souls] reset party-end read failed for bot {} player {}: {}",
                                            key.botId(), playerId, readErr.toString());
                                    return List.<SoulTypes.ConversationRecord>of();
                                }
                                return records;
                            })
                            .thenCompose(records -> {
                                SoulTypes.ConversationCursor partyEnd =
                                        SoulMemoryDigestOps.transcriptEnd(records);
                                LOGGER.info("[souls] reset digest cursors bot={} player={} directEpoch={} partyEnd={}",
                                        key.botId(), playerId, newEpoch,
                                        partyEnd == null ? "none" : partyEnd.epoch() + "/" + partyEnd.nextSequence());
                                return store.updateMind(key.botId(), m -> SoulMemoryDigestOps.archiveFor(
                                        m, playerId, SoulMemoryDigestOps.resetRestartCursors(
                                                playerId, newEpoch, partyEnd)));
                            });
                    if (archived != null) {
                        archived.exceptionally(ex -> {
                            LOGGER.warn("[souls] memory archive failed for bot {} player {}: {}",
                                    key.botId(), key.playerId(), ex.toString());
                            return null;
                        });
                    }
                } catch (RuntimeException ex) {
                    LOGGER.warn("[souls] memory archive submit failed for bot {} player {}: {}",
                            key.botId(), key.playerId(), ex.toString());
                }
            }
        });
    }

    public CompletableFuture<Status> status(UUID botId, UUID playerId) {
        Objects.requireNonNull(botId, "botId");
        Objects.requireNonNull(playerId, "playerId");
        Pipeline pipeline = pipelineRef.get();
        CompletableFuture<Boolean> healthFuture = pipeline.provider().health();
        CompletableFuture<SoulTypes.SoulState> stateFuture = store.state(botId);
        return healthFuture.thenCombine(stateFuture, (healthy, state) -> {
            String cursorKey = SoulStore.cursorKey(
                    new SoulTypes.ConversationKey(botId, playerId, SoulTypes.Channel.DIRECT));
            long epoch = state.conversations()
                    .getOrDefault(cursorKey, new SoulTypes.ConversationCursor(0L, 0L)).epoch();
            return new Status(pipeline.settings().enabled(), pipeline.settings().valid(), isReady(),
                    pipeline.settings().provider(), pipeline.settings().model(),
                    formatHostPort(pipeline.settings().ollamaBaseUri()), healthy,
                    pipeline.scheduler().queueDepth(), botId, state.profileId(), state.active(), epoch);
        });
    }

    /** Async health of the currently installed pipeline's model provider (Ollama {@code /api/tags}). */
    public CompletableFuture<Boolean> providerHealth() {
        return pipelineRef.get().provider().health();
    }

    /** Whether the currently installed pipeline's TTS engine is alive and usable right now. */
    public boolean voiceEngineAlive() {
        return pipelineRef.get().voice().engineAlive();
    }

    /** Current soul-voice settings snapshot, refreshed by {@link #reloadSettings}. */
    public SoulVoiceSettings voiceSettings() {
        return voiceSettings;
    }

    // === Events / disconnect cancellation ===

    public void recordEvent(UUID botId, SoulTypes.SoulEvent event) {
        Objects.requireNonNull(botId, "botId");
        Objects.requireNonNull(event, "event");
        if (store.cachedMind(botId).isEmpty()) {
            // Warm the mind cache on the bot's first event after join, so persisted threads and
            // stance are visible to the cached readers (prompt, sweep, answered) before any write.
            store.mind(botId).exceptionally(ex -> {
                LOGGER.warn("[souls] mind load failed for bot {}: {}", botId, ex.toString());
                return null;
            });
        }
        // Stance rules (ontology Phase 2): a real task from the player earns trust once per
        // day; seeing the owner hurt raises curiosity.
        if (event.type() == SoulTypes.EventType.TASK_STARTED
                && !"hobby".equals(event.facts().getOrDefault("category", ""))) {
            int day = currentDay(botId);
            updateMind(botId, m -> SoulMindOps.noteTaskGiven(m, day));
        } else if (event.type() == SoulTypes.EventType.OWNER_DAMAGE) {
            // Participants after the owner are the other soul bots that saw the same fight hurt
            // (SoulEventObserver.noteOwnerDamage). The owner and any bot without an active
            // profile get no peer stance.
            java.util.List<UUID> peers = new java.util.ArrayList<>();
            for (UUID id : event.participants()) {
                if (id != null && !id.equals(botId) && hasActiveProfile(id)) {
                    peers.add(id);
                }
            }
            if (peers.isEmpty()) {
                updateMind(botId, SoulMindOps::noteOwnerHurt);
            } else {
                int day = currentDay(botId);
                updateMind(botId, m -> SoulMindOps.noteSharedHardship(SoulMindOps.noteOwnerHurt(m), botId, peers, day));
            }
        }
        store.appendEvent(botId, event).exceptionally(ex -> {
            LOGGER.warn("[souls] recordEvent failed for bot {}: {}", botId, ex.toString());
            return null;
        });
    }

    /**
     * Deactivates {@code botId} for soul communication. Called both directly (on disconnect of a
     * registered fake player) and from {@link #setActive(UUID, boolean)} when deactivating: a
     * fake player going offline makes any reply to or from it undeliverable regardless, since
     * {@link SoulMessageDelivery.ProductionDeliveryGuard} already fails closed the moment the bot
     * no longer resolves via the player manager -- this call's job is to stop any *future* turn
     * from being dispatched to it at all.
     *
     * <p>Skips the store write entirely when the master switch is off AND nothing is cached for
     * {@code botId}: a souls-disabled install (or a bot the souls system never touched) has no
     * live pipeline work to cancel and no persisted state to deactivate, so this must not touch
     * the store at all -- {@link SoulStore#setActive} itself refuses to synthesize a fresh
     * soul.json on disk for exactly this case, but skipping the call here avoids even queuing the
     * no-op write. When a profile IS cached (or the master switch is on), the store write still
     * runs unconditionally, same as before -- this never skips deactivating a bot that actually
     * has state to deactivate.
     */
    public void cancelBot(UUID botId) {
        Objects.requireNonNull(botId, "botId");
        cancelBotGenerations(botId);
        if (!isMasterEnabled() && cachedState(botId).isEmpty()) {
            return;
        }
        store.setActive(botId, false).exceptionally(ex -> {
            LOGGER.warn("[souls] cancelBot failed to deactivate {}: {}", botId, ex.toString());
            return null;
        });
    }

    /**
     * Death-time hook for a bot: cancels its queued and active soul generations without
     * touching its profile, so no line it was generating survives into the respawn while the
     * bot keeps its soul (finding 1). {@link #cancelBot} is the separate deactivation, run on
     * death only when {@link SoulDeathPolicy#deactivateOnDeath} says so.
     */
    public void cancelBotGenerations(UUID botId) {
        Objects.requireNonNull(botId, "botId");
        int cancelled;
        synchronized (lifecycleLock) {
            Pipeline pipeline = pipelineRef.get();
            if (pipeline.groupService() != null) {
                pipeline.groupService().cancelForBot(botId);
            }
            if (pipeline.sideChannelClerk() != null) {
                pipeline.sideChannelClerk().cancelForBot(botId);
            }
            cancelled = pipeline.scheduler().cancelForBot(botId);
        }
        GroupScenePlayback playback = scenePlayback;
        if (playback != null) {
            playback.cancelForBot(botId);
        }
        if (cancelled > 0) {
            LOGGER.info("[souls] cancelBotGenerations bot={} cancelledGenerations={}", botId, cancelled);
        }
    }

    /**
     * Disconnect-time hook for a real player: cancels the player's queued and active soul
     * generations so no GPU time (or LoadGoverner stage floor, via
     * {@link #activeGenerations()}) is spent finishing a reply that can no longer be delivered.
     * {@link SoulMessageDelivery.ProductionDeliveryGuard} already fails closed once the player
     * no longer resolves via the player manager — this stops the wasted generation itself, not
     * just its delivery. No separate per-player registry is needed: the scheduler's own
     * queue/active state is keyed by {@link SoulTypes.ConversationKey}, which carries the player
     * id ({@link SoulGenerationScheduler#cancelForPlayer}). Reads {@code pipelineRef} with the
     * same plain-read discipline as {@link #submitTurn}: a cancel racing a concurrent reload
     * lands on whichever scheduler is current, and the displaced pipeline's own {@code close()}
     * tears down anything it still held.
     */
    public void cancelPlayer(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        Pipeline pipeline = pipelineRef.get();
        if (pipeline.sideChannelClerk() != null) {
            pipeline.sideChannelClerk().cancelForPlayer(playerId);
        }
        int cancelled = pipeline.scheduler().cancelForPlayer(playerId);
        if (cancelled > 0) {
            LOGGER.info("[souls] cancelPlayer player={} cancelledGenerations={}", playerId, cancelled);
        }
        // The party key's playerId IS the owner, so the scheduler sweep above already covers
        // queued/active scene generations; this stops a scene that is mid-playback.
        GroupScenePlayback playback = scenePlayback;
        if (playback != null) {
            playback.cancelOwner(playerId);
        }
    }
}
