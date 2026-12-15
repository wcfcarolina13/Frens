package net.wcfcarolina13.network;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.wcfcarolina13.Entity.createFakePlayer;
import net.wcfcarolina13.GameAI.services.BotHomeService;
import net.wcfcarolina13.GameAI.services.MobAttackFilterPolicy;
import net.wcfcarolina13.GameAI.services.MobAttackFilterService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Networking glue for the per-mob attack filter screen.
 *
 * <p>Every C2S request is owner-scoped through {@link BotAccessGate#permitsByName} (matching
 * {@link HuntablesNetworkManager} and the 1.1.313 LAN guest boundaries): a non-op guest can read
 * and edit only their own bots' filters, never the host's or another player's companions.
 */
public final class MobAttackFilterNetworkManager {

    private static final Logger LOGGER = LoggerFactory.getLogger("mob-attack-filter-net");
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static volatile boolean REGISTERED = false;

    private MobAttackFilterNetworkManager() {}

    public static void registerReceiversOnce() {
        if (REGISTERED) {
            return;
        }
        REGISTERED = true;

        ServerPlayNetworking.registerGlobalReceiver(RequestMobAttackFilterPayload.ID, (payload, context) ->
                context.server().execute(() -> handleRequest(context.player(), context.server(), payload.botName())));

        ServerPlayNetworking.registerGlobalReceiver(SaveMobAttackFilterPayload.ID, (payload, context) ->
                context.server().execute(() -> handleSave(context.player(), context.server(), payload.configJson())));
    }

    private static void handleRequest(ServerPlayerEntity player, MinecraftServer server, String botName) {
        if (player == null || player.isRemoved() || server == null || botName == null || botName.isBlank()) {
            return;
        }
        if (!BotAccessGate.permitsByName(player, botName, "mob_attack_filter_read")) {
            return;
        }
        ServerPlayerEntity bot = server.getPlayerManager().getPlayer(botName);
        if (!(bot instanceof createFakePlayer) || bot.isRemoved()) {
            return;
        }
        sendFilterState(player, bot);
    }

    private static void handleSave(ServerPlayerEntity player, MinecraftServer server, String json) {
        if (player == null || player.isRemoved() || server == null || json == null || json.isBlank()) {
            return;
        }
        try {
            Map<String, Object> parsed = GSON.fromJson(json, new TypeToken<Map<String, Object>>() {}.getType());
            if (parsed == null) return;

            String botName = parsed.get("botName") instanceof String s ? s : null;
            if (botName == null || botName.isBlank()) return;
            if (!BotAccessGate.permitsByName(player, botName, "mob_attack_filter_save")) {
                return;
            }
            ServerPlayerEntity bot = server.getPlayerManager().getPlayer(botName);
            if (!(bot instanceof createFakePlayer) || bot.isRemoved()) {
                return;
            }
            List<String> rawMobs = parsed.get("filteredMobs") instanceof List<?> list
                    ? list.stream().filter(o -> o instanceof String).map(o -> (String) o).toList()
                    : List.of();
            MobAttackFilterService.setFilteredMobs(bot, rawMobs);
            sendFilterState(player, bot);
        } catch (Exception e) {
            LOGGER.warn("Failed to parse mob attack filter save: {}", e.getMessage());
        }
    }

    public static void sendFilterState(ServerPlayerEntity player, ServerPlayerEntity bot) {
        if (player == null || player.isRemoved() || bot == null) return;
        Set<String> filtered = MobAttackFilterService.getFilteredMobs(bot);
        List<Map<String, Object>> catalogOut = new ArrayList<>();
        for (MobAttackFilterPolicy.MobEntry entry : MobAttackFilterPolicy.mergedCatalog(filtered)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", entry.id());
            row.put("label", entry.label());
            row.put("category", entry.category());
            catalogOut.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("botName", bot.getName().getString());
        out.put("attackNamedMobs", BotHomeService.isAttackNamedMobs(bot));
        out.put("filteredMobs", MobAttackFilterPolicy.sanitizeFilterList(filtered));
        out.put("catalog", catalogOut);
        ServerPlayNetworking.send(player, new MobAttackFilterPayload(GSON.toJson(out)));
    }
}
