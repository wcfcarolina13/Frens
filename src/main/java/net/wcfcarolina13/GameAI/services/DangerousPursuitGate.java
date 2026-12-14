package net.wcfcarolina13.GameAI.services;

import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.HostileEntity;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.entity.mob.Monster;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.world.World;
import net.wcfcarolina13.GameAI.BotActions;

/**
 * Safety gate for "should the bot pursue this thing?". Composes four rules
 * the user flagged after watching the bot dive into dangerous places:
 *
 * <ol>
 *   <li>Predicted fall damage (target more than 4 blocks below bot) → reject.</li>
 *   <li>Light level 0 at the target → reject (pitch-black caves spawn mobs and
 *       the bot's combat reach is impaired).</li>
 *   <li>2+ visible hostile mobs within 5 blocks of the target → reject.</li>
 *   <li>Non-aggroed mob → require a long-range weapon to engage, unless the
 *       animal-defense service marked it as attacking an owned or named animal.</li>
 * </ol>
 *
 * <p>Used at two call sites:
 * <ul>
 *   <li>{@link DropSweepService} — gate per-drop acceptance (rules 1–3).</li>
 *   <li>BotEventHandler.engageHostiles — non-aggro filter (rule 4) +
 *       optional environment guard for combat initiation.</li>
 * </ul>
 */
public final class DangerousPursuitGate {

    private static final double FALL_REJECT_BLOCKS = 4.0D;
    private static final int MULTI_MOB_REJECT_THRESHOLD = 2;
    private static final double MULTI_MOB_SCAN_RADIUS = 5.0D;

    private DangerousPursuitGate() {}

    /**
     * Drop-sweep / move-to-position pursuit gate. Returns false if any of
     * the environment rules reject the target.
     */
    public static boolean isLocationSafeForPursuit(ServerPlayerEntity bot, BlockPos targetPos, World world) {
        if (bot == null || targetPos == null || !(world instanceof ServerWorld serverWorld)) {
            return true;
        }
        // Rule 1: target sits well below bot.
        // ItemEntities/XP orbs at bot.y - 5 mean diving into a hole.
        if (bot.getY() - targetPos.getY() > FALL_REJECT_BLOCKS) {
            return false;
        }
        // Rule 2: pitch-black target. Combined sky + block light.
        // Hostile spawn threshold is light <= 0 (1.18+); we mirror that.
        if (serverWorld.getLightLevel(targetPos) <= 0) {
            return false;
        }
        // Rule 3: too many hostiles clustered around the target.
        Box box = new Box(
                targetPos.getX() - MULTI_MOB_SCAN_RADIUS, targetPos.getY() - MULTI_MOB_SCAN_RADIUS, targetPos.getZ() - MULTI_MOB_SCAN_RADIUS,
                targetPos.getX() + 1 + MULTI_MOB_SCAN_RADIUS, targetPos.getY() + 1 + MULTI_MOB_SCAN_RADIUS, targetPos.getZ() + 1 + MULTI_MOB_SCAN_RADIUS);
        int hostileCount = 0;
        for (Entity e : serverWorld.getOtherEntities(bot, box)) {
            if (e == null || !e.isAlive() || e.isRemoved()) {
                continue;
            }
            if (e instanceof HostileEntity || e instanceof Monster) {
                hostileCount++;
                if (hostileCount >= MULTI_MOB_REJECT_THRESHOLD) {
                    return false;
                }
            }
        }
        // Rule 5: locked-gate enclosure. Sample the bot→target line; if any
        // sampled cell is a tracked locked door/gate/trapdoor, reject. This
        // catches the common case "drop is inside the user's locked enclosure,
        // bot is outside" without needing the lock service to model zones.
        if (rayCrossesLockedGate(bot, targetPos, serverWorld)) {
            return false;
        }
        return true;
    }

    /**
     * Sample the bot→target line; return true if any sampled cell is a
     * tracked locked door/gate/trapdoor. Used by drop-sweep AND combat
     * targeting to keep the bot out of locked enclosures it's not supposed
     * to enter (e.g. user's animal pen, crop garden behind a locked gate).
     */
    public static boolean crossesLockedGate(ServerPlayerEntity bot, BlockPos targetPos, World world) {
        if (bot == null || targetPos == null || !(world instanceof ServerWorld serverWorld)) {
            return false;
        }
        return rayCrossesLockedGate(bot, targetPos, serverWorld);
    }

    private static boolean rayCrossesLockedGate(ServerPlayerEntity bot, BlockPos targetPos, ServerWorld world) {
        double ax = bot.getX();
        double ay = bot.getY() + bot.getStandingEyeHeight() * 0.5D;
        double az = bot.getZ();
        double bx = targetPos.getX() + 0.5D;
        double by = targetPos.getY() + 0.5D;
        double bz = targetPos.getZ() + 0.5D;
        double dx = bx - ax;
        double dy = by - ay;
        double dz = bz - az;
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (dist < 0.5D) {
            return false;
        }
        int steps = Math.max(2, (int) Math.ceil(dist));
        for (int i = 1; i < steps; i++) {
            double t = (double) i / steps;
            BlockPos sample = BlockPos.ofFloored(ax + dx * t, ay + dy * t, az + dz * t);
            if (LockableBlockService.isLocked(world, sample)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Combat target acceptance gate for non-aggroed mobs. Returns true only
     * if the mob is currently targeting the bot (real threat to defend
     * against) OR the bot has a long-range weapon to safely engage from
     * distance. Aggressive close-quarters pursuit of a non-aggroed mob with
     * only a melee weapon is the failure mode this rule prevents. A mob
     * {@link BotAnimalDefenseService} marked as a defended-animal attacker
     * also passes when {@link #isLocationSafeForPursuit} accepts its spot, so
     * a melee bot defends the animal; the name-tag and locked-gate filters
     * still apply to it.
     */
    public static boolean shouldEngageNonAggro(ServerPlayerEntity bot, Entity candidate) {
        if (bot == null || candidate == null) {
            return false;
        }
        if (!(candidate instanceof MobEntity mob)) {
            // Non-mob entity (e.g. some misc hostile we don't normally see) — let it through.
            return NonAggroEngagePolicy.allows(false, false, false, false, false);
        }
        LivingEntity target = mob.getTarget();
        boolean targetsBot = target == bot;
        // A mob attacking an owned or named animal that the defense service marked for this bot
        // is fought even with a melee weapon (T1), but only where the pursuit safety rules
        // (depth, darkness, cluster, locked gate) accept its spot.
        boolean defended = !targetsBot && BotAnimalDefenseService.isDefendedAttacker(bot, candidate);
        boolean defendedSpotSafe = defended
                && isLocationSafeForPursuit(bot, candidate.getBlockPos(), bot.getEntityWorld());
        boolean ranged = !targetsBot && !(defended && defendedSpotSafe) && BotActions.hasRangedWeapon(bot);
        return NonAggroEngagePolicy.allows(true, targetsBot, defended, defendedSpotSafe, ranged);
    }
}
