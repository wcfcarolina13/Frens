package net.wcfcarolina13.Entity;

import com.mojang.authlib.GameProfile;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.EntityPosition;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.entity.player.HungerManager;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.network.NetworkSide;
import net.minecraft.network.packet.c2s.common.SyncedClientOptions;
import net.minecraft.network.packet.c2s.play.ClientStatusC2SPacket;
import net.minecraft.network.packet.s2c.play.EntityPositionS2CPacket;
import net.minecraft.network.packet.s2c.play.EntitySetHeadYawS2CPacket;
import net.minecraft.registry.RegistryKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTask;
import net.minecraft.server.network.ConnectedClientData;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.storage.ReadView;
import net.minecraft.text.Text;
import net.minecraft.text.TranslatableTextContent;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;
import net.minecraft.world.TeleportTarget;
import net.minecraft.world.World;
import net.wcfcarolina13.network.FakeClientConnection;
import net.wcfcarolina13.GameAI.services.BotAutoHuntService;
import net.wcfcarolina13.GameAI.services.EndCreditsPolicy;
import net.wcfcarolina13.GameAI.services.TaskService;

import java.util.*;
import java.util.concurrent.CompletableFuture;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.wcfcarolina13.Frens;
import net.wcfcarolina13.GameAI.services.BotDeathRecordService;
import net.wcfcarolina13.GameAI.services.BotInventoryStorageService;
import net.wcfcarolina13.GameAI.services.BotPersistenceService;
import net.wcfcarolina13.GameAI.services.BotSkinService;
import net.wcfcarolina13.GameAI.souls.SoulStore;

// Same as carpet's code for spawning fake players, only difference is that it will work even if the command executor is in offline mode

public class createFakePlayer extends ServerPlayerEntity {
    public static final Logger LOGGER = LoggerFactory.getLogger("frens");
    // Whisper-surface routing lines go to the shared souls logger, never the mod logger, per the
    // souls package's logging convention (see SoulChatRouter).
    private static final Logger SOULS_LOGGER = LoggerFactory.getLogger("frens.souls");
    public boolean isAShadow;


    // constructor
    private createFakePlayer(MinecraftServer server, ServerWorld worldIn, GameProfile profile, SyncedClientOptions cli, boolean shadow) {

        super(server, worldIn, profile, cli);
        isAShadow = shadow;

    }

    /** Vanilla owns the state copy and connection handoff after constructing this replacement. */
    public createFakePlayer createRespawnReplacement(MinecraftServer server, ServerWorld world,
                                                     GameProfile profile, SyncedClientOptions options) {
        return new createFakePlayer(server, world, profile, options, isAShadow);
    }

    /**
     * The identity this bot already has in this world's saves, or null. Reads local files and the
     * local name cache only: never ask for a name here, since that asks Mojang, on this thread, and
     * answers with a real account's UUID. {@code onlineAuth}: see {@link BotIdentityRecoveryPolicy#lastLived}.
     */
    private static BotIdentityRecoveryPolicy.Candidate recoverSavedIdentity(MinecraftServer server, String username, boolean onlineAuth) {
        try {
            var cache = server.getApiServices().nameToIdCache();
            List<BotIdentityRecoveryPolicy.Candidate> snapshots = new ArrayList<>();
            for (String raw : BotInventoryStorageService.snapshotUuidsForAlias(server, username)) {
                String name = onlineAuth ? BotInventoryStorageService.aliasInSnapshot(server, username, raw) : null;
                try {
                    if (name == null) {
                        name = cache.getByUuid(UUID.fromString(raw)).map(e -> e.name()).orElse(null);
                    }
                } catch (IllegalArgumentException notAUuid) {
                    continue;
                }
                snapshots.add(new BotIdentityRecoveryPolicy.Candidate(raw, name));
            }
            if (!onlineAuth) {
                return BotIdentityRecoveryPolicy.choose(username, snapshots);
            }
            List<BotIdentityRecoveryPolicy.Candidate> memories = new ArrayList<>();
            for (UUID id : SoulStore.botIdsNewestFirst(server.getSavePath(WorldSavePath.ROOT))) {
                memories.add(new BotIdentityRecoveryPolicy.Candidate(id.toString(),
                        cache.getByUuid(id).map(e -> e.name()).orElse(null)));
            }
            BotDeathRecordService.DeathRecord death = BotDeathRecordService.getBotRecord(server, username);
            return BotIdentityRecoveryPolicy.lastLived(username, snapshots, death == null ? null : death.uuid(), memories);
        } catch (RuntimeException e) {
            LOGGER.warn("UUID recovery for {} failed: {}", username, e.toString());
            return null;
        }
    }

    /** The ID {@link #createFake} would give this bot now, or null when it would make up a new one. */
    public static UUID uuidItWouldSpawnWith(String username, MinecraftServer server) {
        boolean onlineAuth = server.isDedicated() && server.isOnlineMode();
        String configured = Frens.CONFIG.getBotProfileUuid(username);
        boolean unsaved = configured == null || configured.isBlank();
        BotIdentityRecoveryPolicy.Candidate recovered = onlineAuth || unsaved
                ? recoverSavedIdentity(server, username, onlineAuth) : null;
        try {
            return recovered != null ? UUID.fromString(recovered.uuid().trim())
                    : unsaved ? null : UUID.fromString(configured.trim());
        } catch (IllegalArgumentException notAnId) {
            return null;
        }
    }

    /**
     * Spawns a fake player. The bot is connected, and the returned future done, when this returns.
     * Nothing here asks Mojang for anything: a bot's skin comes from {@link BotSkinService}, and an
     * account's UUID would belong to a real player.
     */
    public static CompletableFuture<Void> createFake(String username, MinecraftServer server, Vec3d pos, double yaw, double pitch, RegistryKey<World> dimensionId, GameMode gamemode, boolean flying) {
        return createFake(username, server, pos, yaw, pitch, dimensionId, gamemode, flying, Runnable::run);
    }

    /** Runs admission, connection and any success commit together on the connection's server thread. */
    public static CompletableFuture<Void> createFake(String username, MinecraftServer server, Vec3d pos, double yaw, double pitch, RegistryKey<World> dimensionId, GameMode gamemode, boolean flying,
                                                      java.util.function.Consumer<Runnable> connectionAttempt) {
        Objects.requireNonNull(connectionAttempt, "connectionAttempt");
        if (net.wcfcarolina13.GameAI.services.idmove.FrenIdMoveService.mustNotSpawn(username)) {
            LOGGER.error("Not spawning {}: its ID change stopped part-way. Restart to put its files back.", username);
            return CompletableFuture.failedFuture(new IllegalStateException(username + "'s ID change stopped part-way"));
        }
        ServerWorld worldIn = server.getWorld(dimensionId);
        // These servers used to give a bot the account's UUID whatever the settings said, so there
        // the saves come first. Everywhere else the settings do.
        boolean onlineAuth = server.isDedicated() && server.isOnlineMode();
        String configuredUuid = Frens.CONFIG.getBotProfileUuid(username);
        boolean unsaved = configuredUuid == null || configuredUuid.isBlank();
        // No UUID in the settings (a new bot, or the file was reset): reuse the one its saves keep,
        // so a reset does not make it a different player.
        BotIdentityRecoveryPolicy.Candidate recovered = onlineAuth || unsaved
                ? recoverSavedIdentity(server, username, onlineAuth) : null;

        GameProfile gameProfile;
        if (recovered != null) {
            String name = BotIdentityRecoveryPolicy.profileName(username, recovered);
            gameProfile = new GameProfile(UUID.fromString(recovered.uuid()), name);
            if (unsaved) {
                LOGGER.info("Bot {} has no saved profile in the settings; reusing UUID {} (saved as {})",
                        username, recovered.uuid(), name);
            } else if (!recovered.uuid().equalsIgnoreCase(configuredUuid.trim())) {
                LOGGER.info("Bot {} keeps UUID {}, which its saves in this world are stored under; the settings hold {}",
                        username, recovered.uuid(), configuredUuid);
            }
        } else if (unsaved) {
            gameProfile = new GameProfile(UUID.randomUUID(), username);
        } else {
            try {
                gameProfile = new GameProfile(UUID.fromString(configuredUuid.trim()), username);
                System.out.println("Using existing GameProfile: " + gameProfile);
            } catch (IllegalArgumentException ex) {
                LOGGER.warn("Invalid configured UUID '{}' for alias '{}'; generating a new one.", configuredUuid, username);
                gameProfile = new GameProfile(UUID.randomUUID(), username);
                unsaved = true;
            }
        }
        if (unsaved) {
            try {
                Frens.CONFIG.setBotProfile(gameProfile.name(), gameProfile.id().toString());
                Frens.CONFIG.save();
                System.out.println("Saved data to config");
            } catch (Exception e) {
                LOGGER.error("Could not save data to config: {}", e.getMessage());
            }
        }

        GameProfile profile = gameProfile;
        connectionAttempt.accept(() -> spawnFake(server, worldIn, profile, pos, yaw, pitch, gamemode, flying, dimensionId));
        return CompletableFuture.completedFuture(null);
    }

    private static void spawnFake(MinecraftServer server, ServerWorld worldIn, GameProfile gameprofile, Vec3d pos, double yaw, double pitch, GameMode gamemode, boolean flying, RegistryKey<World> dimensionId) {
        // Apply persisted (or random) skin before connecting so the initial
        // PlayerListS2CPacket already carries the texture.
        // applySkinToProfile returns a NEW GameProfile (records are immutable).
        BotSkinService.SkinSelection selection = BotSkinService.resolveSelectionForSpawn(server, gameprofile.name());
        gameprofile = BotSkinService.applySelectionToProfile(gameprofile, selection);
        BotSkinService.persistSkinSelection(gameprofile.name(), selection);

        createFakePlayer instance = new createFakePlayer(server, worldIn, gameprofile, SyncedClientOptions.createDefault(), false);
//        instance.fixStartingPosition = () -> {
//            instance.refreshPositionAndAngles(pos.x, pos.y, pos.z, (float) yaw, (float) pitch);
//            System.out.println("Fixed " + instance.getName().getString() + "'s starting position");
//            server.getPlayerManager().broadcast(Text.literal("Fixed " + instance.getName().getString() + "'s starting position"), true);
//        };
        server.getPlayerManager().onPlayerConnect(new FakeClientConnection(NetworkSide.SERVERBOUND), instance, new ConnectedClientData(gameprofile, 0, instance.getClientOptions(), false));
        instance.teleport(worldIn, pos.x, pos.y, pos.z, Set.of(), (float) yaw, (float) pitch, true);
        instance.setHealth(20.0F);
        instance.unsetRemoved();
        instance.interactionManager.changeGameMode(gamemode);
        server.getPlayerManager().sendToDimension(new EntitySetHeadYawS2CPacket(instance, (byte) (instance.headYaw * 256 / 360)), dimensionId);
        EntityPosition change = EntityPosition.fromEntity(instance).withRotation((float) yaw, (float) pitch);
        server.getPlayerManager().sendToDimension(new EntityPositionS2CPacket(instance.getId(), change, Set.of(), instance.isOnGround()), dimensionId);
        instance.getAbilities().flying = flying;
    }


    // Code copied over from carpet.



    @Override
    public void onEquipStack(final EquipmentSlot slot, final ItemStack previous, final ItemStack stack)
    {
        if (!isUsingItem()) super.onEquipStack(slot, previous, stack);
    }

    public void kill()
    {
        kill(Text.literal("Killed"));
    }

    public void kill(Text reason)
    {
        shakeOff();

        MinecraftServer server = this.getEntityWorld().getServer();
        if (reason.getContent() instanceof TranslatableTextContent text && text.getKey().equals("multiplayer.disconnect.duplicate_login")) {
            this.networkHandler.disconnect(reason);
        } else {
            if (server != null) {
                server.send(new ServerTask(server.getTicks(), () -> this.networkHandler.disconnect(reason)));
            } else {
                this.networkHandler.disconnect(reason);
            }
        }
    }

    @Override
    public void tick()
    {
        MinecraftServer server = this.getEntityWorld().getServer();
        if (server != null && server.getTicks() % 10 == 0)
        {
            this.networkHandler.syncWithPlayerPosition();
            this.getEntityWorld().getChunkManager().updatePosition(this);
        }
        double startX = this.getX();
        double startY = this.getY();
        double startZ = this.getZ();
        try
        {
            super.tick();
            this.playerTick();
        }
        catch (NullPointerException ignored)
        {
            // happens with that paper port thingy - not sure what that would fix, but hey
            // the game is not going to crash violently.
        }
        trackFall(startX, startY, startZ);


    }

    private void shakeOff()
    {
        if (getVehicle() instanceof PlayerEntity) stopRiding();
        for (Entity passenger : getPassengersDeep())
        {
            if (passenger instanceof PlayerEntity) passenger.stopRiding();
        }
    }

    @Override
    public void onDeath(DamageSource cause)
    {
        shakeOff();
        super.onDeath(cause);
        setHealth(20);
        this.hungerManager = new HungerManager();
        kill(this.getDamageTracker().getDeathMessage());
    }

    @Override
    public String getIp()
    {
        return "127.0.0.1";
    }

    /**
     * Private-whisper surface of the soul-communication pilot: vanilla {@code /msg} (and its
     * aliases {@code /tell} / {@code /w}) delivers the whisper to this fake player through
     * {@code sendChatMessage} with {@code MSG_COMMAND_INCOMING} params. Such a whisper is handed
     * to the same exclusive {@link net.wcfcarolina13.GameAI.souls.SoulChatRouter} gate as a
     * public {@code "<botname> ..."} DM — same DIRECT conversation thread, same private reply
     * path — after the pure {@code isWhisperEligible} facts hold (real incoming whisper, live
     * non-bot player sender, non-blank content). A whisper the gate or router declines stays a
     * plain vanilla whisper with no soul side effects. This override also fires for every public
     * chat line broadcast to the bot, so the message-type check exits first on the hot path;
     * public chat routes through the chat callback in {@code Frens}, never through here.
     */
    @Override
    public void sendChatMessage(net.minecraft.network.message.SentMessage message, boolean filterMaskEnabled,
                                 net.minecraft.network.message.MessageType.Parameters params) {
        super.sendChatMessage(message, filterMaskEnabled, params);
        try {
            routeIncomingWhisperToSoul(message, params);
        } catch (Throwable t) {
            // Never let optional soul wiring break message delivery to the fake player.
            LOGGER.warn("Whisper soul routing threw; whisper stays vanilla: {}", t.toString());
        }
    }

    private void routeIncomingWhisperToSoul(net.minecraft.network.message.SentMessage message,
                                             net.minecraft.network.message.MessageType.Parameters params) {
        if (message == null || params == null
                || !params.type().matchesKey(net.minecraft.network.message.MessageType.MSG_COMMAND_INCOMING)) {
            return;
        }
        if (!(message instanceof net.minecraft.network.message.SentMessage.Chat chat)
                || chat.message().isSenderMissing()) {
            // Profileless/senderless deliveries (console, command blocks) have no player to
            // converse with; isWhisperEligible would reject them via senderKnown=false anyway.
            return;
        }
        MinecraftServer server = this.getEntityWorld().getServer();
        if (server == null) {
            return;
        }
        ServerPlayerEntity sender = server.getPlayerManager().getPlayer(chat.message().getSender());
        if (sender == null) {
            // isWhisperEligible rejects senderKnown=false; exit here so the dereferences below
            // are explicitly safe.
            return;
        }
        boolean senderIsBot = sender instanceof createFakePlayer;
        String content = chat.message().getSignedContent();
        if (!net.wcfcarolina13.GameAI.souls.SoulChatRouter.isWhisperEligible(
                true, true, senderIsBot, content)) {
            return;
        }
        // Same rule as public chat: a how-to question the Guide can answer reaches the soul only
        // when every soul gate is open, and otherwise gets the Guide answer below.
        boolean guideQuestion = !net.wcfcarolina13.GameAI.services.GuideChatAnswerService
                .matchesFor(sender, content.trim()).isEmpty();
        net.wcfcarolina13.GameAI.souls.SoulChatRouter.RouteOutcome outcome = guideQuestion
                ? net.wcfcarolina13.GameAI.souls.SoulChatRouter.tryRouteSilently(this, sender, content.trim())
                : net.wcfcarolina13.GameAI.souls.SoulChatRouter.tryRoute(this, sender, content.trim());
        SOULS_LOGGER.info("[souls] whisper bot={} player={} outcome={}",
                this.getUuid(), sender.getUuid(), outcome);
        if (guideQuestion && outcome == net.wcfcarolina13.GameAI.souls.SoulChatRouter.RouteOutcome.NOT_SOUL) {
            // No soul took the whisper: a how-to question still gets a Guide answer.
            net.wcfcarolina13.GameAI.services.GuideChatAnswerService.tryAnswer(this, sender, content.trim());
        }
    }

    @Override
    public boolean allowsServerListing() {
        return true;
    }

    /**
     * Fall damage for the bot (see {@link FakePlayerFallPolicy}): vanilla only tracks a player's
     * falls from its movement packets ({@code ServerPlayNetworkHandler.onPlayerMove}), which a bot
     * never sends, so fall distance stayed 0 and bots took no fall damage. Called once per tick
     * with where the bot stood before its movement tick, and does what the network handler does:
     * {@code handleFall} with the move and the ground flag ({@code Entity.move} keeps it current
     * for a bot), then a reset after any upward move, so a bot knocked up mid-fall lands as a
     * player would.
     */
    private void trackFall(double startX, double startY, double startZ) {
        if (this.isRemoved()) {
            return;
        }
        double dx = this.getX() - startX;
        double dy = this.getY() - startY;
        double dz = this.getZ() - startZ;
        switch (FakePlayerFallPolicy.classify(dx, dy, dz, this.hasVehicle(), this.isSpectator(), this.isAlive())) {
            case SKIP -> {
            }
            case TELEPORT -> this.onLanding();
            case MOVE -> {
                handleFall(dx, dy, dz, this.isOnGround());
                if (dy > 0.0D) {
                    this.onLanding();
                }
            }
        }
    }

    @Override
    public ServerPlayerEntity teleportTo(TeleportTarget target)
    {
        handleRealTeleportSideEffects();

        ServerPlayerEntity entity = super.teleportTo(target);
        if (notInAnyWorld) {
            requestRespawnFromLimbo();
        }

        // If above branch was taken, *this* has been removed and replaced, the new instance has been set
        // on 'our' connection (which is now theirs, but we still have a ref).
        if (networkHandler.player.isInTeleportationState()) {
            networkHandler.player.onTeleportationDone();
        }
        return networkHandler.player;
    }

    /**
     * Walking into the End exit portal before credits were seen makes vanilla EndPortalBlock call this
     * directly (not teleportTo): it removes the player, sets notInAnyWorld and sends GAME_WON, then waits
     * for the client's PERFORM_RESPAWN. The fake connection never sends one, so answer it here or the bot
     * stays in limbo. Server thread (entity tick, block collision).
     */
    @Override
    public void detachForDimensionChange() {
        super.detachForDimensionChange();
        // Vanilla just set seenCredits; keep it false so the next exit detaches again instead of
        // taking the portal teleport (read as an external teleport). copyFrom carries it over.
        this.seenCredits = EndCreditsPolicy.seenCreditsToKeep(true, this.seenCredits);
        if (notInAnyWorld) {
            requestRespawnFromLimbo();
        }
    }

    /** A save from an earlier exit can hold seenCredits=true: reset it (EndCreditsPolicy). */
    @Override
    protected void readCustomData(ReadView view) {
        super.readCustomData(view);
        this.seenCredits = EndCreditsPolicy.seenCreditsToKeep(true, this.seenCredits);
    }

    /** Stands in for the client's PERFORM_RESPAWN after the credits screen. Server thread only. */
    private void requestRespawnFromLimbo() {
        ClientStatusC2SPacket p = new ClientStatusC2SPacket(ClientStatusC2SPacket.Mode.PERFORM_RESPAWN);
        networkHandler.onClientStatus(p);
    }

    private void handleRealTeleportSideEffects() {
        // Clear shelter state on teleport — bot should be fully responsive at new location.
        net.wcfcarolina13.GameAI.services.BotFleeService.clearShelter(this.getUuid());

        TaskService.getActiveTaskInfo(this.getUuid())
                .filter(info -> info.name() != null
                        && "skill:hunt".equalsIgnoreCase(info.name())
                        && info.openEnded())
                .ifPresent(info -> {
                    TaskService.forceAbort(this.getUuid(), "§cHunt stopped due to external teleport.");
                    BotAutoHuntService.snoozeAfterExternalTeleport(this);
                });
    }


}
