package net.wcfcarolina13.ui;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * This client's own fren-voice preferences, kept in {@code config/frens/client-voice.json}
 * and never in {@code settings.json5}.
 *
 * <p>Why a separate file: while this client is connected to someone else's server (a LAN guest
 * or a dedicated-server player), {@code ManualConfig.save()} is skipped because the in-memory
 * config holds the server's synced globals. A guest's "mute fren voices" choice saved there
 * would silently never reach disk. This file belongs to the client alone, is never synced to
 * or from a server, and saves the same way everywhere.
 *
 * <p>No Minecraft types, so the read/write rules are unit-testable; the production path is
 * resolved lazily through Fabric only when {@link #path()} has not been set by a test.
 */
public final class ClientVoicePrefs {

    public static final String FILE_NAME = "client-voice.json";
    static final String KEY_MUTE_SOUL_VOICES = "muteSoulVoices";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static volatile Path pathOverride;
    private static volatile boolean loaded;
    private static volatile boolean muteSoulVoices;

    private ClientVoicePrefs() {
    }

    /** Whether Soul Chat voice lines are silenced on this client. Loads the file on first use. */
    public static boolean isSoulVoiceMuted() {
        ensureLoaded();
        return muteSoulVoices;
    }

    /** Sets and saves the Soul Chat voice mute. Returns false when the save failed (value still applies this session). */
    public static boolean setSoulVoiceMuted(boolean muted) {
        ensureLoaded();
        muteSoulVoices = muted;
        try {
            write(path(), muted);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** Parses the file body; anything missing or unreadable means "not muted". */
    static boolean parseMuteSoulVoices(String json) {
        if (json == null || json.isBlank()) {
            return false;
        }
        try {
            JsonElement root = JsonParser.parseString(json);
            if (!root.isJsonObject()) {
                return false;
            }
            JsonElement value = root.getAsJsonObject().get(KEY_MUTE_SOUL_VOICES);
            return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()
                    && value.getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }

    static String serialize(boolean muteSoulVoices) {
        JsonObject root = new JsonObject();
        root.addProperty(KEY_MUTE_SOUL_VOICES, muteSoulVoices);
        return GSON.toJson(root);
    }

    static boolean read(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return false;
        }
        try {
            return parseMuteSoulVoices(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    static void write(Path file, boolean muteSoulVoices) throws IOException {
        net.wcfcarolina13.GameAI.services.AtomicStoreWriter.writeString(file, serialize(muteSoulVoices));
    }

    private static void ensureLoaded() {
        if (loaded) {
            return;
        }
        synchronized (ClientVoicePrefs.class) {
            if (loaded) {
                return;
            }
            try {
                muteSoulVoices = read(path());
            } catch (RuntimeException e) {
                muteSoulVoices = false;
            }
            loaded = true;
        }
    }

    private static Path path() {
        Path override = pathOverride;
        if (override != null) {
            return override;
        }
        return net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir()
                .resolve("frens").resolve(FILE_NAME);
    }

    /** Test seam: point the store at {@code file} (null restores the Fabric path) and forget the cached value. */
    static synchronized void useFileForTests(Path file) {
        pathOverride = file;
        loaded = false;
        muteSoulVoices = false;
    }
}
