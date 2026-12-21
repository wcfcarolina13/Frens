package net.wcfcarolina13;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.MappingResolver;
import net.minecraft.entity.Entity;
import net.minecraft.entity.damage.DamageTypes;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerConfigEntry;
import net.minecraft.command.permission.PermissionPredicate;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.wcfcarolina13.ChatUtils.BotAmbientChatter;
import net.wcfcarolina13.ChatUtils.BotMoodManager;
import net.wcfcarolina13.ChatUtils.ChatUtils;
import net.wcfcarolina13.Commands.configCommand;
import net.wcfcarolina13.Commands.modCommandRegistry;
import net.wcfcarolina13.FilingSystem.ManualConfig;
import net.wcfcarolina13.FilingSystem.PlayerPreferenceGate;
import net.wcfcarolina13.GameAI.BotEventHandler;
import net.wcfcarolina13.GameAI.services.SkillResumeService;
import net.wcfcarolina13.GameAI.services.BotPersistenceService;
import net.wcfcarolina13.GameAI.services.HuntSessionService;
import net.wcfcarolina13.GameAI.services.BotAutoReturnSunsetService;
import net.wcfcarolina13.GameAI.services.BotAmbientSocialChatService;
import net.wcfcarolina13.GameAI.services.BotCampfireAvoidanceService;
import net.wcfcarolina13.GameAI.services.BotIdleHobbiesService;
import net.wcfcarolina13.GameAI.services.BotInventoryFullDialogueService;
import net.wcfcarolina13.GameAI.services.HuntCatalog;
import net.wcfcarolina13.GameAI.services.HuntHistoryService;
import net.wcfcarolina13.GameAI.services.BotQuestService;

import net.wcfcarolina13.Entity.AutoFaceEntity;
import net.wcfcarolina13.network.OpenConfigPayload;
import net.wcfcarolina13.network.SaveConfigPayload;
import net.wcfcarolina13.network.UpdatePlayerPreservePayload;
import net.wcfcarolina13.network.RequestPlayerPreservePayload;
import net.wcfcarolina13.network.PlayerPreserveStatePayload;
import net.wcfcarolina13.network.UpdatePlayerAutoAcceptPreciousPayload;
import net.wcfcarolina13.network.RequestPlayerAutoAcceptPreciousPayload;
import net.wcfcarolina13.network.PlayerAutoAcceptPreciousStatePayload;
import net.wcfcarolina13.network.configNetworkManager;
import net.wcfcarolina13.network.ConfirmRecruitmentPayload;
import net.wcfcarolina13.network.OpenRecruitmentDialoguePayload;
import net.wcfcarolina13.network.RecruitmentPromptPayload;
import net.wcfcarolina13.network.RecruitmentStatePayload;
import net.wcfcarolina13.network.RequestRecruitmentDialoguePayload;
import net.wcfcarolina13.network.SurvivalRecruitmentNetworkManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.minecraft.screen.ScreenHandlerType;
import net.minecraft.util.Identifier;
import net.minecraft.registry.Registry;
import net.minecraft.registry.Registries;
import net.minecraft.resource.featuretoggle.FeatureFlags;
import net.wcfcarolina13.items.ModItems;
import net.wcfcarolina13.GameAI.services.LearningModeService;
import net.wcfcarolina13.GameAI.services.NavigationArtifactService;
import net.wcfcarolina13.network.LearningInputSamplePayload;
import net.wcfcarolina13.network.LearningSessionStatusPayload;

public class Frens implements ModInitializer {

    public static final Logger LOGGER = LoggerFactory.getLogger("frens");
    public static final String MOD_ID = "frens";
    private record PermissionResolution(PermissionPredicate predicate, String mode, String className, String fieldName) {}
    // Intermediary ids (verified in the 1.21.11 Yarn mappings.tiny): LeveledPermissionPredicate is
    // class_12086 (OWNERS field_63185 ... ALL field_63181); PermissionPredicate is class_12096
    // (ALL field_63208). Resolved through the MappingResolver so the lookup works in production
    // (intermediary) and in dev (named) alike, and falls back cleanly where the class is absent.
    // Keep these above OPERATOR_PERMISSION_RESOLUTION: static initializers run in source order.
    private static final String LEVELED_PERMISSION_INTERMEDIARY = "net.minecraft.class_12086";
    private static final String[][] LEVELED_PERMISSION_FIELDS = {
            {"field_63185", "OWNERS"}, {"field_63184", "ADMINS"}, {"field_63183", "GAMEMASTERS"},
            {"field_63182", "MODERATORS"}, {"field_63181", "ALL"}};
    private static final String PERMISSION_PREDICATE_INTERMEDIARY = "net.minecraft.class_12096";
    private static final String PERMISSION_PREDICATE_ALL_FIELD = "field_63208";
    private static final PermissionResolution OPERATOR_PERMISSION_RESOLUTION = resolveOperatorPermissions();
    public static final PermissionPredicate OPERATOR_PERMISSIONS = OPERATOR_PERMISSION_RESOLUTION.predicate();

    public static boolean isOperator(ServerPlayerEntity player) {
        if (player == null) {
            return false;
        }
        MinecraftServer server = player.getCommandSource().getServer();
        if (server == null) {
            server = serverInstance;
        }
        if (server == null) {
            return false;
        }
        return server.getPlayerManager().isOperator(new PlayerConfigEntry(player.getGameProfile()));
    }

    public static boolean isOperator(ServerCommandSource source) {
        if (source == null) {
            return false;
        }
        ServerPlayerEntity player = source.getPlayer();
        if (player != null) {
            return isOperator(player);
        }
        return true;
    }

    /**
     * Source form of {@link net.wcfcarolina13.network.BotAccessGate#isServerAdmin}: operator or the
     * integrated-server host. A source with no player (console, command block) passes, the same as
     * {@link #isOperator(ServerCommandSource)}. For world-level and admin command gates.
     */
    public static boolean isServerAdmin(ServerCommandSource source) {
        if (source == null) {
            return false;
        }
        ServerPlayerEntity player = source.getPlayer();
        if (player == null) {
            return true;
        }
        return net.wcfcarolina13.network.BotAccessGate.isServerAdmin(player);
    }

    private static final ConcurrentHashMap<UUID, Long> LAST_LEGACY_CHAT_DENY_WARN_MS = new ConcurrentHashMap<>();
    private static final long LEGACY_CHAT_DENY_WARN_INTERVAL_MS = 10_000L;

    /**
     * Server thread. Whether {@code sender} counts as allowed to direct {@code bot} by chat:
     * operator, integrated host, or the bot's recorded owner
     * ({@link net.wcfcarolina13.GameAI.llm.LegacyChatAccessPolicy}). Feeds the one-time "AI chat
     * is off" notice now that the legacy chat routes are retired. A denial logs a WARN at most
     * once per sender per 10 s.
     */
    public static boolean isLegacyChatAuthorized(ServerPlayerEntity sender, ServerPlayerEntity bot) {
        if (sender == null || bot == null || serverInstance == null) {
            return false;
        }
        boolean host = net.wcfcarolina13.network.BotAccessGate.isHost(serverInstance, sender);
        boolean allowed = net.wcfcarolina13.GameAI.llm.LegacyChatAccessPolicy.isAuthorized(
                host,
                isOperator(sender),
                sender.getUuid(),
                net.wcfcarolina13.GameAI.services.CompanionCommunicationPolicy.resolveOwnerUuid(bot));
        if (!allowed) {
            long now = System.currentTimeMillis();
            Long last = LAST_LEGACY_CHAT_DENY_WARN_MS.get(sender.getUuid());
            if (last == null || now - last >= LEGACY_CHAT_DENY_WARN_INTERVAL_MS) {
                LAST_LEGACY_CHAT_DENY_WARN_MS.put(sender.getUuid(), now);
                LOGGER.warn("[legacy-chat] denied {} -> {}: not the owner, an operator or the host",
                        sender.getName().getString(), bot.getName().getString());
            }
        }
        return allowed;
    }

    /**
     * The {@code requires} gate of the {@code /bot} roots. Also true for a player inside a
     * {@link net.wcfcarolina13.network.AuthorizedBotDispatch#run} for that player: the grant lasts one
     * synchronous parse-and-execute of a command built by {@code BotActionPolicy}. The other callers
     * ({@code modCommandRegistry.hasOperatorPermissions} for the recruit admin commands, and
     * {@code SurvivalRecruitmentService.canChooseWorldMode}) can see the grant only during such a
     * dispatch, and the policy can never build a recruit command, so the grant does not reach them
     * in practice. {@code BotAccessGate}/{@code BotAccessPolicy} use {@link #isOperator}, not this.
     */
    public static boolean hasBotCommandPermission(ServerCommandSource source) {
        if (source == null) {
            return false;
        }
        if (net.wcfcarolina13.network.AuthorizedBotDispatch.isGranted(source)) {
            return true;
        }
        ServerPlayerEntity player = source.getPlayer();
        if (player == null) {
            return true; // console / command block
        }
        // ops.json only. The old hasPermissionLevel(int) reflection was always false on 1.21.11, and
        // a direct getPermissions().hasPermission(...) call cannot compile here: the project's
        // compile-time shim declares PermissionPredicate as an empty class, not the real interface.
        boolean operator = isOperator(player);
        // The integrated-server host (singleplayer or LAN owner, never a LAN guest) passes even with
        // commands off: vanilla lets them enable commands any time through Open to LAN, and every
        // Frens button and key sends /bot. A dedicated server's isHost is always false.
        MinecraftServer server = source.getServer();
        boolean host = !operator && server != null
                && net.wcfcarolina13.network.BotAccessGate.isHost(server, player);
        boolean guestBotsAllowed = !operator && !host && server != null
                && net.wcfcarolina13.GameAI.services.SurvivalRecruitmentService.isLanGuestBotsAllowed(server);
        return net.wcfcarolina13.GameAI.services.LanGuestAccessPolicy.allowsBotCommandRoot(
                false, operator, host, guestBotsAllowed);
    }

    private static PermissionResolution resolveOperatorPermissions() {
        ClassLoader loader = Frens.class.getClassLoader();
        MappingResolver resolver = null;
        try {
            resolver = FabricLoader.getInstance().getMappingResolver();
        } catch (Throwable ignored) {
            // No loader (should not happen in game): named-lookup fallbacks below.
        }

        if (resolver != null) {
            PermissionResolution leveled = resolveMappedStatic(resolver, loader,
                    LEVELED_PERMISSION_INTERMEDIARY, LEVELED_PERMISSION_FIELDS, "leveled-mapped");
            if (leveled != null) {
                return leveled;
            }
            PermissionResolution all = resolveMappedStatic(resolver, loader,
                    PERMISSION_PREDICATE_INTERMEDIARY,
                    new String[][]{{PERMISSION_PREDICATE_ALL_FIELD, "ALL"}}, "permission-all-mapped-fallback");
            if (all != null) {
                return all;
            }
        }

        for (String fieldName : new String[]{"ALL", "NONE"}) {
            PermissionPredicate candidate = readStaticPermissionPredicate(PermissionPredicate.class, fieldName);
            if (candidate != null) {
                return new PermissionResolution(candidate, "permission-static-fallback", PermissionPredicate.class.getName(), fieldName);
            }
        }

        PermissionPredicate fallback = findAnyStaticPermissionPredicate(PermissionPredicate.class);
        if (fallback != null) {
            return new PermissionResolution(fallback, "permission-any-static-fallback", PermissionPredicate.class.getName(), "first-static");
        }

        fallback = constructPermissionPredicate(PermissionPredicate.class);
        if (fallback != null) {
            return new PermissionResolution(fallback, "permission-ctor-fallback", PermissionPredicate.class.getName(), "ctor");
        }

        PermissionPredicate ctorLastResort = new PermissionPredicate();
        return new PermissionResolution(ctorLastResort, "permission-ctor-last-resort", PermissionPredicate.class.getName(), "ctor-direct");
    }

    /**
     * Reads the first present static {@link PermissionPredicate} among {@code fields}
     * ({intermediary, label} pairs) of the class with intermediary name {@code intermediaryClass},
     * mapped to the runtime namespace. Null when the class or every field is absent (e.g. on a
     * Minecraft version without it) -- an expected fallback, not logged. Any other runtime failure logs at debug and also returns null.
     */
    private static PermissionResolution resolveMappedStatic(MappingResolver resolver, ClassLoader loader,
                                                            String intermediaryClass, String[][] fields,
                                                            String mode) {
        try {
            String runtimeClass = resolver.mapClassName("intermediary", intermediaryClass);
            Class<?> clazz = Class.forName(runtimeClass, false, loader);
            String descriptor = "L" + intermediaryClass.replace('.', '/') + ";";
            for (String[] field : fields) {
                String runtimeField = resolver.mapFieldName("intermediary", intermediaryClass, field[0], descriptor);
                PermissionPredicate candidate = readStaticPermissionPredicate(clazz, runtimeField);
                if (candidate != null) {
                    return new PermissionResolution(candidate, mode, runtimeClass, field[1] + "/" + runtimeField);
                }
            }
        } catch (ClassNotFoundException | LinkageError expected) {
            // Class absent on this Minecraft version: caller falls back.
        } catch (RuntimeException e) {
            LOGGER.debug("[PermCheck] mapped lookup of {} failed: {}", intermediaryClass, e.toString());
        }
        return null;
    }

    private static PermissionPredicate readStaticPermissionPredicate(Class<?> clazz, String fieldName) {
        try {
            Field field = clazz.getDeclaredField(fieldName);
            if (!Modifier.isStatic(field.getModifiers())) {
                return null;
            }
            field.setAccessible(true);
            Object value = field.get(null);
            if (value instanceof PermissionPredicate predicate) {
                return predicate;
            }
        } catch (Throwable ignored) {
        }
        try {
            Field field = clazz.getField(fieldName);
            Object value = field.get(null);
            if (value instanceof PermissionPredicate predicate) {
                return predicate;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static PermissionPredicate findAnyStaticPermissionPredicate(Class<?> clazz) {
        for (Field field : clazz.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            if (!PermissionPredicate.class.isAssignableFrom(field.getType())) {
                continue;
            }
            try {
                field.setAccessible(true);
                Object value = field.get(null);
                if (value instanceof PermissionPredicate predicate) {
                    return predicate;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static PermissionPredicate constructPermissionPredicate(Class<?> clazz) {
        try {
            var ctor = clazz.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object value = ctor.newInstance();
            if (value instanceof PermissionPredicate predicate) {
                return predicate;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static ScreenHandlerType<net.wcfcarolina13.ui.BotPlayerInventoryScreenHandler> BOT_PLAYER_INV_HANDLER;
    public static ScreenHandlerType<net.wcfcarolina13.ui.BotEnchantmentScreenHandler> BOT_ENCHANT_HANDLER;
    public static ScreenHandlerType<net.wcfcarolina13.ui.BotAnvilScreenHandler> BOT_ANVIL_HANDLER;
    public static final ManualConfig CONFIG = ManualConfig.load();
    public static MinecraftServer serverInstance = null; // default for now
    private static final java.util.concurrent.ConcurrentHashMap<java.util.UUID, Long> LAST_OPEN_MS = new java.util.concurrent.ConcurrentHashMap<>();
    /** Per-player preference packets: unchanged/flood admission + coalesced config saves. */
    private static final PlayerPreferenceGate PREFERENCE_GATE = new PlayerPreferenceGate();

    // Track bots that need spawn escape checks
    private static final ConcurrentHashMap<UUID, SpawnEscapeCheck> SPAWN_ESCAPE_CHECKS = new ConcurrentHashMap<>();
    
    // Track last IN_WALL damage warning to prevent log flooding
    private static final ConcurrentHashMap<UUID, Long> LAST_IN_WALL_WARNING_TICK = new ConcurrentHashMap<>();
    private static final long IN_WALL_WARNING_COOLDOWN_TICKS = 60L; // 3 seconds between warnings
    
    private static class SpawnEscapeCheck {
        int ticksWaited = 0;
        int attemptsRemaining = 5;
    }

    @Override
    public void onInitialize() {
        // Migrate any data left behind under the old "ai-player" mod-ID directories.
        net.wcfcarolina13.GameAI.services.LegacyDataMigrationService.migrateConfigDir();

        LOGGER.info("[PermCheck] operator-permission mode={} class={} field={}",
                OPERATOR_PERMISSION_RESOLUTION.mode(),
                OPERATOR_PERMISSION_RESOLUTION.className(),
                OPERATOR_PERMISSION_RESOLUTION.fieldName());

        // ScreenHandler registration for bot/player UI
        BOT_PLAYER_INV_HANDLER = Registry.register(
                Registries.SCREEN_HANDLER,
                Identifier.of(MOD_ID, "bot_player_inventory"),
                new ScreenHandlerType<>(net.wcfcarolina13.ui.BotPlayerInventoryScreenHandler::clientFactory, FeatureFlags.VANILLA_FEATURES)
        );
        BOT_ENCHANT_HANDLER = Registry.register(
                Registries.SCREEN_HANDLER,
                Identifier.of(MOD_ID, "bot_enchanting"),
                new ScreenHandlerType<>(net.wcfcarolina13.ui.BotEnchantmentScreenHandler::clientFactory, FeatureFlags.VANILLA_FEATURES)
        );
        BOT_ANVIL_HANDLER = Registry.register(
                Registries.SCREEN_HANDLER,
                Identifier.of(MOD_ID, "bot_anvil"),
                new ScreenHandlerType<>(net.wcfcarolina13.ui.BotAnvilScreenHandler::clientFactory, FeatureFlags.VANILLA_FEATURES)
        );

        // Register bot dialogue sound events
        net.wcfcarolina13.ChatUtils.BotDialogueSounds.registerAll();

        // Register mod items
        ModItems.registerAll();

        UseEntityCallback.EVENT.register(TickGuard.useEntity("use-entity", (player, world, hand, entity, hit) -> {
            if (world.isClient()) return net.minecraft.util.ActionResult.PASS;
            // Only react once (MAIN_HAND). OFF_HAND callback will return PASS to avoid double-fire.
            if (hand != net.minecraft.util.Hand.MAIN_HAND) return net.minecraft.util.ActionResult.PASS;
            // One right-click fires this callback twice on the server (INTERACT_AT with a hit result,
            // then INTERACT without); act on the INTERACT call only, or food is given twice (#120).
            if (net.wcfcarolina13.GameAI.services.UseEntityPacketPolicy.isInteractAtCopy(hit != null)) {
                return net.minecraft.util.ActionResult.PASS;
            }

            // Survival recruitment: interacting with a villager counts as a trigger.
            if (player instanceof net.minecraft.server.network.ServerPlayerEntity serverPlayer
                    && entity instanceof net.minecraft.entity.passive.VillagerEntity) {
                net.wcfcarolina13.GameAI.services.SurvivalRecruitmentService.notePlayerInteraction(serverPlayer, "villager");
                net.wcfcarolina13.GameAI.services.VillageProximityReactionService.onPlayerInteractedVillager(
                        serverPlayer,
                        (net.minecraft.entity.passive.VillagerEntity) entity
                );
                return net.minecraft.util.ActionResult.PASS;
            }

            if (!(entity instanceof net.minecraft.server.network.ServerPlayerEntity bot)) return net.minecraft.util.ActionResult.PASS;

            // Only handle interactions for registered bot players.
            if (!BotEventHandler.isRegisteredBot(bot)) return net.minecraft.util.ActionResult.PASS;

            // Sneak-right-click: "touch" flavor line (opt-in via /bot idle_hobbies on).
            if (player instanceof net.minecraft.server.network.ServerPlayerEntity serverPlayer && serverPlayer.isSneaking()) {
                boolean spoke = net.wcfcarolina13.GameAI.services.BotTouchChatService.trySendTouchLine(serverPlayer, bot);
                return spoke ? net.minecraft.util.ActionResult.SUCCESS : net.minecraft.util.ActionResult.PASS;
            }

            // Normal right-click: try food-giving first, then allow shared inventory.
            if (player instanceof net.minecraft.server.network.ServerPlayerEntity serverPlayer) {
                // If player is holding food, try the food-giving mechanic.
                if (net.wcfcarolina13.GameAI.services.BotFoodGivingService.tryGiveFood(serverPlayer, bot)) {
                    return net.minecraft.util.ActionResult.SUCCESS;
                }
                // Otherwise emit a touch line (cooldown-gated).
                net.wcfcarolina13.GameAI.services.BotTouchChatService.trySendTouchLine(serverPlayer, bot);
            }

            // Allow the shared inventory view when not holding food.

            // Simple debounce per bot to prevent rapid re-open/close edge cases
            long now = System.currentTimeMillis();
            java.util.UUID key = bot.getUuid();
            Long last = LAST_OPEN_MS.getOrDefault(key, 0L);
            if (now - last < 200) return net.minecraft.util.ActionResult.PASS;
            LAST_OPEN_MS.put(key, now);

            if (!net.wcfcarolina13.GameAI.services.BotAccessPolicy.allowed(
                    net.wcfcarolina13.network.BotAccessGate.decide(
                            (net.minecraft.server.network.ServerPlayerEntity) player, bot))) {
                return net.minecraft.util.ActionResult.PASS;
            }

            boolean ok = net.wcfcarolina13.ui.BotInventoryAccess.openBotInventory(
                    (net.minecraft.server.network.ServerPlayerEntity) player, bot
            );
            return ok ? net.minecraft.util.ActionResult.SUCCESS : net.minecraft.util.ActionResult.PASS;
        }));

        // Nether ritual resurrection: sneak-right-click a Respawn Anchor with a Ghast Tear.
        UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
            if (world == null || world.isClient()) return net.minecraft.util.ActionResult.PASS;
            if (!(player instanceof net.minecraft.server.network.ServerPlayerEntity serverPlayer)) return net.minecraft.util.ActionResult.PASS;
            if (!(world instanceof net.minecraft.server.world.ServerWorld serverWorld)) return net.minecraft.util.ActionResult.PASS;

            // Learning mode: record player block interactions (best-effort, non-consuming).
            LearningModeService.onUseBlock(serverPlayer, serverWorld, hand, hitResult);

            // Survival recruitment: interacting with a bell or a bed counts as a trigger.
            // Don't consume the action; just record it.
            if (hand == net.minecraft.util.Hand.MAIN_HAND) {
                try {
                    var pos = hitResult.getBlockPos();
                    var state = serverWorld.getBlockState(pos);
                    if (state != null) {
                        if (state.isOf(net.minecraft.block.Blocks.BELL)) {
                            net.wcfcarolina13.GameAI.services.SurvivalRecruitmentService.notePlayerInteraction(serverPlayer, "bell");
                        } else if (state.isIn(net.minecraft.registry.tag.BlockTags.BEDS)) {
                            net.wcfcarolina13.GameAI.services.SurvivalRecruitmentService.notePlayerInteraction(serverPlayer, "bed");
                        }

                        // Wizard's Tome ritual: sneak-right-click Enchanting Table in The End with Eye of Ender.
                        if (state.isOf(net.minecraft.block.Blocks.ENCHANTING_TABLE)) {
                            net.minecraft.util.ActionResult tome = net.wcfcarolina13.GameAI.services.WizardTomeCraftingService
                                    .tryHandleUseBlock(serverPlayer, serverWorld, hand, pos);
                            if (tome != net.minecraft.util.ActionResult.PASS) {
                                return tome;
                            }
                        }
                    }
                } catch (Throwable ignored) {
                    // Best effort only.
                }
            }
            // Lock mode: right-click to toggle lock on doors/gates/trapdoors (admin only, main hand only)
            if (hand == net.minecraft.util.Hand.MAIN_HAND
                    && net.wcfcarolina13.network.BotAccessGate.isServerAdmin(serverPlayer)
                    && net.wcfcarolina13.GameAI.services.LockableBlockService.isLockModeActive(serverPlayer.getUuid())) {
                var lockPos = hitResult.getBlockPos();
                var lockState = serverWorld.getBlockState(lockPos);
                if (net.wcfcarolina13.GameAI.services.LockableBlockService.isLockableBlock(lockState)) {
                    net.wcfcarolina13.GameAI.services.LockableBlockService.toggleLock(serverWorld, lockPos, serverPlayer);
                    return net.minecraft.util.ActionResult.SUCCESS;
                }
            }

            // Zone wand: right-click to set corners (admin only, main hand only)
            if (hand == net.minecraft.util.Hand.MAIN_HAND
                    && net.wcfcarolina13.network.ZoneNetworkManager.isZoneWand(serverPlayer.getStackInHand(hand))
                    && net.wcfcarolina13.network.BotAccessGate.isServerAdmin(serverPlayer)) {
                net.wcfcarolina13.network.ZoneNetworkManager.handleWandUse(serverPlayer, hitResult.getBlockPos());
                return net.minecraft.util.ActionResult.SUCCESS;
            }

            return net.wcfcarolina13.GameAI.services.CompanionResurrectionService
                    .tryHandleUseBlock(serverPlayer, serverWorld, hand, hitResult.getBlockPos());
        });

        UseItemCallback.EVENT.register((player, world, hand) -> {
            if (world == null || world.isClient()) return net.minecraft.util.ActionResult.PASS;
            if (player instanceof net.minecraft.server.network.ServerPlayerEntity serverPlayer
                    && world instanceof net.minecraft.server.world.ServerWorld serverWorld) {
                LearningModeService.onUseItem(serverPlayer, serverWorld, hand);
            }
            return net.minecraft.util.ActionResult.PASS;
        });

        AttackBlockCallback.EVENT.register((player, world, hand, pos, direction) -> {
            if (world == null || world.isClient()) return net.minecraft.util.ActionResult.PASS;
            if (player instanceof net.minecraft.server.network.ServerPlayerEntity serverPlayer
                    && world instanceof net.minecraft.server.world.ServerWorld serverWorld) {
                LearningModeService.onAttackBlock(serverPlayer, serverWorld, hand, pos, direction);
            }
            return net.minecraft.util.ActionResult.PASS;
        });

        PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, blockEntity) -> {
            if (world == null || world.isClient()) return;
            if (player instanceof net.minecraft.server.network.ServerPlayerEntity serverPlayer
                    && world instanceof net.minecraft.server.world.ServerWorld serverWorld) {
                LearningModeService.onBlockBreakAfter(serverPlayer, serverWorld, pos, state);
                net.wcfcarolina13.GameAI.services.CommanderActivityService.markBlockBreak(serverPlayer);
                net.wcfcarolina13.GameAI.souls.SoulRuntime.notePlayerBlockBreak(serverPlayer, state);
                net.wcfcarolina13.GameAI.services.CompanionContextReactionService.onBotBlockBreak(serverPlayer, serverWorld, pos, state);
            }
        });

        net.fabricmc.fabric.api.event.player.AttackEntityCallback.EVENT.register(TickGuard.attackEntity("attack-entity",
                (player, world, hand, entity, hitResult) -> {
            if (world != null && !world.isClient()
                    && player instanceof net.minecraft.server.network.ServerPlayerEntity serverPlayer) {
                net.wcfcarolina13.GameAI.souls.SoulRuntime.notePlayerAttack(serverPlayer, entity);
            }
            return net.minecraft.util.ActionResult.PASS;
        }));

        LOGGER.info("Hello Fabric world!");

        LOGGER.debug("Running on environment type: {}", FabricLoader.getInstance().getEnvironmentType());

        // registering the packets on the global entrypoint to recognise them
        PayloadTypeRegistry.playC2S().registerLarge(SaveConfigPayload.ID, SaveConfigPayload.CODEC, net.wcfcarolina13.network.ConfigPayloadSizePolicy.MAX_SAVE_PAYLOAD_BYTES);
        PayloadTypeRegistry.playS2C().register(OpenConfigPayload.ID, OpenConfigPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.ConfigSyncPayload.ID, net.wcfcarolina13.network.ConfigSyncPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.VoiceMuteMaskPayload.ID, net.wcfcarolina13.network.VoiceMuteMaskPayload.CODEC);

        // Bases manager UI payloads
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.RequestBasesPayload.ID, net.wcfcarolina13.network.RequestBasesPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.BasesListPayload.ID, net.wcfcarolina13.network.BasesListPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.SoulVoicePayload.ID, net.wcfcarolina13.network.SoulVoicePayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.BaseSetPayload.ID, net.wcfcarolina13.network.BaseSetPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.BaseRemovePayload.ID, net.wcfcarolina13.network.BaseRemovePayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.BaseRenamePayload.ID, net.wcfcarolina13.network.BaseRenamePayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.BaseSetRadiusPayload.ID, net.wcfcarolina13.network.BaseSetRadiusPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.AdminMaxBaseRadiusPayload.ID, net.wcfcarolina13.network.AdminMaxBaseRadiusPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.AdminMaxBaseRadiusStatePayload.ID, net.wcfcarolina13.network.AdminMaxBaseRadiusStatePayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.AdminSpawnWoodcutPayload.ID, net.wcfcarolina13.network.AdminSpawnWoodcutPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.AdminSpawnWoodcutStatePayload.ID, net.wcfcarolina13.network.AdminSpawnWoodcutStatePayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.AdminLanGuestBotsPayload.ID, net.wcfcarolina13.network.AdminLanGuestBotsPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.AdminLanGuestBotsStatePayload.ID, net.wcfcarolina13.network.AdminLanGuestBotsStatePayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.BaseSetOwnerPayload.ID, net.wcfcarolina13.network.BaseSetOwnerPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.BaseSetHomePayload.ID, net.wcfcarolina13.network.BaseSetHomePayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.BaseGoToPayload.ID, net.wcfcarolina13.network.BaseGoToPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.BaseMapVillagePayload.ID, net.wcfcarolina13.network.BaseMapVillagePayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.BaseClaimWallPayload.ID, net.wcfcarolina13.network.BaseClaimWallPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.BaseUnclaimWallPayload.ID, net.wcfcarolina13.network.BaseUnclaimWallPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.BaseGrantWallAccessPayload.ID, net.wcfcarolina13.network.BaseGrantWallAccessPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.BaseRevokeWallAccessPayload.ID, net.wcfcarolina13.network.BaseRevokeWallAccessPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.RequestCraftingHistoryPayload.ID, net.wcfcarolina13.network.RequestCraftingHistoryPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.CraftingHistoryPayload.ID, net.wcfcarolina13.network.CraftingHistoryPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.RequestCookablesPayload.ID, net.wcfcarolina13.network.RequestCookablesPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.CookablesPayload.ID, net.wcfcarolina13.network.CookablesPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.ResumeDecisionPayload.ID, net.wcfcarolina13.network.ResumeDecisionPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.RequestHuntablesPayload.ID, net.wcfcarolina13.network.RequestHuntablesPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.HuntablesPayload.ID, net.wcfcarolina13.network.HuntablesPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.HuntDiscoveryPayload.ID, net.wcfcarolina13.network.HuntDiscoveryPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.SaveHuntConfigPayload.ID, net.wcfcarolina13.network.SaveHuntConfigPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.HuntConfigPayload.ID, net.wcfcarolina13.network.HuntConfigPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.HuntTargetPayload.ID, net.wcfcarolina13.network.HuntTargetPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.HuntTargetModePayload.ID, net.wcfcarolina13.network.HuntTargetModePayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.RequestMobAttackFilterPayload.ID, net.wcfcarolina13.network.RequestMobAttackFilterPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.MobAttackFilterPayload.ID, net.wcfcarolina13.network.MobAttackFilterPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.SaveMobAttackFilterPayload.ID, net.wcfcarolina13.network.SaveMobAttackFilterPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.RequestChestRegistryPayload.ID, net.wcfcarolina13.network.RequestChestRegistryPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.ChestRegistryPayload.ID, net.wcfcarolina13.network.ChestRegistryPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.ChestCollectPayload.ID, net.wcfcarolina13.network.ChestCollectPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.ChestDismissPayload.ID, net.wcfcarolina13.network.ChestDismissPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.StoreTargetPayload.ID, net.wcfcarolina13.network.StoreTargetPayload.CODEC);

        // Survival recruitment (find village -> recruit bot) payloads.
        net.wcfcarolina13.network.GroupChatHint.register();
        net.wcfcarolina13.network.ListeningKeyNetworkManager.registerOnce();
        net.wcfcarolina13.GameAI.services.FirstTimeHowToTipService.registerOnce();
        PayloadTypeRegistry.playS2C().register(RecruitmentPromptPayload.ID, RecruitmentPromptPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(OpenRecruitmentDialoguePayload.ID, OpenRecruitmentDialoguePayload.CODEC);
        PayloadTypeRegistry.playS2C().register(RecruitmentStatePayload.ID, RecruitmentStatePayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.OpenRosterPayload.ID, net.wcfcarolina13.network.OpenRosterPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.RosterRequestPayload.ID, net.wcfcarolina13.network.RosterRequestPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.RosterListPayload.ID, net.wcfcarolina13.network.RosterListPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(RequestRecruitmentDialoguePayload.ID, RequestRecruitmentDialoguePayload.CODEC);
        PayloadTypeRegistry.playC2S().register(ConfirmRecruitmentPayload.ID, ConfirmRecruitmentPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.RequestRecruitmentReplayPayload.ID, net.wcfcarolina13.network.RequestRecruitmentReplayPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.ModeSelectionChoicePayload.ID, net.wcfcarolina13.network.ModeSelectionChoicePayload.CODEC);

        // Companion questline (server-authoritative dialogue checks)
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.CompanionQuestTopicPayload.ID, net.wcfcarolina13.network.CompanionQuestTopicPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.CompanionQuestResponsePayload.ID, net.wcfcarolina13.network.CompanionQuestResponsePayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.CompanionQuestStateRequestPayload.ID, net.wcfcarolina13.network.CompanionQuestStateRequestPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.CompanionQuestStatePayload.ID, net.wcfcarolina13.network.CompanionQuestStatePayload.CODEC);

        // Operator-only admin actions for survival recruitment mode.
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.RecruitmentAdminActionPayload.ID, net.wcfcarolina13.network.RecruitmentAdminActionPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.RecruitmentAdminStatusPayload.ID, net.wcfcarolina13.network.RecruitmentAdminStatusPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.RecruitmentAdminPermissionsPayload.ID, net.wcfcarolina13.network.RecruitmentAdminPermissionsPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.BotTaskPeekRequestPayload.ID, net.wcfcarolina13.network.BotTaskPeekRequestPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.BotTaskPeekStatusPayload.ID, net.wcfcarolina13.network.BotTaskPeekStatusPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(LearningInputSamplePayload.ID, LearningInputSamplePayload.CODEC);
        PayloadTypeRegistry.playS2C().register(LearningSessionStatusPayload.ID, LearningSessionStatusPayload.CODEC);

        // Bot skin change
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.BotSkinPayload.ID, net.wcfcarolina13.network.BotSkinPayload.CODEC);

        // Navigation spell payloads
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.NavigationRequestPayload.ID, net.wcfcarolina13.network.NavigationRequestPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.NavigationResponsePayload.ID, net.wcfcarolina13.network.NavigationResponsePayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.SpellGuidancePayload.ID, net.wcfcarolina13.network.SpellGuidancePayload.CODEC);

        // Guide -> remote bot inventory open
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.GuideOpenInventoryPayload.ID, net.wcfcarolina13.network.GuideOpenInventoryPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.GuideInventoryAccessPayload.ID, net.wcfcarolina13.network.GuideInventoryAccessPayload.CODEC);
        // Fren chat answer -> open the Guide on one card (/frens guide <topic>)
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.GuideOpenTopicPayload.ID, net.wcfcarolina13.network.GuideOpenTopicPayload.CODEC);

        // Bot enchanting screen
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.BotEnchantOpenPayload.ID, net.wcfcarolina13.network.BotEnchantOpenPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.BotAnvilOpenPayload.ID, net.wcfcarolina13.network.BotAnvilOpenPayload.CODEC);

        // Protected zone management
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.ZoneWandRequestPayload.ID, net.wcfcarolina13.network.ZoneWandRequestPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.ZoneCornerSetPayload.ID, net.wcfcarolina13.network.ZoneCornerSetPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.ZoneConfirmPayload.ID, net.wcfcarolina13.network.ZoneConfirmPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.ZoneToggleViewPayload.ID, net.wcfcarolina13.network.ZoneToggleViewPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.ZoneEditPayload.ID, net.wcfcarolina13.network.ZoneEditPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.ZoneDeletePayload.ID, net.wcfcarolina13.network.ZoneDeletePayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.ZoneListPayload.ID, net.wcfcarolina13.network.ZoneListPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.RequestZoneListPayload.ID, net.wcfcarolina13.network.RequestZoneListPayload.CODEC);

        // Lockable blocks
        PayloadTypeRegistry.playC2S().register(net.wcfcarolina13.network.LockModeTogglePayload.ID, net.wcfcarolina13.network.LockModeTogglePayload.CODEC);
        PayloadTypeRegistry.playS2C().register(net.wcfcarolina13.network.LockModeStatePayload.ID, net.wcfcarolina13.network.LockModeStatePayload.CODEC);

        // Player durability preservation preference
        PayloadTypeRegistry.playC2S().register(UpdatePlayerPreservePayload.ID, UpdatePlayerPreservePayload.CODEC);
        PayloadTypeRegistry.playC2S().register(RequestPlayerPreservePayload.ID, RequestPlayerPreservePayload.CODEC);
        PayloadTypeRegistry.playS2C().register(PlayerPreserveStatePayload.ID, PlayerPreserveStatePayload.CODEC);
        PayloadTypeRegistry.playC2S().register(UpdatePlayerAutoAcceptPreciousPayload.ID, UpdatePlayerAutoAcceptPreciousPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(RequestPlayerAutoAcceptPreciousPayload.ID, RequestPlayerAutoAcceptPreciousPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(PlayerAutoAcceptPreciousStatePayload.ID, PlayerAutoAcceptPreciousStatePayload.CODEC);

        // Rescue teleport (player-pressed keybind to un-stick a nearby following bot)
        PayloadTypeRegistry.playC2S().register(
                net.wcfcarolina13.network.RescueTeleportRequestPayload.ID,
                net.wcfcarolina13.network.RescueTeleportRequestPayload.CODEC);

        net.wcfcarolina13.network.BaseNetworkManager.registerReceiversOnce();
        net.wcfcarolina13.network.CraftingHistoryNetworkManager.registerReceiversOnce();
        net.wcfcarolina13.network.CookablesNetworkManager.registerReceiversOnce();
        net.wcfcarolina13.network.HuntablesNetworkManager.registerReceiversOnce();
        net.wcfcarolina13.network.MobAttackFilterNetworkManager.registerReceiversOnce();
        net.wcfcarolina13.network.ChestRegistryNetworkManager.registerReceiversOnce();
        SurvivalRecruitmentNetworkManager.registerReceiversOnce();
        net.wcfcarolina13.network.CompanionQuestNetworkManager.registerReceiversOnce();
        net.wcfcarolina13.network.RosterNetworkManager.registerReceiversOnce();
        net.wcfcarolina13.network.RecruitmentAdminNetworkManager.registerReceiversOnce();
        net.wcfcarolina13.network.BotTaskPeekNetworkManager.registerReceiversOnce();
        net.wcfcarolina13.network.BotSkinNetworkManager.registerReceiversOnce();
        LearningModeService.registerReceiversOnce();
        net.wcfcarolina13.network.SpellNavigationNetworkManager.registerReceiversOnce();
        net.wcfcarolina13.network.GuideInventoryNetworkManager.registerReceiversOnce();
        net.wcfcarolina13.network.BotEnchantNetworkManager.registerReceiversOnce();
        net.wcfcarolina13.network.BotAnvilNetworkManager.registerReceiversOnce();
        net.wcfcarolina13.network.ZoneNetworkManager.registerReceiversOnce();
        net.wcfcarolina13.network.RescueTeleportNetworkManager.registerReceiversOnce();
        // "Set up AI companions" checklist: status request/response + setup actions (payload
        // types and server receivers; the client receiver is registered at client init by FrensClient).
        net.wcfcarolina13.network.AiSetupNetworkManager.registerOnce();
        net.wcfcarolina13.network.BotActionNetworkManager.registerOnce();

        // Lock mode C2S receiver
        net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.registerGlobalReceiver(
                net.wcfcarolina13.network.LockModeTogglePayload.ID, (payload, context) ->
                        context.server().execute(() -> {
                            ServerPlayerEntity player = context.player();
                            if (player == null) return;
                            if (!net.wcfcarolina13.network.BotAccessGate.isServerAdmin(player)) {
                                net.wcfcarolina13.ChatUtils.ChatUtils.sendSystemMessage(player.getCommandSource(),
                                        "Lock mode is for operators and the world host.");
                                net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.send(player,
                                        new net.wcfcarolina13.network.LockModeStatePayload(false));
                                return;
                            }
                            boolean active = payload.active();
                            net.wcfcarolina13.GameAI.services.LockableBlockService.setLockMode(player.getUuid(), active);
                            net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.send(player,
                                    new net.wcfcarolina13.network.LockModeStatePayload(active));
                        }));

        // Config sync C2S receivers (registered once per JVM — global receivers persist
        // across world reloads, so this must not live in SERVER_STARTING).
        configNetworkManager.registerServerReceivers();

        // Player preserve expensive gear C2S receivers
        net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.registerGlobalReceiver(UpdatePlayerPreservePayload.ID, (payload, context) -> {
            ServerPlayerEntity sender = context.player();
            if (sender == null) {
                return;
            }
            java.util.UUID senderUuid = sender.getUuid();
            if (senderUuid == null) {
                return;
            }
            if (Frens.CONFIG == null) {
                return;
            }
            boolean current = Frens.CONFIG.getPreserveExpensiveGear(senderUuid);
            PlayerPreferenceGate.Admission admission = PREFERENCE_GATE.admit(
                    senderUuid, "preserveExpensiveGear", current, payload.enabled(), System.currentTimeMillis());
            if (admission.decision() == PlayerPreferenceGate.Decision.RATE_LIMITED) {
                // Too soon after the last accepted change: resync the client's optimistic
                // toggle — at most once per player+preference per 500 ms.
                if (PREFERENCE_GATE.resyncDue(senderUuid, "preserveExpensiveGear", System.currentTimeMillis())) {
                    net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.send(sender, new PlayerPreserveStatePayload(current));
                }
                return;
            }
            if (!admission.accepted()) {
                return;
            }
            // Saved by the coalesced flush on the server tick (and at SERVER_STOPPING).
            Frens.CONFIG.setPreserveExpensiveGear(senderUuid, payload.enabled());
            // Only a real OFF → ON flip clears stale cooldowns for the player's bots, so the
            // next selection call gets a fresh fallback attempt.
            if (admission.risingEdge()) {
                net.wcfcarolina13.GameAI.services.DurabilityFallbackService.clearCooldownsForOwner(senderUuid);
            }
        });

        net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.registerGlobalReceiver(RequestPlayerPreservePayload.ID, (payload, context) -> {
            ServerPlayerEntity sender = context.player();
            if (sender == null) {
                return;
            }
            java.util.UUID senderUuid = sender.getUuid();
            if (senderUuid == null) {
                return;
            }
            context.server().execute(() -> {
                boolean current = Frens.CONFIG != null
                        && Frens.CONFIG.getPreserveExpensiveGear(senderUuid);
                net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.send(sender, new PlayerPreserveStatePayload(current));
            });
        });

        // Player auto-accept precious foods C2S receivers
        net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.registerGlobalReceiver(UpdatePlayerAutoAcceptPreciousPayload.ID, (payload, context) -> {
            ServerPlayerEntity sender = context.player();
            if (sender == null) return;
            java.util.UUID senderUuid = sender.getUuid();
            if (senderUuid == null) return;
            if (Frens.CONFIG == null) {
                return;
            }
            boolean current = Frens.CONFIG.getAutoAcceptPreciousFoods(senderUuid);
            PlayerPreferenceGate.Admission admission = PREFERENCE_GATE.admit(
                    senderUuid, "autoAcceptPreciousFoods", current, payload.enabled(), System.currentTimeMillis());
            if (admission.decision() == PlayerPreferenceGate.Decision.RATE_LIMITED) {
                if (PREFERENCE_GATE.resyncDue(senderUuid, "autoAcceptPreciousFoods", System.currentTimeMillis())) {
                    net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.send(sender, new PlayerAutoAcceptPreciousStatePayload(current));
                }
                return;
            }
            if (admission.accepted()) {
                // Saved by the coalesced flush on the server tick (and at SERVER_STOPPING).
                Frens.CONFIG.setAutoAcceptPreciousFoods(senderUuid, payload.enabled());
            }
        });

        net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.registerGlobalReceiver(RequestPlayerAutoAcceptPreciousPayload.ID, (payload, context) -> {
            ServerPlayerEntity sender = context.player();
            if (sender == null) return;
            java.util.UUID senderUuid = sender.getUuid();
            if (senderUuid == null) return;
            context.server().execute(() -> {
                boolean current = Frens.CONFIG != null
                        && Frens.CONFIG.getAutoAcceptPreciousFoods(senderUuid);
                net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.send(sender, new PlayerAutoAcceptPreciousStatePayload(current));
            });
        });

        modCommandRegistry.register();
        configCommand.register();
        net.wcfcarolina13.GameAI.services.supply.SupplyRequestService.register();
        net.wcfcarolina13.Commands.SupplyCommands.register();
        net.wcfcarolina13.Commands.AllyCommands.register();
        net.wcfcarolina13.Commands.GuideCommands.register();
        // Knowledge graph: project recipes/tags once the data is loaded, and again after /reload
        // swaps datapacks. Build failure installs an empty graph (souls degrade gracefully).
        // Before the world, its players or any Frens store is loaded.
        ServerLifecycleEvents.SERVER_STARTING.register(
                net.wcfcarolina13.GameAI.services.idmove.FrenIdMoveService::runQueued);
        ServerLifecycleEvents.SERVER_STARTED.register(
                net.wcfcarolina13.GameAI.Knowledge.GameKnowledgeGraphBuilder::rebuild);
        ServerLifecycleEvents.END_DATA_PACK_RELOAD.register((server, resourceManager, success) ->
                net.wcfcarolina13.GameAI.Knowledge.GameKnowledgeGraphBuilder.rebuild(server));

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            net.wcfcarolina13.GameAI.services.TaskService.clearServerStopping();
            // Re-create any executors that SERVER_STOPPING shut down. Without this,
            // exit-to-title + reload within the same Minecraft session leaves every
            // mod executor permanently dead and breaks /bot skill, mining, hunting,
            // hobbies, etc. Each restartExecutors() is a no-op if the executor is
            // still alive (server starting fresh inside a new JVM).
            net.wcfcarolina13.PlayerUtils.MiningTool.restartExecutors();
            net.wcfcarolina13.GameAI.services.BotIdleHobbiesService.restartExecutors();
            net.wcfcarolina13.GameAI.services.TaskService.restartExecutors();
            net.wcfcarolina13.GameAI.BotEventHandler.restartExecutors();
            net.wcfcarolina13.Commands.modCommandRegistry.restartExecutors();
            net.wcfcarolina13.GameAI.services.BotAutoReturnSunsetService.restartExecutors();
            net.wcfcarolina13.GameAI.services.BotAutoHuntService.restartExecutors();
            net.wcfcarolina13.GameAI.services.BotUndergroundSurvivalService.restartExecutors();
            net.wcfcarolina13.GameAI.services.MovementService.restartExecutors();
            net.wcfcarolina13.GameAI.services.BotHomeService.restartExecutors();
            net.wcfcarolina13.PathFinding.PathCompareService.restartExecutors();
            net.wcfcarolina13.GameAI.services.BotZzzSleepService.restartExecutor();
            net.wcfcarolina13.GameAI.services.DurabilityFallbackService.restartExecutors();
            serverInstance = server;
            net.wcfcarolina13.GameAI.souls.SoulRuntime.start(server, CONFIG);
            net.wcfcarolina13.GameAI.souls.SoulEventObserver.initializeProduction();
            LOGGER.info("Server instance stored!");

            System.out.println("Server instance is " + serverInstance);

            // Per-save stores (1.1.234): after the executor restarts (the bot-home
            // writer) and before anything reads bases or recruitment state, let an
            // old save adopt its pre-fingerprint data; a brand-new save starts empty.
            net.wcfcarolina13.GameAI.services.BotHomeService.adoptLegacyWorldData(server);
            net.wcfcarolina13.GameAI.services.SurvivalRecruitmentService.adoptLegacyState(server);
            // 1.1.274: the bot chest registry is per save too (it was level-name keyed).
            net.wcfcarolina13.GameAI.services.BotChestRegistryService.adoptLegacyWorldData(server);
            // The seven stores moved to save-fingerprint keys after 1.1.290 adopt their level-name
            // buckets here too, before any runtime write could create an empty bucket that blocks it.
            // A brand-new save declines (recorded), a #unknown fingerprint adopts nothing.
            net.wcfcarolina13.GameAI.services.BotFurnaceRegistryService.adoptLegacyWorldData(server);
            net.wcfcarolina13.GameAI.services.BotBeehiveRegistryService.adoptLegacyWorldData(server);
            net.wcfcarolina13.GameAI.services.CraftingHistoryService.adoptLegacyWorldData(server);
            net.wcfcarolina13.GameAI.services.HuntHistoryService.adoptLegacyWorldData(server);
            net.wcfcarolina13.GameAI.services.HuntConfigService.adoptLegacyWorldData(server);
            net.wcfcarolina13.GameAI.services.construction.FortificationPersistenceService.adoptLegacyWorldData(server);
            net.wcfcarolina13.GameAI.services.MappedVillageService.adoptLegacyWorldData(server);

            // Seed the server-owned "Spawn" base on first start of each world. Idempotent per
            // world — if an admin deletes it later, the sticky flag keeps us from recreating it.
            for (net.minecraft.server.world.ServerWorld w : server.getWorlds()) {
                try {
                    net.wcfcarolina13.GameAI.services.BotHomeService.initializeSpawnBaseIfNeeded(server, w);
                } catch (Throwable t) {
                    LOGGER.warn("Spawn-base auto-seed failed for world {}: {}",
                            w.getRegistryKey().getValue(), t.getMessage());
                }
            }

            net.wcfcarolina13.GameAI.services.BotControlApplier.applyPersistentSettings(server);
            net.wcfcarolina13.PathFinding.PathFinder.ACTIVE = net.wcfcarolina13.PathFinding.PathFinderDefaultPolicy.fromSaved(
                    CONFIG != null ? CONFIG.getPathfinder() : null);

            if (CONFIG != null) {
                net.wcfcarolina13.GameAI.services.CompanionSafeZoneService.setFortBufferRadius(
                        CONFIG.getFortBufferRadius());
            }

            // Load protected zones for all worlds
            server.getWorlds().forEach(world -> {
                String worldId = world.getRegistryKey().getValue().toString();
                net.wcfcarolina13.GameAI.services.ProtectedZoneService.loadZones(server, worldId);
                net.wcfcarolina13.GameAI.services.LockableBlockService.loadForWorld(server, worldId);
            });

            // Mirror every registered base as an auto-managed protected zone. Runs after
            // loadZones so the in-memory map is the authoritative source; idempotent.
            server.getWorlds().forEach(world ->
                net.wcfcarolina13.GameAI.services.BotHomeService.syncZonesFromBases(server, world));

            // Restore in-flight bot travels that were persisted before shutdown.
            net.wcfcarolina13.GameAI.services.NavigationArtifactService.loadPendingTravels(server);

            // Per-world stuck-cell hazard cache: load existing entries + spin up the
            // single-thread flush executor. Pathfinder reads no-op until load() runs.
            net.wcfcarolina13.GameAI.services.navigation.NavHazardCache.restartExecutors();
            net.wcfcarolina13.GameAI.services.navigation.NavHazardCache.load(server);

            // Per-world doorway-traversal anchors. Mirrors NavHazardCache lifecycle but
            // attracts paths through known-good doors instead of repelling rejected cells.
            net.wcfcarolina13.GameAI.services.navigation.PassageAnchorService.restartExecutors();
            net.wcfcarolina13.GameAI.services.navigation.PassageAnchorService.load(server);

            // Emotecraft soft-dependency: probe for the mod and cache reflected handles.
            // No-op if Emotecraft isn't installed.
            net.wcfcarolina13.GameAI.services.EmotecraftBridge.initialize();
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            // Cancel soul-communication generation and close its executors before general task
            // teardown below -- never blocks the server thread (see SoulRuntime.stop() Javadoc).
            net.wcfcarolina13.GameAI.souls.SoulRuntime.stop();
            AI_CHAT_OFF_HINTED.clear();
            net.wcfcarolina13.GameAI.skills.impl.WoodcutSkill.clearProtectionNudges();
            net.wcfcarolina13.GameAI.services.TaskService.markServerStopping();
            // Persist any player-preference change still waiting for the coalesced tick flush.
            if (PREFERENCE_GATE.drainForShutdown() && CONFIG != null) {
                CONFIG.save();
            }
            // Shut down all mod executor services BEFORE saving — prevents worker threads
            // from submitting new server.execute() tasks that keep the shutdown loop alive.
            net.wcfcarolina13.PlayerUtils.MiningTool.shutdownExecutors();
            net.wcfcarolina13.GameAI.services.BotIdleHobbiesService.shutdownExecutors();
            net.wcfcarolina13.GameAI.services.TaskService.shutdownExecutors();
            net.wcfcarolina13.GameAI.BotEventHandler.shutdownExecutors();
            net.wcfcarolina13.Commands.modCommandRegistry.shutdownExecutors();
            net.wcfcarolina13.GameAI.services.BotAutoReturnSunsetService.shutdownExecutors();
            net.wcfcarolina13.GameAI.services.BotAutoHuntService.shutdownExecutors();
            net.wcfcarolina13.GameAI.services.BotUndergroundSurvivalService.shutdownExecutors();
            net.wcfcarolina13.GameAI.services.MovementService.shutdownExecutors();
            // 1.1.240 slice D debug A/B: in-memory only, gone with the server.
            net.wcfcarolina13.PathFinding.PathCompareService.shutdownExecutors();
            net.wcfcarolina13.PathFinding.PathFinderOverrides.clearAll();
            net.wcfcarolina13.PathFinding.unified.PathPlanIds.reset();
            net.wcfcarolina13.GameAI.services.BotZzzSleepService.shutdownExecutor();
            AutoFaceEntity.onServerStopping(server);
            LearningModeService.onServerStopping(server);
            net.wcfcarolina13.GameAI.services.CompanionOverheadHologramService.removeAll();
            net.wcfcarolina13.GameAI.services.LockableBlockService.saveAllWorlds(server);
            // Zone and lock maps are static: clear them so the next world loaded in this JVM
            // doesn't inherit this one's (and isLoaded() is false until that world's own load).
            net.wcfcarolina13.GameAI.services.LockableBlockService.clearAll();
            net.wcfcarolina13.GameAI.services.ProtectedZoneService.clearAll();
            net.wcfcarolina13.GameAI.services.TravelWaitService.clear();
            net.wcfcarolina13.GameAI.services.TaskService.resetAll("§cServer stopping, aborting active tasks.");
            for (ServerPlayerEntity bot : server.getPlayerManager().getPlayerList()) {
                if (!(bot instanceof net.wcfcarolina13.Entity.createFakePlayer)) {
                    continue;
                }
                if (bot.hasVehicle()) {
                    net.minecraft.entity.Entity vehicle = bot.getVehicle();
                    // See BotPersistenceService.onBotDisconnect for rationale.
                    // Vanilla RootVehicle isn't written for fake players —
                    // always dismount + mark persistent so the horse lives in
                    // chunk data, and record wasMounted for rejoin remount.
                    if (vehicle instanceof net.minecraft.entity.mob.MobEntity mob) {
                        mob.setPersistent();
                    }
                    net.wcfcarolina13.GameAI.services.RideSyncService.SecureResult secureResult =
                            net.wcfcarolina13.GameAI.services.RideSyncService.trySecureMountBeforeDismount(bot, vehicle);
                    boolean shouldRemountOnRejoin = secureResult == net.wcfcarolina13.GameAI.services.RideSyncService.SecureResult.CANNOT_SECURE;
                    bot.stopRiding();
                    net.wcfcarolina13.GameAI.services.MountPersistenceService.recordMount(bot, vehicle, shouldRemountOnRejoin);
                } else {
                    net.wcfcarolina13.GameAI.services.RideSyncService.secureLeashedMountOnDisconnect(bot);
                }
            }
            // Put any torch this service raised back to the bot's own slot BEFORE saving: the
            // selected slot is persisted, the torch-hold bookkeeping is not. Also clears its state.
            net.wcfcarolina13.GameAI.services.BotTorchHoldService.yieldAll(server);
            BotPersistenceService.saveAll(server);
            net.wcfcarolina13.GameAI.services.navigation.NavHazardCache.flushSync(server);
            net.wcfcarolina13.GameAI.services.navigation.NavHazardCache.shutdownExecutors();
            net.wcfcarolina13.GameAI.services.navigation.PassageAnchorService.flushSync();
            net.wcfcarolina13.GameAI.services.navigation.PassageAnchorService.shutdownExecutors();
            net.wcfcarolina13.GameAI.services.NavigationArtifactService.clearSmokeSignalCache();
            net.wcfcarolina13.GameAI.services.DurabilityFallbackService.shutdownExecutors();
            net.wcfcarolina13.GameAI.services.BotAnimalDefenseService.reset();
            net.wcfcarolina13.GameAI.services.BotPillagerAlertService.reset();
            net.wcfcarolina13.GameAI.services.BotRespawnPromptService.clearAll();
            net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService.clearAll();
            net.wcfcarolina13.GameAI.services.BotRandomDanceService.reset();
            net.wcfcarolina13.GameAI.services.EmotecraftBridge.reset();
            // LAST: flush any debounced bot-home state to disk, then stop its writer thread.
            // Everything above (bot persistence, mount recording, task reset, per-service
            // resets) can still mutate home data, so shutting the writer down earlier would
            // force those late marks through the synchronous write-through fallback.
            net.wcfcarolina13.GameAI.services.BotHomeService.shutdownExecutors();
        });

        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            BotEventHandler.resetAll();
            // Tick- and day-based per-bot gates: the next world's ticks restart at 0 with the same
            // bot UUIDs, so stale gates would hold behaviour back for as long as this world ran.
            net.wcfcarolina13.GameAI.services.BotAutoReturnSunsetService.resetSession();
            net.wcfcarolina13.GameAI.services.BotEmergencyRescueService.resetSession();
            net.wcfcarolina13.GameAI.services.BotMutualAidService.resetSession();
            net.wcfcarolina13.GameAI.services.BotAutoHuntService.resetSession();
            net.wcfcarolina13.GameAI.services.BotAutoCookingService.resetSession();
            net.wcfcarolina13.GameAI.services.BotFallSafetyService.resetSession();
            net.wcfcarolina13.GameAI.services.BotCombatCalloutService.resetSession();
            net.wcfcarolina13.GameAI.services.BotFleeService.resetSession();
            net.wcfcarolina13.GameAI.services.TreeStuckEscapeService.resetSession();
            AutoFaceEntity.onServerStopped(server);
            // Integrated-server world reloads keep mod static state alive. Ensure task locks don't leak across reloads.
            net.wcfcarolina13.GameAI.services.TaskService.resetAll("§cServer stopped, clearing task state.");
            // Integrated-server world reloads also keep scheduler state alive; clear idle-hobby backoff so
            // "idle hobbies = on" resumes automatically when re-entering the world.
            net.wcfcarolina13.GameAI.services.BotIdleHobbiesService.resetSession();
            // Clear ambient chatter scheduler state too.
            BotAmbientChatter.resetSession();
            // Clear mood manager state.
            BotMoodManager.resetSession();
            // Clear quest runtime session state (quest memory persists in config).
            BotQuestService.resetSession();
            net.wcfcarolina13.GameAI.services.BotControlApplier.resetSession();
            // Flush pending bot travels to disk, then clear in-memory state.
            net.wcfcarolina13.GameAI.services.NavigationArtifactService.resetSession();
            // Clear Soul of Ender timed buffs.
            net.wcfcarolina13.GameAI.services.SoulOfEnderService.resetSession();
            // Clear RideSync tick-based state. Integrated-server world reloads
            // reset server.getTicks() to 0, but static tick-based cooldown
            // maps in RideSyncService would otherwise retain huge tick values
            // from the previous session — causing cooldownReady() to return
            // false for ~12 minutes and silently blocking every /follow
            // mount attempt after reload.
            net.wcfcarolina13.GameAI.services.RideSyncService.resetSession();
            net.wcfcarolina13.GameAI.services.BotZzzSleepService.reset();
            // Clear soul-event-observer session baselines (dimension/sleep/quest/combat state).
            net.wcfcarolina13.GameAI.souls.SoulEventObserver.resetSession();
        });

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayerEntity player = handler.player;
            BotPersistenceService.onBotJoin(player);

            // Sync survival recruitment state to real players on join.
            if (!(player instanceof net.wcfcarolina13.Entity.createFakePlayer)) {
                net.wcfcarolina13.GameAI.services.SurvivalRecruitmentService.sendRecruitmentState(player);
                // Push the authoritative global config so dedicated-server clients match the host.
                configNetworkManager.sendConfigSync(player);
                // Deliver any travel notifications queued while this player was offline.
                net.wcfcarolina13.GameAI.services.NavigationArtifactService.drainQueuedNotifications(player);
                // Integrated servers defer saved-bot auto-spawn until the host is in the player list.
                net.wcfcarolina13.GameAI.services.BotControlApplier.onRealPlayerJoin(server);
                net.wcfcarolina13.GameAI.services.idmove.FrenIdMoveService.onRealPlayerJoin(player);
            }
            
            // Check if bot spawned in a wall and needs to dig out
            if (BotEventHandler.isRegisteredBot(player)) {
                // Use a scheduled task that runs on the server thread (sync)
                // This avoids Thread.sleep() issues and ensures proper timing
                scheduleSpawnEscapeCheck(server, player);
            }

            // AI setup checklist's new-bot soul default (1.1.296): a bot with no soul state yet
            // gets a soul when the answer is yes. No network probe here.
            if (player instanceof net.wcfcarolina13.Entity.createFakePlayer) {
                net.wcfcarolina13.network.AiSetupNetworkManager.applyNewBotSoulDefault(server, player);
            }
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayerEntity player = handler.player;
            LearningModeService.onPlayerDisconnect(player);
            // Cancel/deactivate soul-communication for whoever just disconnected before bot
            // persistence runs below.
            net.wcfcarolina13.GameAI.souls.SoulRuntime.current().ifPresent(runtime -> {
                if (BotEventHandler.isRegisteredBot(player)) {
                    runtime.cancelBot(player.getUuid());
                } else {
                    runtime.cancelPlayer(player.getUuid());
                }
            });
            // Drop every piece of per-player soul state — overheard-chat ring, observed activity
            // and chat recency, and local-chat director state (cooldown, last line, reply window)
            // — so nothing lingers for a player who is gone.
            net.wcfcarolina13.GameAI.souls.SoulRuntime.forgetPlayer(player.getUuid());
            AI_CHAT_OFF_HINTED.remove(player.getUuid());
            // Speech floors are keyed by audience (a real player): drop the departing player's so a
            // quick rejoin does not start behind a stale floor (up to 20 s after a scene end).
            if (!BotEventHandler.isRegisteredBot(player)) {
                net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService.clear(player.getUuid());
            }
            BotPersistenceService.onBotDisconnect(player);
            // Tree-escape state is per bot; a real player's UUID is never in it, so no bot check.
            net.wcfcarolina13.GameAI.services.TreeStuckEscapeService.forgetBot(player.getUuid());
            net.wcfcarolina13.network.ZoneNetworkManager.clearPendingCorner(player.getUuid());
            net.wcfcarolina13.GameAI.services.ZoneVisualizerService.onPlayerDisconnect(player.getUuid());
            net.wcfcarolina13.GameAI.services.LockableBlockService.clearLockMode(player.getUuid());
            net.wcfcarolina13.ChatUtils.VoiceLineMuteService.clearPlayerMask(player.getUuid());
            net.wcfcarolina13.GameAI.services.TravelWaitService.cancel(player.getUuid());
            // No bot save here for the host leaving a singleplayer/LAN world: this runs on a Netty
            // IO thread, and the host leaving always stops the integrated server, whose
            // IntegratedServer.stop removes every bot on the server thread through
            // PlayerManager.remove, where PlayerManagerRemoveMixin saves each one
            // (BotPersistenceService.onVanillaRemove).
        });

        // Register damage event to handle suffocation immediately
        ServerLivingEntityEvents.ALLOW_DAMAGE.register(TickGuard.allowDamage("allow-damage", (entity, source, amount) -> {
            if (entity instanceof ServerPlayerEntity realPlayer && !(realPlayer instanceof net.wcfcarolina13.Entity.createFakePlayer)) {
                LearningModeService.onPlayerDamage(realPlayer, source, amount);
                // Journal this damage to any owned bot that is local enough to witness it.
                net.wcfcarolina13.GameAI.souls.SoulEventObserver.onPlayerDamage(realPlayer, source, amount);
            }
            if (entity instanceof ServerPlayerEntity serverPlayer && BotEventHandler.isRegisteredBot(serverPlayer)) {
                // Safety net: bots should never be permanently invulnerable
                if (serverPlayer.isInvulnerable()) {
                    serverPlayer.setInvulnerable(false);
                }

                // Journal the bot's own damage as a witnessed soul event.
                net.wcfcarolina13.GameAI.souls.SoulEventObserver.onBotDamage(serverPlayer, source, amount);

                // Notify mood manager of damage (triggers STRESSED state)
                BotMoodManager.noteDamage(serverPlayer);

                // Environmental damage clears shelter — bot needs to react
                if (source != null && (source.isOf(DamageTypes.EXPLOSION)
                        || source.isOf(DamageTypes.PLAYER_EXPLOSION)
                        || source.isOf(DamageTypes.DROWN)
                        || source.isOf(DamageTypes.IN_WALL)
                        || source.isOf(DamageTypes.LAVA)
                        || source.isOf(DamageTypes.ON_FIRE)
                        || source.isOf(DamageTypes.HOT_FLOOR))) {
                    net.wcfcarolina13.GameAI.services.BotFleeService.clearShelter(serverPlayer.getUuid());
                }

                // Handle damage callouts based on attacker type
                if (source != null && source.getAttacker() != null && source.getAttacker() != serverPlayer) {
                    Entity attacker = source.getAttacker();
                    if (attacker instanceof ServerPlayerEntity playerAttacker && !playerAttacker.isRemoved()) {
                        // Player hit the bot - use combat callout (not touch dialogue!)
                        net.wcfcarolina13.GameAI.services.BotCombatCalloutService.onPlayerHit(serverPlayer, playerAttacker, amount);
                    } else if (attacker instanceof net.minecraft.entity.mob.HostileEntity) {
                        // Mob hit the bot - use damage taken callout
                        net.wcfcarolina13.GameAI.services.BotCombatCalloutService.onDamageTaken(serverPlayer, attacker, amount);
                        net.wcfcarolina13.GameAI.services.BotCombatCalloutService.noteHostileDamage(
                                serverPlayer, serverPlayer.getCommandSource().getServer().getTicks());
                        // Hostile damage clears shelter — bot needs to fight back or flee
                        net.wcfcarolina13.GameAI.services.BotFleeService.clearShelter(serverPlayer.getUuid());
                        if (!net.wcfcarolina13.GameAI.services.BotCombatPolicyService.shouldFleeFromAttacker(attacker, serverPlayer)) {
                            pauseTaskForRangedHit(serverPlayer, attacker, source);
                        }
                    }

                    // Snowball-fight reactions: snowball-from-player escalates a probe to ACTIVE,
                    // any other attack mid-fight forces a flee or aborts the probe.
                    {
                        net.minecraft.server.MinecraftServer sbServer = serverPlayer.getCommandSource().getServer();
                        if (sbServer != null) {
                            net.wcfcarolina13.GameAI.services.BotSnowballFightService.notifyBotDamaged(
                                    serverPlayer, source, sbServer.getTicks());
                        }
                    }

                    // Filtered-mob & named-mob pacifism: if a mob on the bot's per-mob ignore
                    // filter (or a name-tagged mob when attackNamedMobs is off) damages the bot,
                    // trigger flee instead of retaliation (Bradley 2026-12-15, item 166).
                    if (net.wcfcarolina13.GameAI.services.BotCombatPolicyService.shouldFleeFromAttacker(attacker, serverPlayer)) {
                        net.minecraft.server.MinecraftServer fleeServer = serverPlayer.getCommandSource().getServer();
                        if (fleeServer != null) {
                            net.wcfcarolina13.GameAI.services.BotFleeService.fleeFromEntity(
                                    serverPlayer, attacker, fleeServer.getTicks());
                        }
                    }
                }

                // If bot is taking IN_WALL damage, try to escape immediately
                // BUT: skip aggressive escape if bot is in ascent mode (digging upward)
                if (source != null && (source.isOf(DamageTypes.IN_WALL)
                    || source.isOf(DamageTypes.FLY_INTO_WALL)
                    || source.isOf(DamageTypes.CRAMMING))) {
                    // Record recent obstruction-like damage (2s window gating)
                    BotEventHandler.noteObstructDamage(serverPlayer);

                    if (source.isOf(DamageTypes.IN_WALL)) {
                        if (net.wcfcarolina13.GameAI.services.TaskService.isInAscentMode(serverPlayer.getUuid())) {
                            LOGGER.debug("Bot {} taking IN_WALL damage during ascent - skipping aggressive escape",
                                    serverPlayer.getName().getString());
                        } else {
                            MinecraftServer server = serverPlayer.getCommandSource().getServer();
                            if (server != null) {
                                // Only log warning once every 3 seconds to prevent flooding
                                UUID botUuid = serverPlayer.getUuid();
                                long now = server.getTicks();
                                Long lastWarning = LAST_IN_WALL_WARNING_TICK.get(botUuid);
                                
                                if (net.wcfcarolina13.GameAI.services.DiagnosticCooldownPolicy.canLog(lastWarning, now, IN_WALL_WARNING_COOLDOWN_TICKS)) {
                                    LOGGER.warn("Bot {} taking IN_WALL damage - attempting immediate escape",
                                            serverPlayer.getName().getString());
                                    LAST_IN_WALL_WARNING_TICK.put(botUuid, now);
                                }
                                
                                server.execute(() -> {
                                    if (!serverPlayer.isRemoved()) {
                                        BotEventHandler.checkAndEscapeSuffocation(serverPlayer);
                                    }
                                });
                            }
                        }
                    }
                }
            }
            return true; // Allow the damage
        }));

        // A bot's hit on a real player (melee or its arrow) that actually landed: the bot apologises.
        // Bot victims are covered by their own friendly-fire-received line in ALLOW_DAMAGE above.
        ServerLivingEntityEvents.AFTER_DAMAGE.register(TickGuard.afterDamage("after-damage", (entity, source, baseDamageTaken, damageTaken, blocked) -> {
            if (!(entity instanceof ServerPlayerEntity victim) || source == null) {
                return;
            }
            Entity attacker = source.getAttacker();
            boolean victimIsHuman = !(victim instanceof net.wcfcarolina13.Entity.createFakePlayer);
            boolean attackerIsBot = attacker instanceof ServerPlayerEntity botAttacker
                    && BotEventHandler.isRegisteredBot(botAttacker);
            if (net.wcfcarolina13.GameAI.services.FriendlyFireCalloutPolicy.shouldApologize(
                    victimIsHuman, attackerIsBot, attacker == victim, blocked, damageTaken)) {
                net.wcfcarolina13.GameAI.services.BotCombatCalloutService.onBotHitPlayer(
                        (ServerPlayerEntity) attacker, victim, damageTaken);
            }
        }));

        ServerLivingEntityEvents.AFTER_DEATH.register(TickGuard.afterDeath("after-death", (entity, damageSource) -> {
            if (entity instanceof ServerPlayerEntity serverPlayer) {
                boolean shouldAutoRespawn = true;
                if (BotEventHandler.isRegisteredBot(serverPlayer)) {
                        LOGGER.info("Detected bot death at ({}, {}, {}) damageSource={} alive={}",
                                serverPlayer.getX(), serverPlayer.getY(), serverPlayer.getZ(),
                                damageSource.getType(), serverPlayer.isAlive());
                        net.wcfcarolina13.GameAI.services.BotCombatCalloutService.resetCombatState(serverPlayer.getUuid());
                        net.wcfcarolina13.GameAI.services.BotFleeService.reset(serverPlayer.getUuid());

                        // Auto-respawn gate: if the user disabled auto-respawn for this bot,
                        // skip the forced respawn and remove the entity so it can be brought
                        // back manually with /bot spawn.  Inventory is wiped by vanilla death
                        // processing in BotPersistenceService.onBotDeath below regardless.
                        // Read before the soul hook, which needs it (finding 1).
                        try {
                            net.minecraft.server.MinecraftServer srv = serverPlayer.getCommandSource().getServer();
                            String alias = serverPlayer.getName().getString();
                            String wk = net.wcfcarolina13.GameAI.services.BotWorldStateService.currentWorldKey(srv);
                            net.wcfcarolina13.FilingSystem.ManualConfig.BotControlSettings ctrl =
                                    CONFIG != null ? CONFIG.getEffectiveBotControl(alias, wk) : null;
                            if (ctrl != null) {
                                shouldAutoRespawn = ctrl.isAutoRespawnOnDeath();
                            }
                        } catch (Throwable ignored) {}

                        // Journal the bot's death and cancel its pending soul lines so none
                        // survives into the respawn. The soul profile is deactivated only when
                        // Auto Respawn is off (the bot is shelved); otherwise it keeps its soul.
                        net.wcfcarolina13.GameAI.souls.SoulEventObserver.onBotDeath(
                                serverPlayer, damageSource, shouldAutoRespawn);

                        if (shouldAutoRespawn) {
                            BotEventHandler.ensureRespawnHandled(serverPlayer);
                        }
                }
                if (serverPlayer instanceof net.wcfcarolina13.Entity.createFakePlayer) {
                    BotPersistenceService.onBotDeath(serverPlayer, damageSource);
                } else {
                    // A real player's death: cause and time for /bot retrieve <bot> me.
                    net.wcfcarolina13.GameAI.services.BotDeathRecordService.recordPlayerDeath(
                            serverPlayer.getCommandSource().getServer(), serverPlayer, damageSource);
                }
                // After death persistence has run: if auto-respawn was disabled,
                // prompt the controller for respawn approval, shelve the bot, and
                // remove the ghost entity.  A "yes" reply (or toggling Auto Respawn
                // ON) will bring the bot back; "no" or session end keeps them gone.
                if (!shouldAutoRespawn && BotEventHandler.isRegisteredBot(serverPlayer)) {
                    net.minecraft.server.MinecraftServer srv = serverPlayer.getCommandSource().getServer();
                    if (srv != null) {
                        net.wcfcarolina13.GameAI.services.BotRespawnPromptService
                                .promptForRespawn(srv, serverPlayer);
                    }
                    BotEventHandler.unregisterBot(serverPlayer);
                    // unregisterBot ends in PlayerManager.remove, which saves player data: that
                    // re-created the .dat onBotDeath just deleted (post-drop inventory, death spot),
                    // so a "yes" respawned the bot where it died. Delete it again, as /bot forget does.
                    if (srv != null) {
                        BotPersistenceService.deletePlayerDataFile(srv, serverPlayer.getUuid());
                    }
                }
                HuntSessionService.clearSession(serverPlayer.getUuid());
            }
            if (entity instanceof net.minecraft.entity.LivingEntity dead) {
                var attacker = damageSource != null ? damageSource.getAttacker() : null;
                if (attacker instanceof ServerPlayerEntity killer
                        && HuntCatalog.isFoodMob(dead.getType())) {
                    net.minecraft.util.Identifier huntId = net.minecraft.entity.EntityType.getId(dead.getType());
                    boolean isNew = HuntHistoryService.recordHunt(killer, huntId);
                    if (isNew && !BotEventHandler.isRegisteredBot(killer)) {
                        HuntCatalog.HuntTarget target = HuntCatalog.findByName(huntId.getPath());
                        String label = target != null ? target.label() : huntId.getPath();
                        net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.send(
                                killer, new net.wcfcarolina13.network.HuntDiscoveryPayload(label));
                    }
                }
                // Combat callout + kill position tracking: bot killed something
                if (attacker instanceof ServerPlayerEntity killer2 && BotEventHandler.isRegisteredBot(killer2)) {
                    net.minecraft.util.math.Vec3d killPos = new net.minecraft.util.math.Vec3d(dead.getX(), dead.getY(), dead.getZ());
                    net.wcfcarolina13.GameAI.services.BotCombatCalloutService.noteKillPosition(killer2.getUuid(), killPos);
                    net.wcfcarolina13.GameAI.souls.SoulEventObserver.onMobKilled(killer2, dead);
                    if (dead instanceof net.minecraft.entity.mob.HostileEntity) {
                        net.wcfcarolina13.GameAI.services.BotCombatCalloutService.onKill(killer2, dead);
                    }
                }

                // Crying emote: real-player (commander) death OR tamed pet death.
                // Soft-dependency on Emotecraft; silent no-op when absent.
                triggerNearbyBotCryingForDeath(dead);

                // Clap emote: commander defeats a high-value hostile (warden, elder
                // guardian, wither, ender dragon, ravager). Bot kills don't count
                // (bot already gets its own combat callout system).
                if (attacker instanceof ServerPlayerEntity killer3
                        && !BotEventHandler.isRegisteredBot(killer3)
                        && isCelebrationWorthyKill(dead)) {
                    triggerNearbyBotClappingForKill(killer3, dead);
                }
            }
        }));

        ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, newPlayer, alive) -> {
            // Check if the respawned player is the bot
            if (oldPlayer instanceof ServerPlayerEntity && newPlayer instanceof ServerPlayerEntity && BotEventHandler.isRegisteredBot(newPlayer)) {
                System.out.println("Bot has respawned. Updating state...");
                BotEventHandler.botSpawnCount++;
                LOGGER.info("AFTER_RESPAWN fired for bot {} (alive flag={})", newPlayer.getName().getString(), alive);
                AutoFaceEntity.handleBotRespawn(newPlayer, alive);
                BotEventHandler.onBotRespawn(newPlayer, alive);
                if (net.wcfcarolina13.GameAI.services.RespawnResetPolicy.plan(alive).noteSoulRespawn()) {
                    net.wcfcarolina13.GameAI.souls.SoulEventObserver.onBotRespawn(newPlayer);
                }
            }
            BotPersistenceService.onBotRespawn(oldPlayer, newPlayer, alive);
            BotEventHandler.ensureBotPresence(newPlayer.getCommandSource().getServer());
        });

        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("SoulRuntime::tickScenes", net.wcfcarolina13.GameAI.souls.SoulRuntime::tickScenes));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotPersistenceService::onServerTick", BotPersistenceService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("SurvivalRecruitmentService::onServerTick", net.wcfcarolina13.GameAI.services.SurvivalRecruitmentService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotEventHandler::tickBurialRescue", BotEventHandler::tickBurialRescue));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotEventHandler::tickHunger", BotEventHandler::tickHunger));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotEventHandler::tickDrowningRescue", BotEventHandler::tickDrowningRescue));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotEventHandler::tickDurabilityArmorAudit", BotEventHandler::tickDurabilityArmorAudit));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("Frens::processSpawnEscapeChecks", Frens::processSpawnEscapeChecks));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("flushPreferenceSaves", server -> flushPreferenceSaves()));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotCampfireAvoidanceService::onServerTick", BotCampfireAvoidanceService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotAnimalDefenseService::onServerTick", net.wcfcarolina13.GameAI.services.BotAnimalDefenseService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotHazardService::onServerTick", net.wcfcarolina13.GameAI.services.BotHazardService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotPowderSnowRescueService::onServerTick", net.wcfcarolina13.GameAI.services.BotPowderSnowRescueService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("NavHazardCache::onServerTick", net.wcfcarolina13.GameAI.services.navigation.NavHazardCache::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("PassageAnchorService::onServerTick", net.wcfcarolina13.GameAI.services.navigation.PassageAnchorService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotTorchHoldService::onServerTick", net.wcfcarolina13.GameAI.services.BotTorchHoldService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotRandomDanceService::onServerTick", net.wcfcarolina13.GameAI.services.BotRandomDanceService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotSnowballFightService::onServerTick", net.wcfcarolina13.GameAI.services.BotSnowballFightService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotFallSafetyService::onServerTick", net.wcfcarolina13.GameAI.services.BotFallSafetyService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotStandDownService::onServerTick", net.wcfcarolina13.GameAI.services.BotStandDownService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotZzzSleepService::onServerTick", net.wcfcarolina13.GameAI.services.BotZzzSleepService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotPressurePlateDiagnosticService::onServerTick", net.wcfcarolina13.GameAI.services.BotPressurePlateDiagnosticService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotAutoHuntService::onServerTick", net.wcfcarolina13.GameAI.services.BotAutoHuntService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotAutoCookingService::onServerTick", net.wcfcarolina13.GameAI.services.BotAutoCookingService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotFoodGivingService::onServerTick", net.wcfcarolina13.GameAI.services.BotFoodGivingService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotAutoReturnSunsetService::onServerTick", BotAutoReturnSunsetService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotEmergencyRescueService::onServerTick", net.wcfcarolina13.GameAI.services.BotEmergencyRescueService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotUndergroundSurvivalService::onServerTick", net.wcfcarolina13.GameAI.services.BotUndergroundSurvivalService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("HuntablesNetworkManager::onServerTick", net.wcfcarolina13.network.HuntablesNetworkManager::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotIdleHobbiesService::onServerTick", BotIdleHobbiesService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("TravelWaitService::onServerTick", net.wcfcarolina13.GameAI.services.TravelWaitService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotMutualAidService::onServerTick", net.wcfcarolina13.GameAI.services.BotMutualAidService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotInventoryFullDialogueService::onServerTick", BotInventoryFullDialogueService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotAmbientSocialChatService::onServerTick", BotAmbientSocialChatService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotMoodManager::onServerTick", BotMoodManager::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotAmbientChatter::onServerTick", BotAmbientChatter::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotQuestService::onServerTick", BotQuestService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("RideSyncService::onServerTick", net.wcfcarolina13.GameAI.services.RideSyncService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotCombatCalloutService::onServerTick", net.wcfcarolina13.GameAI.services.BotCombatCalloutService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("VillageProximityReactionService::onServerTick", net.wcfcarolina13.GameAI.services.VillageProximityReactionService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("PetProximityReactionService::onServerTick", net.wcfcarolina13.GameAI.services.PetProximityReactionService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotDogWalkingHobbyService::onServerTick", net.wcfcarolina13.GameAI.services.BotDogWalkingHobbyService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("CompanionContextReactionService::onServerTick", net.wcfcarolina13.GameAI.services.CompanionContextReactionService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("SweetBerryBushReactionService::onServerTick", net.wcfcarolina13.GameAI.services.SweetBerryBushReactionService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("BotWakeUpDialogueService::onServerTick", net.wcfcarolina13.GameAI.services.BotWakeUpDialogueService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("EnchantingAmbientDialogueService::onServerTick", net.wcfcarolina13.GameAI.services.EnchantingAmbientDialogueService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("PlayerEatingReactionService::onServerTick", net.wcfcarolina13.GameAI.services.PlayerEatingReactionService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("CookingReactionService::onServerTick", net.wcfcarolina13.GameAI.services.CookingReactionService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("ElytraFlightService::onServerTick", net.wcfcarolina13.GameAI.services.ElytraFlightService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("GhastFireballDeflectService::onServerTick", net.wcfcarolina13.GameAI.services.GhastFireballDeflectService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("CompanionOverheadHologramService::onServerTick", net.wcfcarolina13.GameAI.services.CompanionOverheadHologramService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("LearningModeService::onServerTick", LearningModeService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("NavigationArtifactService::tickPendingTravels", NavigationArtifactService::tickPendingTravels));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("SoulOfEnderService::onServerTick", net.wcfcarolina13.GameAI.services.SoulOfEnderService::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("SoulEventObserver::onServerTick", net.wcfcarolina13.GameAI.souls.SoulEventObserver::onServerTick));
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("ZoneVisualizerService::onServerTick", net.wcfcarolina13.GameAI.services.ZoneVisualizerService::onServerTick));

        // Lock mode: crosshair feedback + particle visualization for admin players
        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick("lock-mode", server -> {
            int tick = server.getTicks();
            for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
                if (player instanceof net.wcfcarolina13.Entity.createFakePlayer) continue;
                if (!net.wcfcarolina13.GameAI.services.LockableBlockService.isLockModeActive(player.getUuid())) continue;
                if (!(player.getEntityWorld() instanceof net.minecraft.server.world.ServerWorld sw)) continue;
                if (tick % 10 == 0) {
                    net.wcfcarolina13.GameAI.services.LockableBlockService.tickCrosshairFeedback(player, sw);
                }
                if (tick % 20 == 0) {
                    net.wcfcarolina13.GameAI.services.LockableBlockService.tickParticles(player, sw);
                }
            }
        }));

        ServerMessageEvents.CHAT_MESSAGE.register((message, sender, params) -> {
            String raw = message.getContent().getString();

            // "zzz" chat trigger — fire as early as possible so the sleep attempt isn't
            // delayed by other heavier chat handlers (LLM, quest matcher, etc.).
            // Per-bot debouncing inside the service prevents duplicate triggers from
            // multiple players spamming or repeated messages.
            boolean zzzTriggered = false;
            try {
                zzzTriggered = net.wcfcarolina13.GameAI.services.BotZzzSleepService.handleChatTrigger(sender, raw);
            } catch (Throwable t) {
                LOGGER.warn("zzz handler threw: {}", t.toString());
            }

            // Quest usability: allow a bare "quest"/"mission" ask to target the nearest bot.
            // This keeps the feature discoverable without requiring "<botname> quest".
            boolean nearbyQuestHandled = tryHandleNearbyQuestAsk(sender, raw);

            if (net.wcfcarolina13.GameAI.services.BotRespawnPromptService.handleChat(sender, raw)) {
                return;
            }
            boolean resumeAnswered = SkillResumeService.handleChat(sender, raw);
            // Rare-food prompt ("I can eat Golden Apple, but it's rare... (yes/no)"): answered after the
            // respawn and skill-resume prompts, so one "yes" answers one prompt. A consumed answer
            // goes no further (not to souls, not to the DM follow-up window).
            if (net.wcfcarolina13.GameAI.services.FoodConfirmReplyPolicy.foodMayClaim(resumeAnswered)
                    && net.wcfcarolina13.GameAI.services.FoodConsumptionConfirmationService.tryHandleConfirmation(sender, raw)) {
                return;
            }

            // Banter quiet-window: any typed line (plain chat, DM turn, scene trigger) counts
            // as the player actively conversing.
            net.wcfcarolina13.GameAI.souls.SoulRuntime.notePlayerChat(sender);

            ChatTarget target = resolveChatTargets(raw, sender);
            if (target.otherAddressee()) {
                // Addressed to another online human: close the ambient reply window and the DM
                // follow-up window, and do nothing bot-facing (no soul routing, no overhear).
                net.wcfcarolina13.GameAI.souls.SoulRuntime.noteOtherAddresseeChat(sender);
                return;
            }
            if (!target.bots().isEmpty()) {
                routeAddressedChat(target, sender);
                return;
            }

            boolean earlierHandlerActed = zzzTriggered || nearbyQuestHandled || resumeAnswered;
            // Listening key ("whoever is listening"): when active, route an unaddressed line to
            // the looked-at -> following -> nearest fren through the exact same chat/Guide path.
            if (!earlierHandlerActed && tryRouteListeningKey(sender, raw)) {
                return;
            }

            // DM follow-up window: a bot's soul DM reply was delivered to this player within the
            // last 30 s, so an unaddressed line continues that conversation -- but only when no
            // earlier handler already acted on the line (zzz, nearby quest, the skill-resume
            // yes/no) and the DM path would accept it silently; otherwise the line falls through
            // unchanged.
            if (!earlierHandlerActed && tryRouteDmFollowUp(sender, raw)) {
                return;
            }

            // Ambient/local chat: bots standing nearby may overhear this. Strictly observational:
            // it never consumes the line (local-chat spec §3).
            net.wcfcarolina13.GameAI.souls.SoulRuntime.noteUnaddressedChat(sender, raw);
        });
    }

    /** Routes an addressed chat target (explicit name, "Bots, ...", or active listening key). */
    private static void routeAddressedChat(ChatTarget target, ServerPlayerEntity sender) {
        // Explicit address: close any open ambient reply window and the DM follow-up
        // window. Observational only.
        net.wcfcarolina13.GameAI.souls.SoulRuntime.noteAddressedChat(sender);
        List<ServerPlayerEntity> routedBots = dedupeTargetBots(target.bots());
        // Fast-path: local quest system (no LLM).
        if (!target.prompt().isEmpty()) {
            boolean questHandled = false;
            for (ServerPlayerEntity bot : routedBots) {
                if (bot == null) {
                    continue;
                }
                questHandled |= BotQuestService.tryHandleQuestPrompt(bot, sender, target.prompt());
            }
            if (questHandled) {
                return;
            }
        }

        // Group scenes: a broadcast keyword or a multi-name leading address routes to the
        // soul PARTY channel when souls + the party toggle are on. NOT_SOUL falls through
        // to the AI-chat-off hint below; a single-eligible-bot roster
        // downgrades to the ordinary DM path below via SoulChatRouter.
        if ((target.broadcast() || routedBots.size() >= 2) && !target.prompt().isEmpty()) {
            try {
                ServerPlayerEntity[] downgraded = new ServerPlayerEntity[1];
                boolean partyEnabled = CONFIG == null || CONFIG.isSoulPartyEnabled();
                net.wcfcarolina13.GameAI.souls.SoulGroupRouter.RouteOutcome groupOutcome =
                        net.wcfcarolina13.GameAI.souls.SoulGroupRouter.tryRoute(
                                routedBots, sender, target.prompt(), partyEnabled, downgraded);
                if (groupOutcome == net.wcfcarolina13.GameAI.souls.SoulGroupRouter.RouteOutcome.CONSUMED) {
                    return;
                }
                if (groupOutcome == net.wcfcarolina13.GameAI.souls.SoulGroupRouter.RouteOutcome.DOWNGRADE_TO_DM
                        && downgraded[0] != null
                        && net.wcfcarolina13.GameAI.souls.SoulChatRouter.tryRoute(
                                downgraded[0], sender, target.prompt())
                                == net.wcfcarolina13.GameAI.souls.SoulChatRouter.RouteOutcome.CONSUMED) {
                    return;
                }
            } catch (Throwable t) {
                // Don't let optional soul-communication wiring break chat.
                LOGGER.warn("SoulGroupRouter threw; treating line as unanswered: {}", t.toString());
            }
            if (target.softBroadcast()) {
                // A soft group address ("hey everyone") is honoured only on the soul party
                // path (resolveChatTargets demotes it when that path cannot route); if the
                // party route still did not take it, it is plain chat.
                return;
            }
        }

        // Exclusive soul-communication pilot: single-bot DMs only. Gating on
        // routedBots.size() == 1 alone is not enough: a broadcast keyword resolves to a
        // size-1 list whenever the server has exactly one registered bot, so the
        // resolver's own broadcast flag (never derived from list size) is required too.
        if (net.wcfcarolina13.GameAI.souls.SoulChatRouter.isSingleBotAddress(routedBots.size(), target.broadcast())
                && !target.prompt().isEmpty()) {
            ServerPlayerEntity soulBot = routedBots.get(0);
            if (soulBot != null) {
                try {
                    // A how-to question the Guide can answer goes to the soul only when
                    // every soul gate is open (silent route). Otherwise -- not the owner,
                    // memory loading, model not ready -- the fren answers from the Guide
                    // below instead of sending a refusal notice.
                    boolean guideQuestion = !net.wcfcarolina13.GameAI.services.GuideChatAnswerService
                            .matchesFor(sender, target.prompt()).isEmpty();
                    net.wcfcarolina13.GameAI.souls.SoulChatRouter.RouteOutcome soulOutcome = guideQuestion
                            ? net.wcfcarolina13.GameAI.souls.SoulChatRouter.tryRouteSilently(soulBot, sender, target.prompt())
                            : net.wcfcarolina13.GameAI.souls.SoulChatRouter.tryRoute(soulBot, sender, target.prompt());
                    if (soulOutcome == net.wcfcarolina13.GameAI.souls.SoulChatRouter.RouteOutcome.CONSUMED) {
                        return;
                    }
                } catch (Throwable t) {
                    // Don't let optional soul-communication wiring break chat.
                    LOGGER.warn("SoulChatRouter threw; treating line as unanswered: {}", t.toString());
                }
            }
        }

        // No soul took it: a how-to question gets an answer from the Guide (no LLM).
        if (!target.prompt().isEmpty() && tryAnswerFromGuide(routedBots, sender, target.prompt())) {
            return;
        }
        maybeSendAiChatOffHint(routedBots, target, sender);
    }

    /**
     * Server thread (chat callback). When the sender's listening key is active, resolves the
     * target fren (looked-at -> following -> nearest) and routes the unaddressed line through
     * {@link #routeAddressedChat}.
     */
    private static boolean tryRouteListeningKey(ServerPlayerEntity sender, String raw) {
        if (serverInstance == null || sender == null || raw == null || raw.isBlank()) {
            return false;
        }
        if (!net.wcfcarolina13.network.ListeningKeyNetworkManager.isListening(sender.getUuid())) {
            return false;
        }
        java.util.Optional<net.wcfcarolina13.network.ListeningKeyNetworkManager.ResolvedTarget> resolved =
                net.wcfcarolina13.network.ListeningKeyNetworkManager.resolveTarget(serverInstance, sender);
        if (resolved.isEmpty()) {
            return false;
        }
        ServerPlayerEntity bot = resolved.get().bot();
        LOGGER.info("[listening-key] routed player={} bot={} reason={}",
                sender.getName().getString(), bot.getName().getString(), resolved.get().reason());
        routeAddressedChat(new ChatTarget(List.of(bot), raw.trim(), false, false, false), sender);
        return true;
    }

    /** Returns whether the nearest bot's quest service acted on this bare quest ask. */
    private static boolean tryHandleNearbyQuestAsk(ServerPlayerEntity sender, String raw) {
        if (serverInstance == null || sender == null || sender.isRemoved()) {
            return false;
        }
        if (BotEventHandler.isRegisteredBot(sender)) {
            return false;
        }
        if (!looksLikeQuestAsk(raw)) {
            return false;
        }

        // If message already explicitly targets bots ("Jake quest", "bots quest"), normal routing
        // will handle it; a line addressed to another human is not for the bots at all.
        ChatTarget explicit = resolveChatTargets(raw, sender);
        if (!explicit.bots().isEmpty() || explicit.otherAddressee()) {
            return false;
        }

        // Route to nearest registered bot within a small radius.
        final double maxDistSq = 10.0D * 10.0D;
        ServerPlayerEntity nearest = null;
        double best = Double.POSITIVE_INFINITY;
        for (ServerPlayerEntity bot : BotEventHandler.getRegisteredBots(serverInstance)) {
            if (bot == null || bot.isRemoved()) {
                continue;
            }
            if (bot.getEntityWorld() != sender.getEntityWorld()) {
                continue;
            }
            double d = bot.squaredDistanceTo(sender);
            if (d <= maxDistSq && d < best) {
                best = d;
                nearest = bot;
            }
        }
        if (nearest == null) {
            return false;
        }

        // Let the quest service decide if it should respond.
        return BotQuestService.tryHandleQuestPrompt(nearest, sender, raw);
    }

    private static boolean looksLikeQuestAsk(String raw) {
        if (raw == null) {
            return false;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return false;
        }
        return normalized.equals("quest")
                || normalized.equals("sidequest")
                || normalized.equals("side quest")
                || normalized.equals("mission")
                || normalized.startsWith("quest ")
                || normalized.startsWith("sidequest ")
                || normalized.startsWith("side quest ")
                || normalized.startsWith("got a quest")
                || normalized.startsWith("any quests")
                || normalized.startsWith("give me a quest")
                || normalized.startsWith("give us a quest");
    }

    private static ChatTarget resolveChatTargets(String raw, ServerPlayerEntity sender) {
        if (serverInstance == null || raw == null) {
            return ChatTarget.NONE;
        }
        List<ServerPlayerEntity> bots = BotEventHandler.getRegisteredBots(serverInstance);
        if (bots.isEmpty()) {
            return ChatTarget.NONE;
        }
        // Token matching + prompt extraction live in the pure, unit-tested ChatAddressing
        // resolver; this method only maps the returned name index / flags back onto the live bot
        // entities. A bot slot that is somehow null resolves as an empty name, which the resolver
        // can never match.
        List<String> names = new ArrayList<>(bots.size());
        for (ServerPlayerEntity bot : bots) {
            names.add(bot == null ? "" : bot.getName().getString());
        }
        List<String> humans = otherOnlineHumanNames(sender);
        java.util.Optional<ChatAddressing.Resolution> resolution = ChatAddressing.resolve(raw, names, humans);
        if (resolution.isEmpty()) {
            return ChatTarget.NONE;
        }
        ChatAddressing.Resolution resolved = resolution.get();
        if (resolved.otherAddressee()) {
            return new ChatTarget(List.of(), "", false, true, false);
        }
        // Soft group address: decided here, before the caller closes the ambient reply window or
        // pings every bot's quest handler, so a demoted line is exactly an unaddressed one.
        if (resolved.softBroadcast()) {
            boolean otherHumanOnline = !humans.isEmpty();
            boolean partyCanRoute = !otherHumanOnline && !resolved.prompt().isEmpty()
                    && canRouteSoftBroadcast(bots, sender);
            if (ChatAddressing.shouldDemoteSoftBroadcast(true, otherHumanOnline, partyCanRoute)) {
                return ChatTarget.NONE;
            }
        }
        List<ServerPlayerEntity> targets;
        if (resolved.broadcast()) {
            targets = new ArrayList<>(bots);
        } else {
            targets = new ArrayList<>();
            for (int idx : resolved.matchedNameIndices()) {
                targets.add(bots.get(idx));
            }
        }
        targets = dedupeTargetBots(targets);
        if (targets.isEmpty()) {
            return ChatTarget.NONE;
        }
        return new ChatTarget(targets, resolved.prompt(), resolved.broadcast(), false, resolved.softBroadcast());
    }

    /** Names of the online human players other than {@code sender} (bots excluded). */
    private static List<String> otherOnlineHumanNames(ServerPlayerEntity sender) {
        List<String> humans = new ArrayList<>();
        for (ServerPlayerEntity player : serverInstance.getPlayerManager().getPlayerList()) {
            if (player == null || player instanceof net.wcfcarolina13.Entity.createFakePlayer) {
                continue;
            }
            if (sender != null && player.getUuid().equals(sender.getUuid())) {
                continue;
            }
            humans.add(player.getName().getString());
        }
        return humans;
    }

    /** Whether the soul party path would route a soft broadcast from {@code sender} silently. */
    private static boolean canRouteSoftBroadcast(List<ServerPlayerEntity> bots, ServerPlayerEntity sender) {
        try {
            boolean partyEnabled = CONFIG == null || CONFIG.isSoulPartyEnabled();
            return net.wcfcarolina13.GameAI.souls.SoulGroupRouter.canRouteParty(bots, sender, partyEnabled);
        } catch (Throwable t) {
            // Don't let optional soul-communication wiring break chat: an unroutable soft
            // broadcast is simply plain chat.
            LOGGER.warn("SoulGroupRouter.canRouteParty threw; treating soft broadcast as unaddressed: {}", t.toString());
            return false;
        }
    }

    /**
     * Routes an unaddressed line through the sender's open DM follow-up window, when there is one,
     * no other human is online (the line may be for them -- the same check that demotes a soft
     * broadcast), its bot is online and registered, and the soul DM path accepts the line silently.
     */
    private static boolean tryRouteDmFollowUp(ServerPlayerEntity sender, String raw) {
        if (serverInstance == null || sender == null || raw == null || raw.isBlank()) {
            return false;
        }
        try {
            java.util.Optional<net.wcfcarolina13.GameAI.souls.SoulDmFollowUpWindow.Open> window =
                    net.wcfcarolina13.GameAI.souls.SoulRuntime.dmFollowUp(sender.getUuid());
            if (window.isEmpty() || !otherOnlineHumanNames(sender).isEmpty()) {
                return false;
            }
            ServerPlayerEntity bot = serverInstance.getPlayerManager().getPlayer(window.get().botId());
            if (bot == null || bot.isRemoved() || !BotEventHandler.isRegisteredBot(bot)) {
                return false;
            }
            return net.wcfcarolina13.GameAI.souls.SoulChatRouter.routeDmFollowUp(bot, sender, raw.trim(),
                    window.get().ageMs())
                    == net.wcfcarolina13.GameAI.souls.SoulChatRouter.RouteOutcome.CONSUMED;
        } catch (Throwable t) {
            // Don't let optional soul-communication wiring break chat.
            LOGGER.warn("DM follow-up routing threw; treating line as unaddressed: {}", t.toString());
            return false;
        }
    }

    private static List<ServerPlayerEntity> dedupeTargetBots(List<ServerPlayerEntity> bots) {
        if (bots == null || bots.isEmpty()) {
            return List.of();
        }
        Map<UUID, ServerPlayerEntity> deduped = new LinkedHashMap<>();
        for (ServerPlayerEntity bot : bots) {
            if (bot == null || bot.isRemoved()) {
                continue;
            }
            deduped.putIfAbsent(bot.getUuid(), bot);
        }
        return new ArrayList<>(deduped.values());
    }

    /**
     * Server thread (chat callback). One fren answers a how-to question from the Guide: the only
     * addressed bot, or for "Bots, ..." the nearest addressed bot in the sender's world. Any
     * player may ask; the answer goes to them alone and starts nothing.
     */
    private static boolean tryAnswerFromGuide(List<ServerPlayerEntity> routedBots, ServerPlayerEntity sender,
                                              String prompt) {
        if (sender == null || routedBots == null || routedBots.isEmpty()) {
            return false;
        }
        ServerPlayerEntity answerer = null;
        double best = Double.POSITIVE_INFINITY;
        for (ServerPlayerEntity bot : routedBots) {
            if (bot == null || bot.isRemoved()) {
                continue;
            }
            double d = bot.getEntityWorld() == sender.getEntityWorld()
                    ? bot.squaredDistanceTo(sender)
                    : Double.MAX_VALUE;
            if (answerer == null || d < best) {
                answerer = bot;
                best = d;
            }
        }
        if (answerer == null) {
            return false;
        }
        try {
            return net.wcfcarolina13.GameAI.services.GuideChatAnswerService.tryAnswer(answerer, sender, prompt);
        } catch (Throwable t) {
            // Never let the Guide answer break chat.
            LOGGER.warn("Guide answer threw; treating line as unanswered: {}", t.toString());
            return false;
        }
    }

    /** Players who already saw the AI-chat-off notice this session; cleared on disconnect and stop. */
    private static final Set<UUID> AI_CHAT_OFF_HINTED = ConcurrentHashMap.newKeySet();

    /**
     * Server thread (chat callback). A single bot was addressed by name, nothing answered and the
     * soul master switch is off: tell the sender once per session how to turn AI chat on. A plain
     * system notice like SoulChatRouter's, so neither the scripted nor the soul lane gates it.
     */
    private static void maybeSendAiChatOffHint(List<ServerPlayerEntity> routedBots, ChatTarget target,
                                               ServerPlayerEntity sender) {
        if (sender == null || routedBots == null || routedBots.size() != 1 || routedBots.get(0) == null) {
            return;
        }
        boolean soulMasterEnabled = net.wcfcarolina13.GameAI.souls.SoulRuntime.current()
                .map(net.wcfcarolina13.GameAI.souls.SoulRuntime::isMasterEnabled)
                .orElse(false);
        boolean show = net.wcfcarolina13.GameAI.llm.AiChatOffHintPolicy.shouldHint(
                !target.broadcast(),
                !target.prompt().isEmpty(),
                soulMasterEnabled,
                isLegacyChatAuthorized(sender, routedBots.get(0)),
                AI_CHAT_OFF_HINTED.contains(sender.getUuid()));
        if (show && AI_CHAT_OFF_HINTED.add(sender.getUuid())) {
            sender.sendMessage(net.minecraft.text.Text.literal(net.wcfcarolina13.GameAI.llm.AiChatOffHintPolicy.NOTICE), false);
        }
    }

    /**
     * Schedules a tick-based escape check for bots that spawn inside walls.
     * Uses the server tick event to check periodically without blocking.
     */
    private static void scheduleSpawnEscapeCheck(MinecraftServer server, ServerPlayerEntity bot) {
        SPAWN_ESCAPE_CHECKS.put(bot.getUuid(), new SpawnEscapeCheck());
    }

    /**
     * A hostile's projectile hit a bot that is running a task: pause the task (debounced) so the
     * IDLE branch can fight or flee. Same sequence as the AutoFace phantom pause. Server thread.
     */
    private static void pauseTaskForRangedHit(ServerPlayerEntity bot,
                                              Entity attacker,
                                              net.minecraft.entity.damage.DamageSource source) {
        net.minecraft.server.MinecraftServer server = bot.getCommandSource().getServer();
        if (server == null) {
            return;
        }
        long now = server.getTicks();
        String taskName = net.wcfcarolina13.GameAI.services.TaskService.getActiveTaskName(bot.getUuid()).orElse(null);
        if (taskName == null) {
            return; // no task, nothing to pause and nothing worth a line
        }
        boolean projectile = source.isIn(net.minecraft.registry.tag.DamageTypeTags.IS_PROJECTILE);
        double distance = Math.sqrt(attacker.squaredDistanceTo(bot));
        String typeId = net.minecraft.entity.EntityType.getId(attacker.getType()).toString();
        String skip = net.wcfcarolina13.GameAI.services.RangedThreatPausePolicy.skipReason(
                taskName,
                true,
                projectile,
                distance,
                net.wcfcarolina13.GameAI.services.RangedThreatPausePolicy.pausedRecently(bot.getUuid(), now));
        if (skip == null) {
            net.wcfcarolina13.Entity.AutoFaceEntity.isBotMoving = false;
            net.wcfcarolina13.Entity.AutoFaceEntity.setBotExecutingTask(false);
            net.wcfcarolina13.GameAI.services.BotFleeService.captureInterruptedSurvival(bot);
            // Arms the resume before the pause so a worker finishing in between cannot lose it.
            if (net.wcfcarolina13.GameAI.services.SkillResumeService.pauseWithAutoResume(bot,
                    () -> net.wcfcarolina13.GameAI.skills.SkillManager.requestSkillPause(
                            bot, net.wcfcarolina13.GameAI.services.RangedThreatPausePolicy.PAUSE_MESSAGE))) {
                net.wcfcarolina13.GameAI.services.RangedThreatPausePolicy.notePause(bot.getUuid(), now);
                LOGGER.info("Bot {} paused task for ranged hit: shooter={} ranged={} distance={}",
                        bot.getName().getString(),
                        typeId,
                        net.wcfcarolina13.GameAI.services.RangedThreatPausePolicy.isRangedShooter(typeId),
                        String.format(java.util.Locale.ROOT, "%.1f", distance));
                return;
            }
            skip = "pause-refused";
        }
        if (net.wcfcarolina13.GameAI.services.RangedThreatPausePolicy.claimSkipLog(bot.getUuid(), now)) {
            Entity direct = source.getSource();
            LOGGER.info("Bot {} hostile hit did not pause task: reason={} task={} attacker={} source={} damageType={} projectile={} distance={}",
                    bot.getName().getString(),
                    skip,
                    taskName,
                    typeId,
                    direct == null ? "none" : net.minecraft.entity.EntityType.getId(direct.getType()).toString(),
                    source.getTypeRegistryEntry().getIdAsString(),
                    projectile,
                    String.format(java.util.Locale.ROOT, "%.1f", distance));
        }
    }
    
    /**
     * Fires the crying emote on nearby companion bots when a real player or a
     * tamed pet dies. Real-player check excludes registered bots so a bot's
     * own death doesn't make the rest of the squad cry (death already has its
     * own dialogue path). Tamed-pet check uses {@link net.minecraft.entity.passive.TameableEntity}
     * so any owned wolf/cat/parrot/etc. counts.
     */
    private static void triggerNearbyBotCryingForDeath(net.minecraft.entity.LivingEntity dead) {
        if (dead == null || dead.getEntityWorld() == null) return;
        boolean isRealPlayer = dead instanceof ServerPlayerEntity sp
                && !BotEventHandler.isRegisteredBot(sp);
        boolean isTamedPet = dead instanceof net.minecraft.entity.passive.TameableEntity tame
                && tame.getOwner() != null;
        if (!isRealPlayer && !isTamedPet) return;
        if (!(dead.getEntityWorld() instanceof net.minecraft.server.world.ServerWorld serverWorld)) return;

        double radius = isRealPlayer ? 32.0D : 16.0D;
        double radiusSq = radius * radius;
        for (ServerPlayerEntity bot : net.wcfcarolina13.GameAI.services.BotRegistry
                .getPlayers(serverWorld.getServer())) {
            if (bot == dead) continue;
            if (bot.getEntityWorld() != serverWorld) continue;
            if (bot.squaredDistanceTo(dead) > radiusSq) continue;
            if (!net.wcfcarolina13.GameAI.services.EntityVisibilityUtil.canSee(bot, dead)) continue;
            net.wcfcarolina13.GameAI.services.EmotecraftBridge.playEmote(
                    bot, net.wcfcarolina13.GameAI.services.EmotecraftBridge.EmoteId.CRYING);
        }
    }

    /**
     * Returns {@code true} if the given dead entity is a high-value hostile whose
     * defeat by the commander warrants a celebratory clap from nearby bots.
     */
    private static boolean isCelebrationWorthyKill(net.minecraft.entity.LivingEntity dead) {
        if (dead == null) return false;
        return dead instanceof net.minecraft.entity.boss.WitherEntity
                || dead instanceof net.minecraft.entity.boss.dragon.EnderDragonEntity
                || dead instanceof net.minecraft.entity.mob.WardenEntity
                || dead instanceof net.minecraft.entity.mob.ElderGuardianEntity
                || dead instanceof net.minecraft.entity.mob.RavagerEntity;
    }

    /**
     * Plays the {@code CLAP} emote on every registered bot within 24 blocks of the
     * killer that has line-of-sight. No voice line — pure body language.
     */
    private static void triggerNearbyBotClappingForKill(ServerPlayerEntity killer,
                                                        net.minecraft.entity.LivingEntity dead) {
        if (killer == null || dead == null) return;
        if (!(killer.getEntityWorld() instanceof net.minecraft.server.world.ServerWorld serverWorld)) return;
        double radiusSq = 24.0D * 24.0D;
        for (ServerPlayerEntity bot : net.wcfcarolina13.GameAI.services.BotRegistry
                .getPlayers(serverWorld.getServer())) {
            if (bot == killer) continue;
            if (bot.getEntityWorld() != serverWorld) continue;
            if (bot.squaredDistanceTo(killer) > radiusSq) continue;
            if (!net.wcfcarolina13.GameAI.services.EntityVisibilityUtil.canSee(bot, killer)) continue;
            net.wcfcarolina13.GameAI.services.EmotecraftBridge.playEmote(
                    bot, net.wcfcarolina13.GameAI.services.EmotecraftBridge.EmoteId.CLAP);
        }
    }

    /** Server tick: saves the config at most once per coalescing window after accepted preference changes. */
    private static void flushPreferenceSaves() {
        if (CONFIG != null && PREFERENCE_GATE.flushDue(System.currentTimeMillis())) {
            CONFIG.save();
        }
    }

    /**
     * Processes pending spawn escape checks. Called every server tick.
     */
    private static void processSpawnEscapeChecks(MinecraftServer server) {
        if (SPAWN_ESCAPE_CHECKS.isEmpty()) {
            return;
        }
        
        SPAWN_ESCAPE_CHECKS.entrySet().removeIf(entry -> {
            UUID botId = entry.getKey();
            SpawnEscapeCheck check = entry.getValue();
            
            ServerPlayerEntity bot = (ServerPlayerEntity) server.getPlayerManager().getPlayer(botId);
            if (bot == null || bot.isRemoved()) {
                return true; // Remove check - bot is gone
            }
            
            check.ticksWaited++;
            
            // Start checking after 20 ticks (1 second) to let spawn complete
            if (check.ticksWaited < 20) {
                return false; // Keep checking
            }
            
            // Try escape every 10 ticks (0.5 seconds)
            if ((check.ticksWaited - 20) % 10 == 0 && check.attemptsRemaining > 0) {
                check.attemptsRemaining--;
                int attemptNum = 5 - check.attemptsRemaining;
                
                if (BotEventHandler.checkAndEscapeSuffocation(bot)) {
                    LOGGER.info("Bot {} escaped suffocation on attempt {}", bot.getName().getString(), attemptNum);
                    return true; // Success - remove check
                }
                
                if (check.attemptsRemaining == 0) {
                    LOGGER.warn("Bot {} failed to escape after 5 attempts", bot.getName().getString());
                    return true; // Give up - remove check
                }
            }
            
            // Stop after 70 ticks (3.5 seconds) total
            if (check.ticksWaited > 70) {
                return true; // Timeout - remove check
            }
            
            return false; // Keep checking
        });
    }

    /**
     * {@code broadcast} is true only when {@code bots} was resolved via the "bots"/"all bots"
     * keyword branch in {@link #resolveChatTargets} -- never for an explicit single-bot name
     * match, even when the server happens to have exactly one registered bot. Consumers that must
     * distinguish "explicitly addressed one bot" from "broadcast keyword that resolved to one
     * bot" (e.g. the exclusive soul-communication router) key off this flag rather than
     * {@code bots.size()} alone. A soft group address ("hey everyone") also sets {@code broadcast},
     * with {@code softBroadcast} marking it -- only ever present when the soul party path can
     * route it; otherwise {@link #resolveChatTargets} has already demoted it to {@link #NONE}.
     * {@code otherAddressee} marks a line addressed to another online human (no bots).
     */
    private record ChatTarget(List<ServerPlayerEntity> bots, String prompt, boolean broadcast,
                              boolean otherAddressee, boolean softBroadcast) {
        /** Unaddressed: no bot targets, not another human's line. */
        static final ChatTarget NONE = new ChatTarget(List.of(), "", false, false, false);
    }
}
