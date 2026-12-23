package net.wcfcarolina13.Entity;

import net.wcfcarolina13.Entity.RayCasting;
import net.wcfcarolina13.EntityUtil;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.item.ItemStack;
import net.minecraft.command.argument.EntityAnchorArgumentType;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.wcfcarolina13.ChatUtils.ChatUtils;
import net.wcfcarolina13.GameAI.BotActions;
import net.wcfcarolina13.GameAI.BotEventHandler;
import net.wcfcarolina13.GameAI.services.BotFleeService;
import net.wcfcarolina13.GameAI.services.DangerAlertPolicy;
import net.wcfcarolina13.GameAI.services.HealingService;
import net.wcfcarolina13.GameAI.services.LogThrottle;
import net.wcfcarolina13.GameAI.services.SneakLockService;
import net.wcfcarolina13.GameAI.services.TaskService;
import net.wcfcarolina13.GameAI.services.ResumeFreshnessPolicy;
import net.wcfcarolina13.GameAI.services.SkillResumeService;
import net.wcfcarolina13.GameAI.skills.SkillManager;
import net.wcfcarolina13.PlayerUtils.BlockDistanceLimitedSearch;
import net.wcfcarolina13.PlayerUtils.CombatInventoryManager;
import net.wcfcarolina13.PlayerUtils.blockDetectionUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.wcfcarolina13.DangerZoneDetector.DangerZoneDetector;
import net.wcfcarolina13.PathFinding.PathTracer;

import net.minecraft.registry.tag.FluidTags;
import net.minecraft.fluid.FluidState;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class AutoFaceEntity {

    public static final Logger LOGGER = LoggerFactory.getLogger("frens");
    private static final double BOUNDING_BOX_SIZE = 10.0; // Detection range in blocks
    private static final long LOOP_INTERVAL_MS = 200; // Interval for behaviour loop
    private static final long EMOTE_COOLDOWN_TICKS = 20L * 45; // ~45 seconds
    private static final long HOSTILE_COOLDOWN_TICKS = 20L * 15; // wait 15 seconds after combat
    private static final double EMOTE_MAX_DISTANCE = 6.0D;
    private static final double EMOTE_LOOK_THRESHOLD = 0.65D;
    private static final Random EMOTE_RANDOM = new Random();
    private static final long EMOTE_CROUCH_MS = 900L;
    private static final ScheduledExecutorService EMOTE_EXECUTOR = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread t = new Thread(runnable, "ambient-emote");
        t.setDaemon(true);
        return t;
    });
    public static boolean botBusy;
    private static boolean botExecutingTask;
    public static boolean hostileEntityInFront;
    private static long lastBusyLogMs = 0L;
    private static long lastEmoteTick = -EMOTE_COOLDOWN_TICKS;
    private static long lastHostileTick = 0L;
    private static boolean isWorldTickListenerActive = true; // Flag to control execution
    public static List<Entity> hostileEntities;

    private static final Map<UUID, ScheduledExecutorService> botExecutors = new ConcurrentHashMap<>();
    private static final Map<UUID, AtomicBoolean> autoFaceInFlight = new ConcurrentHashMap<>();
    public static boolean isBotMoving = false;
    // Per-bot threat episode: true once this bot has said the threat line for the hostiles now in
    // range; cleared on its first scan with none (finding 37).
    private static final Map<UUID, Boolean> DANGER_ALERT_EPISODE = new ConcurrentHashMap<>();
    private static final long LOADOUT_SWAP_LOG_INTERVAL_MS = 10_000L;
    private static final Map<String, Long> LOADOUT_SWAP_LOG = new ConcurrentHashMap<>();

    /**
     * Runs the combat loadout and, when it changes the held item while a TaskService task is
     * active, logs one throttled INFO line naming {@code trigger} (so a work tool being swapped
     * out mid-task shows in the log).
     */
    private static void ensureCombatLoadoutLogged(ServerPlayerEntity bot, String trigger) {
        int slotBefore = bot.getInventory().getSelectedSlot();
        ItemStack heldBefore = bot.getMainHandStack().copy();
        CombatInventoryManager.ensureCombatLoadout(bot);
        int slotAfter = bot.getInventory().getSelectedSlot();
        ItemStack heldAfter = bot.getMainHandStack();
        if (slotBefore == slotAfter && ItemStack.areItemsAndComponentsEqual(heldBefore, heldAfter)) {
            return;
        }
        UUID botId = bot.getUuid();
        Optional<String> task = TaskService.getActiveTaskName(botId);
        if (task.isEmpty()) {
            return;
        }
        if (LogThrottle.due(LOADOUT_SWAP_LOG, botId + "|" + trigger, System.currentTimeMillis(),
                LOADOUT_SWAP_LOG_INTERVAL_MS)) {
            LOGGER.info("Combat loadout swapped {} slot {} -> {} ({} -> {}) during task '{}' (trigger: {})",
                    bot.getName().getString(), slotBefore, slotAfter,
                    heldBefore.isEmpty() ? "empty-hand" : heldBefore.getItem().toString(),
                    heldAfter.isEmpty() ? "empty-hand" : heldAfter.getItem().toString(),
                    task.get(), trigger);
        }
    }

    public static void setBotExecutingTask(boolean value) {
        botExecutingTask = value;
    }

    public static boolean isBotExecutingTask() {
        return botExecutingTask;
    }

    public static void startAutoFace(ServerPlayerEntity bot) {
        UUID botId = bot.getUuid();
        shutdownExecutorsWithUuid(botId);
        stopAutoFace(bot);

        ScheduledExecutorService botExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            String botName = bot.getName().getString().replace(' ', '_');
            Thread t = new Thread(runnable, "autoface-" + botName);
            t.setDaemon(true);
            return t;
        });

        botExecutors.put(botId, botExecutor);

        MinecraftServer server = bot.getCommandSource().getServer();

        autoFaceInFlight.computeIfAbsent(bot.getUuid(), uuid -> new AtomicBoolean(false));

        botExecutor.scheduleAtFixedRate(() -> {
            if (server == null) {
                return;
            }
            AtomicBoolean guard = autoFaceInFlight.computeIfAbsent(bot.getUuid(), uuid -> new AtomicBoolean(false));
            if (!guard.compareAndSet(false, true)) {
                return;
            }
            final MinecraftServer dispatchServer = server;
            dispatchServer.execute(() -> {
                try {
                    runAutoFaceTick(bot, dispatchServer);
                } finally {
                    guard.set(false);
                }
            });
        }, 0, LOOP_INTERVAL_MS, TimeUnit.MILLISECONDS);

    }

    private static void keepBotAfloat(ServerPlayerEntity bot) {
        if (bot == null) {
            return;
        }
        ServerWorld world = bot.getCommandSource().getWorld();
        BlockPos feet = bot.getBlockPos();
        FluidState feetFluid = world.getFluidState(feet);
        if (!feetFluid.isIn(FluidTags.WATER)) {
            return;
        }
        boolean headSubmerged = world.getFluidState(feet.up()).isIn(FluidTags.WATER);
        Vec3d velocity = bot.getVelocity();
        if (velocity.y < 0.0D) {
            bot.setVelocity(velocity.x, 0.0D, velocity.z);
        }
        double upward = headSubmerged ? 0.06D : 0.03D;
        bot.addVelocity(0.0D, upward, 0.0D);
        bot.velocityDirty = true;
        bot.setSneaking(false);
    }

    private static void runAutoFaceTick(ServerPlayerEntity bot, MinecraftServer server) {
        if (server == null || bot == null) {
            return;
        }
        if (TaskService.isServerStopping()) {
            stopAutoFace(bot);
            return;
        }
        if (!server.isRunning() || bot.isDisconnected()) {
            stopAutoFace(bot);
            try {
                ServerTickEvents.END_WORLD_TICK.register(world -> {
                    if (!isWorldTickListenerActive) {
                        return;
                    }
                });
            } catch (Exception e) {
                LOGGER.warn("Failed to register END_WORLD_TICK listener", e);
            }
            return;
        }
        if (!bot.isAlive()) {
            return;
        }

        keepBotAfloat(bot);

        if (BotEventHandler.rescueFromBurial(bot)) {
            return;
        }

        List<Entity> nearbyEntities = detectNearbyEntities(bot, BOUNDING_BOX_SIZE);
        hostileEntities = nearbyEntities.stream()
                .filter(EntityUtil::isHostile)
                .toList();

        if (!hostileEntities.isEmpty()) {
            lastHostileTick = server.getTicks();
        }
        DangerAlertPolicy.onHostileScan(DANGER_ALERT_EPISODE, bot.getUuid(), !hostileEntities.isEmpty());

        // Use HealingService for automatic eating (safe regen + hunger maintenance)
        if (HealingService.autoEat(bot, hostileEntities)) {
            return;
        }

        if (shouldInterruptCurrentTaskForActionablePhantom(bot, hostileEntities)) {
            LOGGER.info("Bot {} pausing active digging/mining task for actionable phantom threat",
                    bot.getName().getString());
            isBotMoving = false;
            setBotExecutingTask(false);
            BotFleeService.captureInterruptedSurvival(bot);
            // Resume later only a task this pause actually stopped (finding 23).
            boolean paused = SkillResumeService.pauseWithAutoResume(bot,
                    () -> SkillManager.requestSkillPause(bot, "§cPausing current task for incoming phantom dive."));
            broadcastDangerAlert(bot, paused);
        }

        if (BotEventHandler.updateBehavior(bot, server, nearbyEntities, hostileEntities)) {
            return;
        }

        BlockDistanceLimitedSearch blockDistanceLimitedSearch = new BlockDistanceLimitedSearch(bot, 3, 5);
        List<String> nearbyBlocks = blockDistanceLimitedSearch.detectNearbyBlocks();
        boolean calm = false;
        boolean hasSculkNearby = nearbyBlocks.stream()
                .anyMatch(block -> block.contains("Sculk Sensor") || block.contains("Sculk Shrieker"));

        if (!hostileEntities.isEmpty()) {
            botBusy = true;

            LOGGER.debug("Hostile entity detected!");

            Entity closestHostile = hostileEntities.stream()
                    .min(Comparator.comparingDouble(e -> e.squaredDistanceTo(bot)))
                    .orElseThrow();

            double distanceToHostileEntity = Math.sqrt(closestHostile.squaredDistanceTo(bot));
            // Non-diving phantoms at night are not actionable — shelter/flee handles them
            boolean allNonActionablePhantoms = hostileEntities.stream()
                    .allMatch(e -> e.getType() == EntityType.PHANTOM
                            && !BotActions.isPhantomDiving(bot, e));
            boolean phantomSilent = allNonActionablePhantoms
                    && bot.getEntityWorld() instanceof ServerWorld sw && !sw.isDay();

            // No threat line here: it used to fire whenever the bot saw a hostile the player did
            // not, paused or not. It now only follows a pause that stopped a task (finding 37).
            if (distanceToHostileEntity <= 10.0 && !phantomSilent) {
                boolean botWasBusy = PathTracer.BotSegmentManager.getBotMovementStatus()
                        || isBotMoving
                        || blockDetectionUnit.getBlockDetectionStatus()
                        || isBotExecutingTask();

                // This branch only runs when updateBehavior/engageHostiles declined to act. A
                // running task is paused only for a hostile in range the bot would fight
                // (BotEventHandler.wouldEngage): engageHostiles can still decline one of those for
                // a passing reason (a drowned whose shore hold found no stand this tick), and the
                // task must not walk on into it. Hostiles it won't fight (name-tagged, behind a
                // locked gate, non-aggro without a ranged weapon, a golem that is not after it)
                // never pause the task, so a miner keeps working past them; no threat line either,
                // and no facing or loadout swap that would pull the task's tool out of hand.
                boolean anyEngageableInRange = hostileEntities.stream()
                        .anyMatch(e -> e.squaredDistanceTo(bot) <= 100.0D
                                && BotEventHandler.wouldEngage(bot, e));
                if (botWasBusy && !anyEngageableInRange) {
                    LOGGER.debug("Bot {} busy: not pausing for {} hostile(s) it would not fight",
                            bot.getName().getString(), hostileEntities.size());
                    hostileEntityInFront = false;
                    return;
                }

                if (botWasBusy) {
                    LOGGER.debug("Bot is busy, stopping tasks before reacting to hostile.");
                    isBotMoving = false;
                    setBotExecutingTask(false);
                    // isBotMoving is shared across bots, so "busy" can be true for an idle bot:
                    // ask for a resume, and announce, only when the pause stopped a running task
                    // (findings 23, 37).
                    boolean paused = SkillResumeService.pauseWithAutoResume(bot,
                            () -> SkillManager.requestSkillPause(bot, null));
                    broadcastDangerAlert(bot, paused);
                }

                if (BotEventHandler.isRegisteredBot(bot)) {
                    ensureCombatLoadoutLogged(bot, "hostile within 10 blocks");
                }

                FaceClosestEntity.faceClosestEntity(bot, hostileEntities);

                LOGGER.debug("Closest hostile entity: " + closestHostile.getName().getString()
                        + " at distance: " + distanceToHostileEntity);

                hostileEntityInFront = true;
            }

        } else if ((DangerZoneDetector.detectDangerZone(bot, 10, 10, 10) <= 5
                && DangerZoneDetector.detectDangerZone(bot, 10, 10, 10) != 0) || hasSculkNearby) {

            LOGGER.debug("Triggering handler for danger zone case");
            isBotMoving = false;
            setBotExecutingTask(false);
            botBusy = true;

            // No combat loadout here: this branch only runs with no hostile in range, and the
            // cliff probe follows the look vector, so a bot looking up at stone or a log read as
            // a cliff and had its axe forced back into hand every 200 ms (1.1.274). A hostile
            // takes the branch above, which equips the weapon.

            double distanceToHostileEntity = 0.0;
            Entity closestHostile = hostileEntities.stream()
                    .min(Comparator.comparingDouble(e -> e.squaredDistanceTo(bot)))
                    .orElse(null);
            if (closestHostile != null) {
                distanceToHostileEntity = Math.sqrt(closestHostile.squaredDistanceTo(bot));
                LOGGER.debug("Closest hostile entity: {} at distance {}", closestHostile.getName().getString(), distanceToHostileEntity);
            } else {
                LOGGER.debug("Danger zone triggered but no hostile entity present.");
            }

            // This bot's own path only: another bot's walk must not pause this one's job.
            if (PathTracer.isMoving(bot.getUuid())) {
                LOGGER.debug("Stopping movement since danger zone is detected.");
                boolean paused = SkillResumeService.pauseWithAutoResume(bot,
                        () -> SkillManager.requestSkillPause(bot, null));
                broadcastDangerAlert(bot, paused);
                BotActions.stop(bot);
                isBotMoving = false;
                setBotExecutingTask(false);
            }

        } else {
            if ((PathTracer.BotSegmentManager.getBotMovementStatus() || isBotMoving)
                    || blockDetectionUnit.getBlockDetectionStatus() || isBotExecutingTask()) {
                long now = System.currentTimeMillis();
                if (now - lastBusyLogMs > 2500L) {
                    LOGGER.info("Bot is busy, skipping facing the closest entity. Status: PathTracer={}, isBotMoving={}, blockDetection={}, isBotExecutingTask={}",
                            PathTracer.BotSegmentManager.getBotMovementStatus(), isBotMoving,
                            blockDetectionUnit.getBlockDetectionStatus(), isBotExecutingTask());
                    lastBusyLogMs = now;
                }
            } else {
                botBusy = false;
                lastBusyLogMs = 0L;
                hostileEntityInFront = false;

                FaceClosestEntity.faceClosestEntity(bot, nearbyEntities);

                maybePerformAmbientEmote(bot, server, nearbyEntities);
                calm = true;
            }
        }
        resumePausedWork(bot, server, calm);
    }

    /**
     * Takes up what a threat interrupted: the survival workflow first, then the paused job. In a calm
     * tick as ever; beside a drop or lava, or while another bot is busy, only for a job a threat paused
     * ({@link ResumeFreshnessPolicy#asksForJob}).
     */
    private static void resumePausedWork(ServerPlayerEntity bot, MinecraftServer server, boolean calm) {
        boolean pausedByThreat = SkillResumeService.hasThreatPausedJob(bot.getUuid());
        if (!calm && (!pausedByThreat || !hostileEntities.isEmpty())) {
            return;
        }
        if (BotFleeService.tryResumeInterruptedSurvival(bot, server)) {
            return;
        }
        // Surface recovery runs off-thread; a resumed skill would fight it for movement.
        if (BotFleeService.isSurfaceRecoveryActive(bot.getUuid())) {
            return;
        }
        // A golem is no hostile, so "hostiles cleared" says nothing about one: a job its flee
        // paused waits until the bot has been clear of it for 5 s.
        if (BotEventHandler.golemFleeHoldsResume(bot, server)) {
            return;
        }
        boolean ownWork = TaskService.hasActiveTask(bot.getUuid()) || PathTracer.isMoving(bot.getUuid());
        if (ResumeFreshnessPolicy.asksForJob(!hostileEntities.isEmpty(), ownWork, calm, pausedByThreat)) {
            // Hostiles cleared: resume a threat-paused task only within 10 min of the pause.
            SkillResumeService.tryAutoResumeAfterThreat(bot);
            if (!calm && !SkillResumeService.hasThreatPausedJob(bot.getUuid())) {
                LOGGER.info("{}'s paused job was settled beside a danger or while another bot is busy",
                        bot.getName().getString());
            }
        }
    }

    public static void onServerStopping(MinecraftServer minecraftServer) {
        for (UUID uuid : new ArrayList<>(botExecutors.keySet())) {
            shutdownExecutorsWithUuid(uuid);
        }
    }

    public static void onServerStopped(MinecraftServer minecraftServer) {
        onServerStopping(minecraftServer);
    }


    public static void stopAutoFace(ServerPlayerEntity bot) {
        if (bot == null) {
            return;
        }
        UUID key = bot.getUuid();
        ScheduledExecutorService executor = botExecutors.remove(key);
        if (executor != null && !executor.isShutdown()) {
            executor.shutdownNow();
            try {
                executor.awaitTermination(1, TimeUnit.SECONDS);

                LOGGER.debug("Autoface stopped.");

            } catch (InterruptedException e) {
                LOGGER.debug("Error shutting down executor for bot: {}", bot.getName().getString(), e);
                Thread.currentThread().interrupt();
            }
        }
        BotActions.resetRangedState(bot);
        autoFaceInFlight.remove(key);
        DANGER_ALERT_EPISODE.remove(key);
    }

    private static void shutdownExecutorsWithUuid(UUID uuid) {
        if (uuid == null) {
            return;
        }
        ScheduledExecutorService executor = botExecutors.remove(uuid);
        if (executor != null) {
            shutdownExecutor(executor);
            BotActions.resetRangedState(uuid);
        }
        autoFaceInFlight.remove(uuid);
        DANGER_ALERT_EPISODE.remove(uuid);
    }

    private static void shutdownExecutor(ScheduledExecutorService executor) {
        if (executor == null) {
            return;
        }
        if (!executor.isShutdown()) {
            executor.shutdownNow();
            try {
                executor.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }


    /**
     * Restarts the auto-face loop on the new entity vanilla made for {@code bot} ({@code alive}: it
     * left the End rather than died). The running task is aborted either way: its skill holds the old
     * entity. {@link net.wcfcarolina13.GameAI.services.RespawnResetPolicy} picks the abort message.
     * Neither path pauses before the restart (see below).
     */
    public static void handleBotRespawn(ServerPlayerEntity bot, boolean alive) {
        net.wcfcarolina13.GameAI.services.RespawnResetPolicy.Plan plan =
                net.wcfcarolina13.GameAI.services.RespawnResetPolicy.plan(alive);
        // Ensure complete cleanup before restart
        TaskService.onBotRespawn(bot, plan.taskAbortMessage());
        stopAutoFace(bot);
        isWorldTickListenerActive = true;

        // No pause before the restart: this runs on the server thread (AFTER_RESPAWN), where the
        // old 100 ms sleep froze every player's tick and let no cleanup run meanwhile. stopAutoFace
        // already waits for the old executor to end, and the new loop's first tick is posted with
        // server.execute, so it runs after this event returns.
        startAutoFace(bot);
        LOGGER.info("Bot {} respawned and initialized.", bot.getName().getString());
    }


    public static List<Entity> detectNearbyEntities(ServerPlayerEntity bot, double boundingBoxSize) {
        // Define a bounding box around the bot with the given size
        Box searchBox = bot.getBoundingBox().expand(boundingBoxSize, boundingBoxSize, boundingBoxSize);
        List<Entity> allNearbyEntities = bot.getEntityWorld().getOtherEntities(bot, searchBox);

        // Filter entities to only include those with a line of sight to the bot
        return allNearbyEntities.stream()
                .filter(entity -> RayCasting.hasLineOfSight(bot, entity))
                .toList();
    }

    public static String determineDirectionToBot(ServerPlayerEntity bot, Entity target) {
        double relativeAngle = getRelativeAngle(bot, target);

        // Determine the direction based on relative angle
        if (relativeAngle <= 45 || relativeAngle > 315) {
            return "front"; // Entity is in front of the bot
        } else if (relativeAngle > 45 && relativeAngle <= 135) {
            return "right"; // Entity is to the right
        } else if (relativeAngle > 135 && relativeAngle <= 225) {
            return "behind"; // Entity is behind the bot
        } else {
            return "left"; // Entity is to the left
        }
    }

    private static double getRelativeAngle(Entity bot, Entity target) {
        double botX = bot.getX();
        double botZ = bot.getZ();
        double targetX = target.getX();
        double targetZ = target.getZ();

        // Get bot's facing direction
        float botYaw = bot.getYaw(); // Horizontal rotation (0 = south, 90 = west, etc.)

        // Calculate relative angle to the entity
        double deltaX = targetX - botX;
        double deltaZ = targetZ - botZ;
        double angleToEntity = Math.toDegrees(Math.atan2(deltaZ, deltaX)); // Angle from bot to entity

        // Normalize angles between 0 and 360
        double botFacing = (botYaw + 360) % 360;
        double relativeAngle = (angleToEntity - botFacing + 360) % 360;
        return relativeAngle;
    }

    private static void maybePerformAmbientEmote(ServerPlayerEntity bot, MinecraftServer server, List<Entity> nearbyEntities) {
        if (server == null || bot == null) {
            return;
        }
        // Never emote unless truly idle; this avoids interfering with follow/guard/patrol and any active skills.
        if (BotEventHandler.getCurrentMode(bot) != BotEventHandler.Mode.IDLE) {
            return;
        }
        if (isBotExecutingTask() || SneakLockService.isLocked(bot.getUuid())) {
            return;
        }
        if (hostileEntities != null && !hostileEntities.isEmpty()) {
            return;
        }
        int serverTicks = server.getTicks();
        if (serverTicks - lastEmoteTick < EMOTE_COOLDOWN_TICKS) {
            return;
        }
        if (serverTicks - lastHostileTick < HOSTILE_COOLDOWN_TICKS) {
            return;
        }
        if (bot.isUsingItem() || bot.isBlocking() || bot.isSleeping() || bot.isSneaking()) {
            return;
        }
        if (bot.getVelocity().horizontalLengthSquared() > 0.01D) {
            return;
        }
        if (EMOTE_RANDOM.nextDouble() > 0.2D) { // 20% chance each opportunity
            return;
        }

        Optional<ServerPlayerEntity> target = findGazingPlayer(bot, nearbyEntities);
        if (target.isEmpty()) {
            return;
        }

        ServerPlayerEntity player = target.get();
        server.execute(() -> bot.lookAt(EntityAnchorArgumentType.EntityAnchor.EYES, player.getEyePos()));
        // 70% wave, 30% crouch as a quick "ack" emote.
        if (EMOTE_RANDOM.nextDouble() < 0.30D) {
            performCrouch(bot, server);
        } else {
            server.execute(() -> performWave(bot));
        }
        lastEmoteTick = serverTicks;
    }

    private static Optional<ServerPlayerEntity> findGazingPlayer(ServerPlayerEntity bot, List<Entity> nearbyEntities) {
        return nearbyEntities.stream()
                .filter(entity -> entity instanceof ServerPlayerEntity)
                .map(entity -> (ServerPlayerEntity) entity)
                .filter(player -> !player.getUuid().equals(bot.getUuid()))
                .filter(player -> !player.isSpectator())
                .filter(player -> player.getCommandSource().getWorld() == bot.getCommandSource().getWorld())
                .filter(player -> player.squaredDistanceTo(bot) <= EMOTE_MAX_DISTANCE * EMOTE_MAX_DISTANCE)
                .filter(player -> isLookingAtBot(player, bot))
                .findFirst();
    }

    private static boolean isLookingAtBot(ServerPlayerEntity player, ServerPlayerEntity bot) {
        Vec3d eyeToBot = bot.getEyePos().subtract(player.getEyePos());
        double distanceSq = eyeToBot.lengthSquared();
        if (distanceSq < 0.0001D) {
            return false;
        }
        Vec3d direction = eyeToBot.normalize();
        Vec3d playerLook = player.getRotationVec(1.0F).normalize();
        return playerLook.dotProduct(direction) >= EMOTE_LOOK_THRESHOLD;
    }

    private static void performWave(ServerPlayerEntity bot) {
        if (!bot.getOffHandStack().isEmpty()) {
            bot.swingHand(Hand.OFF_HAND, true);
        } else {
            bot.swingHand(Hand.MAIN_HAND, true);
        }
    }

    private static void performCrouch(ServerPlayerEntity bot, MinecraftServer server) {
        if (bot == null || server == null) {
            return;
        }
        UUID id = bot.getUuid();
        server.execute(() -> {
            if (BotEventHandler.getCurrentMode(bot) != BotEventHandler.Mode.IDLE) {
                return;
            }
            if (SneakLockService.isLocked(id) || isBotExecutingTask()) {
                return;
            }
            BotActions.sneak(bot, true);
        });
        EMOTE_EXECUTOR.schedule(() -> server.execute(() -> {
            if (bot.isRemoved()) {
                return;
            }
            if (BotEventHandler.getCurrentMode(bot) != BotEventHandler.Mode.IDLE) {
                return;
            }
            if (SneakLockService.isLocked(id) || isBotExecutingTask()) {
                return;
            }
            BotActions.sneak(bot, false);
        }), EMOTE_CROUCH_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * Says the threat line once per threat episode for this bot, and only when {@code paused}
     * (the threat pause actually stopped a task). See {@link DangerAlertPolicy}.
     */
    private static void broadcastDangerAlert(ServerPlayerEntity bot, boolean paused) {
        if (bot == null) {
            return;
        }
        if (!DangerAlertPolicy.tryAnnounce(DANGER_ALERT_EPISODE, bot.getUuid(), paused)) {
            return;
        }
        ChatUtils.sendChatMessages(bot.getCommandSource().withSilent(),
            "§cTerminating all current tasks due to threat detections");
    }

    private static boolean shouldInterruptCurrentTaskForActionablePhantom(ServerPlayerEntity bot, List<Entity> hostiles) {
        if (bot == null || hostiles == null || hostiles.isEmpty()) {
            return false;
        }
        if (!TaskService.hasActiveTask(bot.getUuid())) {
            return false;
        }
        String activeTask = TaskService.getActiveTaskName(bot.getUuid()).orElse("").toLowerCase();
        boolean miningSensitive = TaskService.isInAscentMode(bot.getUuid())
                || blockDetectionUnit.getBlockDetectionStatus()
                || activeTask.contains("collect_dirt")
                || activeTask.contains("dirt_shovel")
                || activeTask.contains("woodcut")
                || activeTask.contains("stripmine")
                || activeTask.contains("mine")
                || activeTask.contains("dig")
                || activeTask.contains("excavat")
                || activeTask.contains("rescue")
                || activeTask.contains("fortify");
        if (!miningSensitive) {
            return false;
        }

        for (Entity hostile : hostiles) {
            if (hostile == null || hostile.isRemoved() || !hostile.isAlive() || hostile.getType() != EntityType.PHANTOM) {
                continue;
            }
            boolean actionable = BotActions.isPhantomDiving(bot, hostile)
                    || (hostile.getY() - bot.getY()) <= 3.0D;
            if (actionable && hostile.squaredDistanceTo(bot) <= 100.0D) {
                return true;
            }
        }
        return false;
    }


}
