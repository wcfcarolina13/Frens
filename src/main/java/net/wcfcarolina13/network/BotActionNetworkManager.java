package net.wcfcarolina13.network;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.network.codec.PacketCodec;
import net.minecraft.network.codec.PacketCodecs;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import net.wcfcarolina13.Entity.createFakePlayer;
import net.wcfcarolina13.GameAI.services.BotRegistry;
import net.wcfcarolina13.GameAI.services.CompanionCommunicationPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Server side of the Frens UI buttons for players without {@code /bot} permission (a non-op bot
 * owner on a dedicated server, a LAN guest). The client sends a typed {@link BotActionPayload};
 * the server resolves the bot itself, authorises the sender against it, builds the canonical
 * command with {@link BotActionPolicy#build} and runs it through the normal dispatcher with the
 * player's own source via {@link AuthorizedBotDispatch#run}.
 *
 * <p>Threads: the receiver hops to the server thread; every map here is server-thread only.
 */
public final class BotActionNetworkManager {

    private static final Logger LOGGER = LoggerFactory.getLogger("bot-access");

    /**
     * {@link BotActionPolicy#build} returns the command below the {@code /bot} root
     * ({@code "stop Bob"}); the dispatcher needs the root ({@code "bot stop Bob"}).
     */
    private static final String BOT_ROOT = "bot ";

    private BotActionNetworkManager() {}

    // ── Payload ─────────────────────────────────────────────────────────────

    /**
     * Client → server: one UI action. {@code action} is a {@link BotActionPolicy.Action} name;
     * {@code botAlias} is the bot's name, or "" for "my only bot"; {@code args} are the action's
     * arguments as documented on the enum constant.
     */
    public record BotActionPayload(String action, String botAlias, List<String> args) implements CustomPayload {
        public static final Id<BotActionPayload> ID = new Id<>(Identifier.of("frens", "bot_action"));
        private static final PacketCodec<PacketByteBuf, String> ACTION = new StringCodec(32);
        private static final PacketCodec<PacketByteBuf, String> ALIAS = new StringCodec(64);
        private static final PacketCodec<PacketByteBuf, List<String>> ARGS = PacketCodecs.collection(
                ArrayList::new, new StringCodec(BotActionPolicy.MAX_LABEL_LEN + 16), BotActionPolicy.MAX_ARGS);
        public static final PacketCodec<PacketByteBuf, BotActionPayload> CODEC = PacketCodec.tuple(
                ACTION, BotActionPayload::action,
                ALIAS, BotActionPayload::botAlias,
                ARGS, BotActionPayload::args,
                BotActionPayload::new);

        @Override
        public Id<? extends CustomPayload> getId() {
            return ID;
        }
    }

    // ── Registration ────────────────────────────────────────────────────────

    private static volatile boolean registered;

    /** Registers the payload and its receiver. Called once from {@code Frens.onInitialize}. */
    public static void registerOnce() {
        if (registered) {
            return;
        }
        registered = true;
        PayloadTypeRegistry.playC2S().register(BotActionPayload.ID, BotActionPayload.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(BotActionPayload.ID, (payload, context) ->
                context.server().execute(() -> handle(context.server(), context.player(), payload)));
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            UUID id = handler.player.getUuid();
            server.execute(() -> THROTTLES.remove(id));
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> THROTTLES.clear());
    }

    // ── State (server thread only) ──────────────────────────────────────────

    private static final Map<UUID, BotActionPolicy.Throttle> THROTTLES = new HashMap<>();

    // ── Receiver ────────────────────────────────────────────────────────────

    private static void handle(MinecraftServer server, ServerPlayerEntity player, BotActionPayload payload) {
        if (server == null || payload == null || !isRealPlayer(player)) {
            return;
        }
        long now = System.currentTimeMillis();
        BotActionPolicy.Throttle throttle = THROTTLES.computeIfAbsent(player.getUuid(), id -> new BotActionPolicy.Throttle());
        if (!throttle.tryAcquire(now)) {
            LOGGER.debug("[bot-access] throttled bot action from {}", player.getName().getString());
            if (throttle.shouldNotify(now)) {
                tell(player, "Slow down, that click was ignored.");
            }
            return;
        }
        Optional<BotActionPolicy.Action> parsed = BotActionPolicy.parseAction(payload.action());
        if (parsed.isEmpty()) {
            BotAccessGate.warnDenied(player, payload.botAlias(), payload.action(), "UNKNOWN_ACTION");
            return;
        }
        BotActionPolicy.Action action = parsed.get();
        List<String> args = payload.args() == null ? List.of() : payload.args();
        String alias = payload.botAlias() == null ? "" : payload.botAlias().trim();

        if (action == BotActionPolicy.Action.SPAWN) {
            handleSpawn(server, player, alias, args);
            return;
        }

        ServerPlayerEntity bot;
        if (!alias.isEmpty()) {
            if (!BotActionPolicy.isValidAlias(alias)) {
                BotAccessGate.warnDenied(player, alias, action.name(), "BAD_ALIAS");
                tell(player, "That bot name is not valid.");
                return;
            }
            bot = findRegisteredBot(server, alias);
            if (bot == null) {
                BotAccessGate.warnDenied(player, alias, action.name(), "NO_SUCH_BOT");
                tell(player, "There is no bot called " + alias + " here.");
                return;
            }
        } else {
            List<ServerPlayerEntity> owned = ownedBots(server, player);
            if (owned.size() == 1) {
                bot = owned.get(0);
            } else if (BotAccessGate.isServerAdmin(player) && action.hasUntargetedForm()) {
                // Operators and the host already have /bot. With no alias they keep today's
                // behaviour: the untargeted command acts on their remembered or active bot.
                bot = null;
            } else {
                BotAccessGate.warnDenied(player, "", action.name(),
                        owned.isEmpty() ? "NO_OWNED_BOT" : "SEVERAL_OWNED_BOTS");
                tell(player, owned.isEmpty()
                        ? "You do not have a bot to send that to."
                        : "You have more than one bot. Pick one first.");
                return;
            }
        }
        authorizeBuildRun(server, player, bot, action, args);
    }

    private static void handleSpawn(MinecraftServer server, ServerPlayerEntity player, String name, List<String> args) {
        if (!BotActionPolicy.isValidNewBotName(name)) {
            BotAccessGate.warnDenied(player, name, "SPAWN", "BAD_NAME");
            tell(player, "That bot name is not valid.");
            return;
        }
        boolean isAdmin = BotAccessGate.isServerAdmin(player);
        boolean guestBotsAllowed = net.wcfcarolina13.GameAI.services.SurvivalRecruitmentService.isLanGuestBotsAllowed(server);
        boolean questingEnabled = net.wcfcarolina13.GameAI.services.SurvivalRecruitmentService.isEnabled(server);
        boolean worldRecruited = net.wcfcarolina13.GameAI.services.SurvivalRecruitmentService.isWorldRecruited(server);
        var config = net.wcfcarolina13.Frens.CONFIG;
        var recordedOwner = config == null ? null : config.getOwner(name);
        boolean hasSaved = net.wcfcarolina13.GameAI.services.RosterMembershipService.hasSavedRecord(server, config, name);
        var decision = net.wcfcarolina13.GameAI.services.LanGuestAccessPolicy.evaluateSpawn(
                isAdmin, guestBotsAllowed, false, questingEnabled, worldRecruited,
                player.getUuid(),
                recordedOwner == null ? null : recordedOwner.ownerUuid(),
                hasSaved);
        if (!net.wcfcarolina13.GameAI.services.LanGuestAccessPolicy.spawnAllowed(decision)) {
            BotAccessGate.warnDenied(player, name, "SPAWN", decision.name());
            tell(player, net.wcfcarolina13.GameAI.services.LanGuestAccessPolicy.spawnRefusalMessage(decision));
            return;
        }
        Optional<String> command = BotActionPolicy.build(BotActionPolicy.Action.SPAWN, args, name, knownBotNamesLower(server));
        if (command.isEmpty()) {
            BotAccessGate.warnDenied(player, name, "SPAWN", "BAD_ARGS");
            tell(player, "That action had a value the server does not accept.");
            return;
        }
        // SPAWN binds the new name in its bot_name slot, so the same check applies.
        runOrTell(player, BOT_ROOT + command.get(), name, "SPAWN");
    }

    // ── Shared path (also used by dispatchFor) ──────────────────────────────

    /**
     * Server-side entry for code that already holds the bot, e.g. a hunt re-dispatch or a skill
     * resume: authorises {@code player} for {@code action} on {@code bot}, builds the canonical
     * command and runs it under the grant. Server thread only. Denials are WARN-logged and also
     * told to the player.
     *
     * @return true when the command was dispatched
     */
    public static boolean dispatchFor(ServerPlayerEntity player, ServerPlayerEntity bot,
                                      BotActionPolicy.Action action, List<String> args) {
        if (!isRealPlayer(player) || bot == null || action == null || action == BotActionPolicy.Action.SPAWN) {
            return false;
        }
        MinecraftServer server = player.getCommandSource().getServer();
        if (server == null) {
            return false;
        }
        if (!server.isOnThread()) {
            throw new IllegalStateException("BotActionNetworkManager.dispatchFor must be called on the server thread");
        }
        return authorizeBuildRun(server, player, bot, action, args == null ? List.of() : args);
    }

    /** {@code bot} null means the untargeted form, which the caller allows only for a server admin. */
    private static boolean authorizeBuildRun(MinecraftServer server, ServerPlayerEntity player, ServerPlayerEntity bot,
                                             BotActionPolicy.Action action, List<String> args) {
        String targetName = bot == null ? "" : bot.getName().getString();
        boolean adminOnly = BotActionPolicy.requiresServerAdmin(action, args);
        boolean allowed;
        if (adminOnly) {
            allowed = BotAccessGate.isServerAdmin(player);
        } else {
            allowed = bot == null
                    ? BotAccessGate.isServerAdmin(player)
                    : BotAccessGate.permits(player, bot, action.name());
        }
        if (!allowed) {
            if (adminOnly || bot == null) {
                BotAccessGate.warnDenied(player, targetName, action.name(), "NOT_SERVER_ADMIN");
            }
            tell(player, adminOnly || bot == null
                    ? "You are not allowed to do that."
                    : "You can only do that for your own bot.");
            return false;
        }
        if (SpellPermissionPolicy.isSpellAction(action)
                && !net.wcfcarolina13.GameAI.services.SurvivalRecruitmentService.isAdminPermissionAllowed(
                        player, SpellPermissionPolicy.PERMISSION_KEY)) {
            BotAccessGate.warnDenied(player, targetName, action.name(), "SPELLS_OFF");
            tell(player, SpellPermissionPolicy.REFUSAL);
            return false;
        }
        Set<String> known = knownBotNamesLower(server);
        String botName = bot == null ? null : bot.getGameProfile().name();
        Optional<String> command = BotActionPolicy.build(action, args, botName, known);
        if (command.isEmpty() || !fortifyLabelReachesSkill(action, args)) {
            BotAccessGate.warnDenied(player, targetName, action.name(), "BAD_ARGS");
            tell(player, "That action had a value the server does not accept.");
            return false;
        }
        // expand changes the hull (EDIT), resume/patch/patch_auto/moat work on the plan (WORK, wall
        // grantees allowed), status/drift report (VIEW), start/list touch no saved wall (null).
        FortifyWallEditPolicy.Use wallUse = action == BotActionPolicy.Action.FORTIFY && !args.isEmpty()
                ? FortifyWallEditPolicy.useForSub(args.get(0)) : null;
        // bot null is the untargeted form, which only a server admin reaches (checked above).
        if (wallUse != null && bot != null) {
            String label = args.size() > 1 ? args.get(1) : "";
            BaseNetworkManager.WallCheck wall = BaseNetworkManager.checkWallForBot(player, bot, label, wallUse);
            if (!wall.allowed()) {
                BotAccessGate.warnDenied(player, targetName, action.name(),
                        wallUse == FortifyWallEditPolicy.Use.VIEW ? "WALL_NOT_VISIBLE" : "WALL_NOT_EDITABLE");
                tell(player, wall.refusalMessage());
                return false;
            }
            // Blank label: name the wall that was checked, so the skill cannot pick another one
            // between this check and its own nearest-wall lookup on the worker. A stored name the
            // label rules refuse (a bot name, a number or block id as a word) keeps the blank
            // form, which the skill resolves the same way moments later.
            List<String> named = BotActionPolicy.withResolvedFortifyLabel(action, args, wall.wallName());
            if (named != args) {
                Optional<String> namedCommand = BotActionPolicy.build(action, named, botName, known);
                if (namedCommand.isPresent() && fortifyLabelReachesSkill(action, named)) {
                    command = namedCommand;
                } else {
                    LOGGER.debug("[bot-access] fortify wall '{}' kept the nearest-wall form", wall.wallName());
                }
            }
        }
        boolean ok = runOrTell(player, BOT_ROOT + command.get(), botName, action.name());
        if (ok && bot != null
                && action != BotActionPolicy.Action.SPAWN
                && action != BotActionPolicy.Action.OPEN) {
            net.wcfcarolina13.GameAI.services.FirstTimeHowToTipService.notePlayerCommand(player, bot);
        }
        return ok;
    }

    /**
     * Runs under the grant; a refusal (parse error, unread input, nested dispatch, a parse that
     * did not bind {@code botName} in its bot slot) is told to the player. {@code botName} null
     * (untargeted form) skips the bot-slot check.
     */
    private static boolean runOrTell(ServerPlayerEntity player, String command, String botName, String actionName) {
        int result = AuthorizedBotDispatch.run(player, command, botName, actionName);
        if (result > 0) {
            return true;
        }
        if (result == AuthorizedBotDispatch.REFUSED_BOT_SLOT) {
            tell(player, BotActionPolicy.botSlotRefusalMessage(botName));
            return false;
        }
        tell(player, "That button could not run. Check the server log.");
        return false;
    }

    /**
     * For a FORTIFY call with a label: no label word is a block id, which the skill parser would
     * move out of the wall name (the registry half of {@link FortifyWallEditPolicy#labelReachesSkillIntact};
     * {@link BotActionPolicy#build} already refused the other rewritten words). True otherwise.
     */
    private static boolean fortifyLabelReachesSkill(BotActionPolicy.Action action, List<String> args) {
        if (action != BotActionPolicy.Action.FORTIFY || args.size() < 2 || args.get(1).isEmpty()) {
            return true;
        }
        return FortifyWallEditPolicy.labelReachesSkillIntact(args.get(1), BotActionNetworkManager::isBlockIdToken);
    }

    /** The skill parser's block test ({@code modCommandRegistry.executeSkill}): id as given, then with {@code minecraft:}. */
    private static boolean isBlockIdToken(String token) {
        Identifier id = Identifier.tryParse(token);
        if (id != null && Registries.BLOCK.containsId(id)) {
            return true;
        }
        id = Identifier.tryParse("minecraft:" + token);
        return id != null && Registries.BLOCK.containsId(id);
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private static boolean isRealPlayer(ServerPlayerEntity player) {
        return player != null && !player.isRemoved() && !(player instanceof createFakePlayer);
    }

    /** The online registered Frens bot whose profile name equals {@code alias} (ignoring case), or null. */
    private static ServerPlayerEntity findRegisteredBot(MinecraftServer server, String alias) {
        for (ServerPlayerEntity bot : BotRegistry.getPlayers(server)) {
            if (bot instanceof createFakePlayer && !bot.isRemoved()
                    && bot.getGameProfile().name().equalsIgnoreCase(alias)) {
                return bot;
            }
        }
        return null;
    }

    /** Online registered bots whose configured owner is {@code player}. */
    private static List<ServerPlayerEntity> ownedBots(MinecraftServer server, ServerPlayerEntity player) {
        List<ServerPlayerEntity> out = new ArrayList<>();
        UUID me = player.getUuid();
        for (ServerPlayerEntity bot : BotRegistry.getPlayers(server)) {
            if (bot instanceof createFakePlayer && !bot.isRemoved()
                    && me.equals(CompanionCommunicationPolicy.resolveOwnerUuid(bot))) {
                out.add(bot);
            }
        }
        return out;
    }

    /** Same set the skill parser treats as targets: every online fake player. */
    private static Set<String> knownBotNamesLower(MinecraftServer server) {
        Set<String> names = new HashSet<>();
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            if (p instanceof createFakePlayer) {
                names.add(p.getGameProfile().name().toLowerCase(Locale.ROOT));
            }
        }
        return names;
    }

    private static void tell(ServerPlayerEntity player, String message) {
        player.sendMessage(Text.literal(message).formatted(Formatting.YELLOW), false);
    }
}
