package net.wcfcarolina13.network;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.wcfcarolina13.Frens;
import net.wcfcarolina13.ChatUtils.ChatUtils;
import net.wcfcarolina13.Entity.createFakePlayer;
import net.wcfcarolina13.FilingSystem.ManualConfig;
import net.wcfcarolina13.GameAI.BotEventHandler;
import net.wcfcarolina13.GameAI.services.BotHomeService;
import net.wcfcarolina13.GameAI.services.LodestoneCompassService;
import net.wcfcarolina13.GameAI.services.MappedVillageService;
import net.wcfcarolina13.GameAI.services.construction.FortificationPersistenceService;
import net.wcfcarolina13.GameAI.services.construction.VillageFortificationLayoutService;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Networking glue for the in-inventory Bases manager screen. */
public final class BaseNetworkManager {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Logger LOGGER = LoggerFactory.getLogger(BaseNetworkManager.class);
    private static final Map<String, Long> DENIED_LOG_TIMES = new ConcurrentHashMap<>();
    private static volatile boolean REGISTERED = false;
    private static final Map<UUID, String> PLAYER_BOT_ALIAS_CONTEXT = new ConcurrentHashMap<>();
    /** Per-player bucket shared by the save-base and map-village packets. Server thread only. */
    private static final Map<UUID, BotActionPolicy.Throttle> WRITE_THROTTLES = new HashMap<>();

    private BaseNetworkManager() {}

    public record BaseDto(String kind, String label, int x, int y, int z, boolean home, String detailText, String ownerName, int radius) {}

    public static void registerReceiversOnce() {
        if (REGISTERED) {
            return;
        }
        REGISTERED = true;

        ServerPlayNetworking.registerGlobalReceiver(RequestBasesPayload.ID, (payload, context) ->
                context.server().execute(() -> {
                    ServerPlayerEntity player = context.player();
                    if (player == null) {
                        return;
                    }
                    String botAlias = sanitizeBotAlias(payload != null ? payload.query() : null);
                    rememberBotAliasContext(player, botAlias);
                    sendBasesList(player, botAlias);
                }));

        ServerPlayNetworking.registerGlobalReceiver(BaseSetPayload.ID, (payload, context) ->
                context.server().execute(() -> {
                    ServerPlayerEntity player = context.player();
                    if (player == null) return;
                    // Each base upserts a protected auto-zone that keeps other players' bots out,
                    // so the packet gets the map-village gate and the shared write throttle. The
                    // /bot base set command path (applyBaseSet) keeps its own permission.
                    // A packet handled after disconnect must not recreate a throttle entry.
                    if (player.isRemoved() || !acquireWriteSlot(player)) return;
                    String label = payload != null ? payload.label() : null;
                    if (!BaseAccessPolicy.canMapVillage(ownsAnyBot(player), Frens.isOperator(player), BotAccessGate.isHost(player))) {
                        warnDenied(player, "base_set", label, "not_bot_owner");
                        ChatUtils.sendSystemMessage(player.getCommandSource(),
                                "Only a bot owner, an operator or the host can save a base.");
                        return;
                    }
                    applyBaseSet(player.getCommandSource(), label);
                }));

        ServerPlayNetworking.registerGlobalReceiver(BaseMapVillagePayload.ID, (payload, context) ->
                context.server().execute(() -> {
                    ServerPlayerEntity player = context.player();
                    if (player == null) return;
                    // A packet handled after disconnect must not recreate a throttle entry.
                    if (player.isRemoved() || !acquireWriteSlot(player)) return;
                    if (!BaseAccessPolicy.canMapVillage(ownsAnyBot(player), Frens.isOperator(player), BotAccessGate.isHost(player))) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(),
                                "Only a bot owner, an operator or the host can map a village.");
                        return;
                    }
                    ServerWorld world = player.getCommandSource().getWorld();
                    if (world.getRegistryKey() != World.OVERWORLD) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Villages are only managed in the Overworld.");
                        return;
                    }
                    String label = BaseScreenLimitPolicy.capLabel(payload != null ? payload.label() : null);
                    if (label == null || label.isBlank()) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Enter a village name first.");
                        return;
                    }
                    MinecraftServer server = player.getCommandSource().getServer();
                    if (labelInUse(server, world, label, null)) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "That name is already used by another base, wall, or village.");
                        return;
                    }
                    var layout = VillageFortificationLayoutService.generateLayout(world, player.getBlockPos(), 64);
                    if (layout.hullVertices() == null || layout.hullVertices().size() < 3) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Couldn't map a village here. Move closer to the settlement center and try again.");
                        return;
                    }
                    boolean ok = MappedVillageService.save(
                            server,
                            world,
                            MappedVillageService.create(
                                    label.trim(),
                                    FortificationPersistenceService.serverWorldKey(server, world),
                                    world.getRegistryKey().getValue().toString(),
                                    layout.center(),
                                    layout.hullVertices()
                            )
                    );
                    ChatUtils.sendSystemMessage(player.getCommandSource(), ok
                            ? "Mapped village '" + label.trim() + "' with " + layout.hullVertices().size() + " perimeter vertices."
                            : "Failed to save mapped village '" + label.trim() + "'.");
                    sendBasesList(player, currentBotAliasContext(player));
                }));

        ServerPlayNetworking.registerGlobalReceiver(BaseRemovePayload.ID, (payload, context) ->
                context.server().execute(() -> {
                    ServerPlayerEntity player = context.player();
                    if (player == null) return;
                    applyBaseRemove(player.getCommandSource(), payload.label());
                }));

        ServerPlayNetworking.registerGlobalReceiver(BaseRenamePayload.ID, (payload, context) ->
                context.server().execute(() -> {
                    ServerPlayerEntity player = context.player();
                    if (player == null) return;
                    applyBaseRename(player.getCommandSource(), payload.oldLabel(), payload.newLabel());
                }));

        ServerPlayNetworking.registerGlobalReceiver(BaseSetRadiusPayload.ID, (payload, context) ->
                context.server().execute(() -> {
                    ServerPlayerEntity player = context.player();
                    if (player == null) return;
                    ServerWorld world = player.getCommandSource().getWorld();
                    if (world.getRegistryKey() != World.OVERWORLD) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Bases are only managed in the Overworld.");
                        return;
                    }
                    String label = payload.label();
                    if (label == null || label.isBlank()) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Select a base first.");
                        return;
                    }
                    MinecraftServer srv = player.getCommandSource().getServer();
                    if (!checkBaseEditPermission(player, srv, world, label)) {
                        sendBasesList(player, currentBotAliasContext(player));
                        return;
                    }
                    int cap = BotHomeService.getMaxBaseRadius(srv, world);
                    int requested = payload.radius();
                    int radius = Math.max(1, Math.min(requested, cap));
                    if (requested > cap) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(),
                                "Radius " + requested + " exceeds server cap of " + cap + ", so it was clamped.");
                    }
                    // Check whether growing to `radius` would intrude on another owner's base.
                    // Pass `label` as excludeLabel so the base being resized doesn't conflict
                    // with itself. Operator bypass applies here too.
                    if (!BotAccessGate.isServerAdmin(player)) {
                        BotHomeService.BaseEntry self = null;
                        for (BotHomeService.BaseEntry b : BotHomeService.listBases(srv, world)) {
                            if (b != null && b.label() != null && b.label().equalsIgnoreCase(label)) {
                                self = b;
                                break;
                            }
                        }
                        if (self != null) {
                            var overlap = BotHomeService.findOverlappingBase(srv, world, self.pos(),
                                    radius, player.getUuid().toString(), label);
                            if (overlap.isPresent()) {
                                ChatUtils.sendSystemMessage(player.getCommandSource(),
                                        formatOverlapReject(self.pos(), radius, overlap.get()));
                                sendBasesList(player, currentBotAliasContext(player));
                                return;
                            }
                        }
                    }
                    boolean ok = BotHomeService.setBaseRadius(srv, world, label, radius);
                    ChatUtils.sendSystemMessage(player.getCommandSource(), ok
                            ? "Set protection radius for '" + label + "' to " + radius + " blocks."
                            : "No base named '" + label + "' found.");
                    sendBasesList(player, currentBotAliasContext(player));
                }));

        ServerPlayNetworking.registerGlobalReceiver(BaseSetHomePayload.ID, (payload, context) ->
                context.server().execute(() -> {
                    ServerPlayerEntity player = context.player();
                    if (player == null) {
                        return;
                    }
                    ServerWorld world = player.getCommandSource().getWorld();
                    if (world.getRegistryKey() != World.OVERWORLD) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Bases are only managed in the Overworld.");
                        return;
                    }
                    String botAlias = sanitizeBotAlias(payload != null ? payload.botAlias() : null);
                    String label = payload != null ? payload.label() : null;
                    ServerPlayerEntity bot = resolveControlledBot(player.getCommandSource().getServer(), botAlias, player, "base_set_home");
                    if (bot == null) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Bot '" + botAlias + "' is not available (or you don't own it).");
                        return;
                    }
                    if (!(bot.getEntityWorld() instanceof ServerWorld botWorld)
                            || botWorld.getRegistryKey() != world.getRegistryKey()) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Set Home only works when you and the bot are in the same dimension.");
                        return;
                    }
                    boolean ok = BotHomeService.setPreferredHomeBase(bot, label);
                    ChatUtils.sendSystemMessage(player.getCommandSource(), ok
                            ? bot.getName().getString() + " will treat '" + label + "' as home."
                            : "Couldn't set home. Does that base exist?");
                    rememberBotAliasContext(player, botAlias);
                    sendBasesList(player, botAlias);
                }));

        ServerPlayNetworking.registerGlobalReceiver(BaseGoToPayload.ID, (payload, context) ->
                context.server().execute(() -> {
                    ServerPlayerEntity player = context.player();
                    if (player == null) {
                        return;
                    }
                    ServerWorld world = player.getCommandSource().getWorld();
                    if (world.getRegistryKey() != World.OVERWORLD) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Bases are only managed in the Overworld.");
                        return;
                    }
                    String botAlias = sanitizeBotAlias(payload != null ? payload.botAlias() : null);
                    String label = payload != null ? payload.label() : null;
                    ServerPlayerEntity bot = resolveControlledBot(player.getCommandSource().getServer(), botAlias, player, "base_go_to");
                    if (bot == null) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Bot '" + botAlias + "' is not available (or you don't own it).");
                        return;
                    }
                    if (!(bot.getEntityWorld() instanceof ServerWorld botWorld)
                            || botWorld.getRegistryKey() != world.getRegistryKey()) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), bot.getName().getString() + " can't go to that base across dimensions.");
                        return;
                    }

                    var baseOpt = BotHomeService.getBaseByLabel(player.getCommandSource().getServer(), world, label);
                    if (baseOpt.isEmpty()) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "No base named '" + label + "' found.");
                        return;
                    }

                    String result = BotEventHandler.setReturnToBase(bot, Vec3d.ofCenter(baseOpt.get()));
                    ChatUtils.sendSystemMessage(player.getCommandSource(), result);
                    rememberBotAliasContext(player, botAlias);
                    sendBasesList(player, botAlias);
                }));

        ServerPlayNetworking.registerGlobalReceiver(BaseClaimWallPayload.ID, (payload, context) ->
                context.server().execute(() -> {
                    ServerPlayerEntity player = context.player();
                    if (player == null) {
                        return;
                    }
                    ServerWorld world = player.getCommandSource().getWorld();
                    if (world.getRegistryKey() != World.OVERWORLD) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Walls are only managed in the Overworld.");
                        return;
                    }
                    String label = payload != null ? payload.label() : null;
                    if (label == null || label.isBlank()) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Select a wall to claim.");
                        return;
                    }
                    MinecraftServer server = player.getCommandSource().getServer();
                    String worldKey = FortificationPersistenceService.serverWorldKey(server, world);
                    var opt = FortificationPersistenceService.load(server, worldKey, label);
                    if (opt.isEmpty()) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "No wall named '" + label + "' found.");
                        return;
                    }

                    var fort = opt.get();
                    UUID currentOwner = tryParseUuid(fort.getOwnerUuid());
                    boolean isAdmin = BotAccessGate.isServerAdmin(player);
                    // Saved fortifications have no builder identity to authorize an ownerless claim.
                    if (currentOwner == null && !BaseAccessPolicy.canClaimUnownedWall(
                            false, Frens.isOperator(player), BotAccessGate.isHost(player))) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(),
                                "This wall has no recorded owner or builder. Only an operator or the host can claim it.");
                        return;
                    }
                    if (currentOwner != null && !currentOwner.equals(player.getUuid()) && !isAdmin) {
                        String ownerName = fort.getOwnerName() == null || fort.getOwnerName().isBlank()
                                ? "another player"
                                : fort.getOwnerName();
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "'" + label + "' is already claimed by " + ownerName + ".");
                        return;
                    }

                    boolean ok = FortificationPersistenceService.setOwner(
                            server,
                            worldKey,
                            label,
                            player.getUuid(),
                            player.getName().getString());
                    ChatUtils.sendSystemMessage(player.getCommandSource(), ok
                            ? "Claimed wall '" + label + "' as " + player.getName().getString() + "."
                            : "Failed to claim wall '" + label + "'.");
                    sendBasesList(player, currentBotAliasContext(player));
                }));

        ServerPlayNetworking.registerGlobalReceiver(BaseUnclaimWallPayload.ID, (payload, context) ->
                context.server().execute(() -> {
                    ServerPlayerEntity player = context.player();
                    if (player == null) {
                        return;
                    }
                    ServerWorld world = player.getCommandSource().getWorld();
                    if (world.getRegistryKey() != World.OVERWORLD) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Walls are only managed in the Overworld.");
                        return;
                    }
                    String label = payload != null ? payload.label() : null;
                    if (label == null || label.isBlank()) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Select a wall to unclaim.");
                        return;
                    }
                    MinecraftServer server = player.getCommandSource().getServer();
                    String worldKey = FortificationPersistenceService.serverWorldKey(server, world);
                    var opt = FortificationPersistenceService.load(server, worldKey, label);
                    if (opt.isEmpty()) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "No wall named '" + label + "' found.");
                        return;
                    }

                    var fort = opt.get();
                    UUID currentOwner = tryParseUuid(fort.getOwnerUuid());
                    boolean isAdmin = BotAccessGate.isServerAdmin(player);
                    if (currentOwner != null && !currentOwner.equals(player.getUuid()) && !isAdmin) {
                        String ownerName = fort.getOwnerName() == null || fort.getOwnerName().isBlank()
                                ? "another player"
                                : fort.getOwnerName();
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Only " + ownerName + " (or an operator or the host) can unclaim this wall.");
                        return;
                    }

                    boolean ok = FortificationPersistenceService.clearOwner(server, worldKey, label);
                    ChatUtils.sendSystemMessage(player.getCommandSource(), ok
                            ? "Removed claim from wall '" + label + "'."
                            : "Failed to unclaim wall '" + label + "'.");
                    sendBasesList(player, currentBotAliasContext(player));
                }));

        ServerPlayNetworking.registerGlobalReceiver(BaseGrantWallAccessPayload.ID, (payload, context) ->
                context.server().execute(() -> {
                    ServerPlayerEntity player = context.player();
                    if (player == null) {
                        return;
                    }
                    ServerWorld world = player.getCommandSource().getWorld();
                    if (world.getRegistryKey() != World.OVERWORLD) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Walls are only managed in the Overworld.");
                        return;
                    }

                    String label = payload != null ? payload.label() : null;
                    String granteeRaw = payload != null ? payload.grantee() : null;
                    if (label == null || label.isBlank()) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Select a wall first.");
                        return;
                    }
                    if (granteeRaw == null || granteeRaw.isBlank()) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Enter a player name, UUID, or bot alias owner to permit.");
                        return;
                    }

                    MinecraftServer server = player.getCommandSource().getServer();
                    String worldKey = FortificationPersistenceService.serverWorldKey(server, world);
                    var opt = FortificationPersistenceService.load(server, worldKey, label);
                    if (opt.isEmpty()) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "No wall named '" + label + "' found.");
                        return;
                    }

                    var fort = opt.get();
                    UUID currentOwner = tryParseUuid(fort.getOwnerUuid());
                    boolean isAdmin = BotAccessGate.isServerAdmin(player);
                    if (currentOwner == null) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Wall '" + label + "' is unclaimed. Claim it first.");
                        return;
                    }
                    if (!currentOwner.equals(player.getUuid()) && !isAdmin) {
                        String ownerName = fort.getOwnerName() == null || fort.getOwnerName().isBlank()
                                ? "another player"
                                : fort.getOwnerName();
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Only " + ownerName + " (or an operator or the host) can grant access.");
                        return;
                    }

                    OwnerSubject subject = resolveOwnerSubject(server, granteeRaw);
                    if (subject == null) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Couldn't resolve owner from '" + granteeRaw + "'. Use player name, UUID, or a bot alias.");
                        return;
                    }
                    if (subject.ownerUuid().equals(currentOwner)) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "That owner already controls this wall.");
                        return;
                    }

                    boolean ok = FortificationPersistenceService.grantOwnerAccess(server, worldKey, label, subject.ownerUuid());
                    ChatUtils.sendSystemMessage(player.getCommandSource(), ok
                            ? "Granted wall access for '" + label + "' to " + subject.ownerName() + "."
                            : subject.ownerName() + " already has access to '" + label + "'.");
                    sendBasesList(player, currentBotAliasContext(player));
                }));

        ServerPlayNetworking.registerGlobalReceiver(BaseRevokeWallAccessPayload.ID, (payload, context) ->
                context.server().execute(() -> {
                    ServerPlayerEntity player = context.player();
                    if (player == null) {
                        return;
                    }
                    ServerWorld world = player.getCommandSource().getWorld();
                    if (world.getRegistryKey() != World.OVERWORLD) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Walls are only managed in the Overworld.");
                        return;
                    }

                    String label = payload != null ? payload.label() : null;
                    String granteeRaw = payload != null ? payload.grantee() : null;
                    if (label == null || label.isBlank()) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Select a wall first.");
                        return;
                    }
                    if (granteeRaw == null || granteeRaw.isBlank()) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Enter a player name, UUID, or bot alias owner to revoke.");
                        return;
                    }

                    MinecraftServer server = player.getCommandSource().getServer();
                    String worldKey = FortificationPersistenceService.serverWorldKey(server, world);
                    var opt = FortificationPersistenceService.load(server, worldKey, label);
                    if (opt.isEmpty()) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "No wall named '" + label + "' found.");
                        return;
                    }

                    var fort = opt.get();
                    UUID currentOwner = tryParseUuid(fort.getOwnerUuid());
                    boolean isAdmin = BotAccessGate.isServerAdmin(player);
                    if (currentOwner == null) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Wall '" + label + "' is unclaimed.");
                        return;
                    }
                    if (!currentOwner.equals(player.getUuid()) && !isAdmin) {
                        String ownerName = fort.getOwnerName() == null || fort.getOwnerName().isBlank()
                                ? "another player"
                                : fort.getOwnerName();
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Only " + ownerName + " (or an operator or the host) can revoke access.");
                        return;
                    }

                    OwnerSubject subject = resolveOwnerSubject(server, granteeRaw);
                    if (subject == null) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "Couldn't resolve owner from '" + granteeRaw + "'. Use player name, UUID, or a bot alias.");
                        return;
                    }
                    if (subject.ownerUuid().equals(currentOwner)) {
                        ChatUtils.sendSystemMessage(player.getCommandSource(), "You can't revoke the primary owner.");
                        return;
                    }

                    boolean ok = FortificationPersistenceService.revokeOwnerAccess(server, worldKey, label, subject.ownerUuid());
                    ChatUtils.sendSystemMessage(player.getCommandSource(), ok
                            ? "Revoked wall access for '" + label + "' from " + subject.ownerName() + "."
                            : subject.ownerName() + " did not have explicit access to '" + label + "'.");
                    sendBasesList(player, currentBotAliasContext(player));
                }));

        ServerPlayNetworking.registerGlobalReceiver(net.wcfcarolina13.network.AdminMaxBaseRadiusPayload.ID, (payload, context) ->
                context.server().execute(() -> {
                    ServerPlayerEntity player = context.player();
                    if (player == null) return;
                    ServerWorld world = player.getCommandSource().getWorld();
                    MinecraftServer srv = player.getCommandSource().getServer();
                    if (srv == null) return;
                    int requested = payload.value();
                    if (requested >= 0) {
                        // Set request: require operator permission. Non-ops silently fall through to a query.
                        if (!BotAccessGate.isServerAdmin(player)) {
                            ChatUtils.sendSystemMessage(player.getCommandSource(),
                                    "Only operators or the host can change the world max base radius.");
                        } else {
                            int applied = BotHomeService.setMaxBaseRadius(srv, world, requested);
                            ChatUtils.sendSystemMessage(player.getCommandSource(),
                                    "World max base radius set to " + applied + ".");
                        }
                    }
                    int current = BotHomeService.getMaxBaseRadius(srv, world);
                    ServerPlayNetworking.send(player, new net.wcfcarolina13.network.AdminMaxBaseRadiusStatePayload(
                            current, BotHomeService.HARD_MAX_BASE_RADIUS_LIMIT));
                }));

        ServerPlayNetworking.registerGlobalReceiver(net.wcfcarolina13.network.AdminSpawnWoodcutPayload.ID, (payload, context) ->
                context.server().execute(() -> {
                    ServerPlayerEntity player = context.player();
                    if (player == null) return;
                    MinecraftServer srv = player.getCommandSource().getServer();
                    if (srv == null) return;
                    int requested = payload.value();
                    if (requested < -1 || requested > 1) return; // only -1 query, 0 off, 1 on
                    if (requested >= 0) {
                        // Set request: same operator-or-host gate as the max base radius. Non-admins get the current value back.
                        if (!BotAccessGate.isServerAdmin(player)) {
                            ChatUtils.sendSystemMessage(player.getCommandSource(),
                                    "Only operators or the host can change whether bots cut trees in the Spawn base.");
                        } else {
                            boolean applied = BotHomeService.setSpawnBaseWoodcutAllowed(srv, requested == 1);
                            ChatUtils.sendSystemMessage(player.getCommandSource(), applied
                                    ? "Bots may now cut trees in the Spawn base."
                                    : "Bots will leave the trees in the Spawn base alone.");
                        }
                    }
                    ServerPlayNetworking.send(player, new net.wcfcarolina13.network.AdminSpawnWoodcutStatePayload(
                            BotHomeService.isSpawnBaseWoodcutAllowed(srv)));
                }));

        ServerPlayNetworking.registerGlobalReceiver(net.wcfcarolina13.network.AdminLanGuestBotsPayload.ID, (payload, context) ->
                context.server().execute(() -> {
                    ServerPlayerEntity player = context.player();
                    if (player == null) return;
                    MinecraftServer srv = player.getCommandSource().getServer();
                    if (srv == null) return;
                    int requested = payload.value();
                    if (requested < -1 || requested > 1) return; // only -1 query, 0 off, 1 on
                    if (requested >= 0) {
                        if (!BotAccessGate.isServerAdmin(player)) {
                            ChatUtils.sendSystemMessage(player.getCommandSource(),
                                    "Only operators or the host can change guest bot access.");
                        } else {
                            boolean applied = net.wcfcarolina13.GameAI.services.SurvivalRecruitmentService
                                    .setLanGuestBotsAllowed(srv, requested == 1);
                            ChatUtils.sendSystemMessage(player.getCommandSource(), applied
                                    ? "Guest bot access is now ON (guests may spawn and command only their own frens)."
                                    : "Guest bot access is now OFF (only operators or the host may spawn bots or use /bot).");
                        }
                    }
                    ServerPlayNetworking.send(player, new net.wcfcarolina13.network.AdminLanGuestBotsStatePayload(
                            net.wcfcarolina13.GameAI.services.SurvivalRecruitmentService.isLanGuestBotsAllowed(srv)));
                }));

        ServerPlayNetworking.registerGlobalReceiver(BaseSetOwnerPayload.ID, (payload, context) ->
                context.server().execute(() -> {
                    ServerPlayerEntity player = context.player();
                    if (player == null) return;
                    BaseOwnerArg.Owner owner = BaseOwnerArg.normalize(payload.newOwnerUuid(), payload.newOwnerName());
                    applyBaseOwner(player.getCommandSource(), payload.label(), owner.uuid(), owner.name());
                }));

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            UUID id = handler.player.getUuid();
            server.execute(() -> WRITE_THROTTLES.remove(id));
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> WRITE_THROTTLES.clear());
    }

    /** Whether any configured bot names {@code player} as its owner. */
    private static boolean ownsAnyBot(ServerPlayerEntity player) {
        if (player == null || Frens.CONFIG == null || Frens.CONFIG.getBotOwnership() == null) return false;
        return Frens.CONFIG.getBotOwnership().values().stream()
                .anyMatch(owner -> owner != null && player.getUuid().equals(tryParseUuid(owner.ownerUuid())));
    }

    /**
     * Takes one token from {@code player}'s write bucket ({@link BaseScreenLimitPolicy#newWriteThrottle}).
     * A dropped packet tells the player at most once every {@link BotActionPolicy#THROTTLE_NOTICE_MS}
     * ms, as the bot-action receiver does. Server thread only.
     */
    private static boolean acquireWriteSlot(ServerPlayerEntity player) {
        long now = System.currentTimeMillis();
        BotActionPolicy.Throttle throttle = WRITE_THROTTLES.computeIfAbsent(player.getUuid(),
                id -> BaseScreenLimitPolicy.newWriteThrottle());
        if (throttle.tryAcquire(now)) return true;
        LOGGER.debug("[bot-access] throttled base write from {}", player.getName().getString());
        if (throttle.shouldNotify(now)) {
            ChatUtils.sendSystemMessage(player.getCommandSource(), "Slow down, that click was ignored.");
        }
        return false;
    }

    /**
     * Reassigns a base's owner. Shared by the {@link BaseSetOwnerPayload} receiver and
     * {@code /bot base owner}. Server thread only. Admin gate is {@link Frens#isServerAdmin}
     * (operator or host, console passes). A null uuid/name pair clears the owner (legacy),
     * {@link BotHomeService#SERVER_OWNER_UUID} makes the base server-owned.
     *
     * @return 1 when the owner changed, 0 otherwise (Brigadier result)
     */
    public static int applyBaseOwner(ServerCommandSource source, String label, String newUuid, String newName) {
        if (source == null) return 0;
        ServerWorld world = source.getWorld();
        if (world.getRegistryKey() != World.OVERWORLD) {
            reply(source, "Bases are only managed in the Overworld.");
            return 0;
        }
        if (!Frens.isServerAdmin(source)) {
            reply(source, "Only operators or the host can reassign base ownership.");
            return 0;
        }
        if (label == null || label.isBlank()) {
            reply(source, "Select a base first.");
            return 0;
        }
        MinecraftServer srv = source.getServer();
        BaseOwnerArg.Owner owner = BaseOwnerArg.normalize(newUuid, newName);
        boolean ok = BotHomeService.setBaseOwner(srv, world, label, owner.uuid(), owner.name());
        if (ok) {
            String display = BaseOwnerArg.display(owner);
            LOGGER.info("[base-owner] {} set owner of base '{}' to {} ({})",
                    source.getName(), label, display, owner.uuid() == null ? "none" : owner.uuid());
            reply(source, "Reassigned '" + label + "' owner to " + display + ".");
        } else {
            reply(source, "No base named '" + label + "' found.");
        }
        ServerPlayerEntity player = source.getPlayer();
        if (player != null) {
            sendBasesList(player, currentBotAliasContext(player));
        }
        return ok ? 1 : 0;
    }

    /**
     * Saves a base at the source's position. Shared by the {@link BaseSetPayload} receiver and
     * {@code /bot base set}. Server thread only. Refuses a name already used by a base, wall or
     * village (no silent overwrite). The owner is the calling player, or the server for the
     * console. Non-admin players also get the overlap check against other owners' bases; the
     * console counts as admin ({@link Frens#isServerAdmin}).
     *
     * @return 1 when the base was saved, 0 otherwise (Brigadier result)
     */
    public static int applyBaseSet(ServerCommandSource source, String label) {
        if (source == null) return 0;
        ServerWorld world = source.getWorld();
        if (world.getRegistryKey() != World.OVERWORLD) {
            reply(source, "Bases can only be saved in the Overworld.");
            return 0;
        }
        label = BaseScreenLimitPolicy.capLabel(label);
        if (label == null || label.isBlank()) {
            reply(source, "Enter a base name first.");
            return 0;
        }
        MinecraftServer server = source.getServer();
        if (labelInUse(server, world, label, null)) {
            reply(source, "That name is already used by another base, wall, or village.");
            return 0;
        }
        ServerPlayerEntity player = source.getPlayer();
        BlockPos pos = player != null
                ? player.getBlockPos().toImmutable()
                : BlockPos.ofFloored(source.getPosition());
        BaseOwnerArg.Owner owner = BaseOwnerArg.creator(
                player != null ? player.getUuid().toString() : null,
                player != null ? player.getName().getString() : null);
        // New bases start at the default protection radius. Check that radius against
        // existing other-owner / non-allied bases before committing so we fail fast
        // with a clear message instead of silently creating a base that's already
        // inside someone else's sphere.
        if (!Frens.isServerAdmin(source)) {
            var overlap = BotHomeService.findOverlappingBase(server, world, pos,
                    BotHomeService.DEFAULT_BASE_PROTECTION_RADIUS, owner.uuid(), null);
            if (overlap.isPresent()) {
                reply(source, formatOverlapReject(pos, BotHomeService.DEFAULT_BASE_PROTECTION_RADIUS, overlap.get()));
                refreshBasesList(source);
                return 0;
            }
        }
        boolean ok = BotHomeService.addBase(server, world, label, pos, owner.uuid(), owner.name());
        reply(source, ok
                ? "Saved base '" + label + "' at " + pos.toShortString() + "."
                : "Failed to save base.");
        refreshBasesList(source);
        return ok ? 1 : 0;
    }

    /**
     * Removes a base, wall or village by name. Shared by the {@link BaseRemovePayload} receiver and
     * {@code /bot base remove}. Server thread only. Players go through the screen's edit check
     * ({@link #checkAnyEntryEditPermission}), the console counts as admin.
     *
     * @return 1 when something was removed, 0 otherwise (Brigadier result)
     */
    public static int applyBaseRemove(ServerCommandSource source, String label) {
        if (source == null) return 0;
        ServerWorld world = source.getWorld();
        if (world.getRegistryKey() != World.OVERWORLD) {
            reply(source, "Bases are only managed in the Overworld.");
            return 0;
        }
        if (label == null || label.isBlank()) {
            reply(source, "Select a base to remove.");
            return 0;
        }
        MinecraftServer srv = source.getServer();
        ServerPlayerEntity player = source.getPlayer();
        if (player != null && !checkAnyEntryEditPermission(player, srv, world, label, "base_remove")) {
            refreshBasesList(source);
            return 0;
        }
        boolean removed = removeAnyEntry(srv, world, label);
        reply(source, removed
                ? "Removed '" + label + "'."
                : "No base, wall, or village named '" + label + "' found.");
        refreshBasesList(source);
        return removed ? 1 : 0;
    }

    /**
     * Renames a base, wall or village. Shared by the {@link BaseRenamePayload} receiver and
     * {@code /bot base rename}. Server thread only. Players go through the screen's edit check,
     * the console counts as admin. The new name must not be used by another base, wall or village.
     *
     * @return 1 when the entry was renamed, 0 otherwise (Brigadier result)
     */
    public static int applyBaseRename(ServerCommandSource source, String oldLabel, String newLabel) {
        if (source == null) return 0;
        ServerWorld world = source.getWorld();
        if (world.getRegistryKey() != World.OVERWORLD) {
            reply(source, "Bases are only managed in the Overworld.");
            return 0;
        }
        newLabel = BaseScreenLimitPolicy.capLabel(newLabel);
        if (oldLabel == null || oldLabel.isBlank() || newLabel == null || newLabel.isBlank()) {
            reply(source, "Select a base and enter a new name.");
            return 0;
        }
        MinecraftServer srv = source.getServer();
        ServerPlayerEntity player = source.getPlayer();
        if (player != null && !checkAnyEntryEditPermission(player, srv, world, oldLabel, "base_rename")) {
            refreshBasesList(source);
            return 0;
        }
        if (labelInUse(srv, world, newLabel, oldLabel)) {
            reply(source, "That name is already used by another base, wall, or village.");
            return 0;
        }
        boolean ok = renameAnyEntry(srv, world, oldLabel, newLabel);
        reply(source, ok
                ? "Renamed '" + oldLabel + "' -> '" + newLabel + "'."
                : "Rename failed (does it exist? is the new name already used?).");
        refreshBasesList(source);
        return ok ? 1 : 0;
    }

    /** Resends the Bases list when the source is a player, so an open screen refreshes. */
    private static void refreshBasesList(ServerCommandSource source) {
        ServerPlayerEntity player = source.getPlayer();
        if (player != null) {
            sendBasesList(player, currentBotAliasContext(player));
        }
    }

    /** Players get the usual system message, the console (no player) gets command feedback. */
    private static void reply(ServerCommandSource source, String message) {
        if (source.getPlayer() != null) {
            ChatUtils.sendSystemMessage(source, message);
        } else {
            source.sendFeedback(() -> net.minecraft.text.Text.literal(message), false);
        }
    }

    public static void sendBasesList(ServerPlayerEntity player) {
        sendBasesList(player, currentBotAliasContext(player));
    }

    public static void sendBasesList(ServerPlayerEntity player, String botAliasContext) {
        if (player == null || player.isRemoved()) {
            return;
        }
        ServerWorld world = player.getCommandSource().getWorld();
        if (world.getRegistryKey() != World.OVERWORLD) {
            // Still respond (empty list) so UI can clear itself.
            ServerPlayNetworking.send(player, new BasesListPayload("[]"));
            return;
        }

        String homeLabel = null;
        // Gated like every other bot-targeting packet: a bot the viewer may not act on adds no
        // home mark and no lodestone destinations to the list (its coordinates stay private).
        ServerPlayerEntity selectedBot = resolveControlledBot(player.getCommandSource().getServer(), botAliasContext, player, "bases_list");
        if (selectedBot != null) {
            homeLabel = BotHomeService.getPreferredHomeBaseLabel(selectedBot).orElse(null);
        }
        String homeNorm = homeLabel != null ? homeLabel.trim().toLowerCase(java.util.Locale.ROOT) : "";

        MinecraftServer server = player.getCommandSource().getServer();
        List<BotHomeService.BaseEntry> bases = BotHomeService.listBases(server, world);
        List<BaseDto> out = new ArrayList<>(bases.size());
        // PvP-style visibility: non-operators see only their own, allied, or server-owned
        // bases. Legacy/null-owner bases are hidden for other players (admin can reassign to
        // SERVER to expose as a public landmark). Operators and the integrated host see everything.
        boolean isOp = net.wcfcarolina13.Frens.isOperator(player);
        boolean isHost = BotAccessGate.isHost(player);
        String viewerUuid = player.getUuid().toString();
        for (BotHomeService.BaseEntry b : bases) {
            if (b == null || b.pos() == null) continue;
            if (!isBaseVisibleToViewer(b, viewerUuid, isOp, isHost)) continue;
            String label = b.label() != null ? b.label() : "";
            boolean home = !homeNorm.isBlank() && homeNorm.equals(label.trim().toLowerCase(java.util.Locale.ROOT));
            String displayOwner = b.ownerName() != null && !b.ownerName().isBlank()
                    ? b.ownerName() : null;
            out.add(new BaseDto("base", label, b.pos().getX(), b.pos().getY(), b.pos().getZ(), home, null, displayOwner, b.radius()));
        }

        // Include saved fortification walls — visible to owner, explicitly granted owners,
        // allied owners, and operators. Matches the "walls belong to the player that built
        // them and their alliances" rule.
        String worldKey = FortificationPersistenceService.serverWorldKey(server, world);
        java.util.Set<String> baseLabelsLower = new java.util.HashSet<>();
        for (BaseDto dto : out) {
            if (dto.label() != null) baseLabelsLower.add(dto.label().trim().toLowerCase(java.util.Locale.ROOT));
        }
        for (FortificationPersistenceService.SavedFortification f : FortificationPersistenceService.listForWorld(server, worldKey)) {
            String fName = f.getName();
            if (fName == null) continue;
            // Skip if already present as a base
            if (baseLabelsLower.contains(fName.trim().toLowerCase(java.util.Locale.ROOT))) continue;
            if (!isOp && !isHost && !isWallVisibleToViewer(f, viewerUuid)) continue;
            net.minecraft.util.math.BlockPos center = f.getCenter();
            int totalEdges = f.getHullWallPoints().size();
            String status = f.isComplete() ? "complete"
                    : f.getCompletedEdges().size() + "/" + totalEdges + " edges";
            out.add(new BaseDto("wall", fName, center.getX(), center.getY(), center.getZ(), false, status, f.getOwnerName(), 0));
        }

        for (MappedVillageService.MappedVillage village : MappedVillageService.listForWorld(server, world)) {
            BlockPos center = village.getCenter();
            String detail = village.getVertexCount() + " vertices";
            out.add(new BaseDto("village", village.getName(), center.getX(), center.getY(), center.getZ(), false, detail, null, 0));
        }

        // Include lodestone compass destinations
        if (selectedBot != null) {
            for (LodestoneCompassService.LodestoneCompassEntry lc : LodestoneCompassService.findLodestoneCompasses(selectedBot)) {
                String compassLabel = lc.displayName();
                BlockPos lPos = lc.target().pos();
                String dim = lc.target().dimension().getValue().toString();
                boolean botSameDim = world.getRegistryKey().getValue().toString().equals(dim);
                String detail = botSameDim ? "Lodestone" : "Lodestone (" + dim + ")";
                boolean isHome = compassLabel.equalsIgnoreCase(
                        LodestoneCompassService.getHomeCompassName(selectedBot));
                out.add(new BaseDto("lodestone", compassLabel, lPos.getX(), lPos.getY(), lPos.getZ(),
                        isHome, detail, null, 0));
            }
        }

        ServerPlayNetworking.send(player, new BasesListPayload(encodeBasesList(out)));
    }

    /**
     * {@code out} as the JSON array GSON would write ({@code [a,b,c]}, no whitespace), dropping
     * entries from the end when the whole array would not fit the {@code BasesListPayload} codec
     * ({@link BaseScreenLimitPolicy#MAX_LIST_JSON_CHARS}). An oversized array made netty throw
     * while encoding and disconnected the viewer; a shorter list is the lesser harm.
     */
    static String encodeBasesList(List<BaseDto> out) {
        List<String> encoded = new ArrayList<>(out.size());
        List<Integer> lengths = new ArrayList<>(out.size());
        for (BaseDto dto : out) {
            String one = GSON.toJson(dto);
            encoded.add(one);
            lengths.add(one.length());
        }
        int keep = BaseScreenLimitPolicy.entriesThatFit(lengths, BaseScreenLimitPolicy.MAX_LIST_JSON_CHARS);
        if (keep < encoded.size()) {
            LOGGER.warn("[bases-list] dropped {} of {} entries so the list fits the packet limit",
                    encoded.size() - keep, encoded.size());
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < keep; i++) {
            if (i > 0) sb.append(',');
            sb.append(encoded.get(i));
        }
        return sb.append(']').toString();
    }

    /**
     * Returns true if {@code player} may modify the base with the given label — i.e. the base
     * doesn't exist (likely a wall/village, whose ownership is gated elsewhere), OR the player
     * owns it, OR the player is an operator. On denial, sends a chat message explaining who
     * owns it; the caller still needs to short-circuit its own flow.
     */
    private static boolean checkBaseEditPermission(ServerPlayerEntity player,
                                                   MinecraftServer server,
                                                   ServerWorld world,
                                                   String label) {
        if (player == null || server == null || world == null || label == null) return false;
        String norm = label.trim().toLowerCase(java.util.Locale.ROOT);
        BotHomeService.BaseEntry target = null;
        for (BotHomeService.BaseEntry b : BotHomeService.listBases(server, world)) {
            if (b.label() != null && b.label().trim().toLowerCase(java.util.Locale.ROOT).equals(norm)) {
                target = b;
                break;
            }
        }
        if (target == null) {
            // Not a base — falls through so wall/village-specific handlers can apply their own gating.
            return true;
        }
        if (BotHomeService.canEditBase(player, target)) return true;

        String ownerName = target.ownerName() != null && !target.ownerName().isBlank()
                ? target.ownerName() : "the server";
        ChatUtils.sendSystemMessage(player.getCommandSource(),
                "Only " + ownerName + " (or an operator or the host) can modify '" + label + "'.");
        return false;
    }

    /**
     * Builds a user-facing rejection message for a base overlap. Explains the conflicting base,
     * its owner (or "the server" for server-owned / legacy), and the minimum distance the user
     * would need to move to clear the collision — computed from current center-to-center distance
     * vs the sum of protection radii.
     */
    private static String formatOverlapReject(BlockPos proposedCenter, int proposedRadius,
                                               BotHomeService.BaseEntry conflicting) {
        String ownerDisplay = conflicting.ownerName() != null && !conflicting.ownerName().isBlank()
                ? conflicting.ownerName()
                : "the server";
        int otherRadius = conflicting.radius() > 0 ? conflicting.radius()
                : BotHomeService.DEFAULT_BASE_PROTECTION_RADIUS;
        double dist = Math.sqrt(conflicting.pos().getSquaredDistance(proposedCenter));
        double needed = (double) proposedRadius + (double) otherRadius;
        int moveBy = Math.max(1, (int) Math.ceil(needed - dist));
        String conflictLabel = conflicting.label() != null ? conflicting.label() : "(unnamed)";
        return "Overlaps " + ownerDisplay + "'s base '" + conflictLabel + "'. "
                + "Move at least " + moveBy + " blocks farther (or ally with " + ownerDisplay + ") and try again.";
    }

    /**
     * Visibility rule for bases (PvP-friendly default). Returns true if the non-op viewer should
     * see this base in their list. Operators bypass this and see everything.
     *
     * <p>Visible: viewer owns it, viewer is allied with the owner, or it's a server-owned base
     * (Spawn and admin-claimed public landmarks). Hidden: another player's base, legacy/null-owner
     * bases (admin can reassign to SERVER to expose as a public landmark).
     */
    public static boolean isBaseVisibleToViewer(BotHomeService.BaseEntry base, String viewerUuid,
                                         boolean isOp, boolean isHost) {
        if (base == null) return false;
        String ownerUuid = base.ownerUuid();
        boolean allied = !isOp && !isHost && ownerUuid != null && !ownerUuid.isBlank()
                && !BotHomeService.SERVER_OWNER_UUID.equals(ownerUuid)
                && viewerUuid != null && !viewerUuid.equals(ownerUuid)
                && net.wcfcarolina13.GameAI.services.PlayerAllianceService.areAllied(viewerUuid, ownerUuid);
        return BaseAccessPolicy.baseVisible(isOp, isHost, viewerUuid, ownerUuid,
                BotHomeService.SERVER_OWNER_UUID.equals(ownerUuid), allied);
    }

    /**
     * Outcome of {@link #checkWallForBot}: allowed, the resolved wall's stored name (null when
     * none), and why it refused ({@link FortifyWallEditPolicy.Refusal#NONE} when allowed).
     */
    public record WallCheck(boolean allowed, String wallName, FortifyWallEditPolicy.Refusal refusal) {
        /** Player-facing text for a refused check: a legacy ownerless wall asks for a claim first. */
        public String refusalMessage() {
            return FortifyWallEditPolicy.refusalMessage(refusal);
        }
    }

    /**
     * Whether {@code player} may have {@code bot} run a fortify sub that changes the hull
     * ({@code EDIT}), works on the plan ({@code WORK}, wall grantees allowed) or reports on
     * ({@code VIEW}) the saved wall {@code label} ("" = the nearest wall to the bot,
     * which the skill auto-picks). Quiet: no chat, the caller tells the player. Resolves the wall
     * in the bot's world the way the skill does and decides with {@link FortifyWallEditPolicy};
     * VIEW uses the Base screen's {@link #isWallVisibleToViewer} rule. Server thread.
     */
    public static WallCheck checkWallForBot(ServerPlayerEntity player, ServerPlayerEntity bot, String label,
                                     FortifyWallEditPolicy.Use use) {
        if (player == null || bot == null || use == null) {
            return new WallCheck(false, null, FortifyWallEditPolicy.Refusal.NOT_PERMITTED);
        }
        if (!(bot.getEntityWorld() instanceof ServerWorld world)) {
            return new WallCheck(false, null, FortifyWallEditPolicy.Refusal.NOT_PERMITTED);
        }
        MinecraftServer server = world.getServer();
        if (server == null) {
            return new WallCheck(false, null, FortifyWallEditPolicy.Refusal.NOT_PERMITTED);
        }
        String worldKey = FortificationPersistenceService.serverWorldKey(server, world);
        String wanted = label == null ? "" : label.trim();
        FortificationPersistenceService.SavedFortification wall = null;
        if (wanted.isEmpty()) {
            List<FortificationPersistenceService.SavedFortification> forts = new ArrayList<>();
            List<FortifyWallEditPolicy.WallRef> walls = new ArrayList<>();
            for (FortificationPersistenceService.SavedFortification f
                    : FortificationPersistenceService.listForWorld(server, worldKey)) {
                if (f != null && f.getCenter() != null) {
                    forts.add(f);
                    walls.add(new FortifyWallEditPolicy.WallRef(f.getName(), f.getOwnerUuid(),
                            f.getCenter().getX(), f.getCenter().getZ()));
                }
            }
            BlockPos at = bot.getBlockPos();
            FortifyWallEditPolicy.WallRef nearest = FortifyWallEditPolicy.nearest(walls, at.getX(), at.getZ());
            if (nearest != null) {
                wall = forts.get(walls.indexOf(nearest));
            }
        } else {
            wall = FortificationPersistenceService.load(server, worldKey, wanted).orElse(null);
        }
        String requester = player.getUuid().toString();
        java.util.Set<String> grantees = wall == null ? null : wall.getAllowedOwnerUuids();
        FortifyWallEditPolicy.Refusal refusal = FortifyWallEditPolicy.refusal(use, wall != null,
                wall == null ? null : wall.getOwnerUuid(),
                wall != null && isWallVisibleToViewer(wall, requester),
                grantees != null && grantees.contains(requester),
                requester, Frens.isOperator(player), BotAccessGate.isHost(player));
        return new WallCheck(refusal == FortifyWallEditPolicy.Refusal.NONE,
                wall == null ? null : wall.getName(), refusal);
    }

    private static boolean checkAnyEntryEditPermission(ServerPlayerEntity player, MinecraftServer server,
                                                       ServerWorld world, String label, String action) {
        String wanted = normalizeLabel(label);
        BaseAccessPolicy.EntryKind kind = BaseAccessPolicy.EntryKind.MISSING;
        String owner = null;
        for (BotHomeService.BaseEntry base : BotHomeService.listBases(server, world)) {
            if (base != null && wanted.equals(normalizeLabel(base.label()))) {
                kind = BaseAccessPolicy.EntryKind.BASE;
                owner = base.ownerUuid();
                break;
            }
        }
        if (kind == BaseAccessPolicy.EntryKind.MISSING) {
            String worldKey = FortificationPersistenceService.serverWorldKey(server, world);
            for (FortificationPersistenceService.SavedFortification wall
                    : FortificationPersistenceService.listForWorld(server, worldKey)) {
                if (wall != null && wanted.equals(normalizeLabel(wall.getName()))) {
                    kind = BaseAccessPolicy.EntryKind.WALL;
                    owner = wall.getOwnerUuid();
                    break;
                }
            }
        }
        if (kind == BaseAccessPolicy.EntryKind.MISSING
                && MappedVillageService.containsLabel(server, world, label)) {
            kind = BaseAccessPolicy.EntryKind.VILLAGE;
        }
        boolean allowed = BaseAccessPolicy.canEdit(kind, player.getUuid().toString(), owner,
                Frens.isOperator(player), BotAccessGate.isHost(player));
        if (!allowed) {
            warnDenied(player, action, label, kind == BaseAccessPolicy.EntryKind.MISSING
                    ? "missing_entry" : "not_owner_of_" + kind.name().toLowerCase(java.util.Locale.ROOT));
            ChatUtils.sendSystemMessage(player.getCommandSource(), "You cannot modify '" + label + "'.");
        }
        return allowed;
    }

    private static void warnDenied(ServerPlayerEntity player, String action, String label, String reason) {
        String target = label == null ? "" : label.replaceAll("[\\r\\n\\t]", " ");
        if (target.length() > 64) target = target.substring(0, 64);
        String key = player.getUuid() + ":" + action + ":" + target;
        long now = System.currentTimeMillis();
        Long prior = DENIED_LOG_TIMES.put(key, now);
        if (prior != null && now - prior < 5_000L) return;
        if (DENIED_LOG_TIMES.size() > 1024) DENIED_LOG_TIMES.clear();
        LOGGER.warn("[bot-access] denied action={} sender={} target={} reason={}",
                action, player.getUuid(), target, reason);
    }

    /**
     * Visibility rule for fortification walls. Owner, explicitly granted owners, and allied
     * owners see the wall. Operators bypass.
     */
    private static boolean isWallVisibleToViewer(FortificationPersistenceService.SavedFortification wall,
                                                  String viewerUuid) {
        if (wall == null || viewerUuid == null) return false;
        String ownerUuid = wall.getOwnerUuid();
        if (ownerUuid != null && !ownerUuid.isBlank()) {
            if (viewerUuid.equals(ownerUuid)) return true;
            if (net.wcfcarolina13.GameAI.services.PlayerAllianceService.areAllied(viewerUuid, ownerUuid)) return true;
        }
        java.util.Set<String> granted = wall.getAllowedOwnerUuids();
        if (granted != null && granted.contains(viewerUuid)) return true;
        return false;
    }

    private static void rememberBotAliasContext(ServerPlayerEntity player, String botAlias) {
        if (player == null) {
            return;
        }
        UUID playerId = player.getUuid();
        if (playerId == null) {
            return;
        }
        String alias = sanitizeBotAlias(botAlias);
        if (alias.isBlank()) {
            PLAYER_BOT_ALIAS_CONTEXT.remove(playerId);
            return;
        }
        PLAYER_BOT_ALIAS_CONTEXT.put(playerId, alias);
    }

    private static String currentBotAliasContext(ServerPlayerEntity player) {
        if (player == null || player.getUuid() == null) {
            return "";
        }
        return sanitizeBotAlias(PLAYER_BOT_ALIAS_CONTEXT.get(player.getUuid()));
    }

    private static String sanitizeBotAlias(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.trim();
    }

    /**
     * Resolve a bot by alias.  When {@code requestingPlayer} is non-null, access is enforced
     * through the shared {@link BotAccessGate} for {@code action}: the owner, an operator or the
     * integrated-server host. An unowned bot is refused to everyone else.
     */
    private static ServerPlayerEntity resolveControlledBot(MinecraftServer server, String alias,
                                                           ServerPlayerEntity requestingPlayer,
                                                           String action) {
        if (server == null || alias == null || alias.isBlank()) {
            return null;
        }
        ServerPlayerEntity bot = null;
        if (server.getPlayerManager() != null) {
            bot = server.getPlayerManager().getPlayer(alias);
            if (bot == null) {
                for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
                    if (p != null && p.getName() != null
                            && alias.equalsIgnoreCase(p.getName().getString())) {
                        bot = p;
                        break;
                    }
                }
            }
        }
        if (bot == null || bot.isRemoved()) {
            return null;
        }
        if (!(bot instanceof createFakePlayer)) {
            return null;
        }
        if (!BotEventHandler.isRegisteredBot(bot)) {
            return null;
        }
        // Access gate: requestingPlayer (when provided) must be the owner, an op or the host
        if (requestingPlayer != null
                && !BotAccessGate.permits(requestingPlayer, bot, action)) {
            return null;
        }
        return bot;
    }

    private static UUID tryParseUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static boolean removeAnyEntry(MinecraftServer server, ServerWorld world, String label) {
        if (server == null || world == null || label == null || label.isBlank()) {
            return false;
        }
        if (BotHomeService.removeBase(server, world, label)) {
            return true;
        }
        String worldKey = FortificationPersistenceService.serverWorldKey(server, world);
        if (FortificationPersistenceService.delete(server, worldKey, label)) {
            return true;
        }
        return MappedVillageService.delete(server, world, label);
    }

    private static boolean renameAnyEntry(MinecraftServer server, ServerWorld world, String oldLabel, String newLabel) {
        if (server == null || world == null || oldLabel == null || oldLabel.isBlank() || newLabel == null || newLabel.isBlank()) {
            return false;
        }
        if (BotHomeService.renameBase(server, world, oldLabel, newLabel)) {
            return true;
        }
        String worldKey = FortificationPersistenceService.serverWorldKey(server, world);
        if (FortificationPersistenceService.rename(server, worldKey, oldLabel, newLabel)) {
            return true;
        }
        return MappedVillageService.rename(server, world, oldLabel, newLabel);
    }

    private static boolean labelInUse(MinecraftServer server, ServerWorld world, String label, String excludeLabel) {
        if (server == null || world == null || label == null || label.isBlank()) {
            return false;
        }
        String wanted = normalizeLabel(label);
        String exclude = normalizeLabel(excludeLabel);
        for (BotHomeService.BaseEntry base : BotHomeService.listBases(server, world)) {
            if (base != null && normalizeLabel(base.label()).equals(wanted) && !wanted.equals(exclude)) {
                return true;
            }
        }
        String worldKey = FortificationPersistenceService.serverWorldKey(server, world);
        for (FortificationPersistenceService.SavedFortification fort : FortificationPersistenceService.listForWorld(server, worldKey)) {
            if (fort != null && normalizeLabel(fort.getName()).equals(wanted) && !wanted.equals(exclude)) {
                return true;
            }
        }
        return MappedVillageService.containsLabel(server, world, label) && !wanted.equals(exclude);
    }

    private static String normalizeLabel(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(java.util.Locale.ROOT);
    }

    private record OwnerSubject(UUID ownerUuid, String ownerName) {}

    private static OwnerSubject resolveOwnerSubject(MinecraftServer server, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String token = raw.trim();

        UUID parsed = tryParseUuid(token);
        if (parsed != null) {
            String display = token;
            if (server != null && server.getPlayerManager() != null) {
                ServerPlayerEntity online = server.getPlayerManager().getPlayer(parsed);
                if (online != null && online.getName() != null) {
                    display = online.getName().getString();
                }
            }
            return new OwnerSubject(parsed, display);
        }

        if (server != null && server.getPlayerManager() != null) {
            ServerPlayerEntity byName = server.getPlayerManager().getPlayer(token);
            if (byName == null) {
                for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
                    if (p != null && p.getName() != null && token.equalsIgnoreCase(p.getName().getString())) {
                        byName = p;
                        break;
                    }
                }
            }
            if (byName != null && byName.getUuid() != null) {
                String display = byName.getName() != null ? byName.getName().getString() : token;
                return new OwnerSubject(byName.getUuid(), display);
            }
        }

        if (Frens.CONFIG != null) {
            ManualConfig.BotOwnership owner = Frens.CONFIG.getOwner(token);
            if (owner != null && owner.ownerUuid() != null && !owner.ownerUuid().isBlank()) {
                UUID ownerUuid = tryParseUuid(owner.ownerUuid());
                if (ownerUuid != null) {
                    String display = owner.ownerName() != null && !owner.ownerName().isBlank()
                            ? owner.ownerName()
                            : token;
                    return new OwnerSubject(ownerUuid, display);
                }
            }
        }

        return null;
    }
}
