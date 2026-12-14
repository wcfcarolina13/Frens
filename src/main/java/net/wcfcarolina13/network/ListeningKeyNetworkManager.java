package net.wcfcarolina13.network;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.wcfcarolina13.Entity.createFakePlayer;
import net.wcfcarolina13.GameAI.BotEventHandler;
import net.wcfcarolina13.GameAI.services.ListeningKeyPolicy;
import net.wcfcarolina13.TickGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Server-side manager for the listening key ("whoever is listening").
 *
 * <p>Tracks which human players currently have listening active, resolves their target fren
 * using {@link ListeningKeyPolicy} (looked-at -> following -> nearest within range), and pushes
 * compact {@link ListeningTargetPayload} updates to the client HUD whenever the target changes.
 *
 * <p>Threading: all mutable state is touched on the server thread only.
 */
public final class ListeningKeyNetworkManager {

    private static final Logger LOGGER = LoggerFactory.getLogger("frens");
    private static final int TARGET_SYNC_INTERVAL_TICKS = 5;
    private static final double LOOK_BOX_EXPAND = 0.3D;

    /** Resolved live target bot and the priority reason that picked it. */
    public record ResolvedTarget(ServerPlayerEntity bot, ListeningKeyPolicy.Reason reason) {
    }

    private static final Set<UUID> ACTIVE_PLAYERS = new HashSet<>();
    private static final Map<UUID, ListeningTargetPayload> LAST_SENT = new HashMap<>();
    private static volatile boolean registered = false;

    private ListeningKeyNetworkManager() {
    }

    public static void registerOnce() {
        if (registered) {
            return;
        }
        registered = true;
        PayloadTypeRegistry.playC2S().register(ListeningStatePayload.ID, ListeningStatePayload.CODEC);
        PayloadTypeRegistry.playS2C().register(ListeningTargetPayload.ID, ListeningTargetPayload.CODEC);

        ServerPlayNetworking.registerGlobalReceiver(ListeningStatePayload.ID, (payload, context) ->
                context.server().execute(() -> handleStateUpdate(context.server(), context.player(), payload)));

        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick(
                "ListeningKeyNetworkManager::tick", ListeningKeyNetworkManager::onServerTick));

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            UUID playerId = handler.player.getUuid();
            server.execute(() -> {
                ACTIVE_PLAYERS.remove(playerId);
                LAST_SENT.remove(playerId);
            });
        });

        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            ACTIVE_PLAYERS.clear();
            LAST_SENT.clear();
        });
    }

    /** Server thread only. True while {@code playerId} has the listening key active. */
    public static boolean isListening(UUID playerId) {
        return playerId != null && ACTIVE_PLAYERS.contains(playerId);
    }

    /**
     * Server thread only. Resolves which fren will hear {@code sender}'s unaddressed chat line
     * using {@link ListeningKeyPolicy#pickTarget(List)}.
     */
    public static Optional<ResolvedTarget> resolveTarget(MinecraftServer server, ServerPlayerEntity sender) {
        if (server == null || sender == null || sender.isRemoved() || !sender.isAlive()
                || sender instanceof createFakePlayer) {
            return Optional.empty();
        }
        List<ServerPlayerEntity> registeredBots = BotEventHandler.getRegisteredBots(server);
        if (registeredBots.isEmpty()) {
            return Optional.empty();
        }

        Vec3d eyePos = sender.getEyePos();
        Vec3d lookVec = sender.getRotationVec(1.0F);
        Vec3d rayEnd = eyePos.add(lookVec.multiply(ListeningKeyPolicy.LOOK_RANGE_BLOCKS));
        double lookRangeSq = ListeningKeyPolicy.LOOK_RANGE_BLOCKS * ListeningKeyPolicy.LOOK_RANGE_BLOCKS;

        List<ListeningKeyPolicy.Candidate> candidates = new ArrayList<>(registeredBots.size());
        Map<String, ServerPlayerEntity> botById = new HashMap<>();
        boolean senderIsAdmin = BotAccessGate.isServerAdmin(sender);

        for (ServerPlayerEntity bot : registeredBots) {
            if (bot == null || bot.isRemoved() || !bot.isAlive()) {
                continue;
            }
            if (bot.getEntityWorld() != sender.getEntityWorld()) {
                continue;
            }
            double distSq = bot.squaredDistanceTo(sender);
            if (distSq > ListeningKeyPolicy.MAX_RANGE_SQ) {
                continue;
            }

            boolean lookedAt = false;
            double rayDistSq = Double.POSITIVE_INFINITY;
            if (distSq <= lookRangeSq) {
                Box box = bot.getBoundingBox().expand(LOOK_BOX_EXPAND);
                Optional<Vec3d> hit = box.raycast(eyePos, rayEnd);
                if (hit.isPresent()) {
                    lookedAt = true;
                    rayDistSq = eyePos.squaredDistanceTo(hit.get());
                }
            }

            boolean followingPlayer = BotEventHandler.isFollowingPlayer(bot)
                    && sender.getUuid().equals(BotEventHandler.getFollowTargetUuid(bot));

            UUID ownerUuid = net.wcfcarolina13.GameAI.services.BotTerritoryAuthorizationService.resolveBotOwnerUuid(bot);
            boolean ownedOrAuthorized = senderIsAdmin
                    || ownerUuid == null
                    || ownerUuid.equals(sender.getUuid());

            String name = bot.getName() != null ? bot.getName().getString().trim() : "";
            if (name.isEmpty()) {
                continue;
            }
            String botId = bot.getUuid().toString();
            candidates.add(new ListeningKeyPolicy.Candidate(
                    botId, name, lookedAt, rayDistSq, followingPlayer, distSq, ownedOrAuthorized));
            botById.put(botId, bot);
        }

        ListeningKeyPolicy.Selection selection = ListeningKeyPolicy.pickTarget(candidates);
        if (!selection.hasTarget()) {
            return Optional.empty();
        }
        ServerPlayerEntity chosen = botById.get(selection.botId());
        if (chosen == null || chosen.isRemoved()) {
            return Optional.empty();
        }
        return Optional.of(new ResolvedTarget(chosen, selection.reason()));
    }

    private static void handleStateUpdate(MinecraftServer server,
                                          ServerPlayerEntity player,
                                          ListeningStatePayload payload) {
        if (server == null || player == null || player.isRemoved() || player instanceof createFakePlayer) {
            return;
        }
        UUID playerId = player.getUuid();
        boolean active = payload != null && payload.active();
        if (active) {
            ACTIVE_PLAYERS.add(playerId);
            syncTargetIfChanged(server, player, true);
        } else {
            boolean wasActive = ACTIVE_PLAYERS.remove(playerId);
            LAST_SENT.remove(playerId);
            if (ServerPlayNetworking.canSend(player, ListeningTargetPayload.ID)) {
                ServerPlayNetworking.send(player, new ListeningTargetPayload(false, "", ""));
            }
            if (wasActive) {
                LOGGER.info("[listening-key] state player={} active=false", player.getName().getString());
            }
        }
    }

    private static void onServerTick(MinecraftServer server) {
        if (ACTIVE_PLAYERS.isEmpty() || server.getTicks() % TARGET_SYNC_INTERVAL_TICKS != 0) {
            return;
        }
        for (UUID playerId : new ArrayList<>(ACTIVE_PLAYERS)) {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(playerId);
            if (player == null || player.isRemoved()) {
                ACTIVE_PLAYERS.remove(playerId);
                LAST_SENT.remove(playerId);
                continue;
            }
            syncTargetIfChanged(server, player, false);
        }
    }

    private static void syncTargetIfChanged(MinecraftServer server, ServerPlayerEntity player, boolean forceLog) {
        Optional<ResolvedTarget> resolved = resolveTarget(server, player);
        String botName = resolved.map(r -> r.bot().getName().getString()).orElse("");
        String reason = resolved.map(r -> r.reason().name()).orElse(ListeningKeyPolicy.Reason.NONE.name());
        ListeningTargetPayload next = new ListeningTargetPayload(true, botName, reason);

        ListeningTargetPayload prev = LAST_SENT.get(player.getUuid());
        if (!next.equals(prev)) {
            LAST_SENT.put(player.getUuid(), next);
            if (ServerPlayNetworking.canSend(player, ListeningTargetPayload.ID)) {
                ServerPlayNetworking.send(player, next);
            }
            LOGGER.info("[listening-key] state player={} active=true target={} reason={}",
                    player.getName().getString(),
                    botName.isEmpty() ? "none" : botName,
                    reason);
        } else if (forceLog) {
            LOGGER.info("[listening-key] state player={} active=true target={} reason={}",
                    player.getName().getString(),
                    botName.isEmpty() ? "none" : botName,
                    reason);
        }
    }
}
