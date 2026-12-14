package net.wcfcarolina13.GameAI.services;

/**
 * Pure decision behind {@link DangerousPursuitGate#shouldEngageNonAggro}: may the bot start a
 * fight with this candidate?
 * <ul>
 *   <li>Not a mob (no AI target to read): pass.</li>
 *   <li>A mob targeting the bot: pass (self-defense).</li>
 *   <li>A mob the animal-defense service marked as attacking an owned or named animal: pass,
 *       so a melee-only bot still defends the animal (tamed-animal defense spec, "Attacker within
 *       ~16 blocks (engage)"; T1).</li>
 *   <li>Any other mob: only with a ranged weapon.</li>
 * </ul>
 * The other combat filters (name-tag, locked gate, self-preservation HP) are applied elsewhere and
 * still hold for a defended attacker.
 */
public final class NonAggroEngagePolicy {

    private NonAggroEngagePolicy() {
    }

    public static boolean allows(boolean isMob, boolean targetsBot, boolean defendedAttacker,
                                 boolean defendedSpotSafe, boolean hasRangedWeapon) {
        if (!isMob) {
            return true;
        }
        return targetsBot || (defendedAttacker && defendedSpotSafe) || hasRangedWeapon;
    }
}
