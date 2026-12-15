package net.wcfcarolina13.network;

import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.wcfcarolina13.FilingSystem.ManualConfig;
import net.wcfcarolina13.Frens;
import net.wcfcarolina13.GameAI.services.RosterMembershipService;
import net.wcfcarolina13.GraphicalUserInterface.RosterScopePolicy;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Answers {@link RosterRequestPayload} with the server's own roster, filtered by
 * {@link RosterVisibilityPolicy}. Without this, a player on a remote server saw the names in
 * their own local config, which has nothing to do with the server's companions.
 */
public final class RosterNetworkManager {

    private static volatile boolean REGISTERED = false;
    private static final Map<UUID, Long> LAST_REQUEST_MS = new ConcurrentHashMap<>();
    /** The last list sent to each player, resent when a request comes inside the throttle window. */
    private static final Map<UUID, RosterListPayload> LAST_LIST = new ConcurrentHashMap<>();

    private RosterNetworkManager() {
    }

    public static void registerReceiversOnce() {
        if (REGISTERED) {
            return;
        }
        REGISTERED = true;

        ServerPlayNetworking.registerGlobalReceiver(RosterRequestPayload.ID, (payload, context) ->
                context.server().execute(() -> answer(context.server(), context.player())));

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            if (handler != null && handler.player != null) {
                LAST_REQUEST_MS.remove(handler.player.getUuid());
                LAST_LIST.remove(handler.player.getUuid());
            }
        });
    }

    /** Drops cached roster responses (e.g., when guest bot access toggles). */
    public static void invalidateCache() {
        LAST_REQUEST_MS.clear();
        LAST_LIST.clear();
    }

    private static void answer(MinecraftServer server, ServerPlayerEntity player) {
        if (server == null || player == null || player.isRemoved()) {
            return;
        }
        long now = System.currentTimeMillis();
        Long last = LAST_REQUEST_MS.get(player.getUuid());
        RosterListPayload cached = LAST_LIST.get(player.getUuid());
        if (RosterVisibilityPolicy.requestAction(last == null ? 0L : last, now, cached != null)
                == RosterVisibilityPolicy.RequestAction.RESEND_CACHED) {
            ServerPlayNetworking.send(player, cached);
            return;
        }
        LAST_REQUEST_MS.put(player.getUuid(), now);

        boolean admin = BotAccessGate.isServerAdmin(player);
        boolean guestBotsAllowed = !admin
                && net.wcfcarolina13.GameAI.services.SurvivalRecruitmentService.isLanGuestBotsAllowed(server);
        boolean canManage = net.wcfcarolina13.GameAI.services.LanGuestAccessPolicy
                .canManageRoster(admin, guestBotsAllowed);
        ManualConfig config = Frens.CONFIG;
        List<String> saved = RosterMembershipService.savedAliases(config);
        // Visibility stays strictly keyed on admin: guests only ever see their own companions.
        List<String> visible = RosterVisibilityPolicy.visible(saved, alias -> {
            ManualConfig.BotOwnership owner = config == null ? null : config.getOwner(alias);
            return owner == null ? null : owner.ownerUuid();
        }, player.getUuidAsString(), admin);
        RosterMembershipService.Membership membership = RosterMembershipService.membership(server, config);
        RosterScopePolicy.Scope scope = RosterScopePolicy.scope(visible,
                membership.inThisWorld(), membership.withAnyWorld(), true);
        List<String> thisWorld = RosterVisibilityPolicy.capForPayload(scope.thisWorld());
        List<String> otherWorlds = RosterVisibilityPolicy.capForPayload(
                RosterVisibilityPolicy.otherWorldsFor(scope.otherWorlds(), admin));
        if (thisWorld.size() < scope.thisWorld().size()) {
            Frens.LOGGER.info("[roster] {} companions in this world, sending the first {}",
                    scope.thisWorld().size(), thisWorld.size());
        }
        RosterListPayload list = new RosterListPayload(thisWorld, otherWorlds, canManage);
        LAST_LIST.put(player.getUuid(), list);
        ServerPlayNetworking.send(player, list);
    }
}
