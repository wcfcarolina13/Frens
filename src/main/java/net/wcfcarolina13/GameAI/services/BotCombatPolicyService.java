package net.wcfcarolina13.GameAI.services;

import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.server.network.ServerPlayerEntity;

import java.util.Set;

/**
 * Central policy for whether a bot is allowed to engage a given entity in combat, and whether
 * taking damage from an entity should trigger pacifist flee instead of retaliation.
 *
 * <p>Combines two independent controls:
 * <ol>
 *   <li>Per-mob-type attack filter ({@link MobAttackFilterService}, separate from
 *       {@code attack_named_mobs}): a mob whose entity type is ignored is NEVER attacked on any
 *       combat, self-defense, animal-defense, mutual-aid, guard/patrol/follow, or hunt path, and
 *       causes the bot to flee if it attacks the bot (Bradley 2026-12-15, item 166).</li>
 *   <li>Name-tagged mob protection ({@link BotHomeService#isAttackNamedMobs}): when OFF (default),
 *       name-tagged mobs are off-limits and trigger flee if they hit the bot.</li>
 * </ol>
 *
 * <p>Threat detection itself (see {@code EntityUtil.isHostile}) is intentionally left unchanged so
 * filtered and named hostiles still appear in scans and {@link BotFleeService} can fire flee
 * behavior when they damage the bot.
 */
public final class BotCombatPolicyService {

    private BotCombatPolicyService() {}

    /**
     * @return {@code false} if {@code target} is blocked by {@code bot}'s per-mob attack filter
     *         or is name-tagged while {@code attackNamedMobs} is off; {@code true} otherwise.
     */
    public static boolean shouldBotAttack(Entity target, ServerPlayerEntity bot) {
        if (target == null) return false;
        if (!(target instanceof LivingEntity living)) return true;
        boolean attackNamed = bot != null && BotHomeService.isAttackNamedMobs(bot);
        Set<String> filtered = bot != null ? MobAttackFilterService.getFilteredMobs(bot) : Set.of();
        String typeId = MobAttackFilterService.entityTypeId(living);
        return MobAttackFilterPolicy.shouldAttack(living.hasCustomName(), attackNamed, typeId, filtered);
    }

    /**
     * @return {@code true} if damage from {@code attacker} should force {@code bot} to flee
     *         instead of retaliating (non-player mob whose type is filtered, or name-tagged mob
     *         with {@code attackNamedMobs} off).
     */
    public static boolean shouldFleeFromAttacker(Entity attacker, ServerPlayerEntity bot) {
        if (attacker == null || bot == null) return false;
        if (!(attacker instanceof LivingEntity living)) return false;
        boolean isPlayer = attacker instanceof PlayerEntity;
        boolean attackNamed = BotHomeService.isAttackNamedMobs(bot);
        Set<String> filtered = MobAttackFilterService.getFilteredMobs(bot);
        String typeId = MobAttackFilterService.entityTypeId(living);
        return MobAttackFilterPolicy.shouldFleeOnDamage(isPlayer, living.hasCustomName(), attackNamed, typeId, filtered);
    }
}
