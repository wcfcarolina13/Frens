package net.wcfcarolina13.GameAI.services;

/**
 * Decides whether an entity near a bot should be checked against rule 4
 * (farm animal on the bot's preferred home base, next to a hay bale) so it can
 * join the animal-defense watch list.
 *
 * <p>Step 1 of {@link BotAnimalDefenseService} only sees a farm animal when a
 * hostile targets it, and no vanilla hostile targets a sheep or cow; a stray
 * arrow or a swipe at something else never sets a target. Step 2 closes that
 * gap by watching farm animals, but only ones hit in the last ~10 ticks
 * ({@code hurtTime > 0}), so the costly rule-4 check (base lookup plus a
 * 17x17x17 hay-bale scan) runs only for those few.</p>
 *
 * <p>Player attackers are left out on purpose: bots hunt near bases and the
 * commander butchers their own herd, so a player hit is not a raid on the farm.
 * Hits with no attacker (fire, falls, cactus) are left out too: Step 2 has
 * nobody to engage, and a burning sheep would rerun the hay scan every scan.</p>
 */
public final class FarmAnimalWatchPolicy {

    private FarmAnimalWatchPolicy() {}

    /**
     * True when the rule-4 check should run for this entity. Cheapest tests
     * come first; callers run rule 4 only when this returns true.
     *
     * @param alreadyListed    the entity is already on the watch list
     * @param hurtTime         vanilla {@code LivingEntity.hurtTime} (ticks left of the hurt flash)
     * @param isAnimal         the entity is an {@code AnimalEntity} (rule 4's victim set)
     * @param hasAttacker      the entity has a last attacker (null for fire, falls, cactus)
     * @param attackerIsPlayer the entity's last attacker is a player (human or bot)
     * @param listSize         current watch-list size
     * @param cap              watch-list hard cap
     */
    public static boolean shouldCheckRule4(
            boolean alreadyListed,
            int hurtTime,
            boolean isAnimal,
            boolean hasAttacker,
            boolean attackerIsPlayer,
            int listSize,
            int cap) {
        if (alreadyListed) return false;
        if (listSize >= cap) return false;
        if (hurtTime <= 0) return false;
        if (!isAnimal) return false;
        if (!hasAttacker) return false;
        return !attackerIsPlayer;
    }
}
