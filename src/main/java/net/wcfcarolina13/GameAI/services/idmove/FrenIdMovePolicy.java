package net.wcfcarolina13.GameAI.services.idmove;

import net.wcfcarolina13.GameAI.services.WorldStoreKeyPolicy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Where else on this install a fren of this name is saved. The settings hold one ID per name for
 * every world, so a move here would leave that fren's things in the other world under an ID it no
 * longer has. Bradley's ruling (2026-12-20): refuse. Pure {@code java.nio}.
 */
public final class FrenIdMovePolicy {
    private FrenIdMovePolicy() {}

    /**
     * The folder names of the other worlds that hold this fren: its inventory snapshot, its memory
     * folder, or a position or death saved under that world's key. Worlds are looked for next to
     * this one, which is where both the game and a server keep them. A key whose world is gone from
     * the disk does not count.
     *
     * @param savedKeys the world keys the fren has a saved position or death under
     * @param levelName the level name inside a world folder, for the keys of old versions; may give null
     */
    public static Set<String> otherWorlds(Path world, String currentKey, String alias, String id,
                                          Collection<String> savedKeys, Function<Path, String> levelName)
            throws IOException {
        Set<String> out = new TreeSet<>();
        Path parent = world.getParent();
        if (parent == null) {
            return out;
        }
        String currentName = levelNameOf(currentKey);
        try (Stream<Path> siblings = Files.list(parent)) {
            for (Path other : (Iterable<Path>) siblings::iterator) {
                if (other.equals(world) || !Files.isRegularFile(other.resolve("level.dat"))) {
                    continue;
                }
                String hash = "#" + WorldStoreKeyPolicy.savePathHash(other.toString());
                String level = WorldStoreKeyPolicy.levelNameOrDefault(levelName.apply(other));
                boolean keyed = savedKeys.stream().anyMatch(key -> key.endsWith(hash)
                        // An old key is only a level name. One that this world has too says nothing.
                        || (!key.contains("#") && key.equals(level) && !key.equals(currentName)));
                if (keyed || Files.isDirectory(other.resolve("frens/souls/v1").resolve(id)) || hasSnapshot(other, alias)) {
                    out.add(other.getFileName().toString());
                }
            }
        }
        return out;
    }

    private static boolean hasSnapshot(Path world, String alias) throws IOException {
        String prefix = net.wcfcarolina13.GameAI.services.BotAliasFileName.sanitize(alias) + "_";
        for (String mod : new String[] {"frens", "ai-player"}) {
            Path dir = world.resolve("playerdata").resolve(mod).resolve("inventories");
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> files = Files.list(dir)) {
                // The whole name: "bob_" also starts "bob_smith_<id>.nbt".
                if (files.map(f -> f.getFileName().toString().toLowerCase(java.util.Locale.ROOT))
                        .anyMatch(name -> name.startsWith(prefix)
                                && name.substring(prefix.length()).matches("[0-9a-f-]{36}\\.nbt"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String levelNameOf(String key) {
        int hash = key.lastIndexOf('#');
        return hash < 0 ? key : key.substring(0, hash);
    }
}
