package net.wcfcarolina13.GameAI.skills.impl;

import net.minecraft.block.BlockState;
import net.minecraft.entity.LivingEntity;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.wcfcarolina13.Entity.LookController;
import net.wcfcarolina13.GameAI.BotActions;
import net.wcfcarolina13.GameAI.services.ChunkBlockReader;
import net.wcfcarolina13.GameAI.services.SafePositionService;
import net.wcfcarolina13.GameAI.services.construction.ScaffoldService;
import net.wcfcarolina13.GameAI.skills.SkillManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static net.wcfcarolina13.GameAI.skills.impl.FortifySkillOps.*;

/**
 * Deferred-cleanup processing extracted verbatim from {@link FortifyVillageSkill}:
 * drains the {@link FortifyCleanupHelper} queue (carve repairs, scaffold removal)
 * and owns the mined-block replacement primitives.  Calls back into skill
 * primitives through {@link FortifySkillOps.FortifyNavOps} and
 * {@link FortifySkillOps.FortifySharedContext}.
 */
final class FortifyCleanupProcessor {
    private static final Logger LOGGER = LoggerFactory.getLogger("skill-fortify-cleanup");

    private static final int FORTIFY_MANDATORY_REPLACE_RETRIES = 2;
    private static final long FORTIFY_MANDATORY_REPLACE_RETRY_SLEEP_MS = 60L;
    private static final int FORTIFY_CLEANUP_ACTIVE_RECOVERY_ATTEMPTS = 2;
    private static final int FORTIFY_CLEANUP_ACTIVE_RECOVERY_MAX_DIST = 12;
    /** How far from a hole somebody can be and still have it as their way out. */
    private static final double PEOPLE_RADIUS = 64.0D;

    private final FortifySkillOps.FortifyNavOps ops;
    private final FortifyCleanupHelper cleanupHelper;
    private final FortifySkillOps.FortifySharedContext ctx;

    FortifyCleanupProcessor(FortifySkillOps.FortifyNavOps ops,
                            FortifyCleanupHelper cleanupHelper,
                            FortifySkillOps.FortifySharedContext ctx) {
        this.ops = java.util.Objects.requireNonNull(ops);
        this.cleanupHelper = java.util.Objects.requireNonNull(cleanupHelper);
        this.ctx = java.util.Objects.requireNonNull(ctx);
    }

    private boolean tryRecoverTowardDeferredCleanup(ServerPlayerEntity bot, ServerWorld world, DeferredCleanupTask task) {
        if (bot == null || world == null || task == null || task.pos == null) return false;
        if (task.kind != FortifyCleanupKind.SCAFFOLD_REMOVE && task.kind != FortifyCleanupKind.CARVE_REPAIR) return false;
        if (task.attempts < FORTIFY_CLEANUP_ACTIVE_RECOVERY_ATTEMPTS) return false;
        double distSq = bot.getBlockPos().getSquaredDistance(task.pos);
        if (distSq > (double) (FORTIFY_CLEANUP_ACTIVE_RECOVERY_MAX_DIST * FORTIFY_CLEANUP_ACTIVE_RECOVERY_MAX_DIST)) {
            return false;
        }
        BlockPos before = bot.getBlockPos();
        ops.walkTowardBlock(bot, task.pos, 700L);
        if (!before.equals(bot.getBlockPos())) {
            LOGGER.info("[FortifyCleanup] active-recovery moved toward {} pos={} from={} to={}",
                    task.kind, task.pos.toShortString(), before.toShortString(), bot.getBlockPos().toShortString());
            return true;
        }
        return false;
    }

    void processDeferredFortifyCleanupQueue(ServerPlayerEntity bot, ServerWorld world, String context) {
        if (bot == null || world == null || cleanupHelper.queue.isEmpty()) {
            return;
        }
        if ((SkillManager.shouldAbortSkill(bot) || bot.isRemoved()) && !cleanupHelper.isForcedContext(context)) {
            return;
        }
        boolean forcePass = cleanupHelper.isForcedContext(context);
        if (cleanupHelper.checkAndUpdateThrottle(forcePass)) return;
        long now = System.currentTimeMillis();
        boolean allowActiveRecoveryMovement = cleanupHelper.allowActiveRecovery(context);
        int started = cleanupHelper.queue.size();
        int repaired = 0;
        int removedScaffold = 0;
        int alreadyResolved = 0;
        int skipped = 0;
        int sealRiskSkips = 0;
        Map<String, Integer> skipReasons = new LinkedHashMap<>();
        for (Iterator<DeferredCleanupTask> it = cleanupHelper.queue.iterator(); it.hasNext(); ) {
            DeferredCleanupTask task = it.next();
            if (task == null || task.pos == null) {
                it.remove();
                continue;
            }
            if (!cleanupHelper.isForThisWorld(task)) {
                continue;
            }
            if (task.nextEligibleMs > now) {
                skipped++;
                FortifyCleanupHelper.incrementReason(skipReasons, "backoffDeferred");
                continue;
            }
            BlockPos pos = task.pos;
            // Proximity skip: don't attempt items that are very far away — just defer them.
            // The bot will pick them up when it's closer on a future pass.
            double distSqToItem = bot.getBlockPos().getSquaredDistance(pos);
            if (distSqToItem > 256.0D) { // > 16 blocks away
                skipped++;
                FortifyCleanupHelper.incrementReason(skipReasons, "tooFar");
                continue;
            }
            if (task.kind == FortifyCleanupKind.CARVE_REPAIR) {
                if (task.originalState == null) {
                    it.remove();
                    continue;
                }
                if (!world.getBlockState(pos).isAir()) {
                    cleanupHelper.noteResolved(task);
                    alreadyResolved++;
                    it.remove();
                    continue;
                }
                if (ctx.wouldRepairSealCurrentExit(bot, world, pos)) {
                    cleanupHelper.noteSkip(task, "sealRisk");
                    skipped++;
                    sealRiskSkips++;
                    FortifyCleanupHelper.incrementReason(skipReasons, "sealRisk");
                    continue;
                }
                if (stillNeeded(bot, world, pos, List.of())) {
                    cleanupHelper.noteSkip(task, "stillNeeded");
                    skipped++;
                    FortifyCleanupHelper.incrementReason(skipReasons, "stillNeeded");
                    continue;
                }
                if (!ops.isWithinReach(bot, pos)) {
                    boolean recovered = allowActiveRecoveryMovement && tryRecoverTowardDeferredCleanup(bot, world, task);
                    if (recovered && ops.isWithinReach(bot, pos)) {
                        now = System.currentTimeMillis();
                    } else {
                        cleanupHelper.noteSkip(task, allowActiveRecoveryMovement ? "blockedReach" : "blockedReachNoMove");
                        skipped++;
                        FortifyCleanupHelper.incrementReason(skipReasons, allowActiveRecoveryMovement ? "blockedReach" : "blockedReachNoMove");
                        continue;
                    }
                }
                if (!ops.hasLineOfSight(world, bot, bot.getEyePos(), pos)) {
                    boolean recovered = allowActiveRecoveryMovement && tryRecoverTowardDeferredCleanup(bot, world, task);
                    if (!recovered || !ops.hasLineOfSight(world, bot, bot.getEyePos(), pos)) {
                        cleanupHelper.noteSkip(task, allowActiveRecoveryMovement ? "blockedLOS" : "blockedLOSNoMove");
                        skipped++;
                        FortifyCleanupHelper.incrementReason(skipReasons, allowActiveRecoveryMovement ? "blockedLOS" : "blockedLOSNoMove");
                        continue;
                    }
                }
                ReplaceBlockResult replace = tryReplaceMinedBlock(bot, world, pos, task.originalState, task.mandatory,
                        task.context != null ? task.context : context);
                if (!world.getBlockState(pos).isAir()) {
                    cleanupHelper.noteImmediateRetry(task, null);
                    cleanupHelper.noteResolved(task);
                    repaired++;
                    it.remove();
                } else {
                    cleanupHelper.noteSkip(task, "replaceFail");
                    skipped++;
                    FortifyCleanupHelper.incrementReason(skipReasons, "replaceFail");
                }
                continue;
            }

            // Scaffold removal cleanup
            BlockState current = world.getBlockState(pos);
            if (current.isAir() || !ScaffoldService.SCAFFOLD_BLOCKS.contains(current.getBlock().asItem())) {
                ScaffoldService.getScaffoldMemory(bot).remove(pos);
                cleanupHelper.noteResolved(task);
                alreadyResolved++;
                it.remove();
                continue;
            }
            if (!ops.isWithinMiningReach(bot, pos)) {
                boolean recovered = allowActiveRecoveryMovement && tryRecoverTowardDeferredCleanup(bot, world, task);
                if (recovered && ops.isWithinMiningReach(bot, pos)) {
                    now = System.currentTimeMillis();
                } else {
                    cleanupHelper.noteSkip(task, allowActiveRecoveryMovement ? "blockedReach" : "blockedReachNoMove");
                    skipped++;
                    FortifyCleanupHelper.incrementReason(skipReasons, allowActiveRecoveryMovement ? "blockedReach" : "blockedReachNoMove");
                    continue;
                }
            }
            if (!ops.hasLineOfSight(world, bot, bot.getEyePos(), pos)) {
                boolean recovered = allowActiveRecoveryMovement && tryRecoverTowardDeferredCleanup(bot, world, task);
                if (!recovered || !ops.hasLineOfSight(world, bot, bot.getEyePos(), pos)) {
                    cleanupHelper.noteSkip(task, allowActiveRecoveryMovement ? "blockedLOS" : "blockedLOSNoMove");
                    skipped++;
                    FortifyCleanupHelper.incrementReason(skipReasons, allowActiveRecoveryMovement ? "blockedLOS" : "blockedLOSNoMove");
                    continue;
                }
            }
            LookController.faceBlock(bot, pos);
            ops.sleepQuiet(30L);
            boolean mined = ops.digBlock(bot, world, pos);
            BlockState after = world.getBlockState(pos);
            if (mined && (after.isAir() || !ScaffoldService.SCAFFOLD_BLOCKS.contains(after.getBlock().asItem()))) {
                cleanupHelper.noteImmediateRetry(task, null);
                ScaffoldService.getScaffoldMemory(bot).remove(pos);
                cleanupHelper.noteResolved(task);
                removedScaffold++;
                it.remove();
            } else if (after.isAir() || !ScaffoldService.SCAFFOLD_BLOCKS.contains(after.getBlock().asItem())) {
                cleanupHelper.noteImmediateRetry(task, null);
                ScaffoldService.getScaffoldMemory(bot).remove(pos);
                cleanupHelper.noteResolved(task);
                alreadyResolved++;
                it.remove();
            } else {
                cleanupHelper.noteSkip(task, "digFailed");
                skipped++;
                FortifyCleanupHelper.incrementReason(skipReasons, "digFailed");
                continue;
            }
        }

        if (started > 0) {
            LOGGER.info("[FortifyCleanup] queue-process ctx={} started={} repaired={} scaffoldRemoved={} alreadyResolved={} skipped={} sealRiskSkips={} remaining={} reasons={}",
                    context, started, repaired, removedScaffold, alreadyResolved, skipped, sealRiskSkips,
                    cleanupHelper.queue.size(), FortifyCleanupHelper.formatReasonSummary(skipReasons));
        }
    }

    // ── end of a job ───────────────────────────────────────────────────────────

    /**
     * Closes the holes the bot carved during the job and could not close at the time, because it was standing in the
     * pocket they led out of or had already walked on. Walks (never mines) to a stand with open ground around it, then
     * leaves each repair to the same seal check as always.
     *
     * @return what to tell the player, or null when there is nothing to say
     */
    String settleCarveRepairs(ServerPlayerEntity bot, ServerWorld world) {
        if (bot == null || world == null || bot.isRemoved() || SkillManager.shouldAbortSkill(bot)) {
            return null;
        }
        List<DeferredCleanupTask> open = stillOpen(world);
        if (open.isEmpty()) {
            return null;
        }
        int started = open.size();
        int walledIn = dropWalledIn(bot, world, open);
        Map<CarveRepairStandPolicy.Cell, String> left = new CarveSettleLoop(settleSite(bot, world))
                .run(System.currentTimeMillis() + CarveSettleLoop.BUDGET_MS);
        BotActions.stop(bot);
        walledIn += dropWalledIn(bot, world, stillOpen(world));
        open = stillOpen(world);
        int closed = started - walledIn - open.size();
        int wouldSeal = 0;
        int needed = 0;
        int inUse = 0;
        int unreachable = 0;
        int failed = 0;
        int unfinished = 0;
        for (DeferredCleanupTask task : open) {
            String why = left.getOrDefault(cell(task.pos), "UNFINISHED");
            cleanupHelper.noteSkip(task, "settle:" + why);
            switch (why) {
                case "WOULD_SEAL" -> wouldSeal++;
                case "NEEDED" -> needed++;
                case "OCCUPIED" -> inUse++;
                case "FAILED" -> failed++;
                case "UNREACHABLE" -> unreachable++;
                default -> unfinished++;
            }
        }
        LOGGER.info("[FortifyCleanup] settle started={} closed={} walledIn={} remaining={} wouldSeal={} needed={} occupied={} unreachable={} failed={} unfinished={} botPos={} open={}",
                started, closed, walledIn, open.size(), wouldSeal, needed, inUse, unreachable, failed, unfinished,
                bot.getBlockPos().toShortString(), open.stream().map(t -> t.pos.toShortString()).toList());
        return CarveRepairStandPolicy.report(closed, walledIn, wouldSeal, needed, inUse, unreachable, failed, unfinished,
                open.isEmpty() ? "" : open.get(0).pos.toShortString());
    }

    private CarveSettleLoop.Site settleSite(ServerPlayerEntity bot, ServerWorld world) {
        return new CarveSettleLoop.Site() {
            @Override
            public long now() {
                return System.currentTimeMillis();
            }

            @Override
            public boolean aborted() {
                return SkillManager.shouldAbortSkill(bot);
            }

            @Override
            public CarveRepairStandPolicy.Cell bot() {
                return cell(bot.getBlockPos());
            }

            @Override
            public CarveRepairStandPolicy.Grid grid() {
                return gridOf(world);
            }

            @Override
            public List<CarveRepairStandPolicy.Cell> open() {
                return stillOpen(world).stream().map(t -> cell(t.pos)).toList();
            }

            @Override
            public boolean walk(List<CarveRepairStandPolicy.Cell> path, long deadline) {
                return walkPath(bot, path, deadline);
            }

            @Override
            public Map<CarveRepairStandPolicy.Cell, CarveSettleLoop.Sighting> closeFromHere(
                    List<CarveRepairStandPolicy.Cell> open, List<CarveRepairStandPolicy.Cell> hopeful, CarveRepairStandPolicy.Grid grid) {
                return FortifyCleanupProcessor.this.closeFromHere(bot, world, open, hopeful, grid);
            }

            @Override
            public CarveSettleLoop.Sighting look(CarveRepairStandPolicy.Cell hole, List<CarveRepairStandPolicy.Cell> open) {
                return occupant(bot, world, hole, open);
            }

            @Override
            public void waitsAt(CarveRepairStandPolicy.Cell hole, CarveRepairStandPolicy.Occupied who) {
                LOGGER.info("[FortifyCleanup] settle waits at {}: {}", pos(hole).toShortString(), who);
            }

            @Override
            public void pause(long ms) {
                ops.sleepQuiet(ms);
            }
        };
    }

    /** Takes holes out of the queue that ended up inside solid blocks: only digging the wall open again would reach them. */
    private int dropWalledIn(ServerPlayerEntity bot, ServerWorld world, List<DeferredCleanupTask> open) {
        CarveRepairStandPolicy.Grid grid = gridOf(world);
        int dropped = 0;
        for (DeferredCleanupTask task : open) {
            Set<CarveRepairStandPolicy.Cell> pocket =
                    CarveRepairStandPolicy.walledPocket(cell(task.pos), cell(bot.getBlockPos()), grid);
            if (!pocket.isEmpty() && emptyOfPeople(bot, world, pocket)) {
                LOGGER.info("[FortifyCleanup] settle left {}: walled in, nothing to reach it from", task.pos.toShortString());
                cleanupHelper.noteResolved(task);
                cleanupHelper.queue.remove(task);
                dropped++;
            }
        }
        return dropped;
    }

    private static boolean emptyOfPeople(ServerPlayerEntity bot, ServerWorld world, Set<CarveRepairStandPolicy.Cell> pocket) {
        net.minecraft.util.math.Box box = null;
        for (CarveRepairStandPolicy.Cell c : pocket) {
            net.minecraft.util.math.Box one = new net.minecraft.util.math.Box(pos(c));
            box = box == null ? one : box.union(one);
        }
        net.minecraft.util.math.Box area = box;
        return net.wcfcarolina13.GameAI.services.supply.SupplyServerHop.call(world.getServer(), () ->
                world.getEntitiesByClass(LivingEntity.class, area, e -> BotActions.isSomebody(e, bot)
                        && pocket.stream().anyMatch(c -> e.getBoundingBox().intersects(new net.minecraft.util.math.Box(pos(c)))))
                        .isEmpty(), 2_000L, false);
    }

    private record Person(java.util.UUID id, CarveRepairStandPolicy.Cell feet, boolean climbs, boolean inTheHole) {}

    /**
     * Is a player, another fren, a villager or a pet in the hole, or would closing it take away their way out? The seal
     * check looks after the bot that does the closing, and nobody else.
     */
    private static CarveSettleLoop.Sighting occupant(ServerPlayerEntity bot, ServerWorld world, CarveRepairStandPolicy.Cell hole,
                                                     java.util.Collection<CarveRepairStandPolicy.Cell> open) {
        net.minecraft.util.math.Box block = new net.minecraft.util.math.Box(pos(hole));
        List<Person> people = net.wcfcarolina13.GameAI.services.supply.SupplyServerHop.call(world.getServer(), () ->
                world.getEntitiesByClass(LivingEntity.class, block.expand(PEOPLE_RADIUS), e -> BotActions.isSomebody(e, bot))
                        .stream().map(e -> new Person(e.getUuid(), cell(e.getBlockPos()),
                                e instanceof net.minecraft.entity.player.PlayerEntity, e.getBoundingBox().intersects(block)))
                        .toList(), 2_000L, null);
        if (people == null) {
            return CarveSettleLoop.Sighting.NO_ANSWER;
        }
        CarveRepairStandPolicy.Grid grid = gridOf(world);
        Set<java.util.UUID> inTheHole = new java.util.HashSet<>();
        for (Person person : people) {
            if (CarveRepairStandPolicy.shutsIn(person.feet(), hole, open, grid, person.climbs())) {
                return new CarveSettleLoop.Sighting(CarveRepairStandPolicy.Occupied.BEHIND_IT, Set.of());
            }
            if (person.inTheHole()) {
                inTheHole.add(person.id());
            }
        }
        return inTheHole.isEmpty() ? CarveSettleLoop.Sighting.NOBODY
                : new CarveSettleLoop.Sighting(CarveRepairStandPolicy.Occupied.IN_THE_HOLE, inTheHole);
    }

    /** Closing this carved hole now would wall in another one that is still open, or somebody. */
    boolean stillNeeded(ServerPlayerEntity bot, ServerWorld world, BlockPos pos, java.util.Collection<BlockPos> alsoOpen) {
        Set<CarveRepairStandPolicy.Cell> open = new java.util.HashSet<>();
        cleanupHelper.openCarveRepairs().forEach(t -> open.add(cell(t.pos)));
        alsoOpen.forEach(p -> open.add(cell(p)));
        open.removeIf(c -> !world.getBlockState(new BlockPos(c.x(), c.y(), c.z())).isAir());
        return CarveRepairStandPolicy.wallsInAnother(cell(pos), open, cell(bot.getBlockPos()), gridOf(world))
                || occupant(bot, world, cell(pos), open).who() != CarveRepairStandPolicy.Occupied.NOBODY;
    }

    /** Open carved holes in this world. The ones something else has filled since leave the queue here. */
    private List<DeferredCleanupTask> stillOpen(ServerWorld world) {
        List<DeferredCleanupTask> open = new ArrayList<>();
        for (DeferredCleanupTask task : cleanupHelper.openCarveRepairs()) {
            if (task.originalState == null || !world.getBlockState(task.pos).isAir()) {
                cleanupHelper.noteResolved(task);
                cleanupHelper.queue.remove(task);
            } else {
                open.add(task);
            }
        }
        return open;
    }

    /**
     * Closes what can be closed from where the bot stands, the farthest first so a near block doesn't hide a far one.
     *
     * @return who was seen at the holes that were looked at and are still open
     */
    private Map<CarveRepairStandPolicy.Cell, CarveSettleLoop.Sighting> closeFromHere(ServerPlayerEntity bot, ServerWorld world,
                               List<CarveRepairStandPolicy.Cell> holes, List<CarveRepairStandPolicy.Cell> hopeful,
                               CarveRepairStandPolicy.Grid grid) {
        if (!CarveRepairStandPolicy.staysFree(cell(bot.getBlockPos()), holes, grid)) {
            return Map.of();
        }
        Map<CarveRepairStandPolicy.Cell, CarveSettleLoop.Sighting> seen = new java.util.HashMap<>();
        List<DeferredCleanupTask> order = stillOpen(world);
        BlockPos at = bot.getBlockPos();
        order.sort(java.util.Comparator.comparingDouble((DeferredCleanupTask t) -> at.getSquaredDistance(t.pos)).reversed());
        for (DeferredCleanupTask task : order) {
            String why;
            if (!ops.isWithinReach(bot, task.pos)) {
                continue;
            } else if (ctx.wouldRepairSealCurrentExit(bot, world, task.pos)) {
                why = "sealRisk";
            } else if (CarveRepairStandPolicy.wallsInAnother(cell(task.pos),
                    hopeful.stream().filter(c -> world.getBlockState(pos(c)).isAir()).toList(),
                    cell(bot.getBlockPos()), gridOf(world))) {
                why = "stillNeeded";
            } else {
                CarveSettleLoop.Sighting there = occupant(bot, world, cell(task.pos), holes);
                seen.put(cell(task.pos), there);
                if (there.who() != CarveRepairStandPolicy.Occupied.NOBODY) {
                    why = "somebody there: " + there.who();
                } else if (!ops.hasLineOfSight(world, bot, bot.getEyePos(), task.pos)) {
                    why = "blockedLOS";
                } else {
                    LookController.faceBlock(bot, task.pos);
                    ReplaceBlockResult result = tryReplaceMinedBlock(bot, world, task.pos, task.originalState, task.mandatory,
                            "fortify-settle");
                    if (result.success()) {
                        seen.remove(cell(task.pos));
                        continue;
                    }
                    why = result.reason();
                    if (BotActions.SOMEBODY_IN_THE_WAY.equals(why)) {
                        seen.put(cell(task.pos), new CarveSettleLoop.Sighting(CarveRepairStandPolicy.Occupied.IN_THE_HOLE,
                                Set.of(CarveSettleLoop.UNKNOWN)));
                    }
                }
            }
            LOGGER.info("[FortifyCleanup] settle could not close {} from {}: {}", task.pos.toShortString(),
                    bot.getBlockPos().toShortString(), why);
        }
        return seen;
    }

    /** Follows a path of neighbouring cells. False when the bot stops getting closer. */
    private boolean walkPath(ServerPlayerEntity bot, List<CarveRepairStandPolicy.Cell> path, long deadline) {
        for (CarveRepairStandPolicy.Cell step : path) {
            BlockPos pos = new BlockPos(step.x(), step.y(), step.z());
            Vec3d centre = Vec3d.ofBottomCenter(pos);
            long stepDeadline = Math.min(deadline, System.currentTimeMillis() + 2_500L);
            while (true) {
                double dx = bot.getX() - centre.x;
                double dz = bot.getZ() - centre.z;
                if (dx * dx + dz * dz < 0.12D && Math.abs(bot.getY() - centre.y) < 0.6D) {
                    break;
                }
                if (System.currentTimeMillis() > stepDeadline || SkillManager.shouldAbortSkill(bot)) {
                    LOGGER.info("[FortifyCleanup] settle walk stopped at {} on the way to {}",
                            bot.getBlockPos().toShortString(), pos.toShortString());
                    return false;
                }
                LookController.faceBlock(bot, pos);
                if (bot.isOnGround() && centre.y > bot.getY() + 0.6D) {
                    BotActions.jump(bot);
                }
                BotActions.applyMovementInput(bot, centre, 0.2D);
                ops.sleepQuiet(50L);
            }
        }
        BotActions.stop(bot);
        ops.sleepQuiet(100L);
        return true;
    }

    private static CarveRepairStandPolicy.Cell cell(BlockPos pos) {
        return new CarveRepairStandPolicy.Cell(pos.getX(), pos.getY(), pos.getZ());
    }

    private static BlockPos pos(CarveRepairStandPolicy.Cell cell) {
        return new BlockPos(cell.x(), cell.y(), cell.z());
    }

    private static CarveRepairStandPolicy.Grid gridOf(ServerWorld world) {
        ChunkBlockReader blocks = new ChunkBlockReader(world);
        return new CarveRepairStandPolicy.Grid() {
            @Override
            public boolean clear(int x, int y, int z) {
                BlockState state = blocks.isLoaded(x, z) ? blocks.state(x, y, z) : null;
                return state != null && state.getFluidState().isEmpty() && (state.isAir() || state.isReplaceable())
                        && !state.isIn(net.minecraft.registry.tag.BlockTags.FIRE);
            }

            @Override
            public boolean supports(int x, int y, int z) {
                BlockState state = blocks.isLoaded(x, z) ? blocks.state(x, y, z) : null;
                return state != null && !state.isAir() && !state.isReplaceable()
                        && !state.getCollisionShape(world, new BlockPos(x, y, z)).isEmpty()
                        && !state.isOf(net.minecraft.block.Blocks.MAGMA_BLOCK) && !state.isOf(net.minecraft.block.Blocks.CACTUS);
            }

            @Override
            public boolean wall(int x, int y, int z) {
                BlockState state = blocks.isLoaded(x, z) ? blocks.state(x, y, z) : null;
                return state != null && state.isOpaqueFullCube();
            }

            @Override
            public boolean opens(int x, int y, int z) {
                BlockState state = blocks.isLoaded(x, z) ? blocks.state(x, y, z) : null;
                return state != null && (state.getBlock() instanceof net.minecraft.block.DoorBlock
                        || state.getBlock() instanceof net.minecraft.block.FenceGateBlock
                        || state.getBlock() instanceof net.minecraft.block.TrapdoorBlock);
            }

            @Override
            public boolean climbs(int x, int y, int z) {
                BlockState state = blocks.isLoaded(x, z) ? blocks.state(x, y, z) : null;
                return state != null && state.isIn(net.minecraft.registry.tag.BlockTags.CLIMBABLE);
            }
        };
    }

    static ReplaceFailureKind classifyReplaceFailureKind(String reason) {
        if (reason == null || reason.isBlank()) return ReplaceFailureKind.OTHER;
        if (reason.startsWith("bot-intersects-target")) return ReplaceFailureKind.BOT_OCCUPIES;
        if (reason.startsWith("out-of-reach")) return ReplaceFailureKind.OUT_OF_REACH;
        if (reason.startsWith("no-line-of-sight")) return ReplaceFailureKind.LOS_BLOCKED;
        if (reason.startsWith("no-block-item-available")) return ReplaceFailureKind.NO_MATERIAL;
        return ReplaceFailureKind.OTHER;
    }

    ReplaceBlockResult tryReplaceMinedBlock(ServerPlayerEntity bot, ServerWorld world, BlockPos pos,
                                                    BlockState originalState, boolean mandatory, String context) {
        if (bot == null || world == null || pos == null || originalState == null) {
            return new ReplaceBlockResult(false, ReplaceFailureKind.OTHER, "invalid-args");
        }
        if (!world.getBlockState(pos).isAir()) {
            return new ReplaceBlockResult(true, ReplaceFailureKind.NONE, null);
        }

        Item originalItem = originalState.getBlock().asItem();
        List<Item> replacements;
        if (mandatory) {
            Set<Item> seen = new LinkedHashSet<>();
            if (originalItem != Items.AIR) seen.add(originalItem);
            seen.addAll(FortifyLayoutHelper.STONE_BRICK_FALLBACKS);
            seen.addAll(FortifyLayoutHelper.COBBLE_FALLBACKS);
            replacements = new ArrayList<>(seen);
        } else if (originalItem != Items.AIR) {
            replacements = List.of(originalItem, Items.COBBLESTONE, Items.STONE, Items.DIRT);
        } else {
            replacements = List.of(Items.COBBLESTONE, Items.STONE, Items.DIRT);
        }

        int attempts = mandatory ? (1 + FORTIFY_MANDATORY_REPLACE_RETRIES) : 1;
        ReplaceBlockResult last = new ReplaceBlockResult(false, ReplaceFailureKind.OTHER, "not-attempted");
        for (int attempt = 1; attempt <= attempts; attempt++) {
            if (bot.getBoundingBox().intersects(new net.minecraft.util.math.Box(pos))) {
                BlockPos safe = SafePositionService.findSafeNear(world, bot.getBlockPos(), 2);
                if (safe != null && !safe.equals(bot.getBlockPos())) {
                    ops.walkToTarget(bot.getCommandSource(), bot, safe, 1000L);
                }
            }

            BotActions.PlaceResult place = BotActions.tryPlaceBlockAt(bot, pos, Direction.UP, replacements, false);
            if (place.success()) {
                LOGGER.info("[FortifyNav] Replaced mined block at {}", pos.toShortString());
                return new ReplaceBlockResult(true, ReplaceFailureKind.NONE, null);
            }
            ReplaceFailureKind kind = classifyReplaceFailureKind(place.reason());
            last = new ReplaceBlockResult(false, kind, place.reason());

            boolean finalAttempt = attempt >= attempts;
            if (!finalAttempt && mandatory && last.retryable()) {
                LookController.faceBlock(bot, pos);
                if (kind == ReplaceFailureKind.OUT_OF_REACH
                        && bot.getBlockPos().getSquaredDistance(pos)
                        <= (double) (FORTIFY_CLEANUP_REPAIR_STAGE_MAX_DIST * FORTIFY_CLEANUP_REPAIR_STAGE_MAX_DIST)) {
                    ops.walkTowardBlock(bot, pos, 500L);
                } else {
                    BotActions.stop(bot);
                }
                ops.sleepQuiet(FORTIFY_MANDATORY_REPLACE_RETRY_SLEEP_MS);
                if (!world.getBlockState(pos).isAir()) {
                    return new ReplaceBlockResult(true, ReplaceFailureKind.NONE, null);
                }
            }
        }

        // Fallback: bypass vanilla placement with direct setBlockState for mandatory repairs.
        // This handles cases where blockItem.place() rejects placement due to a dropped item or a mob,
        // line-of-sight issues, or worker-thread read races on block state.
        // Note: forceReplaceBlock has its own server-thread isAir() guard, so no outer check needed.
        if (mandatory) {
            BotActions.PlaceResult forced = BotActions.forceReplaceBlock(bot, pos, replacements);
            if (forced.success() || !world.getBlockState(pos).isAir()) {
                LOGGER.info("[FortifyNav] Force-replaced mined block at {} (bypassed vanilla placement)", pos.toShortString());
                return new ReplaceBlockResult(true, ReplaceFailureKind.NONE, null);
            }
            LOGGER.warn("[FortifyNav] Force-replace also failed pos={} reason={}", pos.toShortString(), forced.reason());
            if (BotActions.SOMEBODY_IN_THE_WAY.equals(forced.reason())) {
                last = new ReplaceBlockResult(false, ReplaceFailureKind.OTHER, forced.reason());
            }
        }

        String ctx = context == null ? "fortify-nav" : context;
        if (mandatory) {
            LOGGER.warn("[FortifyNav] replace-fail ctx={} pos={} mandatory=true reason={}",
                    ctx, pos.toShortString(), last.reason());
        } else {
            LOGGER.debug("[FortifyNav] replace-fail ctx={} pos={} mandatory=false reason={}",
                    ctx, pos.toShortString(), last.reason());
        }
        return last;
    }

    void queueMandatoryCarveRepairIfNeeded(ServerPlayerEntity bot, ServerWorld world,
                                                   BlockPos pos, BlockState originalState,
                                                   boolean mandatory, String context) {
        if (!mandatory || pos == null || originalState == null) return;
        if (world != null && !world.getBlockState(pos).isAir()) return;
        String ctx = context == null ? "fortify-nav" : context;
        cleanupHelper.queue(FortifyCleanupKind.CARVE_REPAIR, pos, originalState, true, ctx);
    }

    void verifyCarveRepairColumn(ServerPlayerEntity bot, ServerWorld world,
                                         BlockPos feetPos, BlockState feetOriginal, boolean feetMandatory,
                                         BlockPos headPos, BlockState headOriginal, boolean headMandatory,
                                         BlockPos overheadPos, BlockState overheadOriginal, boolean overheadMandatory,
                                         String context) {
        queueMandatoryCarveRepairIfNeeded(bot, world, feetPos, feetOriginal, feetMandatory, context);
        queueMandatoryCarveRepairIfNeeded(bot, world, headPos, headOriginal, headMandatory, context);
        queueMandatoryCarveRepairIfNeeded(bot, world, overheadPos, overheadOriginal, overheadMandatory, context);
    }

    /**
     * Closes the gap the bot just broke, in the order given. What can't be closed yet, or is the only way out for
     * somebody, is queued if it belongs to the wall. Entries without a block, because nothing was mined there, are skipped.
     */
    void closeGap(ServerPlayerEntity bot, ServerWorld world, List<DeferredRepair> gap, String context) {
        List<BlockPos> positions = gap.stream().filter(part -> part.state() != null).map(DeferredRepair::pos).toList();
        for (DeferredRepair part : gap) {
            if (part.state() == null || !world.getBlockState(part.pos()).isAir()) {
                continue;
            }
            if (stillNeeded(bot, world, part.pos(), positions)) {
                LOGGER.info("[FortifyNav] Gap at {} stays open for now: still-needed", part.pos().toShortString());
            } else if (tryReplaceMinedBlock(bot, world, part.pos(), part.state(), part.mandatory(), context).success()) {
                continue;
            }
            queueMandatoryCarveRepairIfNeeded(bot, world, part.pos(), part.state(), part.mandatory(), context);
        }
    }
}
