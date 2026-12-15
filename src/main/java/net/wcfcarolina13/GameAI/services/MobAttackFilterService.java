package net.wcfcarolina13.GameAI.services;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.entity.Entity;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Per-bot persistent mob attack filter (separate from {@code BotHomeService#isAttackNamedMobs}).
 *
 * <p>Keyed by the save-root world fingerprint ({@link BotWorldStateService#currentWorldKey}) and
 * lowercased bot name, WITHOUT a dimension suffix so a filter configured in the Overworld still
 * applies when the bot travels to the Nether or End, and survives despawn, respawn, and server
 * restarts.
 */
public final class MobAttackFilterService {

    private static final Logger LOGGER = LoggerFactory.getLogger("mob-attack-filter");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String FILE_NAME = "mob_attack_filter.json";
    private static final Object LOCK = new Object();

    private static RootData DATA = new RootData();
    private static boolean loaded = false;
    private static boolean loadFailed = false;

    private MobAttackFilterService() {}

    private static Path stateFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("frens").resolve(FILE_NAME);
    }

    private static String worldKey(MinecraftServer server) {
        return BotWorldStateService.currentWorldKey(server);
    }

    private static String botKey(ServerPlayerEntity bot) {
        return bot.getName().getString().toLowerCase(Locale.ROOT);
    }

    private static void ensureLoaded() {
        synchronized (LOCK) {
            if (loaded) return;
            Path file = stateFile();
            if (Files.exists(file)) {
                try (Reader reader = Files.newBufferedReader(file)) {
                    RootData parsed = GSON.fromJson(reader, RootData.class);
                    if (parsed != null) {
                        DATA = parsed;
                    }
                } catch (Exception e) {
                    LOGGER.warn("Failed to load mob attack filter config: {}", e.getMessage());
                    DATA = new RootData();
                    Path backup = UnreadableStoreFile.quarantineIfCorrupt(
                            file, e, java.time.LocalDateTime.now(), LOGGER, "mob attack filter");
                    loadFailed = backup == null;
                }
            }
            loaded = true;
        }
    }

    private static boolean flush() {
        synchronized (LOCK) {
            if (loadFailed) {
                LOGGER.warn("Mob attack filter was not saved because its original file could not be read.");
                return false;
            }
            Path temporary = null;
            try {
                Path file = stateFile();
                Files.createDirectories(file.getParent());
                temporary = Files.createTempFile(file.getParent(), "mob-attack-filter-", ".tmp");
                try (Writer writer = Files.newBufferedWriter(temporary)) {
                    GSON.toJson(DATA, writer);
                }
                try {
                    Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
                }
                return true;
            } catch (Exception e) {
                LOGGER.warn("Failed to save mob attack filter config: {}", e.getMessage());
                return false;
            } finally {
                if (temporary != null) {
                    try {
                        Files.deleteIfExists(temporary);
                    } catch (IOException e) {
                        LOGGER.debug("Could not remove mob-attack-filter temporary file: {}", e.getMessage());
                    }
                }
            }
        }
    }

    private static WorldData worldData(MinecraftServer server, boolean create) {
        ensureLoaded();
        String key = worldKey(server);
        synchronized (LOCK) {
            if (DATA.worlds == null) {
                if (!create) return new WorldData();
                DATA.worlds = new HashMap<>();
            }
            WorldData wd = DATA.worlds.get(key);
            if (wd != null) return wd;
            if (!create) return new WorldData();
            wd = new WorldData();
            DATA.worlds.put(key, wd);
            return wd;
        }
    }

    /** Returns an unmodifiable snapshot of filtered (do-not-attack) entity type IDs for {@code bot}. */
    public static Set<String> getFilteredMobs(ServerPlayerEntity bot) {
        if (bot == null || bot.getCommandSource() == null) {
            return Set.of();
        }
        MinecraftServer server = bot.getCommandSource().getServer();
        if (server == null) {
            return Set.of();
        }
        WorldData wd = worldData(server, false);
        synchronized (LOCK) {
            if (wd.filteredMobsByBot == null) {
                return Set.of();
            }
            List<String> list = wd.filteredMobsByBot.get(botKey(bot));
            if (list == null || list.isEmpty()) {
                return Set.of();
            }
            return Collections.unmodifiableSet(new LinkedHashSet<>(list));
        }
    }

    /** Returns the canonical {@code namespace:path} entity type ID for {@code entity}, or {@code null}. */
    public static String entityTypeId(Entity entity) {
        if (entity == null) return null;
        Identifier id = Registries.ENTITY_TYPE.getId(entity.getType());
        return id == null ? null : id.toString();
    }

    /** True when {@code target}'s entity type is on {@code bot}'s ignore list. */
    public static boolean isFiltered(ServerPlayerEntity bot, Entity target) {
        if (bot == null || target == null) return false;
        Set<String> filtered = getFilteredMobs(bot);
        if (filtered.isEmpty()) return false;
        return MobAttackFilterPolicy.isFiltered(entityTypeId(target), filtered);
    }

    /** Replaces {@code bot}'s filtered mob list with the sanitized entries and persists it. */
    public static boolean setFilteredMobs(ServerPlayerEntity bot, Collection<String> mobIds) {
        if (bot == null || bot.getCommandSource() == null) return false;
        MinecraftServer server = bot.getCommandSource().getServer();
        if (server == null) return false;

        List<String> clean = MobAttackFilterPolicy.sanitizeFilterList(mobIds);
        WorldData wd = worldData(server, true);
        synchronized (LOCK) {
            if (wd.filteredMobsByBot == null) {
                wd.filteredMobsByBot = new HashMap<>();
            }
            String key = botKey(bot);
            if (clean.isEmpty()) {
                wd.filteredMobsByBot.remove(key);
            } else {
                wd.filteredMobsByBot.put(key, new ArrayList<>(clean));
            }
        }
        return flush();
    }

    /** Adds one mob type to {@code bot}'s ignore list. Returns true if valid and persisted. */
    public static boolean addFilteredMob(ServerPlayerEntity bot, String mobId) {
        String norm = MobAttackFilterPolicy.normalizeMobId(mobId);
        if (bot == null || norm == null) return false;
        Set<String> next = new LinkedHashSet<>(getFilteredMobs(bot));
        next.add(norm);
        return setFilteredMobs(bot, next);
    }

    /** Removes one mob type from {@code bot}'s ignore list. Returns true if valid and persisted. */
    public static boolean removeFilteredMob(ServerPlayerEntity bot, String mobId) {
        String norm = MobAttackFilterPolicy.normalizeMobId(mobId);
        if (bot == null || norm == null) return false;
        Set<String> next = new LinkedHashSet<>(getFilteredMobs(bot));
        next.remove(norm);
        return setFilteredMobs(bot, next);
    }

    /** Clears all filtered mob types for {@code bot}. */
    public static boolean clearFilteredMobs(ServerPlayerEntity bot) {
        if (bot == null) return false;
        return setFilteredMobs(bot, List.of());
    }

    private static final class RootData {
        Map<String, WorldData> worlds = new HashMap<>();
    }

    private static final class WorldData {
        Map<String, List<String>> filteredMobsByBot = new HashMap<>();
    }
}
