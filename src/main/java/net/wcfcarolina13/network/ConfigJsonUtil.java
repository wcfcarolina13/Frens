package net.wcfcarolina13.network;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.wcfcarolina13.FilingSystem.ManualConfig;
import net.wcfcarolina13.FilingSystem.SharedConfig;

/**
 * Serializes and merges the shared subset of {@link ManualConfig} (see {@link SharedConfig}).
 * Never touches API keys or other host-local settings.
 */
public final class ConfigJsonUtil {

    private static final Gson GSON = new GsonBuilder().create();

    private ConfigJsonUtil() {}

    /** True when {@code s} parses as a JSON object. */
    public static boolean isValidJson(String s) {
        return parseObject(s) != null;
    }

    /** What this client sends to save {@code Frens.CONFIG}; {@code "{}"} when it is unavailable. */
    public static String saveToJson() {
        ManualConfig config = null;
        try {
            config = net.wcfcarolina13.Frens.CONFIG;
        } catch (Throwable ignored) {
            // Frens may not be initialised (unit tests, datagen) — fall through to "{}".
        }
        return saveToJson(config);
    }

    /** See {@link SharedConfig#captureForSave}. */
    public static String saveToJson(ManualConfig config) {
        return config == null ? "{}" : GSON.toJson(SharedConfig.captureForSave(config));
    }

    /** Snapshot of {@code config} as JSON; {@code "{}"} when {@code config} is null. */
    public static String configToJson(ManualConfig config) {
        if (config == null) {
            return "{}";
        }
        return GSON.toJson(SharedConfig.capture(config));
    }

    /**
     * Server to client snapshot: {@link #configToJson(ManualConfig)} plus the server's current
     * world key, so a remote client's per-bot edits land under that world, and the note that
     * this server merges them.
     */
    public static String configToJson(ManualConfig config, String serverWorldKey) {
        if (config == null) {
            return "{}";
        }
        SharedConfig snapshot = SharedConfig.capture(config);
        snapshot.serverWorldKey = serverWorldKey;
        snapshot.mergesBotControls = true;
        return GSON.toJson(snapshot);
    }

    /** {@code json} with the number of the save it is, or that it answers. Unchanged when there is none. */
    public static String withSaveNumber(String json, Integer number) {
        JsonObject object = number == null ? null : parseObject(json);
        if (object == null) {
            return json;
        }
        object.addProperty("saveNumber", number);
        return GSON.toJson(object);
    }

    /** The save number in {@code json}, or null. */
    public static Integer saveNumberOf(String json) {
        JsonObject object = parseObject(json);
        try {
            return object != null && object.has("saveNumber") ? (Integer) object.get("saveNumber").getAsInt() : null;
        } catch (RuntimeException notANumber) {
            return null;
        }
    }

    /** True when the sender is a server that sends save numbers back (1.1.321 on, like merging). */
    public static boolean answersByNumber(String json) {
        JsonObject object = parseObject(json);
        return object != null && object.has("mergesBotControls");
    }

    /** Merges {@code json} onto {@code Frens.CONFIG}. Returns false when nothing was applied. */
    public static boolean applyConfigJson(String json) {
        ManualConfig config = null;
        try {
            config = net.wcfcarolina13.Frens.CONFIG;
        } catch (Throwable ignored) {
            // Frens may not be initialised — treated as "no target".
        }
        return applyConfigJson(json, config);
    }

    /** Server side: applies a client's save ({@link SharedConfig#applySaveTo}) onto {@code target}. */
    public static boolean applySaveJson(String json, ManualConfig target) {
        return apply(json, target, true);
    }

    /**
     * Merges the shared fields carried by {@code json} onto {@code target}. Fields absent from
     * the JSON keep the target's current value.
     *
     * @return true when the merge ran; false (target untouched, WARN logged) on a null target
     *         or malformed / non-object JSON.
     */
    public static boolean applyConfigJson(String json, ManualConfig target) {
        return apply(json, target, false);
    }

    private static boolean apply(String json, ManualConfig target, boolean clientSave) {
        if (target == null) {
            warn("applyConfigJson: no target config, ignoring payload");
            return false;
        }
        JsonObject object = parseObject(json);
        if (object == null) {
            warn("applyConfigJson: malformed config JSON, ignoring payload");
            return false;
        }
        try {
            SharedConfig snapshot = GSON.fromJson(object, SharedConfig.class);
            if (snapshot == null) {
                warn("applyConfigJson: config JSON deserialized to null, ignoring payload");
                return false;
            }
            if (clientSave) {
                snapshot.applySaveTo(target);
            } else {
                snapshot.applyTo(target);
            }
            return true;
        } catch (RuntimeException e) {
            warn("applyConfigJson: failed to apply config JSON: " + e);
            return false;
        }
    }

    private static JsonObject parseObject(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            var element = JsonParser.parseString(json);
            return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void warn(String message) {
        try {
            net.wcfcarolina13.Frens.LOGGER.warn(message);
        } catch (Throwable ignored) {
            // Logger unavailable outside a running mod environment.
        }
    }
}
