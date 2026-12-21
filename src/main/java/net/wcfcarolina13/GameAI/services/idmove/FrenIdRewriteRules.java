package net.wcfcarolina13.GameAI.services.idmove;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Which fields of each saved file hold a <em>fren's</em> ID, and how to switch them to another one.
 *
 * <p>The ID being replaced may also be a real player's, so nothing here searches and replaces. Each
 * method names the fields that only ever hold a bot; every other field with the same ID (a player a
 * memory is about, {@code privateTo}, owners, conversation partners) belongs to the player and is
 * left as it is. Pure: text in, text out.
 */
public final class FrenIdRewriteRules {
    // Nulls and numbers are written back as they were read (Gson keeps a number's own text).
    private static final Gson COMPACT = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();
    private static final Gson PRETTY = COMPACT.newBuilder().setPrettyPrinting().create();

    /** The new text and how many values changed per field; no fields means nothing to write. */
    public record Edit(String text, Map<String, Integer> fields) {
        public boolean changed() {
            return !fields.isEmpty();
        }
    }

    /** One switch of a fren's ID. The IDs are in {@link java.util.UUID#toString()} form. */
    public record Ids(String from, String to) {}

    private interface Rule {
        void apply(JsonElement root, Changes changes);
    }

    private static final class Changes {
        final Ids ids;
        final Map<String, Integer> fields = new TreeMap<>();

        Changes(Ids ids) {
            this.ids = ids;
        }

        boolean matches(JsonElement value) {
            return value != null && value.isJsonPrimitive() && ids.from().equalsIgnoreCase(value.getAsString());
        }

        void count(String field) {
            fields.merge(field, 1, Integer::sum);
        }

        void value(JsonElement holder, String name, String field) {
            if (holder != null && holder.isJsonObject() && matches(holder.getAsJsonObject().get(name))) {
                holder.getAsJsonObject().addProperty(name, ids.to());
                count(field);
            }
        }

        /** Renames a key and keeps its place in the object. */
        void key(JsonElement holder, String from, String to, String field) {
            if (holder == null || !holder.isJsonObject() || !holder.getAsJsonObject().has(from)) {
                return;
            }
            JsonObject object = holder.getAsJsonObject();
            List<Map.Entry<String, JsonElement>> entries = new ArrayList<>(object.entrySet());
            JsonElement moved = object.get(from);
            for (Map.Entry<String, JsonElement> e : entries) {
                object.remove(e.getKey());
            }
            for (Map.Entry<String, JsonElement> e : entries) {
                if (e.getKey().equals(from)) {
                    object.add(to, moved);
                } else if (!e.getKey().equals(to)) {
                    object.add(e.getKey(), e.getValue());
                }
            }
            count(field);
        }

        void items(JsonElement list, int firstIndex, String field) {
            if (list == null || !list.isJsonArray()) {
                return;
            }
            JsonArray array = list.getAsJsonArray();
            for (int i = firstIndex; i < array.size(); i++) {
                if (matches(array.get(i))) {
                    array.set(i, new JsonPrimitive(ids.to()));
                    count(field);
                }
            }
        }
    }

    private FrenIdRewriteRules() {}

    /** {@code souls/v1/<bot>/soul.json}. The conversation keys name players and stay. */
    public static Edit soulState(String text, Ids ids) {
        return json(text, ids, (root, c) -> c.value(root, "botId", "botId"));
    }

    /** {@code souls/v1/<bot>/mind.json}. {@code playerMemories} and {@code digestCursors} name players and stay. */
    public static Edit mind(String text, Ids ids) {
        return json(text, ids, (root, c) -> {
            c.key(child(root, "peerStances"), ids.from(), ids.to(), "peerStances key");
            for (JsonElement thread : items(child(root, "threads"))) {
                c.value(thread, "askerBotId", "threads.askerBotId");
            }
        });
    }

    /**
     * {@code souls/v1/<bot>/events.jsonl}. The actor is always the bot itself. Participants are
     * players, except in OWNER_DAMAGE: the owner comes first and the frens that saw it follow.
     */
    public static Edit events(String text, Ids ids) {
        return lines(text, ids, (root, c) -> {
            c.value(root, "actorId", "actorId");
            JsonElement type = child(root, "type");
            if (type != null && type.isJsonPrimitive() && "OWNER_DAMAGE".equals(type.getAsString())) {
                c.items(child(root, "participants"), 1, "participants (witness)");
            }
        });
    }

    /**
     * A conversation log ({@code active.jsonl} and its archive). Participants are the frens of a
     * party scene; {@code privateTo} is a player and stays.
     */
    public static Edit conversation(String text, Ids ids) {
        return lines(text, ids, (root, c) -> c.items(child(root, "participants"), 0, "participants"));
    }

    /** {@code bot_death_state.json}: this fren's record in this world. {@code player:<id>} keys stay. */
    public static Edit deathRecords(String text, Ids ids, String alias, String worldKey) {
        return json(text, ids, (root, c) ->
                c.value(child(child(root, alias.toLowerCase(Locale.ROOT)), worldKey), "uuid", "uuid"));
    }

    /**
     * {@code fishing_sessions.json} and {@code hunt_sessions.json}: the key ({@code world|id}, or the
     * bare ID in an old entry) and the ID inside the entry.
     */
    public static Edit sessions(String text, Ids ids, String worldKey) {
        return json(text, ids, (root, c) -> {
            for (String prefix : List.of(worldKey + "|", "")) {
                c.value(child(root, prefix + ids.from()), "botId", "botId");
                c.key(root, prefix + ids.from(), prefix + ids.to(), "session key");
            }
        });
    }

    /** {@code pending_travels.json}: trips in this world, and old entries that name no world. */
    public static Edit travels(String text, Ids ids, String worldKey) {
        return json(text, ids, (root, c) -> {
            for (JsonElement trip : items(root)) {
                JsonElement world = child(trip, "worldKey");
                if (world == null || world.isJsonNull() || worldKey.equals(world.getAsString())) {
                    c.value(trip, "botUuid", "botUuid");
                }
            }
        });
    }

    /** {@code bot_home_data.json}: the scaffold blocks this fren remembers in this world's dimensions. */
    public static Edit homes(String text, Ids ids, String worldKey) {
        return json(text, ids, (root, c) -> {
            JsonElement worlds = child(root, "worlds");
            if (worlds == null || !worlds.isJsonObject()) {
                return;
            }
            for (Map.Entry<String, JsonElement> world : worlds.getAsJsonObject().entrySet()) {
                if (world.getKey().startsWith(worldKey + ":")) {
                    c.key(child(world.getValue(), "ownedSpawnScaffoldBlocks"), ids.from(), ids.to(),
                            "ownedSpawnScaffoldBlocks key");
                }
            }
        });
    }

    private static JsonElement child(JsonElement holder, String name) {
        return holder != null && holder.isJsonObject() ? holder.getAsJsonObject().get(name) : null;
    }

    private static Iterable<JsonElement> items(JsonElement list) {
        return list != null && list.isJsonArray() ? list.getAsJsonArray() : List.of();
    }

    /** @throws JsonParseException when the file names the ID but is not readable JSON */
    private static Edit json(String text, Ids ids, Rule rule) {
        if (!text.contains(ids.from())) {
            return new Edit(text, Map.of());
        }
        JsonElement root = JsonParser.parseString(text);
        Changes changes = new Changes(ids);
        rule.apply(root, changes);
        boolean pretty = text.stripTrailing().contains("\n");
        return changes.fields.isEmpty() ? new Edit(text, Map.of())
                : new Edit((pretty ? PRETTY : COMPACT).toJson(root), changes.fields);
    }

    /** Only lines with a change are rewritten. A line that is not JSON (a cut-off last one) stays as it is. */
    private static Edit lines(String text, Ids ids, Rule rule) {
        if (!text.contains(ids.from())) {
            return new Edit(text, Map.of());
        }
        Changes changes = new Changes(ids);
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].contains(ids.from())) {
                continue;
            }
            int before = changes.fields.values().stream().mapToInt(Integer::intValue).sum();
            JsonElement root;
            try {
                root = JsonParser.parseString(lines[i]);
            } catch (JsonParseException cutOff) {
                continue;
            }
            rule.apply(root, changes);
            if (changes.fields.values().stream().mapToInt(Integer::intValue).sum() > before) {
                lines[i] = COMPACT.toJson(root);
            }
        }
        return changes.fields.isEmpty() ? new Edit(text, Map.of()) : new Edit(String.join("\n", lines), changes.fields);
    }
}
