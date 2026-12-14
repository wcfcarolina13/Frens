package net.wcfcarolina13.GameAI.souls;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Keys of the first-sighting registry ({@link SoulTypes.SoulMind#seen()}), #170. The situation
 * snapshot lists a herd as {@code "cow x4"}; the registry must key the animal on its bare type, or
 * a bigger herd reads as a new first sighting. Pure, no game types.
 */
final class SoulSeenKeys {

    static final String ANIMAL_PREFIX = "animal:";
    private static final Pattern HERD_COUNT = Pattern.compile("\\s+x\\d+$");

    private SoulSeenKeys() {
    }

    /** {@code "cow x4"} becomes {@code "cow"}; a name without a herd count is returned trimmed. */
    static String bareAnimalName(String animal) {
        String s = animal == null ? "" : animal.trim();
        return HERD_COUNT.matcher(s).replaceFirst("");
    }

    /** The registry key for a nearby-animal entry: {@code "animal:cow"} for {@code "Cow x4"}. */
    static String animalKey(String animal) {
        return ANIMAL_PREFIX + bareAnimalName(animal).toLowerCase(Locale.ROOT);
    }

    /** Legacy keys written with a herd count ({@code "animal:cow x2"}) map to the bare key; others pass through. */
    static String normalise(String key) {
        if (key == null || !key.startsWith(ANIMAL_PREFIX)) {
            return key;
        }
        return ANIMAL_PREFIX + bareAnimalName(key.substring(ANIMAL_PREFIX.length()));
    }

    /** {@link #normalise} over a whole registry, keeping first-insertion order when keys collapse. */
    static Set<String> normaliseAll(Set<String> seen) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String key : seen) {
            if (key != null) {
                out.add(normalise(key));
            }
        }
        return out;
    }
}
