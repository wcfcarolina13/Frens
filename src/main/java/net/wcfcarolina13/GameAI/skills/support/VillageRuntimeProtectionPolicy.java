package net.wcfcarolina13.GameAI.skills.support;

import java.util.Collection;
import java.util.function.Function;
import java.util.function.Predicate;

final class VillageRuntimeProtectionPolicy {

    private VillageRuntimeProtectionPolicy() {
    }

    /** Same as the five-argument form with no Spawn-base protection. */
    static TreeDetector.WoodcutProtectionDecision decideWoodcutProtection(boolean explicitProtectedZone,
                                                                          boolean nearSavedBase,
                                                                          boolean insideFortificationZone,
                                                                          boolean insideMappedVillage) {
        return decideWoodcutProtection(explicitProtectedZone, nearSavedBase, false,
                insideFortificationZone, insideMappedVillage);
    }

    /**
     * Woodcut protection verdict. {@code explicitProtectedZone} arrives with SERVER-owned base
     * auto-zones already filtered out by the caller, and {@code nearSavedBase} counts only
     * player-owned bases. {@code insideBlockedSpawnBase} is the server Spawn base (zone or radius)
     * when the admin toggle has not opened it to woodcut; it is reported as its own reason so the
     * bot can say why it leaves spawn. Player claims win the tie, since their line is more useful.
     */
    static TreeDetector.WoodcutProtectionDecision decideWoodcutProtection(boolean explicitProtectedZone,
                                                                          boolean nearSavedBase,
                                                                          boolean insideBlockedSpawnBase,
                                                                          boolean insideFortificationZone,
                                                                          boolean insideMappedVillage) {
        if (explicitProtectedZone) {
            return new TreeDetector.WoodcutProtectionDecision(true, "admin-zone");
        }
        if (nearSavedBase) {
            return new TreeDetector.WoodcutProtectionDecision(true, "base-radius");
        }
        if (insideBlockedSpawnBase) {
            return new TreeDetector.WoodcutProtectionDecision(true, WoodcutBaseAccessPolicy.SPAWN_BASE_REASON);
        }
        if (insideFortificationZone) {
            return new TreeDetector.WoodcutProtectionDecision(true, "fort-buffer");
        }
        if (insideMappedVillage) {
            return new TreeDetector.WoodcutProtectionDecision(true, "mapped-village");
        }
        return new TreeDetector.WoodcutProtectionDecision(false, "none");
    }

    /**
     * Woodcut verdict from the explicit-zone classification. A position whose blocking zones are
     * all player base auto-zones ({@code playerBaseZonesOnly}) is a base, not an admin area, so it
     * reports "base-radius" and the bot says the "inside your base" line (#93). Any user-drawn or
     * unknown zone among them keeps "admin-zone".
     */
    static TreeDetector.WoodcutProtectionDecision decideWoodcutProtection(WoodcutBaseAccessPolicy.ZoneVerdict zoneVerdict,
                                                                          boolean playerBaseZonesOnly,
                                                                          boolean nearPlayerBase,
                                                                          boolean insideBlockedSpawnBase,
                                                                          boolean insideFortificationZone,
                                                                          boolean insideMappedVillage) {
        boolean otherZone = zoneVerdict == WoodcutBaseAccessPolicy.ZoneVerdict.OTHER;
        boolean baseZone = otherZone && playerBaseZonesOnly;
        return decideWoodcutProtection(otherZone && !baseZone, nearPlayerBase || baseZone,
                insideBlockedSpawnBase, insideFortificationZone, insideMappedVillage);
    }

    /**
     * True when every containing zone that classifies as {@link WoodcutBaseAccessPolicy.ZoneKind#OTHER}
     * is a base auto-zone (an OTHER base auto-zone always has a player owner). A null zone or kind,
     * or a user-drawn zone, makes it false. Server and legacy base zones are ignored here.
     */
    static <T> boolean otherZonesAreAllPlayerBases(Collection<T> containingZones,
                                                   Function<T, WoodcutBaseAccessPolicy.ZoneKind> kindOf,
                                                   Predicate<T> isBaseAutoZone) {
        if (containingZones == null || containingZones.isEmpty()) {
            return false;
        }
        return !anyNonExemptZone(containingZones, zone -> {
            WoodcutBaseAccessPolicy.ZoneKind kind = kindOf.apply(zone);
            return kind != null && (kind != WoodcutBaseAccessPolicy.ZoneKind.OTHER || isBaseAutoZone.test(zone));
        });
    }

    /**
     * True when any of the explicit zones containing a position is not exempt. Overlapping
     * zones: one non-exempt zone is enough to block, whatever exempt zones sit alongside it.
     * A null element is treated as non-exempt (conservative).
     */
    static <T> boolean anyNonExemptZone(Collection<T> containingZones, Predicate<T> exempt) {
        if (containingZones == null || containingZones.isEmpty()) {
            return false;
        }
        for (T zone : containingZones) {
            if (zone == null || !exempt.test(zone)) {
                return true;
            }
        }
        return false;
    }
}
