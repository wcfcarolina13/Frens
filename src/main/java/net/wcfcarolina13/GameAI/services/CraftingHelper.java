package net.wcfcarolina13.GameAI.services;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.ChestBlock;
import net.minecraft.entity.ItemEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.inventory.DoubleInventory;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.recipe.RecipeEntry;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.registry.Registries;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.wcfcarolina13.ChatUtils.ChatUtils;
import net.wcfcarolina13.Entity.LookController;
import net.wcfcarolina13.PlayerUtils.MiningTool;
import net.wcfcarolina13.GameAI.BotActions;
import net.wcfcarolina13.GameAI.services.MovementService;
import net.wcfcarolina13.GameAI.services.BlockInteractionService;
import net.wcfcarolina13.GameAI.services.ReturnBaseStuckService;
import net.wcfcarolina13.GameAI.services.construction.ScaffoldService;
import net.wcfcarolina13.GameAI.services.supply.CraftSupplyNeedPolicy;
import net.wcfcarolina13.GameAI.services.supply.SupplyBundlePromptPolicy;
import net.wcfcarolina13.GameAI.services.supply.SupplyServerHop;
import net.wcfcarolina13.GameAI.services.supply.SupplyWithdrawalPolicy;
import net.wcfcarolina13.GameAI.services.supply.SupplyWithdrawals;
import net.wcfcarolina13.GameAI.skills.SkillPreferences;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.List;
import net.wcfcarolina13.PlayerUtils.BundleReachPolicy;
import net.wcfcarolina13.PlayerUtils.InventoryIterator;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Minimal crafting helper focused on basic block crafts (starting with crafting tables).
 */
public final class CraftingHelper {

    private static final Logger LOGGER = LoggerFactory.getLogger("crafting-helper");
    private static final Identifier CRAFTING_TABLE_ID = Identifier.of("minecraft", "crafting_table");
    private static final Identifier WHITE_WOOL_RECIPE_ID = Identifier.of("minecraft", "white_wool");
    private static final double STATION_REACH_SQ = 4.5D * 4.5D; // mimic player interact range
    private static final double COMMANDER_LOOK_RANGE = 24.0D;
    private static final int CHEST_SEARCH_RADIUS = 10;
    private static final int CHEST_OFFLOAD_SEARCH_RADIUS = 18;
    private static final int CHEST_OFFLOAD_SEARCH_YSPAN = 6;
    private static final Set<Item> CHEAP_MOB_DROPS = Set.of(
            Items.ROTTEN_FLESH,
            Items.BONE,
            Items.STRING,
            Items.SPIDER_EYE,
            Items.FEATHER,
            Items.LEATHER
    );
    private static final Set<Item> CHEAP_BLOCKS = Set.of(
            Items.DIRT,
            Items.COARSE_DIRT,
            Items.ROOTED_DIRT,
            Items.GRAVEL,
            Items.SAND,
            Items.RED_SAND,
            Items.COBBLESTONE,
            Items.COBBLED_DEEPSLATE,
            Items.BLACKSTONE,
            Items.CRAFTING_TABLE,
            // Boats — deposited to chest or jettisoned when inventory is full
            Items.OAK_BOAT, Items.SPRUCE_BOAT, Items.BIRCH_BOAT, Items.JUNGLE_BOAT,
            Items.ACACIA_BOAT, Items.DARK_OAK_BOAT, Items.MANGROVE_BOAT, Items.CHERRY_BOAT,
            Items.BAMBOO_RAFT,
            Items.OAK_CHEST_BOAT, Items.SPRUCE_CHEST_BOAT, Items.BIRCH_CHEST_BOAT,
            Items.JUNGLE_CHEST_BOAT, Items.ACACIA_CHEST_BOAT, Items.DARK_OAK_CHEST_BOAT,
            Items.MANGROVE_CHEST_BOAT, Items.CHERRY_CHEST_BOAT, Items.BAMBOO_CHEST_RAFT
    );
    private static final double MAX_REMEMBERED_TABLE_DIST_SQ = 140.0D * 140.0D;
    private static final Map<UUID, WorldPos> LAST_KNOWN_CRAFTING_TABLE = new java.util.concurrent.ConcurrentHashMap<>();

    // Cooldown after failing to reach a crafting table — prevents cascade of 6-second blocking
    // attempts when multiple tool provisions all try to reach the same unreachable table.
    // It holds the failed table's position, so only that table is skipped: another table out of
    // reach is still walked to (finding 13, 1.1.274).
    private record ReachFail(long posLong, long atMs) { }
    private static final Map<UUID, ReachFail> CRAFT_TABLE_REACH_FAILURE = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long CRAFT_TABLE_FAILURE_COOLDOWN_MS = 30_000L;

    // Message cooldown — prevents 15+ identical "I need a crafting table" messages per second
    // when multiple tool provisions all fail in quick succession.
    private static final Map<UUID, Long> CRAFT_TABLE_MSG_COOLDOWN = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long CRAFT_TABLE_MSG_COOLDOWN_MS = 30_000L;
    // When a server-thread ensureCraftingStation gives up instead of walking, the one INFO line the
    // field checklist greps, at most once per bot per CraftingStationPolicy.DECLINE_LOG_INTERVAL_MS.
    // Like the cooldown maps above it has no lifecycle hook: one entry per bot, dropped when a
    // server-thread call finds or places a table in reach.
    private static final Map<UUID, Long> CRAFT_STATION_DECLINE_LOGGED = new ConcurrentHashMap<>();
    // Separate cooldown for the "I don't know how to craft X" message. Evicted for a bot
    // as soon as any craftGeneric call succeeds, so the map does not grow unbounded.
    private static final Map<UUID, Long> UNKNOWN_CRAFT_MSG_COOLDOWN = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long UNKNOWN_CRAFT_MSG_COOLDOWN_MS = 30_000L;
    // A player's /bot craft gets the same line at most once per 30 s per bot and item name
    // (finding 7, 1.1.274), keyed CraftingStationPolicy.unknownCraftKey; evicted with the map above.
    private static final Map<String, Long> UNKNOWN_CRAFT_EXPLICIT_MSG = new ConcurrentHashMap<>();
    // A server-thread craft refused for a full pack with nothing cheap to drop (makeRoomForOutput):
    // its chat line at most once per bot per CraftingStationPolicy.DECLINE_LOG_INTERVAL_MS.
    private static final Map<UUID, Long> CRAFT_FULL_PACK_LINE = new ConcurrentHashMap<>();
    // Set when makeRoomForOutput refuses a craft for a full pack; cleared by a caller right before a
    // sub-craft it then judges, so a refused stick craft is not read as missing sticks. Refusals only
    // happen on the server thread, and the caller reads the flag on that same thread.
    private static final ThreadLocal<Boolean> LAST_CRAFT_REFUSED_FULL_PACK = ThreadLocal.withInitial(() -> Boolean.FALSE);
    /**
     * Quiet mode for an automatic craft (the idle stone upgrade): craft lines go to the log, not
     * chat (finding 58, 1.1.279). Set and cleared by {@link #craftQuietlyKeeping}; the idle tick and
     * its crafts run synchronously on one thread, so a ThreadLocal reaches every nested line.
     */
    private static final ThreadLocal<Boolean> QUIET = ThreadLocal.withInitial(() -> Boolean.FALSE);
    // Set while ensureCraftingStation re-enters itself to use a table a nested craft placed (one re-entry).
    private static final ThreadLocal<Boolean> NESTED_TABLE_RECHECK = ThreadLocal.withInitial(() -> Boolean.FALSE);
    /** What the rest of the idle upgrade batch still needs; the make-room drop keeps it (finding 57). */
    private static final ThreadLocal<StoneUpgradePolicy.BatchReserve> BATCH_RESERVE =
            ThreadLocal.withInitial(() -> StoneUpgradePolicy.BatchReserve.NONE);

    // Cooldown after crafting a new table — prevents spam-crafting when placement/reach keeps failing.
    private static final Map<UUID, Long> CRAFT_TABLE_CRAFT_COOLDOWN = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long CRAFT_TABLE_CRAFT_COOLDOWN_MS = 60_000L;
    // Deadline after a table craft that failed for want of planks (CraftingStationPolicy.mayTryTableCraft,
    // TABLE_NO_PLANKS_RETRY_MS): until then a call without the planks skips the craft and its chest
    // pulls, which a pull that found nothing does not pause (CraftChestPullPolicy.shouldPause).
    private static final Map<UUID, Long> TABLE_CRAFT_NO_PLANKS_UNTIL = new java.util.concurrent.ConcurrentHashMap<>();

    // Chest pulls (withdrawFromNearbyChests). A pull the owner's decision ended, or that found the
    // owner away, and that got nothing and holds nothing pauses that material for the bot
    // (CraftChestPullPolicy.shouldPause, PAUSE_MS), keyed "<bot uuid>|<material>".
    // Both are cleared at SERVER_STOPPED by resetSession(); they are also hints with wall-clock
    // deadlines — a pause ends after PAUSE_MS, a held ticket is forgotten after the facade's ticket
    // lifetime — and at most one entry per bot (per material for pauses).
    private static final Map<String, Long> CHEST_PULL_PAUSED_UNTIL = new ConcurrentHashMap<>();
    // The chest and item a bot's open supply ticket is about (a prompt not yet answered, or a yes
    // the bot has not reached yet). While the prompt is open the facade answers an ask about
    // anything else with OTHER_REQUEST_PENDING, and a yes lapses unspent after its grant lifetime,
    // so the next pull asks this chest and item first.
    private static final Map<UUID, PendingPull> CHEST_PULL_PENDING = new ConcurrentHashMap<>();
    // How long a worker waits for the server thread to list chest stacks before pulling nothing.
    private static final long CHEST_PULL_SCAN_HOP_MS = 2_500L;
    private static final int LOCAL_PLACEMENT_RELOCATION_RADIUS = 4;
    private static final int UTILITY_PLACEMENT_REJECTION_SAMPLE_LIMIT = 3;
    private static final Set<net.minecraft.block.Block> SOFT_PLACEMENT_BLOCKS = Set.of(
            Blocks.SNOW,
            Blocks.SNOW_BLOCK,
            Blocks.GRASS_BLOCK,
            Blocks.DIRT_PATH,
            Blocks.GRAVEL,
            Blocks.SAND,
            Blocks.RED_SAND,
            Blocks.SHORT_GRASS,
            Blocks.TALL_GRASS,
            Blocks.FERN,
            Blocks.LARGE_FERN,
            Blocks.LEAF_LITTER
    );

    private record WorldPos(net.minecraft.registry.RegistryKey<net.minecraft.world.World> worldKey, BlockPos pos) {}
    static record PreparedPlacement(BlockPos placePos,
                                    BlockPos standPos,
                                    boolean carvedPocket,
                                    boolean relocated,
                                    String detail) {}
    private static final class PlacementAttemptLog {
        private final String label;
        private final BlockPos origin;
        private final Map<String, Integer> rejectionCounts = new LinkedHashMap<>();
        private final List<String> rejectionSamples = new ArrayList<>();
        private int clearedCells;
        private BlockPos relocationStand;
        private boolean emitted;

        private PlacementAttemptLog(String label, BlockPos origin) {
            this.label = label;
            this.origin = origin == null ? null : origin.toImmutable();
        }

        private void reject(BlockPos pos, String reason) {
            if (reason == null || reason.isBlank()) {
                reason = "unknown";
            }
            rejectionCounts.merge(reason, 1, Integer::sum);
            if (pos != null && rejectionSamples.size() < UTILITY_PLACEMENT_REJECTION_SAMPLE_LIMIT) {
                rejectionSamples.add(pos.toShortString() + ":" + reason);
            }
        }

        private void noteClearedCell() {
            clearedCells++;
        }

        private void noteRelocation(BlockPos stand) {
            if (stand != null) {
                relocationStand = stand.toImmutable();
            }
        }

        private void flush(String outcome, PreparedPlacement prepared, BlockPos botPos, boolean warnOnFailure) {
            flush(outcome, prepared, botPos, warnOnFailure, false);
        }

        /**
         * @param atDebug write the summary at DEBUG whatever its usual level: a server-thread miss,
         *                which a caller may retry every second
         */
        private void flush(String outcome, PreparedPlacement prepared, BlockPos botPos, boolean warnOnFailure, boolean atDebug) {
            if (emitted) {
                return;
            }
            emitted = true;
            boolean interesting = !rejectionCounts.isEmpty()
                    || clearedCells > 0
                    || relocationStand != null
                    || warnOnFailure;
            if (!interesting) {
                return;
            }
            String place = prepared != null && prepared.placePos() != null ? prepared.placePos().toShortString() : "none";
            String stand = prepared != null && prepared.standPos() != null ? prepared.standPos().toShortString() : "none";
            String bot = botPos != null ? botPos.toShortString() : "unknown";
            String relocation = relocationStand != null ? relocationStand.toShortString() : "none";
            if (atDebug) {
                LOGGER.debug("Utility placement summary [{}]: outcome={} origin={} bot={} place={} stand={} relocation={} clearedCells={} rejectionCounts={} samples={}",
                        label,
                        outcome,
                        origin == null ? "unknown" : origin.toShortString(),
                        bot,
                        place,
                        stand,
                        relocation,
                        clearedCells,
                        rejectionCounts,
                        rejectionSamples);
                return;
            }
            if (warnOnFailure) {
                LOGGER.warn("Utility placement summary [{}]: outcome={} origin={} bot={} place={} stand={} relocation={} clearedCells={} rejectionCounts={} samples={}",
                        label,
                        outcome,
                        origin == null ? "unknown" : origin.toShortString(),
                        bot,
                        place,
                        stand,
                        relocation,
                        clearedCells,
                        rejectionCounts,
                        rejectionSamples);
                return;
            }
            LOGGER.info("Utility placement summary [{}]: outcome={} origin={} bot={} place={} stand={} relocation={} clearedCells={} rejectionCounts={} samples={}",
                    label,
                    outcome,
                    origin == null ? "unknown" : origin.toShortString(),
                    bot,
                    place,
                    stand,
                    relocation,
                    clearedCells,
                    rejectionCounts,
                    rejectionSamples);
        }
    }

    private CraftingHelper() {
    }

    /**
     * A player's own {@code /bot craft} in progress, keyed by bot: its table and materials lines
     * skip the 30 s throttle (once per call instead), its unknown-item line is throttled per item
     * name instead of per bot, and it ends with "I couldn't craft X." when
     * it made nothing and said nothing. Skill sub-step and server-thread crafts never register.
     */
    private static final class ExplicitCraftCall {
        final ServerCommandSource source;
        volatile boolean saidAnything;
        volatile boolean saidTableLine;

        ExplicitCraftCall(ServerCommandSource source) {
            this.source = source;
        }
    }

    private static final Map<UUID, ExplicitCraftCall> EXPLICIT_CRAFTS = new ConcurrentHashMap<>();

    private static ExplicitCraftCall explicitCall(ServerPlayerEntity bot) {
        return bot == null ? null : EXPLICIT_CRAFTS.get(bot.getUuid());
    }

    private static boolean isExplicitSource(ServerCommandSource source) {
        for (ExplicitCraftCall call : EXPLICIT_CRAFTS.values()) {
            if (call.source == source) {
                return true;
            }
        }
        return false;
    }

    /** Every craft line to the player goes through here, so an explicit craft knows it answered. */
    private static void say(ServerCommandSource source, String msg) {
        sayTo(source, msg, false);
    }

    /**
     * A line that reaches the owner even during a quiet craft: the full-pack refusal, already
     * throttled to once per 30 s per bot, so a bot whose pack is full does not silently never
     * upgrade its tools.
     */
    private static void sayEvenIfQuiet(ServerCommandSource source, String msg) {
        sayTo(source, msg, true);
    }

    private static void sayTo(ServerCommandSource source, String msg, boolean ignoreQuiet) {
        if (source == null) return;
        if (!ignoreQuiet && CraftingStationPolicy.chatSuppressed(QUIET.get(), isExplicitSource(source))) {
            LOGGER.info("craft (quiet): {}", msg);
            return;
        }
        ChatUtils.sendSystemMessage(source, msg);
        for (ExplicitCraftCall call : EXPLICIT_CRAFTS.values()) {
            if (call.source == source) {
                call.saidAnything = true;
            }
        }
    }

    /**
     * A player's {@code /bot craft}: {@link #craftGeneric}, but its failure lines are never held
     * back by the throttle an earlier automatic craft armed, and a craft that made nothing and
     * said nothing still answers once.
     */
    public static int craftGenericForPlayer(ServerCommandSource source,
                                            ServerPlayerEntity bot,
                                            ServerPlayerEntity commander,
                                            String item,
                                            int amount,
                                            String materialPreference) {
        if (bot == null) {
            return craftGeneric(source, bot, commander, item, amount, materialPreference);
        }
        UUID botId = bot.getUuid();
        ExplicitCraftCall call = new ExplicitCraftCall(source);
        EXPLICIT_CRAFTS.put(botId, call);
        int crafted;
        try {
            crafted = craftGeneric(source, bot, commander, item, amount, materialPreference);
        } finally {
            EXPLICIT_CRAFTS.remove(botId, call);
        }
        if (CraftingStationPolicy.needsFallbackLine(crafted, call.saidAnything, TaskService.isAbortRequested(botId))) {
            say(source, CraftingStationPolicy.fallbackLine(item));
        }
        return crafted;
    }

    /**
     * Send a crafting-table-needed (or materials) line: for an automatic craft at most once per
     * cooldown period per bot, for a player's own craft once per call (see
     * {@link CraftingStationPolicy#shouldSendTableLine}).
     */
    private static void sendCraftTableNeededOnce(ServerPlayerEntity bot, ServerCommandSource source, String msg) {
        if (bot == null || source == null) return;
        ExplicitCraftCall call = explicitCall(bot);
        if (CraftingStationPolicy.chatSuppressed(QUIET.get(), call != null)) {
            // Quiet: log only, and leave the throttle alone so it does not hold a later line back.
            LOGGER.info("craft (quiet) {}: {}", bot.getName().getString(), msg);
            return;
        }
        Long last = CRAFT_TABLE_MSG_COOLDOWN.get(bot.getUuid());
        long now = System.currentTimeMillis();
        boolean cooldownActive = last != null && (now - last) < CRAFT_TABLE_MSG_COOLDOWN_MS;
        if (!CraftingStationPolicy.shouldSendTableLine(call != null, call != null && call.saidTableLine, cooldownActive,
                QUIET.get())) {
            return;
        }
        if (call != null) {
            call.saidTableLine = true;
            call.saidAnything = true;
        }
        CRAFT_TABLE_MSG_COOLDOWN.put(bot.getUuid(), now);
        say(source, msg);
    }

    /**
     * A usable table was found: clear the table-line throttle, but only during a player's own craft
     * ({@link CraftingStationPolicy#mayClearTableLineCooldown}). An automatic craft keeps its 30 s.
     */
    private static void clearTableLineCooldown(ServerPlayerEntity bot) {
        if (bot != null && CraftingStationPolicy.mayClearTableLineCooldown(explicitCall(bot) != null)) {
            CRAFT_TABLE_MSG_COOLDOWN.remove(bot.getUuid());
        }
    }

    /**
     * Send an "I don't know how to craft X" message at most once per cooldown period per bot; for a
     * player's own craft, once per cooldown per bot and item name, and a held-back line still
     * counts as an answer so the "I couldn't craft X." fallback does not replace it.
     */
    private static void sendUnknownCraftNameOnce(ServerPlayerEntity bot, ServerCommandSource source, String item) {
        if (source == null) return;
        String label = (item == null || item.isBlank()) ? "that" : item.replace('_', ' ').trim();
        String msg = "I don't know how to craft " + label + ".";
        if (bot == null) {
            say(source, msg);
            return;
        }
        long now = System.currentTimeMillis();
        ExplicitCraftCall call = explicitCall(bot);
        if (call != null) {
            String key = CraftingStationPolicy.unknownCraftKey(bot.getUuidAsString(), label);
            if (LogThrottle.due(UNKNOWN_CRAFT_EXPLICIT_MSG, key, now, UNKNOWN_CRAFT_MSG_COOLDOWN_MS)) {
                say(source, msg);
            } else {
                call.saidAnything = true;
            }
            return;
        }
        Long last = UNKNOWN_CRAFT_MSG_COOLDOWN.get(bot.getUuid());
        if (last != null && (now - last) < UNKNOWN_CRAFT_MSG_COOLDOWN_MS) return;
        UNKNOWN_CRAFT_MSG_COOLDOWN.put(bot.getUuid(), now);
        say(source, msg);
    }

    /** Registry path of an item, e.g. "oak_planks", for use in missing-material messages. */
    private static String itemLabel(Item item) {
        if (item == null) return "item";
        Identifier id = Registries.ITEM.getId(item);
        return id == null ? "item" : id.getPath();
    }

    /**
     * Emit a "Can't craft X: need N more Y" line built from needed/have maps. Falls back to
     * {@code fallback} when nothing actually reads as missing.
     */
    private static void reportMissing(ServerCommandSource source,
                                      String thing,
                                      Map<String, Integer> needed,
                                      Map<String, Integer> have,
                                      String fallback) {
        if (source == null) return;
        String msg = CraftingRequirementsPolicy.format(thing, CraftingRequirementsPolicy.missing(needed, have));
        say(source, msg.isEmpty() ? fallback : msg);
    }

    /**
     * Crafts tables from planks as a sub-step of ensureCraftingStation (the only caller). It is
     * quiet exactly when the station call is: a strict tool craft answers with its own shortfall
     * line, so the table must not add a second one, while a non-strict craft or an automatic one
     * needs the planks line here, because the table line after it would name the wrong blocker.
     * Later table lines in the same call are held back by the once-per-call / cooldown throttle.
     */
    public static boolean craftCraftingTable(ServerCommandSource source, ServerPlayerEntity bot, ServerPlayerEntity commander, int amountRequested, boolean quiet) {
        if (bot == null || source == null) {
            return false;
        }
        MinecraftServer server = source.getServer();
        if (server == null) {
            return false;
        }

        int crafts = craftWithPlanks(bot, source, commander, CRAFTING_TABLE_ID, 4, Items.CRAFTING_TABLE, amountRequested, quiet, false);
        if (crafts > 0) {
            LOGGER.info("Crafted {} crafting table(s) for a station sub-step", crafts);
            return true;
        }
        return false;
    }

    public static int craftGeneric(ServerCommandSource source,
                                   ServerPlayerEntity bot,
                                   ServerPlayerEntity commander,
                                   String item,
                                   int amount,
                                   String materialPreference) {
        // The commander for the plank sub-step's recipe gate (ensurePlanksFromLogs has no commander argument).
        ServerPlayerEntity previousCommander = CRAFT_COMMANDER.get();
        CRAFT_COMMANDER.set(commander);
        int crafted;
        try {
            crafted = craftGenericInternal(source, bot, commander, item, amount, materialPreference);
        } finally {
            if (previousCommander == null) {
                CRAFT_COMMANDER.remove();
            } else {
                CRAFT_COMMANDER.set(previousCommander);
            }
        }
        if (crafted > 0 && bot != null) {
            // Any successful craft clears the unknown-name message cooldown for this bot,
            // which is also the only eviction path for that map.
            UNKNOWN_CRAFT_MSG_COOLDOWN.remove(bot.getUuid());
            String prefix = CraftingStationPolicy.unknownCraftKey(bot.getUuidAsString(), "");
            UNKNOWN_CRAFT_EXPLICIT_MSG.keySet().removeIf(k -> k.startsWith(prefix));
        }
        return crafted;
    }

    /**
     * An automatic craft (the idle stone upgrade): {@link #craftGeneric} in quiet mode, its lines go
     * to the log only, and while it runs the make-room drop also keeps {@code keep}, what the rest
     * of the batch still needs. Both are cleared again when it returns.
     */
    public static int craftQuietlyKeeping(ServerCommandSource source,
                                          ServerPlayerEntity bot,
                                          ServerPlayerEntity commander,
                                          String item,
                                          String materialPreference,
                                          StoneUpgradePolicy.BatchReserve keep) {
        Boolean previousQuiet = QUIET.get();
        StoneUpgradePolicy.BatchReserve previousKeep = BATCH_RESERVE.get();
        QUIET.set(Boolean.TRUE);
        BATCH_RESERVE.set(keep == null ? StoneUpgradePolicy.BatchReserve.NONE : keep);
        try {
            return craftGeneric(source, bot, commander, item, 1, materialPreference);
        } finally {
            QUIET.set(previousQuiet);
            BATCH_RESERVE.set(previousKeep);
        }
    }

    private static int craftGenericInternal(ServerCommandSource source,
                                            ServerPlayerEntity bot,
                                            ServerPlayerEntity commander,
                                            String item,
                                            int amount,
                                            String materialPreference) {
        // "stone_axe", "wood pickaxe", "minecraft:golden_hoe" -> generic tool + material family.
        // A material named in the item wins over the separate preference argument.
        CraftRequestNamePolicy.Parsed parsed = CraftRequestNamePolicy.parse(item);
        String normalized = parsed.genericName();
        boolean strictMaterial = parsed.hasMaterial();
        String effectiveMaterial = materialPreference;
        if (strictMaterial) {
            if (materialPreference != null && !materialPreference.isBlank()
                    && !materialPreference.equalsIgnoreCase(parsed.material())) {
                LOGGER.info("Craft '{}': material '{}' in the item name overrides preference '{}'",
                        item, parsed.material(), materialPreference);
            }
            effectiveMaterial = parsed.material();
            if ("netherite".equals(effectiveMaterial)) {
                if (source != null) say(source, "Netherite tools aren't crafted. They're upgraded from diamond ones at a smithing table.");
                return 0;
            }
        }
        if (normalized.endsWith("_planks")) {
            Item target = Registries.ITEM.get(Identifier.of("minecraft", normalized));
            return craftPlanks(bot, source, commander, amount, target);
        }
        // Iron, golden and diamond armour (backlog 1217); netherite is a smithing upgrade.
        if (ArmorCraftPolicy.isNetheriteArmor(normalized)) {
            if (source != null) say(source, "Netherite armor isn't crafted. It's upgraded from diamond armor at a smithing table with a netherite ingot and an upgrade template.");
            return 0;
        }
        ArmorCraftPolicy.Piece armorPiece = ArmorCraftPolicy.piece(normalized);
        if (armorPiece != null) {
            return craftMetalArmor(bot, source, commander, amount,
                    Registries.ITEM.get(Identifier.of(armorPiece.itemId())),
                    Registries.ITEM.get(Identifier.of(armorPiece.materialId())),
                    armorPiece.perPiece());
        }
        return switch (normalized) {
            case "crafting_table" -> craftWithPlanks(bot, source, commander, CRAFTING_TABLE_ID, 4, Items.CRAFTING_TABLE, amount, false, true);
            case "sticks", "stick" -> craftSticks(bot, source, commander, amount);
            case "torch", "torches" -> craftTorches(bot, source, commander, amount);
            case "door", "doors" -> craftDoor(bot, source, commander, amount);
            case "fence", "fences" -> craftFence(bot, source, commander, amount);
            case "saddle" -> craftSaddle(bot, source, commander, amount);
            case "lead", "leads" -> craftLead(bot, source, commander, amount);
            case "bundle", "bundles" -> craftBundle(bot, source, commander, amount);
            case "leather" -> craftLeather(bot, source, commander, amount);
            case "leather_helmet" -> craftLeatherArmor(bot, source, commander, amount, Items.LEATHER_HELMET, 5);
            case "leather_chestplate" -> craftLeatherArmor(bot, source, commander, amount, Items.LEATHER_CHESTPLATE, 8);
            case "leather_leggings" -> craftLeatherArmor(bot, source, commander, amount, Items.LEATHER_LEGGINGS, 7);
            case "leather_boots" -> craftLeatherArmor(bot, source, commander, amount, Items.LEATHER_BOOTS, 4);
            case "carrot_on_a_stick" -> craftCarrotOnStick(bot, source, commander, amount);
            case "warped_fungus_on_a_stick" -> craftWarpedFungusOnStick(bot, source, commander, amount);
            case "axe" -> craftToolForRequest(bot, source, commander, amount, ToolKind.AXE, effectiveMaterial, strictMaterial);
            case "shovel" -> craftToolForRequest(bot, source, commander, amount, ToolKind.SHOVEL, effectiveMaterial, strictMaterial);
            case "pickaxe" -> craftToolForRequest(bot, source, commander, amount, ToolKind.PICKAXE, effectiveMaterial, strictMaterial);
            case "hoe" -> craftToolForRequest(bot, source, commander, amount, ToolKind.HOE, effectiveMaterial, strictMaterial);
            case "sword" -> craftToolForRequest(bot, source, commander, amount, ToolKind.SWORD, effectiveMaterial, strictMaterial);
            case "shield" -> craftShield(bot, source, commander, amount);
            case "fishing_rod", "rod" -> craftFishingRod(bot, source, commander, amount);
            case "bucket" -> craftSimple(bot, source, commander, amount, Items.BUCKET, Items.IRON_INGOT, 3);
            case "shears" -> craftSimple(bot, source, commander, amount, Items.SHEARS, Items.IRON_INGOT, 2);
            case "furnace" -> craftCobbleBlock(bot, source, commander, amount, Items.FURNACE, 8);
            case "chest" -> craftWithPlanks(bot, source, commander, Identifier.of("minecraft", "chest"), 8, Items.CHEST, amount, false, true);
            case "planks", "plank" -> craftPlanks(bot, source, commander, amount, null);
            case "ladder", "ladders" -> craftLadders(bot, source, commander, amount);
            case "bed", "beds" -> craftBed(bot, source, commander, amount);
            default -> {
                sendUnknownCraftNameOnce(bot, source, normalized);
                yield 0;
            }
        };
    }

    private static int craftPlanks(ServerPlayerEntity bot,
                                   ServerCommandSource source,
                                   ServerPlayerEntity commander,
                                   int amount,
                                   Item targetPlank) {
        if (bot == null || source == null) {
            return 0;
        }
        int needed = Math.max(1, amount);
        int logsNeeded = (int) Math.ceil(needed / (double) PLANKS_PER_LOG);
        int crafted = 0;
        String lockedLine = null;

        // The scan reads slots on the caller's thread; each conversion (those logs out, their
        // planks in) is one commit, which checks the slot again on the server thread.
        for (int i = 0; i < bot.getInventory().size() && logsNeeded > 0; i++) {
            ItemStack stack = bot.getInventory().getStack(i);
            if (stack.isEmpty() || !stack.isIn(net.minecraft.registry.tag.ItemTags.LOGS)) {
                continue;
            }
            if (targetPlank != null && !isMatchingPlank(stack.getItem(), targetPlank)) {
                continue;
            }
            int use = Math.min(stack.getCount(), logsNeeded);
            Item plankItem = mapLogToPlank(stack.getItem());
            if (plankItem == null || plankItem == Items.AIR) {
                continue;
            }
            if (!hasRecipePermission(commander, source.getServer(), plankItem)) {
                lockedLine = recipeRefusalLine(); // this log's planks are locked: try the next log
                continue;
            }
            CraftCommitPolicy.Outcome outcome = commitLogsToPlanks(bot, i, stack.getItem(), stack.getCount(), use, plankItem);
            if (!CraftCommitPolicy.continueScan(outcome)) {
                break;
            }
            if (outcome != CraftCommitPolicy.Outcome.CRAFTED) {
                continue;
            }
            recordCraftHistory(commander, plankItem);
            crafted += use * PLANKS_PER_LOG;
            logsNeeded -= use;
        }

        if (crafted == 0) {
            if (lockedLine != null) {
                say(source, lockedLine);
            } else if (targetPlank != null && targetPlank != Items.AIR) {
                say(source, "I need matching logs to craft " + targetPlank.getName().getString() + ".");
            } else {
                say(source, "I need logs to craft planks.");
            }
            return 0;
        }
        return crafted;
    }

    private static int craftLadders(ServerPlayerEntity bot, ServerCommandSource source, ServerPlayerEntity commander, int amountRequested) {
        if (bot == null || source == null) {
            return 0;
        }
        // Ladder: 7 sticks => 3 ladders (3x3 recipe)
        if (!hasRecipePermission(commander, source.getServer(), Identifier.of("minecraft", "ladder"))) {
            say(source, recipeRefusalLine());
            return 0;
        }
        // One combined chest ask for the sticks (or the planks or logs they come from) and the
        // table's planks, before the station and the stick sub-step find them in the pack.
        switch (askChestForKnownCraft(bot, source, Items.LADDER, amountRequested, s -> false, true)) {
            case STOP_SILENT, STOP_WITH_LINE -> {
                return 0;
            }
            default -> {
            }
        }
        if (!ensureCraftingStation(bot, source)) {
            sendCraftTableNeededOnce(bot, source, "I need a crafting table placed nearby to craft that.");
            return 0;
        }

        int craftsNeeded = (int) Math.ceil(amountRequested / 3.0);
        int neededSticks = craftsNeeded * 7;
        if (!ensureSticks(bot, source, neededSticks)) {
            if (!CraftingStationPolicy.reportStickShortfall(takeFullPackRefusal())) {
                return 0; // the full-pack line already said why
            }
            int haveSticks = countItem(bot, Items.STICK);
            int planks = countPlanks(bot);
            say(source, "Missing sticks for ladders. Need " + neededSticks + ", have " + haveSticks + " (planks: " + planks + ").");
            return 0;
        }

        int sticks = countItem(bot, Items.STICK);
        int crafts = Math.min(craftsNeeded, sticks / 7);
        if (crafts <= 0) {
            say(source, "Missing sticks for ladders.");
            return 0;
        }
        Map<Item, Integer> reserveItems = new HashMap<>();
        reserveItems.put(Items.STICK, crafts * 7);
        if (!ensureInventorySpaceForOutput(bot, source, Items.LADDER, crafts * 3, 0, 0, reserveItems)) {
            return 0;
        }
        if (commitCraft(bot, Items.LADDER, crafts * 3,
                () -> consumeItemOnServer(bot, Items.STICK, crafts * 7)) != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, Identifier.of("minecraft", "ladder"));
        return crafts * 3;
    }

    private static int craftBed(ServerPlayerEntity bot, ServerCommandSource source, ServerPlayerEntity commander, int amount) {
        if (bot == null || source == null) {
            return 0;
        }
        // Wool and planks are checked before the crafting table: string -> wool and logs -> planks
        // are 2x2 recipes, and a table placed for a bed the bot cannot make is litter.
        // Choose a color based on available wool stacks (3 required per bed).
        record BedRecipe(net.minecraft.item.Item wool, net.minecraft.item.Item bed, Identifier recipeId) {}
        List<BedRecipe> allRecipes = List.of(
                new BedRecipe(Items.WHITE_WOOL, Items.WHITE_BED, Identifier.of("minecraft", "white_bed")),
                new BedRecipe(Items.BLACK_WOOL, Items.BLACK_BED, Identifier.of("minecraft", "black_bed")),
                new BedRecipe(Items.BLUE_WOOL, Items.BLUE_BED, Identifier.of("minecraft", "blue_bed")),
                new BedRecipe(Items.BROWN_WOOL, Items.BROWN_BED, Identifier.of("minecraft", "brown_bed")),
                new BedRecipe(Items.CYAN_WOOL, Items.CYAN_BED, Identifier.of("minecraft", "cyan_bed")),
                new BedRecipe(Items.GRAY_WOOL, Items.GRAY_BED, Identifier.of("minecraft", "gray_bed")),
                new BedRecipe(Items.GREEN_WOOL, Items.GREEN_BED, Identifier.of("minecraft", "green_bed")),
                new BedRecipe(Items.LIGHT_BLUE_WOOL, Items.LIGHT_BLUE_BED, Identifier.of("minecraft", "light_blue_bed")),
                new BedRecipe(Items.LIGHT_GRAY_WOOL, Items.LIGHT_GRAY_BED, Identifier.of("minecraft", "light_gray_bed")),
                new BedRecipe(Items.LIME_WOOL, Items.LIME_BED, Identifier.of("minecraft", "lime_bed")),
                new BedRecipe(Items.MAGENTA_WOOL, Items.MAGENTA_BED, Identifier.of("minecraft", "magenta_bed")),
                new BedRecipe(Items.ORANGE_WOOL, Items.ORANGE_BED, Identifier.of("minecraft", "orange_bed")),
                new BedRecipe(Items.PINK_WOOL, Items.PINK_BED, Identifier.of("minecraft", "pink_bed")),
                new BedRecipe(Items.PURPLE_WOOL, Items.PURPLE_BED, Identifier.of("minecraft", "purple_bed")),
                new BedRecipe(Items.RED_WOOL, Items.RED_BED, Identifier.of("minecraft", "red_bed")),
                new BedRecipe(Items.YELLOW_WOOL, Items.YELLOW_BED, Identifier.of("minecraft", "yellow_bed"))
        );
        // The recipe-permission check runs before the ask (as ladders do): a bed the bot may not
        // craft (a datapack removed the recipe) never takes its wool and planks from the chest
        // first. Only the permitted colours are chosen from, before and after the ask.
        List<BedRecipe> recipes = allRecipes.stream()
                .filter(r -> hasRecipePermission(commander, source.getServer(), r.recipeId()))
                .toList();
        if (recipes.isEmpty()) {
            say(source, recipeRefusalLine());
            return 0;
        }

        // One combined chest ask for the wool and the planks (and the table's planks): the colour
        // is the first the bot holds enough of, else the first one chest completes. Off the
        // server thread the colour choice below sees the inventory alone, so this is also how a
        // worker bed craft reaches wool that is only in a chest.
        List<String> woolIds = recipes.stream().map(r -> Registries.ITEM.getId(r.wool()).toString()).toList();
        Set<Item> woolItems = new HashSet<>(recipes.stream().map(BedRecipe::wool).toList());
        int bedAmount = Math.max(1, amount);
        CraftAsk bedAsk = new CraftAsk(input -> {
            String wool = CraftBundleAskPolicy.chooseBedWool(woolIds, input.have(), input.chestPools(), 3 * bedAmount);
            if (wool == null) {
                return null;
            }
            BedRecipe recipe = recipes.get(woolIds.indexOf(wool));
            return CraftBundleAskPolicy.bedCraft(Registries.ITEM.getId(recipe.bed()).toString(), wool);
        }, s -> woolItems.contains(s.getItem()), bedAmount, true, List.of());
        switch (askChestForCraftMaterials(bot, source, bedAsk, null)) {
            case STOP_SILENT, STOP_WITH_LINE -> {
                return 0;
            }
            default -> {
            }
        }

        BedRecipe chosen = null;
        Map<Item, Integer> totals = countItemsInInventoryAndNearbyChests(
                bot,
                source,
                recipes.stream().map(BedRecipe::wool).toList());
        for (BedRecipe recipe : recipes) {
            int count = totals.getOrDefault(recipe.wool(), 0);
            if (count >= 3) {
                chosen = recipe;
                break;
            }
        }
        if (chosen == null) {
            craftWhiteWoolFromString(bot, source, commander, 3 * amount);
            totals = countItemsInInventoryAndNearbyChests(
                    bot,
                    source,
                    recipes.stream().map(BedRecipe::wool).toList());
            for (BedRecipe recipe : recipes) {
                int count = totals.getOrDefault(recipe.wool(), 0);
                if (count >= 3) {
                    chosen = recipe;
                    break;
                }
            }
        }
        if (chosen == null) {
            int bestWool = 0;
            for (BedRecipe recipe : recipes) {
                bestWool = Math.max(bestWool, totals.getOrDefault(recipe.wool(), 0));
            }
            reportMissing(source, "bed",
                    Map.of("matching wool", 3 * Math.max(1, amount)),
                    Map.of("matching wool", bestWool),
                    "Beds need 3 matching wool or enough string to make it, plus 3 planks per bed.");
            return 0;
        }

        // With no table to use, ensureCraftingStation crafts one from these same planks: count its
        // 4 up front so one log (4 planks) is not turned into a table and then "need planks".
        boolean tableMustBeCrafted = !tableAvailableWithoutCrafting(bot, source);
        int planksNeeded = CraftingStationPolicy.bedPlanksNeeded(amount, tableMustBeCrafted);
        if (!ensurePlanksAvailable(bot, source, planksNeeded)) {
            reportMissing(source, "bed",
                    Map.of("planks", planksNeeded),
                    Map.of("planks", countPlanks(bot)),
                    tableMustBeCrafted
                            ? "Beds need 3 planks per bed, plus 4 for a crafting table."
                            : "Beds need 3 planks per bed.");
            return 0;
        }

        if (!ensureCraftingStation(bot, source)) {
            sendCraftTableNeededOnce(bot, source, "I need a crafting table placed nearby to craft a bed.");
            return 0;
        }
        // Crafting the table may have used planks the check above counted; top them back up.
        if (!ensurePlanksAvailable(bot, source, 3 * amount)) {
            reportMissing(source, "bed",
                    Map.of("planks", 3 * Math.max(1, amount)),
                    Map.of("planks", countPlanks(bot)),
                    "Beds need 3 planks per bed.");
            return 0;
        }

        int desiredWool = 3 * amount;
        Item woolItem = chosen.wool();
        int woolInInv = countItem(bot, woolItem);
        if (woolInInv < desiredWool) {
            withdrawFromNearbyChests(bot, source, s -> s.isOf(woolItem), desiredWool - woolInInv,
                    Registries.ITEM.getId(woolItem).toString());
        }

        int plankCount = countPlanks(bot);
        int woolCount = countItem(bot, woolItem);
        int maxByPlanks = plankCount / 3;
        int maxByWool = woolCount / 3;
        int crafts = Math.min(amount, Math.min(maxByPlanks, maxByWool));
        if (crafts <= 0) {
            Map<String, Integer> bedNeeded = new LinkedHashMap<>();
            bedNeeded.put(itemLabel(woolItem), 3 * Math.max(1, amount));
            bedNeeded.put("planks", 3 * Math.max(1, amount));
            Map<String, Integer> bedHave = new LinkedHashMap<>();
            bedHave.put(itemLabel(woolItem), woolCount);
            bedHave.put("planks", plankCount);
            reportMissing(source, "bed", bedNeeded, bedHave, "Beds need 3 wool + 3 planks per bed.");
            return 0;
        }
        Map<Item, Integer> reserveItems = new HashMap<>();
        reserveItems.put(chosen.wool(), crafts * 3);
        if (!ensureInventorySpaceForOutput(bot, source, chosen.bed(), crafts, crafts * 3, 0, reserveItems)) {
            return 0;
        }
        BedRecipe bed = chosen;
        CraftCommitPolicy.Outcome committed = commitCraft(bot, bed.bed(), crafts,
                () -> consumePlanksOnServer(bot, crafts * 3) && consumeItemOnServer(bot, bed.wool(), crafts * 3));
        if (committed == CraftCommitPolicy.Outcome.ABORTED) {
            say(source, "I couldn't reserve planks for beds.");
            return 0;
        }
        if (committed != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, bed.recipeId());
        return crafts;
    }

    private static int craftWhiteWoolFromString(ServerPlayerEntity bot,
                                                ServerCommandSource source,
                                                ServerPlayerEntity commander,
                                                int desiredWool) {
        if (bot == null || source == null || desiredWool <= 0) {
            return 0;
        }
        if (!hasRecipePermission(commander, source.getServer(), WHITE_WOOL_RECIPE_ID)) {
            return 0;
        }

        int whiteWool = countItem(bot, Items.WHITE_WOOL);
        int missingWool = Math.max(0, desiredWool - whiteWool);
        if (missingWool <= 0) {
            return 0;
        }

        ensureItemAvailable(bot, source, Items.STRING, missingWool * 4);
        int availableString = countItem(bot, Items.STRING);
        int crafts = Math.min(missingWool, availableString / 4);
        if (crafts <= 0) {
            return 0;
        }

        Map<Item, Integer> reserveItems = new HashMap<>();
        reserveItems.put(Items.STRING, crafts * 4);
        if (!ensureInventorySpaceForOutput(bot, source, Items.WHITE_WOOL, crafts, 0, 0, reserveItems)) {
            return 0;
        }
        if (commitCraft(bot, Items.WHITE_WOOL, crafts,
                () -> consumeItemOnServer(bot, Items.STRING, crafts * 4)) != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, WHITE_WOOL_RECIPE_ID);
        LOGGER.info("Crafted {} white wool from string for {} while preparing bed materials.",
                crafts,
                bot.getName().getString());
        return crafts;
    }

    private static boolean isPlank(ItemStack stack) {
        return stack != null && !stack.isEmpty() && stack.isIn(net.minecraft.registry.tag.ItemTags.PLANKS);
    }

    /** Bundle-aware plank count. Pair every consume with {@link #reachForItem} first. */
    /** Planks held plus what held logs would make (4 each), as a table craft would convert them. */
    private static int plankEquivalentHeld(ServerPlayerEntity bot) {
        int logs = InventoryIterator.count(bot,
                s -> s != null && !s.isEmpty() && s.isIn(net.minecraft.registry.tag.ItemTags.LOGS));
        return CraftingStationPolicy.plankEquivalent(countPlanks(bot), logs);
    }

    private static int countPlanks(ServerPlayerEntity bot) {
        return InventoryIterator.count(bot, CraftingHelper::isPlank);
    }

    /**
     * Server thread only, from inside a {@link #commitCraft} lambda: {@link #consumeItemOnServer}
     * for any planks. False means too few: the commit stops before any output.
     */
    private static boolean consumePlanksOnServer(ServerPlayerEntity bot, int needed) {
        // Bundle-aware counts feed the "can I craft this?" gate, but decrementing a bundled view is a
        // no-op — pull the shortfall into real slots before touching any stack.
        reachForItem(bot, CraftingHelper::isPlank, needed);
        int remaining = needed;
        for (int i = 0; i < bot.getInventory().size() && remaining > 0; i++) {
            ItemStack stack = bot.getInventory().getStack(i);
            if (stack.isEmpty() || !stack.isIn(net.minecraft.registry.tag.ItemTags.PLANKS)) {
                continue;
            }
            int take = Math.min(stack.getCount(), remaining);
            stack.decrement(take);
            remaining -= take;
            if (stack.isEmpty()) {
                bot.getInventory().setStack(i, ItemStack.EMPTY);
            }
        }
        return reportConsumeShortfall(bot, "planks", needed, remaining);
    }

    /** The commander of the {@link #craftGeneric} running on this thread, for sub-steps that take no commander. */
    private static final ThreadLocal<ServerPlayerEntity> CRAFT_COMMANDER = new ThreadLocal<>();

    /** The refusal line the last {@link #hasRecipePermission} on this thread chose, or null for the generic one. */
    private static final ThreadLocal<String> RECIPE_REFUSAL_LINE = new ThreadLocal<>();

    /**
     * Backlog 1224: under the {@code limitedCrafting} game rule a bot only crafts what its human
     * commander has unlocked, as vanilla gates the player. The decision is
     * {@link RecipeGatePolicy#decide}; a refusal leaves its line for {@link #recipeRefusalLine()}.
     */
    private static boolean hasRecipePermission(ServerPlayerEntity commander, MinecraftServer server, Identifier recipeId) {
        RECIPE_REFUSAL_LINE.remove();
        if (commander == null) {
            return true;
        }
        if (server == null) {
            server = commander.getEntityWorld().getServer();
        }
        var key = net.minecraft.registry.RegistryKey.of(net.minecraft.registry.RegistryKeys.RECIPE, recipeId);
        Optional<RecipeEntry<?>> recipe = server.getRecipeManager().get(key);
        boolean human = !(commander instanceof net.wcfcarolina13.Entity.createFakePlayer);
        boolean limited = human && Boolean.TRUE.equals(commander.getEntityWorld().getGameRules()
                .getValue(net.minecraft.world.rule.GameRules.LIMITED_CRAFTING));
        RecipeGatePolicy.Decision decision = RecipeGatePolicy.decide(
                recipe.isPresent(),
                human,
                limited,
                recipe.isPresent() && recipe.get().value().isIgnoredInRecipeBook(),
                limited && commander.getRecipeBook().isUnlocked(key));
        if (decision == RecipeGatePolicy.Decision.LOCKED) {
            RECIPE_REFUSAL_LINE.set(RecipeGatePolicy.lockedLine(commander.getName().getString(), recipeId.getPath()));
            LOGGER.info("Recipe gate: refused {} for {} (limitedCrafting on, recipe locked)",
                    recipeId, commander.getName().getString());
        }
        return decision == RecipeGatePolicy.Decision.ALLOW;
    }

    /** {@link #hasRecipePermission} for a craft whose vanilla recipe id is its output's item id. */
    private static boolean hasRecipePermission(ServerPlayerEntity commander, MinecraftServer server, Item output) {
        return hasRecipePermission(commander, server, Registries.ITEM.getId(output));
    }

    /** The line for a failed {@link #hasRecipePermission} just before: the locked-recipe line, or the generic one. */
    private static String recipeRefusalLine() {
        String line = RECIPE_REFUSAL_LINE.get();
        RECIPE_REFUSAL_LINE.remove();
        return line != null ? line : "I don't know how to craft that yet.";
    }

    private static int craftWithPlanks(ServerPlayerEntity bot,
                                       ServerCommandSource source,
                                       ServerPlayerEntity commander,
                                       Identifier recipeId,
                                       int planksPerItem,
                                       net.minecraft.item.Item output,
                                       int amountRequested,
                                       boolean quiet,
                                       boolean askChest) {
        // The recipe-permission check comes before the ask: a craft the bot may not make never
        // takes its planks from the chest and then says it does not know the recipe.
        if (!hasRecipePermission(commander, source.getServer(), recipeId)) {
            if (!quiet) say(source, recipeRefusalLine());
            return 0;
        }
        if (askChest) {
            // One combined chest ask for the planks (or the logs they come from) and, for a 3x3
            // output, the table's planks. The station sub-step (a table made for another craft)
            // never asks here: that craft's own ask, where it has one, already counted the table.
            switch (askChestForKnownCraft(bot, source, output, amountRequested, s -> false,
                    !output.equals(Items.CRAFTING_TABLE))) {
                case STOP_SILENT, STOP_WITH_LINE -> {
                    return 0;
                }
                default -> {
                }
            }
        }
        if (!output.equals(Items.CRAFTING_TABLE)) {
            if (!ensureCraftingStation(bot, source, quiet)) {
                if (!quiet) sendCraftTableNeededOnce(bot, source, "I need a crafting table placed nearby to craft that.");
                return 0;
            }
        }
        if (!ensurePlanksAvailable(bot, source, planksPerItem * amountRequested)) {
            if (!quiet) {
                boolean hasLogs = InventoryIterator.count(bot,
                        st -> st.isIn(net.minecraft.registry.tag.ItemTags.LOGS)) > 0;
                sendCraftTableNeededOnce(bot, source, PlanksShortLinePolicy.line(planksPerItem, hasLogs,
                        bot.getInventory().getEmptySlot() == -1));
            }
            return 0;
        }
        int plankCount = countPlanks(bot);
        int maxByPlanks = plankCount / planksPerItem;
        int crafts = Math.min(amountRequested, maxByPlanks);
        if (crafts <= 0) {
            if (!quiet) sendCraftTableNeededOnce(bot, source, "I need " + planksPerItem + " planks per craft. Missing " + (planksPerItem - plankCount) + ".");
            return 0;
        }
        if (!ensureInventorySpaceForSubCraft(bot, source, output, crafts, crafts * planksPerItem, 0, Map.of(), quiet)) {
            return 0;
        }
        // Making room can craft (a chest, whose own station step may craft and place a table), and
        // those nested crafts spend the planks counted above. Count again before the commit.
        boolean stationTable = output.equals(Items.CRAFTING_TABLE) && !askChest;
        boolean tableNowAvailable = stationTable && tableAvailableWithoutCrafting(bot, source);
        int planksNow = countPlanks(bot);
        if (!tableNowAvailable && planksNow < crafts * planksPerItem) {
            ensurePlanksAvailable(bot, source, crafts * planksPerItem);
            planksNow = countPlanks(bot);
        }
        switch (CraftingStationPolicy.afterMakeRoom(stationTable, tableNowAvailable, planksNow, crafts * planksPerItem)) {
            case NESTED_TABLE -> {
                LOGGER.info("Making room for a crafting table placed one already; {} is not crafting another",
                        bot.getName().getString());
                return 0;
            }
            case SHORT -> {
                LOGGER.info("Making room for {} spent its planks ({} of {} left); not crafting it",
                        output.getName().getString(), planksNow, crafts * planksPerItem);
                if (!quiet) sendCraftTableNeededOnce(bot, source, "I need " + planksPerItem + " planks per craft. Missing "
                        + (crafts * planksPerItem - planksNow) + ".");
                return 0;
            }
            case CRAFT -> {
            }
        }
        CraftCommitPolicy.Outcome committed = commitCraft(bot, output, crafts,
                () -> consumePlanksOnServer(bot, crafts * planksPerItem));
        if (committed == CraftCommitPolicy.Outcome.ABORTED) {
            if (!quiet) say(source, "I couldn't reserve planks for crafting.");
            return 0;
        }
        if (committed != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, recipeId);
        return crafts;
    }

    private static int craftSticks(ServerPlayerEntity bot, ServerCommandSource source, ServerPlayerEntity commander, int amount) {
        return craftSticks(bot, source, commander, amount, false);
    }

    /**
     * {@code quiet}: the caller answers with its own line (a strict tool craft's shortfall), so the
     * stick sub-step says nothing.
     */
    private static int craftSticks(ServerPlayerEntity bot, ServerCommandSource source, ServerPlayerEntity commander,
                                   int amount, boolean quiet) {
        // 2 planks => 4 sticks
        int craftsNeeded = (int) Math.ceil(amount / 4.0);
        if (!ensurePlanksAvailable(bot, source, craftsNeeded * 2)) {
            if (!quiet) {
                sendCraftTableNeededOnce(bot, source, "Sticks need 2 planks per craft.");
            }
            return 0;
        }
        if (!hasRecipePermission(commander, source.getServer(), Identifier.of("minecraft", "stick"))) {
            if (!quiet) {
                say(source, recipeRefusalLine());
            }
            return 0;
        }
        int plankCount = countPlanks(bot);
        int maxByPlanks = plankCount / 2;
        int crafts = Math.min(craftsNeeded, maxByPlanks);
        if (crafts <= 0) {
            if (!quiet) {
                sendCraftTableNeededOnce(bot, source, "Sticks need 2 planks per craft.");
            }
            return 0;
        }
        if (!ensureInventorySpaceForSubCraft(bot, source, Items.STICK, crafts * 4, crafts * 2, 0, Map.of(), quiet)) {
            return 0;
        }
        CraftCommitPolicy.Outcome committed = commitCraft(bot, Items.STICK, crafts * 4,
                () -> consumePlanksOnServer(bot, crafts * 2));
        if (committed == CraftCommitPolicy.Outcome.ABORTED) {
            if (!quiet) {
                say(source, "I couldn't reserve planks for sticks.");
            }
            return 0;
        }
        if (committed != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, Identifier.of("minecraft", "stick"));
        return crafts * 4;
    }

    private static int craftTorches(ServerPlayerEntity bot, ServerCommandSource source, ServerPlayerEntity commander, int amountRequested) {
        if (bot == null || source == null) {
            return 0;
        }
        Identifier recipeId = Identifier.of("minecraft", "torch");
        if (!hasRecipePermission(commander, source.getServer(), recipeId)) {
            say(source, recipeRefusalLine());
            return 0;
        }
        int targetTorches = Math.max(1, amountRequested);
        int craftsNeeded = (int) Math.ceil(targetTorches / 4.0);
        // One combined chest ask for the coal or charcoal and the sticks (a 2x2 recipe: no table).
        switch (askChestForKnownCraft(bot, source, Items.TORCH, targetTorches, CraftingHelper::isTorchFuel, false)) {
            case STOP_SILENT, STOP_WITH_LINE -> {
                return 0;
            }
            default -> {
            }
        }
        if (!ensureSticks(bot, source, craftsNeeded)) {
            if (!CraftingStationPolicy.reportStickShortfall(takeFullPackRefusal())) {
                return 0; // the full-pack line already said why
            }
            reportMissing(source, "torch",
                    Map.of("stick", craftsNeeded),
                    Map.of("stick", countItem(bot, Items.STICK)),
                    "Torches need sticks, and I don't have enough.");
            return 0;
        }
        // The bundle may have granted charcoal (TORCH_FUEL is coal or charcoal), so only the fuel
        // still short is pulled, coal first and then charcoal, as before the bundle when nothing
        // was held: held charcoal must not open a second prompt for coal.
        int coal = countItem(bot, Items.COAL);
        int charcoal = countItem(bot, Items.CHARCOAL);
        int fuelShort = CraftBundleAskPolicy.torchFuelShortfall(craftsNeeded, coal, charcoal);
        if (fuelShort > 0) {
            ensureItemAvailable(bot, source, Items.COAL, coal + fuelShort);
            coal = countItem(bot, Items.COAL);
            fuelShort = CraftBundleAskPolicy.torchFuelShortfall(craftsNeeded, coal, charcoal);
            if (fuelShort > 0) {
                ensureItemAvailable(bot, source, Items.CHARCOAL, charcoal + fuelShort);
                charcoal = countItem(bot, Items.CHARCOAL);
            }
        }
        int sticks = countItem(bot, Items.STICK);
        int fuel = coal + charcoal;
        int crafts = Math.min(craftsNeeded, Math.min(sticks, fuel));
        if (crafts <= 0) {
            Map<String, Integer> torchNeeded = new LinkedHashMap<>();
            torchNeeded.put("stick", craftsNeeded);
            torchNeeded.put("coal or charcoal", craftsNeeded);
            Map<String, Integer> torchHave = new LinkedHashMap<>();
            torchHave.put("stick", sticks);
            torchHave.put("coal or charcoal", fuel);
            reportMissing(source, "torch", torchNeeded, torchHave,
                    "Torches need 1 stick and 1 coal/charcoal per craft.");
            return 0;
        }
        Map<Item, Integer> reserveItems = new HashMap<>();
        reserveItems.put(Items.STICK, crafts);
        if (coal > 0) {
            reserveItems.put(Items.COAL, Math.min(crafts, coal));
        }
        if (charcoal > 0 && coal < crafts) {
            reserveItems.put(Items.CHARCOAL, Math.min(crafts - coal, charcoal));
        }
        if (!ensureInventorySpaceForOutput(bot, source, Items.TORCH, crafts * 4, 0, 0, reserveItems)) {
            return 0;
        }
        int useCoal = Math.min(crafts, coal);
        int useCharcoal = crafts - useCoal;
        if (commitCraft(bot, Items.TORCH, crafts * 4, () -> {
            if (!consumeItemOnServer(bot, Items.STICK, crafts)) {
                return false;
            }
            if (useCoal > 0 && !consumeItemOnServer(bot, Items.COAL, useCoal)) {
                return false;
            }
            return useCharcoal <= 0 || consumeItemOnServer(bot, Items.CHARCOAL, useCharcoal);
        }) != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, recipeId);
        return crafts * 4;
    }

    private static int craftDoor(ServerPlayerEntity bot, ServerCommandSource source, ServerPlayerEntity commander, int amountRequested) {
        if (bot == null || source == null) {
            return 0;
        }
        if (!ensureCraftingStation(bot, source)) {
            sendCraftTableNeededOnce(bot, source, "I need a crafting table placed nearby to craft a door.");
            return 0;
        }
        record DoorRecipe(Item plank, Item door, Identifier recipeId) {}
        List<DoorRecipe> recipes = List.of(
                new DoorRecipe(Items.OAK_PLANKS, Items.OAK_DOOR, Identifier.of("minecraft", "oak_door")),
                new DoorRecipe(Items.SPRUCE_PLANKS, Items.SPRUCE_DOOR, Identifier.of("minecraft", "spruce_door")),
                new DoorRecipe(Items.BIRCH_PLANKS, Items.BIRCH_DOOR, Identifier.of("minecraft", "birch_door")),
                new DoorRecipe(Items.JUNGLE_PLANKS, Items.JUNGLE_DOOR, Identifier.of("minecraft", "jungle_door")),
                new DoorRecipe(Items.ACACIA_PLANKS, Items.ACACIA_DOOR, Identifier.of("minecraft", "acacia_door")),
                new DoorRecipe(Items.DARK_OAK_PLANKS, Items.DARK_OAK_DOOR, Identifier.of("minecraft", "dark_oak_door")),
                new DoorRecipe(Items.MANGROVE_PLANKS, Items.MANGROVE_DOOR, Identifier.of("minecraft", "mangrove_door")),
                new DoorRecipe(Items.CHERRY_PLANKS, Items.CHERRY_DOOR, Identifier.of("minecraft", "cherry_door")),
                new DoorRecipe(Items.BAMBOO_PLANKS, Items.BAMBOO_DOOR, Identifier.of("minecraft", "bamboo_door")),
                new DoorRecipe(Items.CRIMSON_PLANKS, Items.CRIMSON_DOOR, Identifier.of("minecraft", "crimson_door")),
                new DoorRecipe(Items.WARPED_PLANKS, Items.WARPED_DOOR, Identifier.of("minecraft", "warped_door"))
        );

        List<Item> plankItems = new ArrayList<>();
        for (DoorRecipe recipe : recipes) {
            plankItems.add(recipe.plank());
        }
        Map<Item, Integer> totals = countItemsInInventoryAndNearbyChests(bot, source, plankItems);
        DoorRecipe best = null;
        int bestCount = 0;
        for (DoorRecipe recipe : recipes) {
            int count = totals.getOrDefault(recipe.plank(), 0);
            if (count > bestCount) {
                bestCount = count;
                best = recipe;
            }
        }
        if (bestCount < 6) {
            ensurePlanksAvailable(bot, source, 6);
            totals = countItemsInInventoryAndNearbyChests(bot, source, plankItems);
            for (DoorRecipe recipe : recipes) {
                int count = totals.getOrDefault(recipe.plank(), 0);
                if (count > bestCount) {
                    bestCount = count;
                    best = recipe;
                }
            }
        }
        if (best == null || bestCount < 6) {
            reportMissing(source, "door",
                    Map.of("matching planks", 6),
                    Map.of("matching planks", bestCount),
                    "I need 6 matching planks to craft a door.");
            return 0;
        }
        if (!hasRecipePermission(commander, source.getServer(), best.recipeId())) {
            say(source, recipeRefusalLine());
            return 0;
        }

        int craftsNeeded = (int) Math.ceil(amountRequested / 3.0);
        ensureItemAvailable(bot, source, best.plank(), craftsNeeded * 6);
        int availablePlanks = countItem(bot, best.plank());
        int crafts = Math.min(craftsNeeded, availablePlanks / 6);
        if (crafts <= 0) {
            reportMissing(source, "door",
                    Map.of(itemLabel(best.plank()), craftsNeeded * 6),
                    Map.of(itemLabel(best.plank()), availablePlanks),
                    "I need 6 matching planks per door craft.");
            return 0;
        }
        Map<Item, Integer> reserveItems = new HashMap<>();
        reserveItems.put(best.plank(), crafts * 6);
        if (!ensureInventorySpaceForOutput(bot, source, best.door(), crafts * 3, 0, 0, reserveItems)) {
            return 0;
        }
        DoorRecipe door = best;
        if (commitCraft(bot, door.door(), crafts * 3,
                () -> consumeItemOnServer(bot, door.plank(), crafts * 6)) != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, door.recipeId());
        return crafts * 3;
    }

    private static int craftFence(ServerPlayerEntity bot, ServerCommandSource source, ServerPlayerEntity commander, int amountRequested) {
        if (bot == null || source == null) {
            return 0;
        }
        if (!ensureCraftingStation(bot, source)) {
            sendCraftTableNeededOnce(bot, source, "I need a crafting table placed nearby to craft that.");
            return 0;
        }
        record FenceRecipe(Item plank, Item fence, Identifier recipeId) {}
        List<FenceRecipe> recipes = List.of(
                new FenceRecipe(Items.OAK_PLANKS, Items.OAK_FENCE, Identifier.of("minecraft", "oak_fence")),
                new FenceRecipe(Items.SPRUCE_PLANKS, Items.SPRUCE_FENCE, Identifier.of("minecraft", "spruce_fence")),
                new FenceRecipe(Items.BIRCH_PLANKS, Items.BIRCH_FENCE, Identifier.of("minecraft", "birch_fence")),
                new FenceRecipe(Items.JUNGLE_PLANKS, Items.JUNGLE_FENCE, Identifier.of("minecraft", "jungle_fence")),
                new FenceRecipe(Items.ACACIA_PLANKS, Items.ACACIA_FENCE, Identifier.of("minecraft", "acacia_fence")),
                new FenceRecipe(Items.DARK_OAK_PLANKS, Items.DARK_OAK_FENCE, Identifier.of("minecraft", "dark_oak_fence")),
                new FenceRecipe(Items.MANGROVE_PLANKS, Items.MANGROVE_FENCE, Identifier.of("minecraft", "mangrove_fence")),
                new FenceRecipe(Items.CHERRY_PLANKS, Items.CHERRY_FENCE, Identifier.of("minecraft", "cherry_fence")),
                new FenceRecipe(Items.BAMBOO_PLANKS, Items.BAMBOO_FENCE, Identifier.of("minecraft", "bamboo_fence")),
                new FenceRecipe(Items.CRIMSON_PLANKS, Items.CRIMSON_FENCE, Identifier.of("minecraft", "crimson_fence")),
                new FenceRecipe(Items.WARPED_PLANKS, Items.WARPED_FENCE, Identifier.of("minecraft", "warped_fence"))
        );
        List<Item> plankItems = new ArrayList<>();
        for (FenceRecipe recipe : recipes) {
            plankItems.add(recipe.plank());
        }
        Map<Item, Integer> totals = countItemsInInventoryAndNearbyChests(bot, source, plankItems);
        FenceRecipe best = null;
        int bestCount = 0;
        for (FenceRecipe recipe : recipes) {
            int count = totals.getOrDefault(recipe.plank(), 0);
            if (count > bestCount) {
                bestCount = count;
                best = recipe;
            }
        }
        if (bestCount < 4) {
            ensurePlanksAvailable(bot, source, 4);
            totals = countItemsInInventoryAndNearbyChests(bot, source, plankItems);
            for (FenceRecipe recipe : recipes) {
                int count = totals.getOrDefault(recipe.plank(), 0);
                if (count > bestCount) {
                    bestCount = count;
                    best = recipe;
                }
            }
        }
        if (best == null || bestCount < 4) {
            reportMissing(source, "fence",
                    Map.of("matching planks", 4),
                    Map.of("matching planks", bestCount),
                    "I need 4 matching planks to craft a fence.");
            return 0;
        }
        if (!hasRecipePermission(commander, source.getServer(), best.recipeId())) {
            say(source, recipeRefusalLine());
            return 0;
        }
        int craftsNeeded = (int) Math.ceil(amountRequested / 3.0);
        ensureItemAvailable(bot, source, Items.STICK, craftsNeeded * 2);
        int sticks = countItem(bot, Items.STICK);
        LAST_CRAFT_REFUSED_FULL_PACK.set(Boolean.FALSE);
        if (sticks < craftsNeeded * 2 && ensurePlanksAvailable(bot, source, 2)) {
            int missing = craftsNeeded * 2 - sticks;
            craftSticks(bot, source, commander, missing);
            sticks = countItem(bot, Items.STICK);
        }
        boolean stickCraftRefused = takeFullPackRefusal();
        int plankCount = countItem(bot, best.plank());
        int crafts = Math.min(craftsNeeded, Math.min(plankCount / 4, sticks / 2));
        if (crafts <= 0) {
            if (!CraftingStationPolicy.reportStickShortfall(stickCraftRefused)) {
                return 0; // the full-pack line already said why
            }
            Map<String, Integer> fenceNeeded = new LinkedHashMap<>();
            fenceNeeded.put(itemLabel(best.plank()), craftsNeeded * 4);
            fenceNeeded.put("stick", craftsNeeded * 2);
            Map<String, Integer> fenceHave = new LinkedHashMap<>();
            fenceHave.put(itemLabel(best.plank()), plankCount);
            fenceHave.put("stick", sticks);
            reportMissing(source, "fence", fenceNeeded, fenceHave,
                    "Fences need 4 matching planks and 2 sticks per craft.");
            return 0;
        }
        Map<Item, Integer> reserveItems = new HashMap<>();
        reserveItems.put(best.plank(), crafts * 4);
        reserveItems.put(Items.STICK, crafts * 2);
        if (!ensureInventorySpaceForOutput(bot, source, best.fence(), crafts * 3, 0, 0, reserveItems)) {
            return 0;
        }
        FenceRecipe fence = best;
        if (commitCraft(bot, fence.fence(), crafts * 3,
                () -> consumeItemOnServer(bot, fence.plank(), crafts * 4)
                        && consumeItemOnServer(bot, Items.STICK, crafts * 2)) != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, fence.recipeId());
        return crafts * 3;
    }

    private static int craftLead(ServerPlayerEntity bot, ServerCommandSource source, ServerPlayerEntity commander, int amountRequested) {
        if (bot == null || source == null) {
            return 0;
        }
        if (!ensureCraftingStation(bot, source)) {
            sendCraftTableNeededOnce(bot, source, "I need a crafting table placed nearby to craft that.");
            return 0;
        }
        Identifier recipeId = Identifier.of("minecraft", "lead");
        if (!hasRecipePermission(commander, source.getServer(), recipeId)) {
            say(source, recipeRefusalLine());
            return 0;
        }
        int craftsNeeded = (int) Math.ceil(amountRequested / 2.0);
        ensureItemAvailable(bot, source, Items.STRING, craftsNeeded * 4);
        ensureItemAvailable(bot, source, Items.SLIME_BALL, craftsNeeded);
        int string = countItem(bot, Items.STRING);
        int slime = countItem(bot, Items.SLIME_BALL);
        int crafts = Math.min(craftsNeeded, Math.min(string / 4, slime));
        if (crafts <= 0) {
            say(source, "Leads need 4 string and 1 slime ball each.");
            return 0;
        }
        Map<Item, Integer> reserveItems = new HashMap<>();
        reserveItems.put(Items.STRING, crafts * 4);
        reserveItems.put(Items.SLIME_BALL, crafts);
        if (!ensureInventorySpaceForOutput(bot, source, Items.LEAD, crafts * 2, 0, 0, reserveItems)) {
            return 0;
        }
        if (commitCraft(bot, Items.LEAD, crafts * 2,
                () -> consumeItemOnServer(bot, Items.STRING, crafts * 4)
                        && consumeItemOnServer(bot, Items.SLIME_BALL, crafts)) != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, recipeId);
        return crafts * 2;
    }

    private static int craftBundle(ServerPlayerEntity bot, ServerCommandSource source, ServerPlayerEntity commander, int amountRequested) {
        if (bot == null || source == null) {
            return 0;
        }
        if (!ensureCraftingStation(bot, source)) {
            sendCraftTableNeededOnce(bot, source, "I need a crafting table placed nearby to craft that.");
            return 0;
        }
        Identifier recipeId = Identifier.of("minecraft", "bundle");
        if (!hasRecipePermission(commander, source.getServer(), recipeId)) {
            say(source, recipeRefusalLine());
            return 0;
        }
        int craftsNeeded = Math.max(1, amountRequested);
        ensureItemAvailable(bot, source, Items.LEATHER, craftsNeeded);
        ensureItemAvailable(bot, source, Items.STRING, craftsNeeded);
        int leather = countItem(bot, Items.LEATHER);
        int string = countItem(bot, Items.STRING);
        int crafts = Math.min(craftsNeeded, Math.min(leather, string));
        if (crafts <= 0) {
            say(source, "Bundles need 1 leather and 1 string each.");
            return 0;
        }
        Map<Item, Integer> reserveItems = new HashMap<>();
        reserveItems.put(Items.LEATHER, crafts);
        reserveItems.put(Items.STRING, crafts);
        if (!ensureInventorySpaceForOutput(bot, source, Items.BUNDLE, crafts, 0, 0, reserveItems)) {
            return 0;
        }
        if (commitCraft(bot, Items.BUNDLE, crafts,
                () -> consumeItemOnServer(bot, Items.LEATHER, crafts)
                        && consumeItemOnServer(bot, Items.STRING, crafts)) != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, recipeId);
        return crafts;
    }

    private static int craftLeather(ServerPlayerEntity bot, ServerCommandSource source, ServerPlayerEntity commander, int amountRequested) {
        if (bot == null || source == null) {
            return 0;
        }
        Identifier recipeId = Identifier.of("minecraft", "leather");
        if (!hasRecipePermission(commander, source.getServer(), recipeId)) {
            say(source, recipeRefusalLine());
            return 0;
        }
        int craftsNeeded = Math.max(1, amountRequested);
        ensureItemAvailable(bot, source, Items.RABBIT_HIDE, craftsNeeded * 4);
        int hides = countItem(bot, Items.RABBIT_HIDE);
        int crafts = Math.min(craftsNeeded, hides / 4);
        if (crafts <= 0) {
            say(source, "Leather needs 4 rabbit hide each.");
            return 0;
        }
        Map<Item, Integer> reserveItems = new HashMap<>();
        reserveItems.put(Items.RABBIT_HIDE, crafts * 4);
        if (!ensureInventorySpaceForOutput(bot, source, Items.LEATHER, crafts, 0, 0, reserveItems)) {
            return 0;
        }
        if (commitCraft(bot, Items.LEATHER, crafts,
                () -> consumeItemOnServer(bot, Items.RABBIT_HIDE, crafts * 4)) != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, recipeId);
        return crafts;
    }

    private static int craftSaddle(ServerPlayerEntity bot, ServerCommandSource source, ServerPlayerEntity commander, int amountRequested) {
        if (bot == null || source == null) {
            return 0;
        }
        if (!ensureCraftingStation(bot, source)) {
            sendCraftTableNeededOnce(bot, source, "I need a crafting table placed nearby to craft a saddle.");
            return 0;
        }
        Identifier recipeId = Identifier.of("minecraft", "saddle");
        if (!hasRecipePermission(commander, source.getServer(), recipeId)) {
            say(source, recipeRefusalLine());
            return 0;
        }
        int craftsNeeded = Math.max(1, amountRequested);
        ensureItemAvailable(bot, source, Items.LEATHER, craftsNeeded * 3);
        ensureItemAvailable(bot, source, Items.IRON_INGOT, craftsNeeded);
        int leather = countItem(bot, Items.LEATHER);
        int iron = countItem(bot, Items.IRON_INGOT);
        int crafts = Math.min(craftsNeeded, Math.min(leather / 3, iron));
        if (crafts <= 0) {
            say(source, "Saddles need 3 leather and 1 iron ingot each.");
            return 0;
        }
        Map<Item, Integer> reserveItems = new HashMap<>();
        reserveItems.put(Items.LEATHER, crafts * 3);
        reserveItems.put(Items.IRON_INGOT, crafts);
        if (!ensureInventorySpaceForOutput(bot, source, Items.SADDLE, crafts, 0, 0, reserveItems)) {
            return 0;
        }
        if (commitCraft(bot, Items.SADDLE, crafts,
                () -> consumeItemOnServer(bot, Items.LEATHER, crafts * 3)
                        && consumeItemOnServer(bot, Items.IRON_INGOT, crafts)) != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, recipeId);
        return crafts;
    }

    private static int craftCarrotOnStick(ServerPlayerEntity bot, ServerCommandSource source, ServerPlayerEntity commander, int amountRequested) {
        if (bot == null || source == null) {
            return 0;
        }
        if (!ensureCraftingStation(bot, source)) {
            sendCraftTableNeededOnce(bot, source, "I need a crafting table placed nearby to craft that.");
            return 0;
        }
        Identifier recipeId = Identifier.of("minecraft", "carrot_on_a_stick");
        if (!hasRecipePermission(commander, source.getServer(), recipeId)) {
            say(source, recipeRefusalLine());
            return 0;
        }
        int craftsNeeded = Math.max(1, amountRequested);
        ensureItemAvailable(bot, source, Items.CARROT, craftsNeeded);
        int carrots = countItem(bot, Items.CARROT);
        if (countItem(bot, Items.FISHING_ROD) <= 0) {
            craftFishingRod(bot, source, commander, 1);
        }
        int rods = countItem(bot, Items.FISHING_ROD);
        int crafts = Math.min(craftsNeeded, Math.min(carrots, rods));
        if (crafts <= 0) {
            say(source, "Carrot on a stick needs a fishing rod and a carrot.");
            return 0;
        }
        Map<Item, Integer> reserveItems = new HashMap<>();
        reserveItems.put(Items.CARROT, crafts);
        reserveItems.put(Items.FISHING_ROD, crafts);
        if (!ensureInventorySpaceForOutput(bot, source, Items.CARROT_ON_A_STICK, crafts, 0, 0, reserveItems)) {
            return 0;
        }
        if (commitCraft(bot, Items.CARROT_ON_A_STICK, crafts,
                () -> consumeItemOnServer(bot, Items.CARROT, crafts)
                        && consumeItemOnServer(bot, Items.FISHING_ROD, crafts)) != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, recipeId);
        return crafts;
    }

    private static int craftWarpedFungusOnStick(ServerPlayerEntity bot, ServerCommandSource source, ServerPlayerEntity commander, int amountRequested) {
        if (bot == null || source == null) {
            return 0;
        }
        if (!ensureCraftingStation(bot, source)) {
            sendCraftTableNeededOnce(bot, source, "I need a crafting table placed nearby to craft that.");
            return 0;
        }
        Identifier recipeId = Identifier.of("minecraft", "warped_fungus_on_a_stick");
        if (!hasRecipePermission(commander, source.getServer(), recipeId)) {
            say(source, recipeRefusalLine());
            return 0;
        }
        int craftsNeeded = Math.max(1, amountRequested);
        ensureItemAvailable(bot, source, Items.WARPED_FUNGUS, craftsNeeded);
        int fungus = countItem(bot, Items.WARPED_FUNGUS);
        if (countItem(bot, Items.FISHING_ROD) <= 0) {
            craftFishingRod(bot, source, commander, 1);
        }
        int rods = countItem(bot, Items.FISHING_ROD);
        int crafts = Math.min(craftsNeeded, Math.min(fungus, rods));
        if (crafts <= 0) {
            say(source, "Warped fungus on a stick needs a fishing rod and warped fungus.");
            return 0;
        }
        Map<Item, Integer> reserveItems = new HashMap<>();
        reserveItems.put(Items.WARPED_FUNGUS, crafts);
        reserveItems.put(Items.FISHING_ROD, crafts);
        if (!ensureInventorySpaceForOutput(bot, source, Items.WARPED_FUNGUS_ON_A_STICK, crafts, 0, 0, reserveItems)) {
            return 0;
        }
        if (commitCraft(bot, Items.WARPED_FUNGUS_ON_A_STICK, crafts,
                () -> consumeItemOnServer(bot, Items.WARPED_FUNGUS, crafts)
                        && consumeItemOnServer(bot, Items.FISHING_ROD, crafts)) != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, recipeId);
        return crafts;
    }

    private enum ToolKind {
        AXE, SHOVEL, PICKAXE, HOE, SWORD
    }

    private record ToolMaterial(net.minecraft.item.Item headItem, int headCount, String name) {}

    /** First reason a name-qualified tool craft failed, told once at the end instead of per variant. */
    private static final class ToolShortfall {
        String message;
        /** A material's craft was refused for a full pack; that line already said why (finding 61). */
        boolean packFull;
    }

    /** {@link #craftToolMaterialAware} for one request; the recipe check's refusals are logged once at its end. */
    private static int craftToolForRequest(ServerPlayerEntity bot,
                                           ServerCommandSource source,
                                           ServerPlayerEntity commander,
                                           int amount,
                                           ToolKind kind,
                                           String materialPreference,
                                           boolean strictMaterial) {
        ToolRecipeCheckPolicy.Refusals refusals = new ToolRecipeCheckPolicy.Refusals();
        try {
            return craftToolMaterialAware(bot, source, commander, amount, kind, materialPreference, strictMaterial, refusals);
        } finally {
            refusals.summary(bot.getName().getString()).ifPresent(refused ->
                    LOGGER.info("Recipe check: refused {}: the server's recipe differs from the tool table", refused));
        }
    }

    /**
     * @param strictMaterial the material came from the item name ("stone_axe"): craft only that
     *                       material and report exactly what is missing. Otherwise
     *                       {@code materialPreference} only orders the fallback list.
     */
    private static int craftToolMaterialAware(ServerPlayerEntity bot,
                                              ServerCommandSource source,
                                              ServerPlayerEntity commander,
                                              int amount,
                                              ToolKind kind,
                                              String materialPreference,
                                              boolean strictMaterial,
                                              ToolRecipeCheckPolicy.Refusals refusals) {
        List<ToolMaterial> materials = List.of(
                new ToolMaterial(Items.DIAMOND, 3, "diamond"),
                new ToolMaterial(Items.IRON_INGOT, 3, "iron"),
                new ToolMaterial(Items.COBBLESTONE, 3, "stone"),
                new ToolMaterial(Items.COBBLED_DEEPSLATE, 3, "stone"),
                new ToolMaterial(Items.BLACKSTONE, 3, "stone"),
                new ToolMaterial(Items.OAK_PLANKS, 3, "wood") // plank sentinel, counted via countPlanks
        );

        if (strictMaterial) {
            // A named material is never swapped for another tier. Gold is offered only when named,
            // so a bare "axe" never spends gold ingots.
            materials = CraftingStationPolicy.strictMaterials(materials, ToolMaterial::name, materialPreference,
                    () -> new ToolMaterial(Items.GOLD_INGOT, 3, "gold"));
        } else if (materialPreference != null && !materialPreference.isBlank()) {
            // Determine preferred material order
            materials = materials.stream()
                    .sorted((a, b) -> Boolean.compare(
                            b.name().equalsIgnoreCase(materialPreference),
                            a.name().equalsIgnoreCase(materialPreference)))
                    .toList();
        }

        if (materialPreference == null || materialPreference.isBlank()) {
            String avail = listAvailableMaterials(bot, materials);
            LOGGER.info("Crafting {} with default material order. Available: {}", kind.name().toLowerCase(Locale.ROOT), avail);
        }

        ToolShortfall shortfall = strictMaterial ? new ToolShortfall() : null;
        java.util.function.Predicate<ToolMaterial> heldEnough =
                mat -> headMaterialOnHand(bot, mat) >= headCountFor(kind, mat);
        List<ToolMaterial> toTry = CraftingStationPolicy.materialsToTry(materials, heldEnough, strictMaterial);
        if (!strictMaterial) {
            LOGGER.info("Crafting {}: {} of {} materials held, those first",
                    kind.name().toLowerCase(Locale.ROOT), materials.stream().filter(heldEnough).count(), materials.size());
        }
        String lockedLine = null;
        int lockedMaterials = 0;
        for (ToolMaterial mat : toTry) {
            int crafts = craftToolWithMaterial(bot, source, commander, kind, amount, mat, shortfall, refusals);
            if (crafts > 0) {
                return crafts;
            }
            if (crafts == RECIPE_LOCKED) {
                // limitedCrafting: this material's recipe is locked for the commander, so the next
                // material is tried; a strict craft answers with the lock line.
                lockedLine = recipeRefusalLine();
                lockedMaterials++;
                if (shortfall != null && shortfall.message == null) {
                    shortfall.message = lockedLine;
                }
                continue;
            }
            if (crafts == SUPPLY_DECLINED) {
                // The owner declined the one combined chest ask, or never answered: one line (already
                // said, or held in the strict shortfall) and no other material is tried behind their back.
                if (shortfall != null && shortfall.message != null && source != null) {
                    say(source, shortfall.message);
                }
                return 0;
            }
            if (shortfall != null && shortfall.packFull) {
                // The pack is full for every material: no per-material shortfall line after it.
                return 0;
            }
            if (crafts == STATION_UNAVAILABLE) {
                // No table for one material is no table for any: stop here, the station already
                // said why (throttled), and "Missing materials" would be the wrong diagnosis.
                if (shortfall != null && shortfall.message != null && source != null) {
                    say(source, shortfall.message);
                }
                return 0;
            }
        }
        if (shortfall != null) {
            // An explicit request always gets its answer: not through the table-message throttle,
            // which an unrelated earlier craft may be holding.
            if (shortfall.message != null && source != null) {
                say(source, shortfall.message);
            }
            return 0;
        }
        if (lockedLine != null && lockedMaterials == toTry.size()) {
            say(source, lockedLine); // every material was locked: the lock is the answer, not materials
            return 0;
        }
        sendCraftTableNeededOnce(bot, source, "Missing materials for " + kind.name().toLowerCase(Locale.ROOT) + ".");
        return 0;
    }

    /** "stone axe", "wooden pickaxe", "golden hoe". */
    private static String toolLabel(ToolKind kind, ToolMaterial mat) {
        String material = switch (mat.name()) {
            case "wood" -> "wooden";
            case "gold" -> "golden";
            default -> mat.name();
        };
        return material + " " + kind.name().toLowerCase(Locale.ROOT);
    }

    /**
     * What this bot's inventory lacks for {@code amount} tools of one material, as a player line
     * ("I need 3 cobblestone and 2 sticks for a stone axe — I have 2 sticks."), or "" when the
     * ingredients are all there.
     */
    private static String toolShortfallLine(ServerPlayerEntity bot, ToolKind kind, ToolMaterial mat,
                                            int amount, int headCount, int stickCount) {
        boolean headIsPlanks = mat.headItem().equals(Items.OAK_PLANKS);
        // Held logs count as the planks they make: the craft converts them before giving up, so a
        // bot holding logs is never told it has none of that.
        int planks = plankEquivalentHeld(bot);
        int heads = headIsPlanks ? planks : countItem(bot, mat.headItem());
        List<CraftingRequirementsPolicy.Missing> reqs = ToolCraftShortfallPolicy.requirements(
                headIsPlanks ? "planks" : itemLabel(mat.headItem()),
                headCount, stickCount, amount, heads, countItem(bot, Items.STICK), planks, headIsPlanks);
        return ToolCraftShortfallPolicy.message(toolLabel(kind, mat), amount, reqs);
    }

    /** {@link #craftToolWithMaterial}'s answer when no crafting table could be reached or placed. */
    private static final int STATION_UNAVAILABLE = -1;
    /** {@link #craftToolWithMaterial}'s answer when the owner declined (or never answered) the one combined chest ask. */
    private static final int SUPPLY_DECLINED = -2;
    /** {@link #craftToolWithMaterial}'s answer when limitedCrafting locks this material's recipe; the line waits in {@link #recipeRefusalLine()}. */
    private static final int RECIPE_LOCKED = -3;

    /** Head items one tool of this kind takes. */
    private static int headCountFor(ToolKind kind, ToolMaterial mat) {
        return switch (kind) {
            case SHOVEL -> 1;
            case HOE -> 2;
            case SWORD -> 2;
            default -> mat.headCount();
        };
    }

    /** Head material in the bot's own inventory; for wood, planks plus what its logs would make. */
    private static int headMaterialOnHand(ServerPlayerEntity bot, ToolMaterial mat) {
        if (mat.headItem().equals(Items.OAK_PLANKS)) {
            return plankEquivalentHeld(bot);
        }
        return countItem(bot, mat.headItem());
    }

    /**
     * Crafts up to {@code amount} tools of one material. Returns how many were made, or
     * {@link #STATION_UNAVAILABLE} when no crafting table could be had.
     */
    private static int craftToolWithMaterial(ServerPlayerEntity bot,
                                             ServerCommandSource source,
                                             ServerPlayerEntity commander,
                                             ToolKind kind,
                                             int amount,
                                             ToolMaterial mat,
                                             ToolShortfall shortfall,
                                             ToolRecipeCheckPolicy.Refusals refusals) {
        int stickCount = switch (kind) {
            case SWORD -> 1;
            case SHOVEL -> 2;
            default -> 2;
        };
        int headCount = headCountFor(kind, mat);
        // The recipe gate comes first: a locked material asks no chest and needs no table.
        if (!hasRecipePermission(commander, serverOf(bot), toolOutput(kind, mat))) {
            return RECIPE_LOCKED;
        }
        // A datapack may have changed the tool's recipe: craft from the fixed table only while the
        // server's recipes still turn the table's grid into this tool (C-recipe).
        if (!serverRecipeMatchesTable(bot, kind, mat, refusals)) {
            RECIPE_REFUSAL_LINE.set(ToolRecipeCheckPolicy.refusalLine(toolLabel(kind, mat)));
            return RECIPE_LOCKED;
        }

        // One combined chest ask for everything this craft lacks (the table's planks included), before
        // the station and the per-item sub-steps below, which then find the materials in the pack.
        switch (askChestForToolMaterials(bot, source, kind, mat, amount, headCount, stickCount, shortfall)) {
            case STOP_SILENT, STOP_WITH_LINE -> {
                return SUPPLY_DECLINED;
            }
            case SKIP_MATERIAL -> {
                // Neither the bot nor any chest here has this head: nothing is asked for its sticks.
                if (shortfall != null && shortfall.message == null) {
                    shortfall.message = toolShortfallLine(bot, kind, mat, amount, headCount, stickCount);
                }
                return 0;
            }
            case CONTINUE -> {
            }
        }

        // Ensure crafting table nearby for 3x3 recipes. An explicit-material craft answers with
        // one shortfall line that names the table too, so the station stays quiet for it.
        if (!ensureCraftingStation(bot, source, shortfall != null)) {
            if (shortfall == null) {
                sendCraftTableNeededOnce(bot, source, "I need a crafting table placed nearby to craft that.");
            } else if (shortfall.message == null) {
                // No chest pull without a table, so this is the inventory alone. A held table the
                // station could not place is named as such, never as a table the bot needs.
                String line = toolShortfallLine(bot, kind, mat, amount, headCount, stickCount);
                shortfall.message = findItemInInventory(bot, Items.CRAFTING_TABLE) != -1
                        ? ToolCraftShortfallPolicy.withStationUnplaceable(line)
                        : ToolCraftShortfallPolicy.withStationNeeded(line);
            }
            return STATION_UNAVAILABLE;
        }

        int neededSticks = stickCount * amount;
        // A strict craft answers with its own shortfall line, so the stick sub-step stays quiet.
        if (!ensureSticks(bot, source, neededSticks, shortfall != null)) {
            boolean packFull = takeFullPackRefusal();
            if (shortfall != null) {
                if (shortfall.message == null && packFull) {
                    // The quiet stick sub-step was refused for a full pack: say that, not "missing sticks".
                    shortfall.message = fullPackCraftLine(Items.STICK);
                } else if (shortfall.message == null) {
                    String line = toolShortfallLine(bot, kind, mat, amount, headCount, stickCount);
                    shortfall.message = line.isEmpty()
                            ? "I couldn't get " + neededSticks + " sticks to craft " + toolLabel(kind, mat) + "."
                            : line;
                }
                return 0;
            }
            if (!CraftingStationPolicy.reportStickShortfall(packFull)) {
                return 0; // the full-pack line already said why
            }
            int haveSticks = countItem(bot, Items.STICK);
            int planks = countPlanks(bot);
            sendCraftTableNeededOnce(bot, source, "Missing sticks. Need " + neededSticks + ", have " + haveSticks + " (planks: " + planks + "). Add planks/logs and retry.");
            return 0;
        }
        int sticks = countItem(bot, Items.STICK);

        if (mat.headItem().equals(Items.OAK_PLANKS)) {
            ensurePlanksAvailable(bot, source, headCount * amount);
        } else {
            ensureItemAvailable(bot, source, mat.headItem(), headCount * amount);
        }
        int heads = mat.headItem().equals(Items.OAK_PLANKS) ? countPlanks(bot) : countItem(bot, mat.headItem());

        int maxBySticks = sticks / stickCount;
        int maxByHead = heads / headCount;
        int crafts = Math.min(amount, Math.min(maxBySticks, maxByHead));
        if (crafts <= 0) {
            if (shortfall != null) {
                if (shortfall.message == null) {
                    String line = toolShortfallLine(bot, kind, mat, amount, headCount, stickCount);
                    shortfall.message = line.isEmpty()
                            ? "I'm missing materials to craft " + toolLabel(kind, mat) + "."
                            : line;
                }
                return 0;
            }
            sendCraftTableNeededOnce(bot, source, "Missing materials for " + mat.name() + " " + kind.name().toLowerCase(Locale.ROOT) + ".");
            return 0;
        }

        net.minecraft.item.Item output = toolOutput(kind, mat);
        Map<Item, Integer> reserveItems = new HashMap<>();
        reserveItems.put(Items.STICK, crafts * stickCount);
        if (mat.headItem().equals(Items.OAK_PLANKS)) {
            if (!ensureInventorySpaceForOutput(bot, source, output, crafts, crafts * headCount, 0, reserveItems)) {
                if (shortfall != null) shortfall.packFull = true;
                return 0;
            }
        } else {
            reserveItems.put(mat.headItem(), crafts * headCount);
            if (!ensureInventorySpaceForOutput(bot, source, output, crafts, 0, 0, reserveItems)) {
                if (shortfall != null) shortfall.packFull = true;
                return 0;
            }
        }

        boolean woodHead = mat.headItem().equals(Items.OAK_PLANKS);
        if (commitCraft(bot, output, crafts, () -> {
            if (!consumeItemOnServer(bot, Items.STICK, crafts * stickCount)) {
                return false;
            }
            return woodHead
                    ? consumePlanksOnServer(bot, crafts * headCount)
                    : consumeItemOnServer(bot, mat.headItem(), crafts * headCount);
        }) != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }

        LOGGER.info("Crafted {} {}(s) using {} (sticks {} each, heads {}x {})",
                crafts,
                kind.name().toLowerCase(Locale.ROOT),
                mat.name(),
                stickCount,
                headCount,
                mat.headItem().getName().getString());
        recordCraftHistory(commander, output);
        return crafts;
    }

    /**
     * Whether the server's crafting recipes still make {@code toolOutput(kind, mat)} from the grid
     * the fixed table assumes ({@link ToolRecipeCheckPolicy#layout}). The lookup runs on the server
     * thread (inline when already there); a timeout allows the craft. A refusal is added to
     * {@code refusals}, which the request logs once.
     */
    private static boolean serverRecipeMatchesTable(ServerPlayerEntity bot, ToolKind kind, ToolMaterial mat,
                                                    ToolRecipeCheckPolicy.Refusals refusals) {
        MinecraftServer server = serverOf(bot);
        if (server == null || !(bot.getEntityWorld() instanceof ServerWorld world)) {
            return true;
        }
        Item output = toolOutput(kind, mat);
        Item head = mat.headItem();
        String layout = ToolRecipeCheckPolicy.layout(kind.name());
        ToolRecipeCheckPolicy.Lookup lookup = SupplyServerHop.call(server, () -> {
            List<ItemStack> grid = new ArrayList<>(9);
            for (char c : layout.toCharArray()) {
                grid.add(c == 'H' ? new ItemStack(head) : c == 'S' ? new ItemStack(Items.STICK) : ItemStack.EMPTY);
            }
            net.minecraft.recipe.input.CraftingRecipeInput input =
                    net.minecraft.recipe.input.CraftingRecipeInput.create(3, 3, grid);
            var match = server.getRecipeManager().getFirstMatch(net.minecraft.recipe.RecipeType.CRAFTING, input, world);
            if (match.isEmpty()) {
                return ToolRecipeCheckPolicy.Lookup.NO_MATCH;
            }
            ItemStack result = match.get().value().craft(input, world.getRegistryManager());
            return result.isOf(output) ? ToolRecipeCheckPolicy.Lookup.MAKES_TOOL : ToolRecipeCheckPolicy.Lookup.MAKES_OTHER;
        }, CHEST_PULL_SCAN_HOP_MS, ToolRecipeCheckPolicy.Lookup.TIMED_OUT);
        if (!ToolRecipeCheckPolicy.allows(lookup)) {
            refusals.add(Registries.ITEM.getId(output).toString(), lookup);
            return false;
        }
        if (lookup == ToolRecipeCheckPolicy.Lookup.TIMED_OUT) {
            LOGGER.warn("Recipe check for {} timed out on the server thread; crafting from the tool table",
                    Registries.ITEM.getId(output));
        }
        return true;
    }

    /** The tool item one kind and material make. */
    private static net.minecraft.item.Item toolOutput(ToolKind kind, ToolMaterial mat) {
        return switch (kind) {
            case AXE -> resolveTiered(mat, Items.WOODEN_AXE, Items.STONE_AXE, Items.IRON_AXE, Items.GOLDEN_AXE, Items.DIAMOND_AXE);
            case SHOVEL -> resolveTiered(mat, Items.WOODEN_SHOVEL, Items.STONE_SHOVEL, Items.IRON_SHOVEL, Items.GOLDEN_SHOVEL, Items.DIAMOND_SHOVEL);
            case PICKAXE -> resolveTiered(mat, Items.WOODEN_PICKAXE, Items.STONE_PICKAXE, Items.IRON_PICKAXE, Items.GOLDEN_PICKAXE, Items.DIAMOND_PICKAXE);
            case HOE -> resolveTiered(mat, Items.WOODEN_HOE, Items.STONE_HOE, Items.IRON_HOE, Items.GOLDEN_HOE, Items.DIAMOND_HOE);
            case SWORD -> resolveTiered(mat, Items.WOODEN_SWORD, Items.STONE_SWORD, Items.IRON_SWORD, Items.GOLDEN_SWORD, Items.DIAMOND_SWORD);
        };
    }

    // ── One combined chest ask (Bradley 2026-10-23) ──────────────────────────────────────────

    /** One exact chest stack the plan may draw on: the listing's candidate, its pool and what the policy could grant. */
    private record BundleStack(PullCandidate stack, String pool, int grantable) {
    }

    /** One chest near the bot: its stacks and, per pool, what it could grant in all. Built on the server thread. */
    private record BundleChest(BlockPos pos, List<BundleStack> stacks, Map<String, Integer> pools) {
    }

    /** What the plan needs from the world: the bot's own counts per pool and the chests, nearest first. */
    private record BundleInput(Map<String, Integer> have, List<BundleChest> chests) {
        /** Each chest's grantable count per pool, nearest first. */
        List<Map<String, Integer>> chestPools() {
            List<Map<String, Integer>> pools = new ArrayList<>(chests.size());
            for (BundleChest chest : chests) {
                pools.add(chest.pools());
            }
            return pools;
        }
    }

    /**
     * One craft's combined ask, as {@link #askChestForCraftMaterials} needs it.
     *
     * @param craftFor   the craft to plan from what was gathered (a bed picks its wool colour from
     *                   it); {@code null} means nothing to plan, today's path runs
     * @param match      the exact items this craft draws on besides planks, logs and sticks
     * @param amount     how many of the target
     * @param needsTable whether the craft is a 3×3 recipe (its table joins the ask when none is near)
     * @param headKeys   the keys whose absence everywhere makes the craft hopeless
     *                   ({@link CraftBundleAskPolicy#headHopeless}); empty for a craft with no
     *                   alternative material
     */
    private record CraftAsk(java.util.function.Function<BundleInput, CraftBundleAskPolicy.KnownCraft> craftFor,
                            Predicate<ItemStack> match,
                            int amount,
                            boolean needsTable,
                            List<String> headKeys) {
    }

    /**
     * One tool craft's ask: its head items (planks for wood) and sticks; see
     * {@link #askChestForCraftMaterials} for the flow.
     */
    private static CraftBundleAskPolicy.Next askChestForToolMaterials(ServerPlayerEntity bot,
                                                                      ServerCommandSource source,
                                                                      ToolKind kind,
                                                                      ToolMaterial mat,
                                                                      int amount,
                                                                      int headCount,
                                                                      int stickCount,
                                                                      ToolShortfall shortfall) {
        if (mat == null) {
            return CraftBundleAskPolicy.Next.CONTINUE;
        }
        Item head = mat.headItem();
        boolean headIsPlanks = head.equals(Items.OAK_PLANKS);
        String headKey = headIsPlanks ? CraftBundleAskPolicy.PLANKS : Registries.ITEM.getId(head).toString();
        String toolId = Registries.ITEM.getId(toolOutput(kind, mat)).toString();
        String label = toolLabel(kind, mat);
        CraftBundleAskPolicy.KnownCraft tool = new CraftBundleAskPolicy.KnownCraft(toolId,
                CraftBundleAskPolicy.toolRecipe(headKey, headCount, stickCount), label, label + "s");
        CraftAsk ask = new CraftAsk(input -> tool, s -> !headIsPlanks && s.isOf(head), amount, true,
                CraftBundleAskPolicy.headKeys(headKey));
        return askChestForCraftMaterials(bot, source, ask, shortfall);
    }

    /**
     * The ask for a craft in {@link CraftBundleAskPolicy#known}'s table (ladder, torch, shield,
     * bucket, shears, furnace, chest, crafting table); an item not in the table asks nothing.
     *
     * @param match      the exact items the craft draws on besides planks, logs and sticks
     * @param needsTable whether the craft is a 3×3 recipe
     */
    private static CraftBundleAskPolicy.Next askChestForKnownCraft(ServerPlayerEntity bot,
                                                                   ServerCommandSource source,
                                                                   Item output,
                                                                   int amount,
                                                                   Predicate<ItemStack> match,
                                                                   boolean needsTable) {
        if (output == null) {
            return CraftBundleAskPolicy.Next.CONTINUE;
        }
        CraftBundleAskPolicy.KnownCraft craft = CraftBundleAskPolicy.known(Registries.ITEM.getId(output).toString());
        if (craft == null) {
            return CraftBundleAskPolicy.Next.CONTINUE;
        }
        return askChestForCraftMaterials(bot, source, new CraftAsk(input -> craft, match, amount, needsTable, List.of()), null);
    }

    /**
     * Everything one craft lacks, asked of one chest in ONE prompt (Bradley's ruling of
     * 2026-10-23), before the station and the per-item sub-steps. The bot's own counts and each
     * chest's grantable counts (reserve already out) are gathered on the server thread
     * ({@link #gatherBundleInput}, through {@link SupplyServerHop} from a worker); the recipe
     * lookup ({@link CraftBundleAskPolicy#craftRecipes}), the plan ({@link CraftSupplyNeedPolicy})
     * and the chest choice ({@link CraftBundleAskPolicy}) run on the caller's thread; the one ask
     * and the takes run through {@link SupplyWithdrawals#withdrawBundle}.
     *
     * <p>Worker threads only. The worker waits for the owner's answer ({@link SupplyWithdrawals.WaitMode#UNTIL_ANSWERED}),
     * walks once when the answer is yes but the chest is out of reach, and converts taken logs to
     * the planks the craft counted on. On the server thread (the idle stone upgrade from
     * {@code onServerTick}) nothing is asked and the per-item pulls run as before the bundle: that
     * caller cannot wait, and it retries no sooner than the grant lives, so a prompt it opened
     * would never be redeemed and would reopen on every retry. Nothing to ask (no chest, nothing
     * needed, nothing grantable) keeps today's per-item path too.
     *
     * @param shortfall a strict tool craft's shortfall, which carries the stop line instead of a
     *                  chat message; {@code null} for every other craft
     * @return what the craft does next; {@link CraftBundleAskPolicy.Next#STOP_WITH_LINE} has said
     *         its line (or left it in {@code shortfall} for a strict craft)
     */
    private static CraftBundleAskPolicy.Next askChestForCraftMaterials(ServerPlayerEntity bot,
                                                                       ServerCommandSource source,
                                                                       CraftAsk ask,
                                                                       ToolShortfall shortfall) {
        if (bot == null || source == null || ask == null || !(source.getWorld() instanceof ServerWorld world)) {
            return CraftBundleAskPolicy.Next.CONTINUE;
        }
        MinecraftServer server = world.getServer();
        if (server == null) {
            return CraftBundleAskPolicy.Next.CONTINUE;
        }
        if (server.isOnThread()) {
            // A server-thread craft cannot wait for the answer and would not be back before the
            // grant expired: it keeps the per-item pulls, exactly as before the bundle.
            return CraftBundleAskPolicy.Next.CONTINUE;
        }
        Predicate<ItemStack> extra = ask.match() == null ? s -> false : ask.match();
        Predicate<ItemStack> match = s -> isPlank(s) || isLog(s) || s.isOf(Items.STICK) || extra.test(s);
        boolean tableMustBeCrafted = ask.needsTable() && !tableAvailableWithoutCrafting(bot, source);
        BundleInput input = SupplyServerHop.call(server, () -> gatherBundleInput(world, bot, match),
                CHEST_PULL_SCAN_HOP_MS, null);
        if (input == null || input.chests().isEmpty()) {
            return CraftBundleAskPolicy.Next.CONTINUE;
        }
        CraftBundleAskPolicy.KnownCraft craft = ask.craftFor() == null ? null : ask.craftFor().apply(input);
        if (craft == null) {
            return CraftBundleAskPolicy.Next.CONTINUE;
        }
        int amount = Math.max(1, ask.amount());
        java.util.function.Function<String, CraftSupplyNeedPolicy.Recipe> recipes = CraftBundleAskPolicy.craftRecipes(
                craft, amount, tableMustBeCrafted);
        List<CraftSupplyNeedPolicy.Plan> plans = new ArrayList<>(input.chests().size());
        for (BundleChest chest : input.chests()) {
            plans.add(CraftSupplyNeedPolicy.plan(CraftBundleAskPolicy.CRAFT_SET, 1, recipes, input.have(), chest.pools(),
                    CraftSupplyNeedPolicy.Limits.defaults()));
        }
        if (CraftBundleAskPolicy.headHopeless(plans, ask.headKeys())) {
            LOGGER.info("Craft bundle: no chest near {} can complete {} ({} missing everywhere); skipping it",
                    bot.getName().getString(), craft.singular(), ask.headKeys());
            return CraftBundleAskPolicy.Next.SKIP_MATERIAL;
        }
        // A bed's wool must come whole from the one chest asked: a chest with the planks alone is
        // never asked (nor is one with the wool but not the planks: today's path runs instead).
        int chosen = CraftBundleAskPolicy.chooseChest(plans, craft.mustComplete());
        if (chosen < 0) {
            if (craft.mustComplete() != null) {
                LOGGER.info("Craft bundle: no one chest near {} completes {} ({} must come whole); keeping the per-item path",
                        bot.getName().getString(), craft.singular(), craft.mustComplete());
            }
            return CraftBundleAskPolicy.Next.CONTINUE;
        }
        CraftSupplyNeedPolicy.Plan plan = plans.get(chosen);
        BundleChest chest = input.chests().get(chosen);
        SupplyBundlePromptPolicy.Decision decision = SupplyBundlePromptPolicy.decide(plan);
        if (decision != SupplyBundlePromptPolicy.Decision.ASK_ALL
                && decision != SupplyBundlePromptPolicy.Decision.ASK_PARTIAL) {
            return CraftBundleAskPolicy.Next.CONTINUE;
        }
        // Each pooled line ("3 planks") becomes one ask per exact stack the chest holds of that pool.
        List<SupplyWithdrawals.BundleAsk> asks = new ArrayList<>();
        List<SupplyBundlePromptPolicy.Shown> askedShown = new ArrayList<>();
        for (CraftSupplyNeedPolicy.Line line : plan.fromChest()) {
            List<BundleStack> ofPool = new ArrayList<>();
            for (BundleStack stack : chest.stacks()) {
                if (stack.pool().equals(line.item())) {
                    ofPool.add(stack);
                }
            }
            int[] grantable = new int[ofPool.size()];
            for (int i = 0; i < ofPool.size(); i++) {
                grantable[i] = ofPool.get(i).grantable();
            }
            int[] takes = CraftBundleAskPolicy.splitLine(line.count(), grantable);
            for (int i = 0; i < takes.length; i++) {
                if (takes[i] > 0) {
                    ItemStack sample = ofPool.get(i).stack().sample();
                    asks.add(new SupplyWithdrawals.BundleAsk(sample, takes[i], takes[i]));
                    askedShown.add(new SupplyBundlePromptPolicy.Shown(takes[i], sample.getName().getString()));
                }
            }
        }
        if (asks.isEmpty()) {
            return CraftBundleAskPolicy.Next.CONTINUE;
        }
        List<SupplyBundlePromptPolicy.Shown> missing = new ArrayList<>();
        for (CraftSupplyNeedPolicy.Line line : plan.missing()) {
            missing.add(new SupplyBundlePromptPolicy.Shown(line.count(), poolDisplayName(line.item(), line.count())));
        }
        String purpose = CraftBundleAskPolicy.purposeText(craft.singular(), craft.plural(), amount, tableMustBeCrafted);
        // A worker (the only caller past the thread check above) waits for the one answer.
        SupplyWithdrawals.WaitMode mode = SupplyWithdrawals.WaitMode.UNTIL_ANSWERED;
        // A /bot stop (or any abort of this bot's task) ends the worker's wait for the owner.
        UUID botId = bot.getUuid();
        java.util.function.BooleanSupplier abort = () -> TaskService.isAbortRequested(botId);
        SupplyWithdrawals.BundleResult result = SupplyWithdrawals.withdrawBundle(bot, chest.pos(), asks, purpose,
                missing, mode, abort);
        if (result.kind() == SupplyWithdrawals.Kind.READY) {
            // Permitted but out of reach: walk there once, then take; the second call checks reach itself.
            moveNearBlock(bot, source, chest.pos(), STATION_REACH_SQ);
            result = SupplyWithdrawals.withdrawBundle(bot, chest.pos(), asks, purpose, missing, mode, abort);
        }
        if (result.moved() > 0) {
            // The plan counted the logs it asked for as planks: make them so, as the per-item path would.
            ensurePlanksFromLogs(bot, CraftBundleAskPolicy.planksWanted(craft.recipe(), amount,
                    countItem(bot, Items.STICK), tableMustBeCrafted));
        }
        CraftBundleAskPolicy.Next next = CraftBundleAskPolicy.afterBundle(result.kind(), result.why());
        LOGGER.info("Craft bundle for {} ({}): chest={} asked={} missing={} result={} moved={} why={} next={}",
                bot.getName().getString(), purpose, chest.pos().toShortString(),
                SupplyBundlePromptPolicy.join(askedShown), SupplyBundlePromptPolicy.join(missing),
                result.kind(), result.moved(), result.why(), next);
        if (next == CraftBundleAskPolicy.Next.STOP_WITH_LINE) {
            String line = CraftBundleAskPolicy.stopLine(purpose, askedShown, result.why());
            if (shortfall != null) {
                if (shortfall.message == null) {
                    shortfall.message = line;
                }
            } else {
                sendCraftTableNeededOnce(bot, source, line);
            }
        }
        return next;
    }

    /**
     * Server thread only (chests read as absent anywhere else). The bot's own counts per pool and,
     * per chest near it (nearest first, in reach or not: a worker walks once for a yes), every
     * stack of the pools this craft draws on with what the supply policy could grant of it
     * ({@link SupplyWithdrawals#grantableEstimate}: allowlisted, above the reserve). Read-only.
     */
    private static BundleInput gatherBundleInput(ServerWorld world, ServerPlayerEntity bot, Predicate<ItemStack> match) {
        Map<String, Integer> have = new HashMap<>();
        InventoryIterator.stream(bot).forEach(slot -> {
            ItemStack stack = slot.stack();
            if (stack != null && !stack.isEmpty() && match.test(stack)) {
                have.merge(bundlePool(stack), stack.getCount(), Integer::sum);
            }
        });
        Map<BlockPos, List<BundleStack>> byChest = new LinkedHashMap<>();
        for (PullCandidate candidate : findPullCandidates(world, bot, match, false)) {
            int grantable = SupplyWithdrawals.grantableEstimate(world, candidate.sample(), candidate.count());
            if (grantable <= 0) {
                continue;
            }
            String pool = bundlePool(candidate.sample());
            byChest.computeIfAbsent(candidate.chestPos(), k -> new ArrayList<>())
                    .add(new BundleStack(candidate, pool, grantable));
        }
        List<BundleChest> chests = new ArrayList<>(byChest.size());
        for (Map.Entry<BlockPos, List<BundleStack>> e : byChest.entrySet()) {
            Map<String, Integer> pools = new HashMap<>();
            for (BundleStack stack : e.getValue()) {
                pools.merge(stack.pool(), stack.grantable(), Integer::sum);
            }
            chests.add(new BundleChest(e.getKey(), e.getValue(), pools));
        }
        return new BundleInput(have, chests);
    }

    private static boolean isLog(ItemStack stack) {
        return stack != null && !stack.isEmpty() && stack.isIn(net.minecraft.registry.tag.ItemTags.LOGS);
    }

    /** Coal or charcoal: either lights a torch. */
    private static boolean isTorchFuel(ItemStack stack) {
        return stack != null && (stack.isOf(Items.COAL) || stack.isOf(Items.CHARCOAL));
    }

    /** The blocks a furnace takes, as {@link #countCobble} counts them. */
    private static boolean isStoneCraftingMaterial(ItemStack stack) {
        return stack != null && (stack.isOf(Items.COBBLESTONE) || stack.isOf(Items.COBBLED_DEEPSLATE)
                || stack.isOf(Items.BLACKSTONE));
    }

    /** The plan's key for a stack: its pool (planks, logs, torch fuel, stone) or its exact item id. */
    private static String bundlePool(ItemStack stack) {
        return CraftBundleAskPolicy.poolKey(Registries.ITEM.getId(stack.getItem()).toString(),
                isPlank(stack), isLog(stack), isTorchFuel(stack), isStoneCraftingMaterial(stack));
    }

    /** The prompt's name for a plan item: the pools by name, anything else by its item name. */
    private static String poolDisplayName(String key, int count) {
        String pool = CraftBundleAskPolicy.poolDisplayName(key, count);
        if (pool != null) {
            return pool;
        }
        Identifier id = Identifier.tryParse(key);
        if (id == null) {
            return key;
        }
        return Registries.ITEM.getOptionalValue(id).map(item -> item.getName().getString()).orElse(key);
    }

    private static net.minecraft.item.Item resolveTiered(ToolMaterial mat,
                                                         net.minecraft.item.Item wood,
                                                         net.minecraft.item.Item stone,
                                                         net.minecraft.item.Item iron,
                                                         net.minecraft.item.Item gold,
                                                         net.minecraft.item.Item diamond) {
        if (mat.headItem().equals(Items.DIAMOND)) return diamond;
        if (mat.headItem().equals(Items.IRON_INGOT)) return iron;
        if (mat.headItem().equals(Items.GOLD_INGOT)) return gold;
        if (mat.name().equals("stone")) return stone;
        return wood;
    }

    private static String listAvailableMaterials(ServerPlayerEntity bot, List<ToolMaterial> mats) {
        List<String> available = new ArrayList<>();
        for (ToolMaterial m : mats) {
            int count = m.headItem().equals(Items.OAK_PLANKS)
                    ? countPlanks(bot)
                    : countItem(bot, m.headItem());
            if (count >= m.headCount()) {
                available.add(m.name() + " (" + count + ")");
            }
        }
        return available.isEmpty() ? "none" : String.join(", ", available);
    }

    private static int craftShield(ServerPlayerEntity bot,
                                   ServerCommandSource source,
                                   ServerPlayerEntity commander,
                                   int amount) {
        if (!hasRecipePermission(commander, serverOf(bot), Items.SHIELD)) {
            say(source, recipeRefusalLine());
            return 0;
        }
        // One combined chest ask for the planks, the iron ingot and the table's planks.
        switch (askChestForKnownCraft(bot, source, Items.SHIELD, amount, s -> s.isOf(Items.IRON_INGOT), true)) {
            case STOP_SILENT, STOP_WITH_LINE -> {
                return 0;
            }
            default -> {
            }
        }
        if (!ensureCraftingStation(bot, source)) {
            sendCraftTableNeededOnce(bot, source, "I need a crafting table placed nearby to craft a shield.");
            return 0;
        }
        ensurePlanksAvailable(bot, source, 6 * amount);
        ensureItemAvailable(bot, source, Items.IRON_INGOT, amount);
        int planks = countPlanks(bot);
        int iron = countItem(bot, Items.IRON_INGOT);
        int crafts = Math.min(amount, Math.min(planks / 6, iron / 1));
        if (crafts <= 0) {
            say(source, "Shield needs 6 planks and 1 iron ingot each.");
            return 0;
        }
        Map<Item, Integer> reserveItems = new HashMap<>();
        reserveItems.put(Items.IRON_INGOT, crafts);
        if (!ensureInventorySpaceForOutput(bot, source, Items.SHIELD, crafts, crafts * 6, 0, reserveItems)) {
            return 0;
        }
        if (commitCraft(bot, Items.SHIELD, crafts,
                () -> consumePlanksOnServer(bot, crafts * 6)
                        && consumeItemOnServer(bot, Items.IRON_INGOT, crafts)) != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, Items.SHIELD);
        return crafts;
    }

    public static boolean ensureCraftingStation(ServerPlayerEntity bot, ServerCommandSource source) {
        return ensureCraftingStation(bot, source, false);
    }

    /**
     * @param quiet the caller sends its own line for a missing table, so the table-craft and
     *              table-needed failure lines here stay unsaid (log lines are unchanged)
     */
    private static boolean ensureCraftingStation(ServerPlayerEntity bot, ServerCommandSource source, boolean quiet) {
        if (bot == null) return false;
        // On the server thread (idle hobbies, /bot cook, auto-cook, RideSync) the bot never walks,
        // nudges or carves: a walk there only sets velocity and waits for a tick that cannot run.
        // It uses a table already in reach, or places one on a cell that is ready now.
        boolean onServerThread = isServerThreadCall(source, bot);
        // A table the bot recently failed to reach is passed over (see skipsFailedTable), so the
        // scan can pick another one or fall through to placing or crafting a table.
        // Check nearby crafting table
        BlockPos botPos = bot.getBlockPos();
        ServerWorld world = source.getWorld();
        BlockPos nearest = null;
        int radius = CraftingStationPolicy.scanHorizontal(onServerThread);
        int ySpan = CraftingStationPolicy.scanVertical(onServerThread);
        // Set when the server thread passed over a table it would have had to walk to.
        boolean skippedTableOutOfReach = false;

        // Prefer a remembered table location for this bot/world (fast, avoids large scans).
        WorldPos remembered = LAST_KNOWN_CRAFTING_TABLE.get(bot.getUuid());
        if (remembered != null && remembered.worldKey() != null && remembered.worldKey().equals(world.getRegistryKey())) {
            BlockPos pos = remembered.pos();
            if (pos != null && botPos.getSquaredDistance(pos) <= MAX_REMEMBERED_TABLE_DIST_SQ) {
                if (onServerThread && world.isChunkLoaded(pos)
                        && !world.getBlockState(pos).isOf(net.minecraft.block.Blocks.CRAFTING_TABLE)) {
                    // Gone: forget it before the reach test, as the check below does for a chosen
                    // table, so the scan still runs and a miss reports no-table, not far-table.
                    LAST_KNOWN_CRAFTING_TABLE.remove(bot.getUuid());
                } else if (skipsFailedTable(bot, botPos, pos, onServerThread)) {
                    // The table we just failed to reach: leave nearest null so the scan runs.
                    LAST_KNOWN_CRAFTING_TABLE.remove(bot.getUuid());
                } else if (CraftingStationPolicy.acceptKnownTable(onServerThread, withinStationReach(bot, pos))) {
                    nearest = pos.toImmutable();
                } else {
                    skippedTableOutOfReach = true;
                }
            }
        }

        // First: use commander look target if it's a crafting table.
        BlockPos commanderLook = null;
        if (source.getPlayer() != null && (source.getServer() == null || source.getServer().isOnThread())) {
            var hit = source.getPlayer().raycast(COMMANDER_LOOK_RANGE, 0, false);
            if (hit instanceof net.minecraft.util.hit.BlockHitResult bhr) {
                commanderLook = bhr.getBlockPos();
            }
        }
        if (commanderLook != null && world.getBlockState(commanderLook).isOf(net.minecraft.block.Blocks.CRAFTING_TABLE)
                && !skipsFailedTable(bot, botPos, commanderLook, onServerThread)) {
            if (CraftingStationPolicy.acceptKnownTable(onServerThread, withinStationReach(bot, commanderLook))) {
                nearest = commanderLook.toImmutable();
            } else {
                skippedTableOutOfReach = true;
            }
        }

        if (nearest == null) {
            double best = Double.MAX_VALUE;
            for (BlockPos pos : findBlocksInBox(world, botPos.add(-radius, -ySpan, -radius),
                    botPos.add(radius, ySpan, radius), CraftingHelper::isCraftingTable, "Crafting table", true)) {
                if (skipsFailedTable(bot, botPos, pos, onServerThread)) {
                    continue;
                }
                if (!CraftingStationPolicy.acceptKnownTable(onServerThread, withinStationReach(bot, pos))) {
                    skippedTableOutOfReach = true;
                    continue;
                }
                double distSq = botPos.getSquaredDistance(pos);
                if (distSq < best) {
                    best = distSq;
                    nearest = pos;
                }
            }
        }
        if (nearest != null) {
            // If the chunk is loaded and the remembered table is gone, drop it.
            if (world.isChunkLoaded(nearest) && !world.getBlockState(nearest).isOf(net.minecraft.block.Blocks.CRAFTING_TABLE)) {
                LAST_KNOWN_CRAFTING_TABLE.remove(bot.getUuid());
                nearest = null;
            }
        }
        if (nearest != null) {
            // If we recently failed to reach this table, skip expensive movement and
            // fall through to the placement/crafting path instead.
            if (skipsFailedTable(bot, botPos, nearest, onServerThread)) {
                LOGGER.info("Skipping unreachable crafting table at {} (cooldown active)", nearest.toShortString());
                nearest = null;
            }
        }
        if (nearest != null) {
            double distSq = botPos.getSquaredDistance(nearest);
            logStationStep(onServerThread, "Found nearby crafting table at {}", nearest.toShortString());
            LAST_KNOWN_CRAFTING_TABLE.put(bot.getUuid(), new WorldPos(world.getRegistryKey(), nearest.toImmutable()));
            if (!CraftingStationPolicy.mayWalk(onServerThread)) {
                // Only a table in reach gets this far on the server thread: use it from here, with
                // no stand search, approach walk, nudge or leaf clearing. The cooldowns clear only once
                // the table is usable: a blocked one keeps the "I need a crafting table" chat throttled.
                if (ensureStationInteractable(bot, nearest, STATION_REACH_SQ)) {
                    CRAFT_TABLE_REACH_FAILURE.remove(bot.getUuid());
                    clearTableLineCooldown(bot);
                    CRAFT_STATION_DECLINE_LOGGED.remove(bot.getUuid());
                    return true;
                }
                logTickSideDecline(bot, "table-blocked");
                return false;
            }
            if (distSq > 36.0D) { // >6 blocks away
                say(source,
                        "Give me a moment. I'll use the crafting table at "
                                + nearest.getX() + ", " + nearest.getY() + ", " + nearest.getZ() + ".");
            }

            // If this table is far enough that its chunk may be unloaded, approach conservatively first
            // (avoid scanning standable blocks which can chunk-load and hitch).
            if (!world.isChunkLoaded(nearest) && distSq > (CraftingStationPolicy.WORKER_SCAN_HORIZONTAL * (double) CraftingStationPolicy.WORKER_SCAN_HORIZONTAL)) {
                boolean allowTeleport = SkillPreferences.teleportDuringSkills(bot);
                List<BlockPos> approaches = List.of(
                        nearest.north(),
                        nearest.south(),
                        nearest.east(),
                        nearest.west()
                );
                for (BlockPos approach : approaches) {
                    MovementService.MovementPlan plan = new MovementService.MovementPlan(
                            MovementService.Mode.DIRECT,
                            approach,
                            approach,
                            null,
                            null,
                            bot.getHorizontalFacing());
                    MovementService.MovementResult res = MovementService.execute(bot.getCommandSource(), bot, plan, allowTeleport, true);
                    if (res.success() || bot.getBlockPos().getSquaredDistance(nearest) <= STATION_REACH_SQ) {
                        if (ensureStationInteractable(bot, nearest, STATION_REACH_SQ)) {
                            CRAFT_TABLE_REACH_FAILURE.remove(bot.getUuid());
                            clearTableLineCooldown(bot);
                            return true;
                        }
                    }
                    ReturnBaseStuckService.tickAndCheckStuck(bot, Vec3d.ofCenter(nearest));
                }
                // Fall through to the normal standable scan once the chunk is likely loaded.
            }
            List<BlockPos> standables = findStandableOptions(world, nearest, 3);
            LOGGER.info("Standable options near crafting table ({}): {}", nearest.toShortString(), standables.size());
            if (standables.isEmpty()) {
                LOGGER.warn("No standable spot near crafting table at {} — scanning for alternatives", nearest.toShortString());
                BlockPos unreachable = nearest;
                LAST_KNOWN_CRAFTING_TABLE.remove(bot.getUuid());
                // Re-scan for a different, accessible table
                nearest = null;
                double best2 = Double.MAX_VALUE;
                for (BlockPos pos2 : findBlocksInBox(world, botPos.add(-radius, -ySpan, -radius),
                        botPos.add(radius, ySpan, radius), CraftingHelper::isCraftingTable, "Alternative crafting table", true)) {
                    if (pos2.equals(unreachable) || skipsFailedTable(bot, botPos, pos2, onServerThread)) continue;
                    List<BlockPos> altStandables = findStandableOptions(world, pos2, 3);
                    if (altStandables.isEmpty()) continue;
                    double distSq2 = botPos.getSquaredDistance(pos2);
                    if (distSq2 < best2) {
                        best2 = distSq2;
                        nearest = pos2;
                        standables = altStandables;
                    }
                }
                if (nearest == null) {
                    LOGGER.warn("No accessible crafting table found in range");
                    // Fall through to placement/crafting path below
                }
            }
            if (nearest != null && !standables.isEmpty()) {
                BlockPos approach = standables.get(0);
                LOGGER.info("Selected approach {} (dist={})", approach.toShortString(), Math.sqrt(approach.getSquaredDistance(nearest)));
                if (bot.getBlockPos().getSquaredDistance(approach) <= STATION_REACH_SQ) {
                    CRAFT_TABLE_REACH_FAILURE.remove(bot.getUuid());
                    clearTableLineCooldown(bot);
                    return ensureStationInteractable(bot, nearest, STATION_REACH_SQ);
                }

                // Clear leaf/snow obstructions along the path to the crafting table.
                clearPathObstructions(bot, world, approach);

                boolean allowTeleport = SkillPreferences.teleportDuringSkills(bot);
                MovementService.MovementPlan plan = new MovementService.MovementPlan(
                        MovementService.Mode.DIRECT,
                        approach,
                        approach,
                        null,
                        null,
                        bot.getHorizontalFacing());
                MovementService.MovementResult res = MovementService.execute(bot.getCommandSource(), bot, plan, allowTeleport, true);
                if (res.success() || bot.getBlockPos().getSquaredDistance(approach) <= STATION_REACH_SQ) {
                    LOGGER.info("Reached crafting table approach {}", approach.toShortString());
                    CRAFT_TABLE_REACH_FAILURE.remove(bot.getUuid());
                    clearTableLineCooldown(bot);
                    return ensureStationInteractable(bot, nearest, STATION_REACH_SQ);
                }
                ReturnBaseStuckService.tickAndCheckStuck(bot, Vec3d.ofCenter(nearest));
                MovementService.clearRecentWalkAttempt(bot.getUuid());
                boolean close = MovementService.nudgeTowardUntilClose(bot, approach, STATION_REACH_SQ, 2200L, 0.14, "craft-table-nudge");
                if (!close) {
                    LOGGER.warn("Failed to reach crafting table at {}", nearest.toShortString());
                    if (CraftingStationPolicy.armsReachFailCooldown(onServerThread)) {
                        CRAFT_TABLE_REACH_FAILURE.put(bot.getUuid(), new ReachFail(nearest.asLong(), System.currentTimeMillis()));
                        // Forget it too, or the next call picks it again and never scans.
                        LAST_KNOWN_CRAFTING_TABLE.remove(bot.getUuid());
                    }
                    ReturnBaseStuckService.tickAndCheckStuck(bot, Vec3d.ofCenter(nearest));
                }
                if (close && ensureStationInteractable(bot, nearest, STATION_REACH_SQ)) {
                    CRAFT_TABLE_REACH_FAILURE.remove(bot.getUuid());
                    clearTableLineCooldown(bot);
                    return true;
                }
                // Fall through to placement/crafting path instead of giving up.
                LOGGER.info("Unreachable crafting table at {}; trying to place or craft one nearby", nearest.toShortString());
            }
        }

        // Try placing from inventory
        int slot = findItemInInventory(bot, Items.CRAFTING_TABLE);
        if (slot != -1) {
            PreparedPlacement prepared = prepareNearbyUtilityPlacement(source, bot, world, bot.getBlockPos(), "crafting_table", STATION_REACH_SQ);
            if (prepared == null) {
                warnStationStep(onServerThread, "Failed to place crafting table from inventory near {}", botPos.toShortString());
                if (!quiet) tellStationFailure(bot, source, "I couldn't place a crafting table here.");
                declineIfTickSide(bot, onServerThread, "no-placement-cell");
                return false;
            }
            BlockPos placeAt = prepared.placePos();
            BotActions.PlaceResult placeResult = BotActions.tryPlaceBlockAt(bot, placeAt, Direction.UP, java.util.List.of(Items.CRAFTING_TABLE));
            boolean placed = placeResult.success() && world.getBlockState(placeAt).isOf(net.minecraft.block.Blocks.CRAFTING_TABLE);
            if (!placed && isLocalPlacementIntersection(placeResult) && CraftingStationPolicy.mayWalk(onServerThread)) {
                placed = retryCraftingTablePlacementAfterLocalReposition(source, bot, world, prepared, placeAt, "crafting-table-place");
            }
            if (!placed) {
                warnStationStep(onServerThread, "Failed to place crafting table from inventory near {} detail={}",
                        bot.getBlockPos().toShortString(), placeResult.reason());
                if (!quiet) tellStationFailure(bot, source, "I couldn't place a crafting table here.");
                declineIfTickSide(bot, onServerThread, placeFailureReason(placeResult));
                return false;
            }
            LOGGER.info("Placed crafting table from inventory at {}", placeAt.toShortString());
            LAST_KNOWN_CRAFTING_TABLE.put(bot.getUuid(), new WorldPos(world.getRegistryKey(), placeAt.toImmutable()));
            if (!CraftingStationPolicy.mayWalk(onServerThread)) {
                return usePlacedTableWithoutWalking(bot, placeAt);
            }
            boolean allowTeleport = SkillPreferences.teleportDuringSkills(bot);
            BlockPos approachTarget = prepared.standPos() != null ? prepared.standPos() : placeAt;
            MovementService.MovementPlan plan = new MovementService.MovementPlan(
                    MovementService.Mode.DIRECT,
                    approachTarget,
                    approachTarget,
                    null,
                    null,
                    bot.getHorizontalFacing());
            MovementService.MovementResult res = MovementService.execute(bot.getCommandSource(), bot, plan, allowTeleport, true);
            if (res.success() || bot.getBlockPos().getSquaredDistance(placeAt) <= STATION_REACH_SQ) {
                LOGGER.info("Reached newly placed crafting table at {}", placeAt.toShortString());
                clearTableLineCooldown(bot);
                return true;
            }
            LOGGER.warn("Failed to step to newly placed crafting table at {}: {}", placeAt.toShortString(), res.detail());
            ReturnBaseStuckService.tickAndCheckStuck(bot, Vec3d.ofCenter(placeAt));
            MovementService.clearRecentWalkAttempt(bot.getUuid());
            boolean close = MovementService.nudgeTowardUntilClose(bot, placeAt, STATION_REACH_SQ, 1500L, 0.14, "craft-place-nudge");
            return close;
        }

        // Try crafting a crafting table from materials — but only if we don't already have one in inventory
        // (prevents crafting duplicates when repeated calls fail to reach a just-placed table).
        if (findItemInInventory(bot, Items.CRAFTING_TABLE) != -1) {
            LOGGER.info("Already have a crafting table in inventory; skipping craft, placing directly.");
            // Jump to placement logic below via the "place from inventory" path above — re-check.
            BlockPos placeAtDirect = findNearbyStationPlacement(world, botPos);
            if (placeAtDirect == null) placeAtDirect = botPos.offset(bot.getHorizontalFacing());
            if (BotActions.placeBlockAt(bot, placeAtDirect, java.util.List.of(Items.CRAFTING_TABLE))
                    && world.getBlockState(placeAtDirect).isOf(net.minecraft.block.Blocks.CRAFTING_TABLE)) {
                LOGGER.info("Placed existing crafting table at {}", placeAtDirect.toShortString());
                LAST_KNOWN_CRAFTING_TABLE.put(bot.getUuid(), new WorldPos(world.getRegistryKey(), placeAtDirect.toImmutable()));
                return bot.getBlockPos().getSquaredDistance(placeAtDirect) <= STATION_REACH_SQ;
            }
        }
        // Don't spam-craft tables: a table crafted in the last minute that is still in range but could
        // not be used is not followed by another. With no table in range at all (the bot moved on, or
        // the table is gone), the cooldown has nothing to protect and the bot crafts one.
        Long lastCraft = CRAFT_TABLE_CRAFT_COOLDOWN.get(bot.getUuid());
        boolean cooldownActive = lastCraft != null && (System.currentTimeMillis() - lastCraft) < CRAFT_TABLE_CRAFT_COOLDOWN_MS;
        boolean tableInRange = cooldownActive && !findBlocksInBox(world, botPos.add(-radius, -ySpan, -radius),
                botPos.add(radius, ySpan, radius), CraftingHelper::isCraftingTable, "Crafting table cooldown", true).isEmpty();
        if (cooldownActive && !tableInRange) {
            logStationStep(onServerThread, "Table craft cooldown ignored: no crafting table within {} blocks of {}",
                    radius, botPos.toShortString());
        }
        if (CraftingStationPolicy.tableCraftCooldownBlocks(cooldownActive, tableInRange)) {
            logStationStep(onServerThread, "Skipping crafting table craft (cooldown active, last craft {}ms ago)",
                    System.currentTimeMillis() - lastCraft);
            declineIfTickSide(bot, onServerThread, skippedTableOutOfReach ? "far-table" : "no-table");
            return false;
        }
        // A craft that just failed for want of planks is not retried (nor its chest pulls) until
        // TABLE_NO_PLANKS_RETRY_MS passes, unless the bot now holds the planks.
        Long noPlanksUntil = TABLE_CRAFT_NO_PLANKS_UNTIL.get(bot.getUuid());
        if (!CraftingStationPolicy.mayTryTableCraft(noPlanksUntil, System.currentTimeMillis(), plankEquivalentHeld(bot))) {
            logStationStep(onServerThread, "Skipping crafting table craft (no planks, retry in {}ms)",
                    noPlanksUntil - System.currentTimeMillis());
            declineIfTickSide(bot, onServerThread, skippedTableOutOfReach ? "far-table" : "no-table");
            return false;
        }
        LOGGER.info("No crafting table found; attempting to craft one.");
        ensurePlanksAvailable(bot, source, 4);
        boolean crafted = craftCraftingTable(source, bot, source.getPlayer(), 1, quiet);
        if (crafted) {
            // Only a table actually made arms the no-spam cooldown: a craft that failed for want
            // of planks must not stop a retry once the planks are there.
            CRAFT_TABLE_CRAFT_COOLDOWN.put(bot.getUuid(), System.currentTimeMillis());
            TABLE_CRAFT_NO_PLANKS_UNTIL.remove(bot.getUuid());
        } else if (plankEquivalentHeld(bot) < CraftingStationPolicy.TABLE_PLANKS) {
            TABLE_CRAFT_NO_PLANKS_UNTIL.put(bot.getUuid(),
                    System.currentTimeMillis() + CraftingStationPolicy.TABLE_NO_PLANKS_RETRY_MS);
        }
        if (crafted && findItemInInventory(bot, Items.CRAFTING_TABLE) != -1) {
            PreparedPlacement prepared = prepareNearbyUtilityPlacement(source, bot, world, bot.getBlockPos(), "crafting_table", STATION_REACH_SQ);
            if (prepared == null) {
                warnStationStep(onServerThread, "Crafted a crafting table but failed to place it near {}", botPos.toShortString());
                if (!quiet) tellStationFailure(bot, source, "I crafted a crafting table but couldn't place it here.");
                declineIfTickSide(bot, onServerThread, "no-placement-cell");
                return false;
            }
            BlockPos placeAt = prepared.placePos();
            BotActions.PlaceResult placeResult = BotActions.tryPlaceBlockAt(bot, placeAt, Direction.UP, java.util.List.of(Items.CRAFTING_TABLE));
            boolean placed = placeResult.success() && world.getBlockState(placeAt).isOf(net.minecraft.block.Blocks.CRAFTING_TABLE);
            if (!placed && isLocalPlacementIntersection(placeResult) && CraftingStationPolicy.mayWalk(onServerThread)) {
                placed = retryCraftingTablePlacementAfterLocalReposition(source, bot, world, prepared, placeAt, "crafting-table-crafted-place");
            }
            if (!placed) {
                warnStationStep(onServerThread, "Crafted a crafting table but failed to place it near {} detail={}",
                        bot.getBlockPos().toShortString(), placeResult.reason());
                if (!quiet) tellStationFailure(bot, source, "I crafted a crafting table but couldn't place it here.");
                declineIfTickSide(bot, onServerThread, placeFailureReason(placeResult));
                return false;
            }
            LOGGER.info("Crafted and placed crafting table at {}", placeAt.toShortString());
            LAST_KNOWN_CRAFTING_TABLE.put(bot.getUuid(), new WorldPos(world.getRegistryKey(), placeAt.toImmutable()));
            if (!CraftingStationPolicy.mayWalk(onServerThread)) {
                return usePlacedTableWithoutWalking(bot, placeAt);
            }
            boolean allowTeleport = SkillPreferences.teleportDuringSkills(bot);
            BlockPos approachTarget = prepared.standPos() != null ? prepared.standPos() : placeAt;
            MovementService.MovementPlan plan = new MovementService.MovementPlan(
                    MovementService.Mode.DIRECT,
                    approachTarget,
                    approachTarget,
                    null,
                    null,
                    bot.getHorizontalFacing());
            MovementService.MovementResult res = MovementService.execute(bot.getCommandSource(), bot, plan, allowTeleport, true);
            if (res.success() || bot.getBlockPos().getSquaredDistance(placeAt) <= STATION_REACH_SQ) {
                clearTableLineCooldown(bot);
                return true;
            }
            ReturnBaseStuckService.tickAndCheckStuck(bot, Vec3d.ofCenter(placeAt));
            MovementService.clearRecentWalkAttempt(bot.getUuid());
            boolean close = MovementService.nudgeTowardUntilClose(bot, placeAt, STATION_REACH_SQ, 1500L, 0.14, "craft-crafted-table-nudge");
            if (close) clearTableLineCooldown(bot);
            return close;
        }

        if (!crafted && !NESTED_TABLE_RECHECK.get() && tableAvailableWithoutCrafting(bot, source)) {
            // The table craft made room by placing a chest, and that chest's own craft placed a table:
            // use it (scanned once more, never a third table: the craft cooldown is armed).
            LOGGER.info("A nested craft placed a crafting table for {}; using it", bot.getName().getString());
            NESTED_TABLE_RECHECK.set(Boolean.TRUE);
            try {
                return ensureCraftingStation(bot, source, quiet);
            } finally {
                NESTED_TABLE_RECHECK.set(Boolean.FALSE);
            }
        }
        logStationStep(onServerThread, "No crafting table within {} blocks of {}", radius, botPos.toShortString());
        if (!quiet) sendCraftTableNeededOnce(bot, source, "I need a crafting table nearby to craft that.");
        declineIfTickSide(bot, onServerThread, skippedTableOutOfReach ? "far-table" : "no-table");
        return false;
    }

    /** Whether a station call runs on the server thread: asks the source's server, else the bot's. */
    /**
     * Whether {@link #ensureCraftingStation} would find a table without crafting one: a table held,
     * or one its scan would accept (remembered or in the scan box, in reach on the server thread,
     * not the one under the reach-failure cooldown). A read-only pre-check so a craft can count
     * the table's planks before anything is crafted; a miss only means 4 extra planks are asked for.
     */
    private static boolean tableAvailableWithoutCrafting(ServerPlayerEntity bot, ServerCommandSource source) {
        if (bot == null || source == null) {
            return false;
        }
        if (findItemInInventory(bot, Items.CRAFTING_TABLE) != -1) {
            return true;
        }
        boolean onServerThread = isServerThreadCall(source, bot);
        ServerWorld world = source.getWorld();
        BlockPos botPos = bot.getBlockPos();
        WorldPos remembered = LAST_KNOWN_CRAFTING_TABLE.get(bot.getUuid());
        if (remembered != null && remembered.worldKey() != null && remembered.worldKey().equals(world.getRegistryKey())) {
            BlockPos pos = remembered.pos();
            if (pos != null && botPos.getSquaredDistance(pos) <= MAX_REMEMBERED_TABLE_DIST_SQ
                    && usableTableForCraft(bot, world, botPos, pos, onServerThread)) {
                return true;
            }
        }
        int radius = CraftingStationPolicy.scanHorizontal(onServerThread);
        int ySpan = CraftingStationPolicy.scanVertical(onServerThread);
        for (BlockPos pos : findBlocksInBox(world, botPos.add(-radius, -ySpan, -radius),
                botPos.add(radius, ySpan, radius), CraftingHelper::isCraftingTable, "Crafting table pre-check", true)) {
            if (CraftingStationPolicy.acceptKnownTable(onServerThread, withinStationReach(bot, pos))
                    && !skipsFailedTable(bot, botPos, pos, onServerThread)) {
                return true;
            }
        }
        return false;
    }

    private static boolean usableTableForCraft(ServerPlayerEntity bot, ServerWorld world, BlockPos botPos, BlockPos pos,
                                               boolean onServerThread) {
        if (!world.isChunkLoaded(pos) || !world.getBlockState(pos).isOf(net.minecraft.block.Blocks.CRAFTING_TABLE)) {
            return false;
        }
        if (!CraftingStationPolicy.acceptKnownTable(onServerThread, withinStationReach(bot, pos))) {
            return false;
        }
        return !skipsFailedTable(bot, botPos, pos, onServerThread);
    }

    /**
     * Whether {@code pos} is the table this bot failed to reach within the last
     * {@link #CRAFT_TABLE_FAILURE_COOLDOWN_MS} and is still out of reach. Any other table is fair
     * game. A server-thread call never walks, so the cooldown does not apply there.
     */
    private static boolean skipsFailedTable(ServerPlayerEntity bot, BlockPos botPos, BlockPos pos, boolean onServerThread) {
        if (!CraftingStationPolicy.mayWalk(onServerThread)) {
            return false;
        }
        ReachFail fail = CRAFT_TABLE_REACH_FAILURE.get(bot.getUuid());
        if (fail == null || botPos.getSquaredDistance(pos) <= STATION_REACH_SQ) {
            return false;
        }
        return CraftingStationPolicy.skipForReachCooldown(fail.posLong(), pos.asLong(),
                System.currentTimeMillis() - fail.atMs(), CRAFT_TABLE_FAILURE_COOLDOWN_MS);
    }

    private static boolean isServerThreadCall(ServerCommandSource source, ServerPlayerEntity bot) {
        MinecraftServer server = source != null ? source.getServer() : null;
        if (server == null && bot != null && bot.getCommandSource() != null) {
            server = bot.getCommandSource().getServer();
        }
        return server != null && server.isOnThread();
    }

    /**
     * Whether a block is within station reach of where the bot stands: the distance half of
     * {@link BlockInteractionService#canInteract}, whose sight-line half (and the door it may open)
     * {@link #ensureStationInteractable} checks once a table is chosen.
     */
    private static boolean withinStationReach(ServerPlayerEntity bot, BlockPos pos) {
        return bot != null && pos != null && bot.squaredDistanceTo(Vec3d.ofCenter(pos)) <= STATION_REACH_SQ;
    }

    /**
     * Server thread, just after placing a table: use it if it is interactable from where the bot
     * stands. The bot never walks to the placement's stand here; a table left out of reach stays
     * placed for a later call to find in reach or remembered.
     */
    private static boolean usePlacedTableWithoutWalking(ServerPlayerEntity bot, BlockPos placeAt) {
        if (ensureStationInteractable(bot, placeAt, STATION_REACH_SQ)) {
            clearTableLineCooldown(bot);
            CRAFT_STATION_DECLINE_LOGGED.remove(bot.getUuid());
            return true;
        }
        logTickSideDecline(bot, "placed-out-of-reach");
        return false;
    }

    private static String placeFailureReason(BotActions.PlaceResult placeResult) {
        return isLocalPlacementIntersection(placeResult) ? "place-intersects-bot" : "place-failed";
    }

    private static boolean isCraftingTable(BlockState state) {
        return state.isOf(net.minecraft.block.Blocks.CRAFTING_TABLE);
    }

    private static boolean isChest(BlockState state) {
        return state.isOf(Blocks.CHEST) || state.isOf(Blocks.TRAPPED_CHEST);
    }

    /**
     * Every cell of the box {@code from}..{@code to} whose block matches, in the order
     * {@code BlockPos.iterate(from, to)} visits them (see {@link CraftingStationPolicy#compareScanOrder}).
     * Same cells as that loop with its {@code isChunkLoaded} skip, but read through one
     * {@link ChunkBlockReader} and walking only the chunk sections whose palette holds a match: an
     * 81x13x81 table box is ~85k reads, each a server round trip from a worker, and most sections
     * hold no table at all. Unloaded chunks are skipped and never loaded, as before.
     *
     * @param stepLine log the scan as a station step ({@link #logStationStep}); false logs it at
     *                 DEBUG only (chest scans, which run on every deposit)
     */
    private static List<BlockPos> findBlocksInBox(ServerWorld world, BlockPos from, BlockPos to,
                                                  Predicate<BlockState> match, String label,
                                                  boolean stepLine) {
        long startNs = System.nanoTime();
        List<BlockPos> hits = new ArrayList<>();
        int minX = Math.min(from.getX(), to.getX()), maxX = Math.max(from.getX(), to.getX());
        int minY = Math.min(from.getY(), to.getY()), maxY = Math.max(from.getY(), to.getY());
        int minZ = Math.min(from.getZ(), to.getZ()), maxZ = Math.max(from.getZ(), to.getZ());
        ChunkBlockReader reader = new ChunkBlockReader(world);
        int sectionsWalked = 0;
        for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
            for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
                net.minecraft.world.chunk.WorldChunk chunk = reader.chunk(cx, cz);
                if (chunk == null) {
                    continue;
                }
                int x0 = Math.max(minX, cx << 4), x1 = Math.min(maxX, (cx << 4) + 15);
                int z0 = Math.max(minZ, cz << 4), z1 = Math.min(maxZ, (cz << 4) + 15);
                for (int sy = minY >> 4; sy <= maxY >> 4; sy++) {
                    int index = chunk.getSectionIndex(sy << 4);
                    if (index < 0 || index >= chunk.countVerticalSections()) {
                        continue;
                    }
                    net.minecraft.world.chunk.ChunkSection section = chunk.getSection(index);
                    if (section == null || section.isEmpty() || !section.hasAny(match)) {
                        continue;
                    }
                    sectionsWalked++;
                    int y0 = Math.max(minY, sy << 4), y1 = Math.min(maxY, (sy << 4) + 15);
                    for (int y = y0; y <= y1; y++) {
                        for (int z = z0; z <= z1; z++) {
                            for (int x = x0; x <= x1; x++) {
                                if (match.test(section.getBlockState(x & 15, y & 15, z & 15))) {
                                    hits.add(new BlockPos(x, y, z));
                                }
                            }
                        }
                    }
                }
            }
        }
        hits.sort((a, b) -> CraftingStationPolicy.compareScanOrder(
                a.getX(), a.getY(), a.getZ(), b.getX(), b.getY(), b.getZ()));
        MinecraftServer server = world.getServer();
        String format = "{} scan: {} hit(s) in a {}x{}x{} box, {} section(s) walked, {} ms";
        Object[] args = {label, hits.size(), maxX - minX + 1, maxY - minY + 1, maxZ - minZ + 1, sectionsWalked,
                String.format(Locale.ROOT, "%.2f", (System.nanoTime() - startNs) / 1_000_000.0D)};
        if (stepLine) {
            logStationStep(server != null && server.isOnThread(), format, args);
        } else {
            LOGGER.debug(format, args);
        }
        return hits;
    }

    /** A per-call step line: its usual INFO off the server thread, DEBUG on it. */
    private static void logStationStep(boolean onServerThread, String format, Object... args) {
        if (CraftingStationPolicy.logAtInfo(onServerThread)) {
            LOGGER.info(format, args);
        } else {
            LOGGER.debug(format, args);
        }
    }

    /** A per-call placement failure: its usual WARN off the server thread, DEBUG on it. */
    private static void warnStationStep(boolean onServerThread, String format, Object... args) {
        if (CraftingStationPolicy.logAtInfo(onServerThread)) {
            LOGGER.warn(format, args);
        } else {
            LOGGER.debug(format, args);
        }
    }

    /**
     * A placement failure told to the player as a table line (see {@link #sendCraftTableNeededOnce}),
     * which also quiets the "I need a crafting table" line the caller sends right after.
     */
    private static void tellStationFailure(ServerPlayerEntity bot, ServerCommandSource source, String msg) {
        sendCraftTableNeededOnce(bot, source, msg);
    }

    /** On the server thread, where the bot may not walk, a failed call is a decline: say so (rate-limited). */
    private static void declineIfTickSide(ServerPlayerEntity bot, boolean onServerThread, String reason) {
        if (!CraftingStationPolicy.mayWalk(onServerThread)) {
            logTickSideDecline(bot, reason);
        }
    }

    /** The one line the field checklist greps, at most once per bot per {@link CraftingStationPolicy#DECLINE_LOG_INTERVAL_MS}. */
    private static void logTickSideDecline(ServerPlayerEntity bot, String reason) {
        UUID botId = bot.getUuid();
        long now = System.currentTimeMillis();
        if (!CraftingStationPolicy.shouldLogDecline(now, CRAFT_STATION_DECLINE_LOGGED.get(botId))) {
            return;
        }
        CRAFT_STATION_DECLINE_LOGGED.put(botId, now);
        LOGGER.info("craft-station tick-side: no table in reach for {}, not walking (reason={})",
                bot.getName().getString(), reason);
    }

    /**
     * Clears leaf/snow obstructions between the bot and a target position.
     * Also clears headroom (2 blocks above bot) and at the target position.
     */
    private static void clearPathObstructions(ServerPlayerEntity bot, ServerWorld world, BlockPos target) {
        if (bot == null || world == null || target == null) return;
        // Clear headroom above bot (leaves blocking upward step)
        for (int dy = 1; dy <= 2; dy++) {
            BlockPos overhead = bot.getBlockPos().up(dy);
            BlockState state = world.getBlockState(overhead);
            if (state.isIn(BlockTags.LEAVES) || state.isOf(Blocks.SNOW) || (state.isReplaceable() && !state.isAir())) {
                LookController.faceBlock(bot, overhead);
                MiningTool.mineBlock(bot, overhead);
                try { Thread.sleep(80); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
        }
        // Clear foot and head height at the target position
        for (int dy = 0; dy <= 1; dy++) {
            BlockPos atTarget = target.up(dy);
            BlockState state = world.getBlockState(atTarget);
            if (state.isIn(BlockTags.LEAVES) || state.isOf(Blocks.SNOW) || (state.isReplaceable() && !state.isAir())) {
                LookController.faceBlock(bot, atTarget);
                MiningTool.mineBlock(bot, atTarget);
                try { Thread.sleep(80); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
        }
    }

    private static BlockPos findNearbyStationPlacement(ServerWorld world, BlockPos origin) {
        List<BlockPos> options = findNearbyStationPlacementOptions(world, origin);
        return options.isEmpty() ? null : options.get(0);
    }

    private static boolean isLocalPlacementIntersection(BotActions.PlaceResult placeResult) {
        if (placeResult == null || placeResult.reason() == null) {
            return false;
        }
        return placeResult.reason().toLowerCase(Locale.ROOT).contains("bot-intersects-target");
    }

    /**
     * After a placement refused because the bot's hitbox reaches into the place cell: step to the
     * planned stand (re-centering when the bot's block already is that stand) or, when the plan has
     * no stand clear of the place cell, to a relocation stand that never holds it, then retry once.
     * The decision is {@link UtilityPlacementStandPolicy#decide}.
     */
    private static boolean retryCraftingTablePlacementAfterLocalReposition(ServerCommandSource source,
                                                                           ServerPlayerEntity bot,
                                                                           ServerWorld world,
                                                                           PreparedPlacement prepared,
                                                                           BlockPos placeAt,
                                                                           String label) {
        if (source == null || bot == null || world == null || prepared == null || placeAt == null) {
            return false;
        }
        BlockPos planned = prepared.standPos();
        UtilityPlacementStandPolicy.Action action = UtilityPlacementStandPolicy.decide(
                botOverlapsCell(bot, placeAt),
                planned != null,
                planned != null ? planned.getX() : 0,
                planned != null ? planned.getY() : 0,
                planned != null ? planned.getZ() : 0,
                placeAt.getX(), placeAt.getY(), placeAt.getZ());
        BlockPos stand = null;
        switch (action) {
            case PLACE_NOW -> { }
            case STEP_TO_STAND -> stand = planned;
            case RELOCATE -> stand = findRepositionStandClearOf(world, bot, placeAt, placeAt);
        }
        if (action != UtilityPlacementStandPolicy.Action.PLACE_NOW && stand == null) {
            LOGGER.info("Crafting table local reposition [{}]: no stand clear of place={} bot={}",
                    label, placeAt.toShortString(), bot.getBlockPos().toShortString());
            return false;
        }
        if (stand != null) {
            LOGGER.info("Crafting table local reposition [{}]: action={} bot={} stand={} place={}",
                    label,
                    action,
                    bot.getBlockPos().toShortString(),
                    stand.toShortString(),
                    placeAt.toShortString());
            if (!stand.equals(bot.getBlockPos())
                    && !moveToPlacementStand(source, bot, stand, STATION_REACH_SQ, label + "-reposition")) {
                return false;
            }
            // The move can report success without moving (the stand is already within reach), so
            // re-check the footprint: whenever the bot still reaches into the place cell, walk it to
            // the middle of the stand (it is on the stand or one cell beside it at this point).
            if (stand.equals(bot.getBlockPos()) || botOverlapsCell(bot, placeAt)) {
                recenterOnStand(bot, stand);
            }
        }
        BotActions.PlaceResult retryResult = BotActions.tryPlaceBlockAt(bot, placeAt, Direction.UP, java.util.List.of(Items.CRAFTING_TABLE));
        boolean placed = retryResult.success() && world.getBlockState(placeAt).isOf(net.minecraft.block.Blocks.CRAFTING_TABLE);
        if (!placed) {
            LOGGER.info("Crafting table local reposition [{}] retry failed detail={}",
                    label,
                    retryResult.reason());
        }
        return placed;
    }

    /** Whether the bot's hitbox reaches into the block cell, as a footprint check of {@link UtilityPlacementStandPolicy}. */
    private static boolean botOverlapsCell(ServerPlayerEntity bot, BlockPos cell) {
        if (bot == null || cell == null) {
            return false;
        }
        net.minecraft.util.math.Box box = bot.getBoundingBox();
        final double eps = 1.0E-7D;
        return UtilityPlacementStandPolicy.footprintOverlapsCell(
                (int) Math.floor(box.minX), (int) Math.floor(box.maxX - eps),
                (int) Math.floor(box.minY), (int) Math.floor(box.maxY - eps),
                (int) Math.floor(box.minZ), (int) Math.floor(box.maxZ - eps),
                cell.getX(), cell.getY(), cell.getZ());
    }

    /**
     * Walks the bot toward the middle of the stand it is on or beside (a few short steps, stopping
     * once centred, worker thread only:
     * callers are behind {@link CraftingStationPolicy#mayWalk}) so its hitbox stays inside the stand.
     */
    public static void recenterOnStand(ServerPlayerEntity bot, BlockPos stand) {
        if (bot == null || stand == null) {
            return;
        }
        Vec3d center = Vec3d.ofBottomCenter(stand);
        for (int i = 0; i < 8; i++) {
            double dx = center.x - bot.getX();
            double dz = center.z - bot.getZ();
            if (dx * dx + dz * dz <= 0.01D) {
                break;
            }
            BotActions.moveToward(bot, center, 0.5D);
            try {
                Thread.sleep(60L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        BotActions.stop(bot);
    }

    static PreparedPlacement prepareNearbyUtilityPlacement(ServerCommandSource source,
                                                           ServerPlayerEntity bot,
                                                           ServerWorld world,
                                                           BlockPos origin,
                                                           String label,
                                                           double interactionReachSq) {
        if (source == null || bot == null || world == null || origin == null) {
            return null;
        }
        // On the server thread only a cell that is ready now will do: carving waits on mining the
        // server thread itself would have to run, and a relocation is a walk.
        boolean onServerThread = isServerThreadCall(source, bot);
        PlacementAttemptLog attemptLog = new PlacementAttemptLog(label, origin);
        PreparedPlacement immediate = findPreparedPlacement(world, bot, origin, origin, label, false, false, attemptLog);
        if (immediate != null) {
            attemptLog.flush("ready", immediate, bot.getBlockPos(), false);
            return immediate;
        }
        PreparedPlacement carved = CraftingStationPolicy.mayCarve(onServerThread)
                ? carvePlacementPocket(source, bot, world, origin, origin, label, attemptLog)
                : null;
        if (carved != null) {
            attemptLog.flush("carved-pocket", carved, bot.getBlockPos(), false);
            return carved;
        }

        BlockPos relocation = CraftingStationPolicy.mayWalk(onServerThread)
                ? findPlacementRelocationStand(world, bot, origin)
                : null;
        if (relocation != null && !relocation.equals(bot.getBlockPos())) {
            attemptLog.noteRelocation(relocation);
            if (moveToPlacementStand(source, bot, relocation, interactionReachSq, label + "-placement-relocate")) {
                BlockPos movedOrigin = bot.getBlockPos();
                PreparedPlacement relocatedImmediate = findPreparedPlacement(world, bot, movedOrigin, movedOrigin, label, false, true, attemptLog);
                if (relocatedImmediate != null) {
                    attemptLog.flush("relocated-ready", relocatedImmediate, bot.getBlockPos(), false);
                    return relocatedImmediate;
                }
                PreparedPlacement relocatedCarved = CraftingStationPolicy.mayCarve(onServerThread)
                        ? carvePlacementPocket(source, bot, world, movedOrigin, movedOrigin, label, attemptLog)
                        : null;
                if (relocatedCarved != null) {
                    PreparedPlacement prepared = new PreparedPlacement(relocatedCarved.placePos(),
                            relocatedCarved.standPos(),
                            relocatedCarved.carvedPocket(),
                            true,
                            relocatedCarved.detail());
                    attemptLog.flush("relocated-carved-pocket", prepared, bot.getBlockPos(), false);
                    return prepared;
                }
            }
        }
        // On the server thread a caller may retry every second (RideSync), so the miss stays at DEBUG;
        // for a crafting table the rate-limited "craft-station tick-side" line reports it.
        attemptLog.flush("failed", null, bot.getBlockPos(), true, !CraftingStationPolicy.logAtInfo(onServerThread));
        return null;
    }

    private static PreparedPlacement carvePlacementPocket(ServerCommandSource source,
                                                          ServerPlayerEntity bot,
                                                          ServerWorld world,
                                                          BlockPos origin,
                                                          BlockPos reference,
                                                          String label,
                                                          PlacementAttemptLog attemptLog) {
        for (BlockPos pos : buildNearbyPlacementCandidates(origin)) {
            if (!world.isChunkLoaded(pos) || !world.isChunkLoaded(pos.down())) {
                continue;
            }
            if (inTunnelAhead(bot, pos)) {
                logPlacementRejection(attemptLog, pos, "tunnel-keep-clear");
                continue;
            }
            BlockPos stand = findAdjacentStandCandidate(world, pos, reference, true);
            if (stand == null) {
                logPlacementRejection(attemptLog, pos, "no-stand-to-carve");
                continue;
            }
            if (inTunnelAhead(bot, stand)) {
                logPlacementRejection(attemptLog, pos, "tunnel-keep-clear-stand");
                continue;
            }
            if (!hasSolidSupport(world, pos.down())) {
                logPlacementRejection(attemptLog, pos, "placement-support-missing");
                continue;
            }
            if (!hasSolidSupport(world, stand.down())) {
                logPlacementRejection(attemptLog, pos, "stand-support-missing");
                continue;
            }
            boolean cleared = clearPlacementCell(bot, world, pos, label, "placement", attemptLog)
                    && clearPlacementCell(bot, world, pos.up(), label, "placement-head", attemptLog)
                    && clearPlacementCell(bot, world, stand, label, "stand", attemptLog)
                    && clearPlacementCell(bot, world, stand.up(), label, "stand-head", attemptLog);
            if (!cleared) {
                continue;
            }
            if (isPlacementCellReady(world, pos) && isStandCellReady(world, stand)) {
                return new PreparedPlacement(pos.toImmutable(), stand.toImmutable(), true, false, "carved-pocket");
            }
        }
        return null;
    }

    /**
     * The nearest ready place cell with a ready adjacent stand. A cell the bot's own hitbox reaches
     * into is skipped: its block position may be the stand next door while its body pokes over the
     * edge, and the placement would then fail with "bot-intersects-target".
     */
    private static PreparedPlacement findPreparedPlacement(ServerWorld world,
                                                           ServerPlayerEntity bot,
                                                           BlockPos origin,
                                                           BlockPos reference,
                                                           String label,
                                                           boolean carved,
                                                           boolean relocated,
                                                           PlacementAttemptLog attemptLog) {
        for (BlockPos pos : buildNearbyPlacementCandidates(origin)) {
            if (!isPlacementCellReady(world, pos)) {
                logPlacementRejection(attemptLog, pos, placementRejectReason(world, pos));
                continue;
            }
            if (botOverlapsCell(bot, pos)) {
                logPlacementRejection(attemptLog, pos, "bot-occupies");
                continue;
            }
            if (inTunnelAhead(bot, pos)) {
                logPlacementRejection(attemptLog, pos, "tunnel-keep-clear");
                continue;
            }
            BlockPos stand = findAdjacentStandCandidate(world, pos, reference, false);
            if (stand == null) {
                logPlacementRejection(attemptLog, pos, "no-adjacent-stand");
                continue;
            }
            if (inTunnelAhead(bot, stand)) {
                logPlacementRejection(attemptLog, pos, "tunnel-keep-clear-stand");
                continue;
            }
            return new PreparedPlacement(pos.toImmutable(), stand.toImmutable(), carved, relocated,
                    carved ? "carved-pocket" : "ready");
        }
        return null;
    }

    private static List<BlockPos> buildNearbyPlacementCandidates(BlockPos origin) {
        List<BlockPos> candidates = new ArrayList<>();
        for (Direction dir : Direction.Type.HORIZONTAL) {
            candidates.add(origin.offset(dir));
        }
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                candidates.add(origin.add(dx, 0, dz));
            }
        }
        LinkedHashSet<BlockPos> ordered = new LinkedHashSet<>();
        candidates.stream()
                .sorted(java.util.Comparator.comparingDouble(p -> p.getSquaredDistance(origin)))
                .forEach(pos -> ordered.add(pos.toImmutable()));
        return new ArrayList<>(ordered);
    }

    private static BlockPos findPlacementRelocationStand(ServerWorld world, ServerPlayerEntity bot, BlockPos origin) {
        if (world == null || origin == null) {
            return null;
        }
        BlockPos botPos = bot == null ? null : bot.getBlockPos();
        for (int radius = 1; radius <= LOCAL_PLACEMENT_RELOCATION_RADIUS; radius++) {
            BlockPos safe = SafePositionService.findSafeNear(world, origin, radius);
            if (safe != null && isStandCellReady(world, safe) && (botPos == null || !safe.equals(botPos))
                    && !inTunnelAhead(bot, safe)) {
                return safe.toImmutable();
            }
        }
        return null;
    }

    /**
     * Retry-path stand search. The nearest ready stand around {@code origin} (rings out to
     * {@link #LOCAL_PLACEMENT_RELOCATION_RADIUS}) other than the bot's block, and, with
     * {@code avoidPlace} set, never one that is (or whose body column holds) that place cell.
     *
     * <p>Walks the rings itself: {@link SafePositionService#findSafeNear} always returns the first
     * safe column, ring 0 included, so a caller that rejected that column got the same one back at
     * every radius. Searching around the place cell handed back the place cell (open air on grass),
     * which is how the reposition walked the bot onto its own table cell.
     */
    private static BlockPos findRepositionStandClearOf(ServerWorld world, ServerPlayerEntity bot, BlockPos origin, BlockPos avoidPlace) {
        if (world == null || origin == null) {
            return null;
        }
        BlockPos botPos = bot == null ? null : bot.getBlockPos();
        for (int r = 0; r <= LOCAL_PLACEMENT_RELOCATION_RADIUS; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.abs(dx) != r && Math.abs(dz) != r) {
                        continue;
                    }
                    BlockPos safe = SafePositionService.findSafeColumn(world, origin.add(dx, 0, dz));
                    if (safe == null || !isStandCellReady(world, safe)) {
                        continue;
                    }
                    if (botPos != null && safe.equals(botPos)) {
                        continue;
                    }
                    if (inTunnelAhead(bot, safe)) {
                        continue;
                    }
                    if (avoidPlace != null && UtilityPlacementStandPolicy.standOverlapsPlace(
                            safe.getX(), safe.getY(), safe.getZ(),
                            avoidPlace.getX(), avoidPlace.getY(), avoidPlace.getZ())) {
                        continue;
                    }
                    return safe.toImmutable();
                }
            }
        }
        return null;
    }

    private static boolean moveToPlacementStand(ServerCommandSource source,
                                                ServerPlayerEntity bot,
                                                BlockPos stand,
                                                double interactionReachSq,
                                                String label) {
        MovementService.MovementPlan plan = new MovementService.MovementPlan(
                MovementService.Mode.DIRECT,
                stand,
                stand,
                null,
                null,
                bot.getHorizontalFacing());
        MovementService.MovementResult result = MovementService.execute(source, bot, plan, false, true, true, false);
        if (result.success() || bot.getBlockPos().getSquaredDistance(stand) <= interactionReachSq) {
            return true;
        }
        MovementService.clearRecentWalkAttempt(bot.getUuid());
        return MovementService.nudgeTowardUntilClose(bot, stand, interactionReachSq, 2_000L, 0.18D, label);
    }

    private static String placementRejectReason(ServerWorld world, BlockPos pos) {
        if (world == null || pos == null) {
            return "invalid";
        }
        if (!world.isChunkLoaded(pos) || !world.isChunkLoaded(pos.down())) {
            return "chunk-unloaded";
        }
        if (!world.getFluidState(pos).isEmpty() || !world.getFluidState(pos.down()).isEmpty()) {
            return "fluid-blocked";
        }
        if (!hasSolidSupport(world, pos.down())) {
            return "placement-support-missing";
        }
        BlockState state = world.getBlockState(pos);
        if (!state.isAir() && !state.isReplaceable() && !state.isOf(Blocks.SNOW)) {
            return "occupied=" + state.getBlock().getTranslationKey();
        }
        return "unknown";
    }

    private static void logPlacementRejection(PlacementAttemptLog attemptLog, BlockPos pos, String reason) {
        if (attemptLog == null || pos == null || reason == null) {
            return;
        }
        attemptLog.reject(pos, reason);
    }

    private static boolean clearPlacementCell(ServerPlayerEntity bot,
                                              ServerWorld world,
                                              BlockPos pos,
                                              String label,
                                              String role,
                                              PlacementAttemptLog attemptLog) {
        if (bot == null || world == null || pos == null) {
            return false;
        }
        BlockState state = world.getBlockState(pos);
        if (state.isAir() || (state.isReplaceable() && state.getCollisionShape(world, pos).isEmpty())) {
            return true;
        }
        if (!isAllowedPlacementRecoveryBlock(bot, world, pos, state)) {
            logPlacementRejection(attemptLog, pos, "blocked-by=" + state.getBlock().getTranslationKey());
            return false;
        }
        try {
            String result = MiningTool.mineBlock(bot, pos, false, false).get(6, TimeUnit.SECONDS);
            boolean cleared = world.getBlockState(pos).isAir()
                    || (world.getBlockState(pos).isReplaceable() && world.getBlockState(pos).getCollisionShape(world, pos).isEmpty());
            if (cleared) {
                if (attemptLog != null) {
                    attemptLog.noteClearedCell();
                }
                LOGGER.debug("Utility placement cleared [{}]: role={} pos={} result={}",
                        label, role, pos.toShortString(), result);
            }
            return cleared;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            LOGGER.warn("Utility placement clear failed [{}]: role={} pos={} error={}",
                    label, role, pos.toShortString(), e.getMessage());
            return false;
        }
    }

    private static boolean isAllowedPlacementRecoveryBlock(ServerPlayerEntity bot,
                                                           ServerWorld world,
                                                           BlockPos pos,
                                                           BlockState state) {
        if (bot == null || world == null || pos == null || state == null || state.isAir()) {
            return false;
        }
        if (state.isOf(Blocks.CHEST)
                || state.isOf(Blocks.TRAPPED_CHEST)
                || state.isOf(Blocks.BARREL)
                || state.isOf(Blocks.ENDER_CHEST)
                || state.isIn(BlockTags.BEDS)
                || state.isIn(BlockTags.SHULKER_BOXES)) {
            return false;
        }
        if (state.isIn(BlockTags.LEAVES)
                || state.isOf(Blocks.SNOW)
                || state.isReplaceable()
                || state.isIn(BlockTags.DIRT)
                || SOFT_PLACEMENT_BLOCKS.contains(state.getBlock())) {
            return true;
        }
        return ScaffoldService.isTrackedScaffold(bot.getUuid(), pos)
                && state.getBlock().asItem() != Items.AIR
                && ScaffoldService.SCAFFOLD_BLOCKS.contains(state.getBlock().asItem());
    }

    private static boolean isPlacementCellReady(ServerWorld world, BlockPos pos) {
        if (world == null || pos == null || !world.isChunkLoaded(pos) || !world.isChunkLoaded(pos.down())) {
            return false;
        }
        if (!world.getFluidState(pos).isEmpty() || !world.getFluidState(pos.down()).isEmpty()) {
            return false;
        }
        if (!hasSolidSupport(world, pos.down())) {
            return false;
        }
        BlockState state = world.getBlockState(pos);
        return state.isAir() || state.isReplaceable() || state.isOf(Blocks.SNOW);
    }

    /** A cell in the tunnel the bot is digging ({@link TunnelKeepClearService}): never a place or stand cell. */
    private static boolean inTunnelAhead(ServerPlayerEntity bot, BlockPos cell) {
        if (bot == null || cell == null) {
            return false;
        }
        BlockPos at = bot.getBlockPos();
        return TunnelKeepClearService.blocks(bot.getUuid(), at.getX(), at.getY(), at.getZ(),
                cell.getX(), cell.getY(), cell.getZ());
    }

    private static BlockPos findAdjacentStandCandidate(ServerWorld world,
                                                       BlockPos placePos,
                                                       BlockPos reference,
                                                       boolean allowCarveable) {
        if (world == null || placePos == null) {
            return null;
        }
        List<BlockPos> candidates = new ArrayList<>();
        for (Direction dir : Direction.Type.HORIZONTAL) {
            candidates.add(placePos.offset(dir).toImmutable());
        }
        candidates.sort(java.util.Comparator.comparingDouble(pos ->
                reference == null ? placePos.getSquaredDistance(pos) : reference.getSquaredDistance(pos)));
        for (BlockPos stand : candidates) {
            if (allowCarveable ? isStandCellCarveable(world, stand) : isStandCellReady(world, stand)) {
                return stand;
            }
        }
        return null;
    }

    private static boolean isStandCellCarveable(ServerWorld world, BlockPos stand) {
        if (world == null || stand == null || !world.isChunkLoaded(stand) || !world.isChunkLoaded(stand.down()) || !world.isChunkLoaded(stand.up())) {
            return false;
        }
        if (!world.getFluidState(stand).isEmpty()
                || !world.getFluidState(stand.up()).isEmpty()
                || !world.getFluidState(stand.down()).isEmpty()) {
            return false;
        }
        return hasSolidSupport(world, stand.down())
                && isCarveableUtilityCell(world.getBlockState(stand))
                && isCarveableUtilityCell(world.getBlockState(stand.up()));
    }

    private static boolean isCarveableUtilityCell(BlockState state) {
        if (state == null || state.isAir()) {
            return true;
        }
        return state.isIn(BlockTags.LEAVES)
                || state.isOf(Blocks.SNOW)
                || state.isReplaceable()
                || state.isIn(BlockTags.DIRT)
                || SOFT_PLACEMENT_BLOCKS.contains(state.getBlock());
    }

    private static boolean isStandCellReady(ServerWorld world, BlockPos stand) {
        if (world == null || stand == null || !world.isChunkLoaded(stand) || !world.isChunkLoaded(stand.down()) || !world.isChunkLoaded(stand.up())) {
            return false;
        }
        if (!world.getFluidState(stand).isEmpty()
                || !world.getFluidState(stand.down()).isEmpty()
                || !world.getFluidState(stand.up()).isEmpty()) {
            return false;
        }
        if (!hasSolidSupport(world, stand.down())) {
            return false;
        }
        return world.getBlockState(stand).getCollisionShape(world, stand).isEmpty()
                && world.getBlockState(stand.up()).getCollisionShape(world, stand.up()).isEmpty();
    }

    private static boolean hasSolidSupport(ServerWorld world, BlockPos pos) {
        return world != null
                && pos != null
                && world.isChunkLoaded(pos)
                && !world.getBlockState(pos).getCollisionShape(world, pos).isEmpty();
    }

    private static List<BlockPos> findNearbyStationPlacementOptions(ServerWorld world, BlockPos origin) {
        if (world == null || origin == null) {
            return List.of();
        }
        List<BlockPos> candidates = new ArrayList<>();
        for (net.minecraft.util.math.Direction dir : net.minecraft.util.math.Direction.Type.HORIZONTAL) {
            candidates.add(origin.offset(dir));
        }
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                if (dx == 0 && dz == 0) continue;
                candidates.add(origin.add(dx, 0, dz));
            }
        }
        List<BlockPos> valid = new ArrayList<>();
        for (BlockPos pos : candidates) {
            if (!world.isChunkLoaded(pos)) {
                continue;
            }
            BlockPos below = pos.down();
            if (!world.isChunkLoaded(below)) {
                continue;
            }
            if (!world.getFluidState(pos).isEmpty() || !world.getFluidState(below).isEmpty()) {
                continue;
            }
            if (world.getBlockState(below).getCollisionShape(world, below).isEmpty()) {
                continue;
            }
            net.minecraft.block.BlockState state = world.getBlockState(pos);
            if (!state.isAir() && !state.isReplaceable() && !state.isOf(net.minecraft.block.Blocks.SNOW)) {
                continue;
            }
            if (!hasAnyAdjacentStand(world, pos)) {
                continue;
            }
            valid.add(pos.toImmutable());
        }
        valid.sort(java.util.Comparator.comparingDouble(p -> p.getSquaredDistance(origin)));
        return valid;
    }

    private static boolean hasAnyAdjacentStand(ServerWorld world, BlockPos stationPos) {
        if (world == null || stationPos == null) {
            return false;
        }
        for (net.minecraft.util.math.Direction dir : net.minecraft.util.math.Direction.Type.HORIZONTAL) {
            BlockPos stand = stationPos.offset(dir);
            BlockPos below = stand.down();
            if (!world.isChunkLoaded(stand) || !world.isChunkLoaded(below)) {
                continue;
            }
            if (!world.getFluidState(stand).isEmpty() || !world.getFluidState(below).isEmpty()) {
                continue;
            }
            if (world.getBlockState(below).getCollisionShape(world, below).isEmpty()) {
                continue;
            }
            if (!world.getBlockState(stand).getCollisionShape(world, stand).isEmpty()) {
                continue;
            }
            if (!world.getBlockState(stand.up()).getCollisionShape(world, stand.up()).isEmpty()) {
                continue;
            }
            return true;
        }
        return false;
    }

    private static boolean ensureStationInteractable(ServerPlayerEntity bot, BlockPos stationPos, double reachSq) {
        if (bot == null || stationPos == null) {
            return false;
        }
        if (BlockInteractionService.canInteract(bot, stationPos, reachSq)) {
            return true;
        }
        // If something is blocking interaction (often a door), try to open it and re-check.
        BlockPos blockingDoor = BlockInteractionService.findBlockingDoor(bot, stationPos, reachSq);
        if (blockingDoor != null) {
            MovementService.tryOpenDoorAt(bot, blockingDoor);
            return BlockInteractionService.canInteract(bot, stationPos, reachSq);
        }
        return false;
    }

    private static int craftSimple(ServerPlayerEntity bot,
                                   ServerCommandSource source,
                                   ServerPlayerEntity commander,
                                   int amount,
                                   net.minecraft.item.Item output,
                                   net.minecraft.item.Item input,
                                   int per) {
        if (!hasRecipePermission(commander, serverOf(bot), output)) {
            say(source, recipeRefusalLine());
            return 0;
        }
        // One combined chest ask for the ingots (and the bucket's table planks).
        switch (askChestForKnownCraft(bot, source, output, amount, s -> s.isOf(input), output.equals(Items.BUCKET))) {
            case STOP_SILENT, STOP_WITH_LINE -> {
                return 0;
            }
            default -> {
            }
        }
        if (output.equals(Items.BUCKET)) {
            if (!ensureCraftingStation(bot, source)) {
                sendCraftTableNeededOnce(bot, source, "I need a crafting table placed nearby to craft that.");
                return 0;
            }
        }
        if (input.equals(Items.IRON_INGOT)) {
            ensureItemAvailable(bot, source, Items.IRON_INGOT, per * amount);
        }
        int have = countItem(bot, input);
        int crafts = Math.min(amount, have / per);
        if (crafts <= 0) {
            say(source, "I need " + per + " " + input.getName().getString() + " per craft.");
            return 0;
        }
        Map<Item, Integer> reserveItems = new HashMap<>();
        reserveItems.put(input, crafts * per);
        if (!ensureInventorySpaceForOutput(bot, source, output, crafts, 0, 0, reserveItems)) {
            return 0;
        }
        if (commitCraft(bot, output, crafts,
                () -> consumeItemOnServer(bot, input, crafts * per)) != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, output);
        return crafts;
    }

    private static int craftLeatherArmor(ServerPlayerEntity bot,
                                          ServerCommandSource source,
                                          ServerPlayerEntity commander,
                                          int amount,
                                          net.minecraft.item.Item output,
                                          int leatherPer) {
        if (!hasRecipePermission(commander, serverOf(bot), output)) {
            say(source, recipeRefusalLine());
            return 0;
        }
        if (!ensureCraftingStation(bot, source)) {
            return 0;
        }
        ensureItemAvailable(bot, source, Items.LEATHER, leatherPer * amount);
        int have = countItem(bot, Items.LEATHER);
        int crafts = Math.min(amount, have / leatherPer);
        if (crafts <= 0) {
            return 0;
        }
        Map<Item, Integer> reserveItems = new HashMap<>();
        reserveItems.put(Items.LEATHER, crafts * leatherPer);
        if (!ensureInventorySpaceForOutput(bot, source, output, crafts, 0, 0, reserveItems)) {
            return 0;
        }
        if (commitCraft(bot, output, crafts,
                () -> consumeItemOnServer(bot, Items.LEATHER, crafts * leatherPer)) != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, output);
        return crafts;
    }

    /**
     * Iron, golden or diamond armour ({@link ArmorCraftPolicy}): {@code per} of {@code material}
     * per piece at a crafting table, as {@link #craftSimple} does for a bucket, with one combined
     * chest ask for the material and the table's planks first.
     */
    private static int craftMetalArmor(ServerPlayerEntity bot,
                                       ServerCommandSource source,
                                       ServerPlayerEntity commander,
                                       int amount,
                                       net.minecraft.item.Item output,
                                       net.minecraft.item.Item material,
                                       int per) {
        if (!hasRecipePermission(commander, serverOf(bot), output)) {
            say(source, recipeRefusalLine());
            return 0;
        }
        switch (askChestForKnownCraft(bot, source, output, amount, s -> s.isOf(material), true)) {
            case STOP_SILENT, STOP_WITH_LINE -> {
                return 0;
            }
            default -> {
            }
        }
        if (!ensureCraftingStation(bot, source)) {
            sendCraftTableNeededOnce(bot, source, "I need a crafting table placed nearby to craft armor.");
            return 0;
        }
        ensureItemAvailable(bot, source, material, per * amount);
        int have = countItem(bot, material);
        int crafts = Math.min(amount, have / per);
        if (crafts <= 0) {
            say(source, "I need " + per + " " + material.getName().getString() + " for each "
                    + output.getName().getString() + ".");
            return 0;
        }
        Map<Item, Integer> reserveItems = new HashMap<>();
        reserveItems.put(material, crafts * per);
        if (!ensureInventorySpaceForOutput(bot, source, output, crafts, 0, 0, reserveItems)) {
            return 0;
        }
        if (commitCraft(bot, output, crafts,
                () -> consumeItemOnServer(bot, material, crafts * per)) != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, output);
        return crafts;
    }

    private static int craftCobbleBlock(ServerPlayerEntity bot,
                                        ServerCommandSource source,
                                        ServerPlayerEntity commander,
                                        int amount,
                                        net.minecraft.item.Item output,
                                        int per) {
        if (!hasRecipePermission(commander, serverOf(bot), output)) {
            say(source, recipeRefusalLine());
            return 0;
        }
        // One combined chest ask for the cobblestone-like blocks (and the furnace's table planks).
        switch (askChestForKnownCraft(bot, source, output, amount, CraftingHelper::isStoneCraftingMaterial,
                output.equals(Items.FURNACE))) {
            case STOP_SILENT, STOP_WITH_LINE -> {
                return 0;
            }
            default -> {
            }
        }
        if (output.equals(Items.FURNACE)) {
            if (!ensureCraftingStation(bot, source)) {
                sendCraftTableNeededOnce(bot, source, "I need a crafting table placed nearby to craft that.");
                return 0;
            }
        }
        ensureCobbleAvailable(bot, source, per * amount);
        int cobble = countCobble(bot);
        int crafts = Math.min(amount, cobble / per);
        if (crafts <= 0) {
            say(source, "I need " + per + " cobblestone (or similar) per craft.");
            return 0;
        }
        Map<Item, Integer> reserveItems = new HashMap<>();
        reserveItems.put(Items.COBBLESTONE, crafts * per);
        reserveItems.put(Items.COBBLED_DEEPSLATE, crafts * per);
        reserveItems.put(Items.BLACKSTONE, crafts * per);
        if (!ensureInventorySpaceForOutput(bot, source, output, crafts, 0, 0, reserveItems)) {
            return 0;
        }
        if (commitCraft(bot, output, crafts,
                () -> consumeCobbleOnServer(bot, crafts * per)) != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, output);
        return crafts;
    }

    private static int craftFishingRod(ServerPlayerEntity bot,
                                       ServerCommandSource source,
                                       ServerPlayerEntity commander,
                                       int amount) {
        if (!hasRecipePermission(commander, serverOf(bot), Items.FISHING_ROD)) {
            say(source, recipeRefusalLine());
            return 0;
        }
        if (!ensureCraftingStation(bot, source)) {
            sendCraftTableNeededOnce(bot, source, "Fishing rods require a nearby crafting table.");
            return 0;
        }
        ensureSticks(bot, source, amount * 3);
        boolean stickCraftRefused = takeFullPackRefusal();
        ensureItemAvailable(bot, source, Items.STRING, amount * 2);
        int sticks = countItem(bot, Items.STICK);
        int strings = countItem(bot, Items.STRING);
        int crafts = Math.min(amount, Math.min(sticks / 3, strings / 2));
        if (crafts <= 0) {
            if (!CraftingStationPolicy.reportStickShortfall(stickCraftRefused)) {
                return 0; // the full-pack line already said why
            }
            say(source, "Fishing rods need 3 sticks and 2 strings each.");
            return 0;
        }
        Map<Item, Integer> reserveItems = new HashMap<>();
        reserveItems.put(Items.STICK, crafts * 3);
        reserveItems.put(Items.STRING, crafts * 2);
        if (!ensureInventorySpaceForOutput(bot, source, Items.FISHING_ROD, crafts, 0, 0, reserveItems)) {
            return 0;
        }
        if (commitCraft(bot, Items.FISHING_ROD, crafts,
                () -> consumeItemOnServer(bot, Items.STICK, crafts * 3)
                        && consumeItemOnServer(bot, Items.STRING, crafts * 2)) != CraftCommitPolicy.Outcome.CRAFTED) {
            return 0;
        }
        recordCraftHistory(commander, Items.FISHING_ROD);
        return crafts;
    }

    /** Bundle-aware item count. Pair every consume with {@link #reachForItem} first. */
    private static int countItem(ServerPlayerEntity bot, net.minecraft.item.Item item) {
        if (item == null) {
            return 0;
        }
        return InventoryIterator.count(bot, stack -> stack.isOf(item));
    }

    /**
     * Pulls bundled copies of {@code match} into direct inventory slots until the direct supply covers
     * {@code needed} (or the bundles run dry).
     *
     * <p>Mutation path — <b>server thread only</b>, same as its callers ({@code consumeItemOnServer}
     * / {@code consumePlanksOnServer} decrement live stacks inside a {@link #commitCraft} hop).
     * Only extracts from bundles into slots: no walking, no chest, no wait.
     */
    private static void reachForItem(ServerPlayerEntity bot,
                                     java.util.function.Predicate<ItemStack> match,
                                     int needed) {
        if (bot == null || match == null || needed <= 0) {
            return;
        }
        int direct = InventoryIterator.countDirect(bot, match);
        int bundled = InventoryIterator.count(bot, match) - direct;
        int attempts = BundleReachPolicy.extractionsNeeded(needed, direct, bundled);
        while (attempts > 0) {
            if (BundleService.extractFirst(bot, match).isEmpty()) {
                return;
            }
            direct = InventoryIterator.countDirect(bot, match);
            bundled = InventoryIterator.count(bot, match) - direct;
            attempts = BundleReachPolicy.extractionsNeeded(needed, direct, bundled);
        }
    }

    /**
     * Server thread only, from inside a {@link #commitCraft} lambda. Takes {@code needed} of
     * {@code item} from the pack, bundled copies first pulled into real slots ({@link #reachForItem}:
     * bundled stacks are read-only views, so a decrement on one is a no-op).
     *
     * @return false when the pack held too few: the commit then stops before any output
     */
    private static boolean consumeItemOnServer(ServerPlayerEntity bot, net.minecraft.item.Item item, int needed) {
        reachForItem(bot, stack -> stack.isOf(item), needed);
        int remaining = needed;
        for (int i = 0; i < bot.getInventory().size() && remaining > 0; i++) {
            ItemStack stack = bot.getInventory().getStack(i);
            if (!stack.isOf(item)) {
                continue;
            }
            int take = Math.min(stack.getCount(), remaining);
            stack.decrement(take);
            remaining -= take;
            if (stack.isEmpty()) {
                bot.getInventory().setStack(i, ItemStack.EMPTY);
            }
        }
        return reportConsumeShortfall(bot, item.getName().getString(), needed, remaining);
    }

    /**
     * Server thread only, from inside a {@link #commitCraft} lambda. Takes {@code count} from the
     * one slot a caller's scan chose, only while it still holds at least that many of {@code item}
     * (the scan ran on the caller's thread, so the slot is checked again here).
     */
    private static boolean consumeSlotOnServer(ServerPlayerEntity bot, int slot, Item item, int count) {
        if (slot < 0 || slot >= bot.getInventory().size() || count <= 0) {
            return false;
        }
        ItemStack stack = bot.getInventory().getStack(slot);
        if (stack.isEmpty() || !stack.isOf(item) || stack.getCount() < count) {
            LOGGER.warn("craft commit: slot {} of {} no longer holds {}x {}; this conversion is skipped",
                    slot, bot.getName().getString(), count, item.getName().getString());
            return false;
        }
        stack.decrement(count);
        if (stack.isEmpty()) {
            bot.getInventory().setStack(slot, ItemStack.EMPTY);
        }
        return true;
    }

    /** One WARN for a consume that came up short; its {@code remaining == 0} answer is the consume's. */
    private static boolean reportConsumeShortfall(ServerPlayerEntity bot, String what, int needed, int remaining) {
        if (remaining > 0) {
            LOGGER.warn("craft commit: {} held only {} of the {} {} the craft counted on; no output is made",
                    bot.getName().getString(), needed - remaining, needed, what);
            return false;
        }
        return true;
    }

    /** The bot's server, for {@link SupplyServerHop}: abandon-safe, so a commit the caller gave up
     *  on never runs late, and one already running is waited for rather than reported as failed. */
    private static net.minecraft.server.MinecraftServer serverOf(ServerPlayerEntity bot) {
        return bot != null && bot.getCommandSource() != null ? bot.getCommandSource().getServer() : null;
    }

    /**
     * The one inventory step of a craft: {@code consumes} (the ingredient takes, which may reach
     * into bundles but never walk) and the output's insert run together in ONE server-thread hop,
     * so a worker's craft can never leave the output without its ingredients taken, or the
     * ingredients taken without the output (the deferral "off-thread inventory mutation in
     * CraftingHelper"). Separate hops would let a stall abandon the first and still run the
     * second: output with no ingredients, a duplication bug.
     *
     * <p>Room for an output that does not fit is made afterwards, on the caller's thread, in the
     * old hand-out's order: a normal make-room, an insert, then a forced make-room and an insert that
     * drops the rest at the bot's feet. Off the server thread {@link #makeRoomForOutput} may walk to a
     * chest; because the ingredients are already spent by then, it can never offload them (the
     * review finding that a make-room before the consume, with no reserves, deposited the logs a
     * plank craft was about to use). keepsStackForCraft still keeps an idle batch's BATCH_RESERVE.
     *
     * <p>The hop snapshots the pack first: a consume that reports too few ingredients, or one that
     * throws, restores it, so an aborted craft takes nothing (not even an earlier ingredient of the
     * same recipe) and makes nothing ({@link CraftCommitPolicy.Outcome#ABORTED}). A hop that did not
     * complete ({@link SupplyServerHop.Status}) reports {@link CraftCommitPolicy.Outcome#TIMED_OUT}
     * and the craft reports nothing made: true unless the hop was still running (UNFINISHED), which
     * the log names.
     *
     * @param consumes server thread only: the takes, true when every one had enough
     */
    private static CraftCommitPolicy.Outcome commitCraft(ServerPlayerEntity bot, Item output, int count, BooleanSupplier consumes) {
        if (bot == null || output == null || consumes == null || count <= 0) {
            return CraftCommitPolicy.Outcome.ABORTED;
        }
        debugChest("Commit craft output=" + output.getName().getString() + " count=" + count
                + " emptySlot=" + bot.getInventory().getEmptySlot());
        net.minecraft.server.MinecraftServer server = serverOf(bot);
        SupplyServerHop.Hop<CraftCommitPolicy.HopResult> first = SupplyServerHop.hop(server, () -> {
            net.minecraft.entity.player.PlayerInventory inventory = bot.getInventory();
            List<ItemStack> before = snapshotInventory(inventory);
            try {
                if (!consumes.getAsBoolean()) {
                    restoreInventory(inventory, before);
                    return CraftCommitPolicy.HopResult.ABORTED;
                }
            } catch (RuntimeException e) {
                restoreInventory(inventory, before);
                throw e;
            }
            ItemStack stack = new ItemStack(output, count);
            boolean added = inventory.insertStack(stack);
            debugChest("InsertStack result added=" + added + " remaining=" + stack.getCount());
            return CraftCommitPolicy.HopResult.done(stack.getCount());
        }, CraftCommitPolicy.HOP_TIMEOUT_MS);
        CraftCommitPolicy.HopResult hop = first.status() == SupplyServerHop.Status.DONE ? first.value() : null;
        CraftCommitPolicy.Outcome outcome = CraftCommitPolicy.outcome(hop);
        if (outcome == CraftCommitPolicy.Outcome.TIMED_OUT) {
            LOGGER.warn("craft commit: {}'s {}x {} did not complete (hop {}): {}",
                    bot.getName().getString(), count, output.getName().getString(), first.status(),
                    first.status() == SupplyServerHop.Status.UNFINISHED
                            ? "it is still running and may yet finish; reported as not crafted"
                            : "nothing was taken or made");
            return outcome;
        }
        if (!CraftCommitPolicy.needsSecondHop(hop)) {
            return outcome;
        }
        int leftover = placeLeftoverOutput(bot, server, output, hop.leftover(), false);
        if (leftover > 0) {
            placeLeftoverOutput(bot, server, output, leftover, true);
        }
        return outcome;
    }

    /**
     * Makes room on the caller's thread, then inserts {@code leftover} of {@code output} in one hop;
     * {@code forced} also drops what still does not fit. Returns what is left to place (0 when
     * forced). A normal pass whose hop never ran hands the whole leftover to the forced pass; any
     * other hop that did not complete loses that remainder (the ingredients are spent): ERROR.
     */
    private static int placeLeftoverOutput(ServerPlayerEntity bot, net.minecraft.server.MinecraftServer server,
                                           Item output, int leftover, boolean forced) {
        debugChest("InsertStack left " + leftover + "; making room (forced=" + forced + ")");
        makeRoomForOutput(bot, bot.getCommandSource(), output, leftover, 0, 0, Map.of(), forced, true, true);
        SupplyServerHop.Hop<Integer> hop = SupplyServerHop.hop(server, () -> {
            ItemStack stack = new ItemStack(output, leftover);
            boolean added = bot.getInventory().insertStack(stack);
            debugChest("InsertStack retry added=" + added + " remaining=" + stack.getCount());
            if (forced && !stack.isEmpty()) {
                bot.dropItem(stack, false, false);
                return 0;
            }
            return stack.getCount();
        }, CraftCommitPolicy.HOP_TIMEOUT_MS);
        if (hop.status() != SupplyServerHop.Status.DONE) {
            boolean neverRan = hop.status() == SupplyServerHop.Status.TIMED_OUT
                    || hop.status() == SupplyServerHop.Status.NOT_RUNNING
                    || hop.status() == SupplyServerHop.Status.INTERRUPTED;
            if (neverRan && !forced) {
                // The insert provably did not run: hand the whole leftover to the forced pass.
                LOGGER.warn("craft commit: placing {}'s leftover {}x {} did not run (hop {}); trying the forced pass",
                        bot.getName().getString(), leftover, output.getName().getString(), hop.status());
                return leftover;
            }
            LOGGER.error("craft commit: placing {}'s leftover {}x {} did not complete (hop {}); that output is lost",
                    bot.getName().getString(), leftover, output.getName().getString(), hop.status());
            return 0;
        }
        return hop.value() == null ? 0 : hop.value();
    }

    /** Server thread only: a deep copy of every slot, for {@link #restoreInventory}. */
    private static List<ItemStack> snapshotInventory(net.minecraft.entity.player.PlayerInventory inventory) {
        List<ItemStack> copy = new ArrayList<>(inventory.size());
        for (int i = 0; i < inventory.size(); i++) {
            copy.add(inventory.getStack(i).copy());
        }
        return copy;
    }

    /** Server thread only: puts every slot back as {@link #snapshotInventory} saw it. */
    private static void restoreInventory(net.minecraft.entity.player.PlayerInventory inventory, List<ItemStack> snapshot) {
        for (int i = 0; i < snapshot.size() && i < inventory.size(); i++) {
            inventory.setStack(i, snapshot.get(i));
        }
        inventory.markDirty();
    }

    /**
     * Before a craft uses any ingredient: false means refuse the craft (return 0), which only
     * happens on the server thread with a full pack and no cheap stack to drop.
     */
    private static boolean ensureInventorySpaceForOutput(ServerPlayerEntity bot,
                                                         ServerCommandSource source,
                                                         Item output,
                                                         int outputCount,
                                                         int reservePlanks,
                                                         int reserveLogs,
                                                         Map<Item, Integer> reserveItems) {
        return ensureInventorySpaceForSubCraft(bot, source, output, outputCount, reservePlanks, reserveLogs, reserveItems, false);
    }

    /**
     * {@link #ensureInventorySpaceForOutput} for a sub-craft (sticks, planks crafts). {@code quiet}:
     * its caller answers for it, so a full-pack refusal only logs.
     */
    private static boolean ensureInventorySpaceForSubCraft(ServerPlayerEntity bot,
                                                         ServerCommandSource source,
                                                         Item output,
                                                         int outputCount,
                                                         int reservePlanks,
                                                         int reserveLogs,
                                                         Map<Item, Integer> reserveItems,
                                                         boolean quiet) {
        return makeRoomForOutput(bot, source, output, outputCount, reservePlanks, reserveLogs, reserveItems,
                false, false, quiet);
    }

    /**
     * Frees a slot for a craft's output. Off the server thread it offloads to a nearby chest (or
     * places one) as before and always lets the craft go on. On the server thread
     * ({@link CraftingStationPolicy#mayOffloadToChest}) it never walks, places or fills a chest: it
     * drops one cheap stack that is not one of the craft's reserves, and with none it returns false.
     * {@code afterCraft}: called from {@link #placeLeftoverOutput} once the ingredients are spent, so no
     * refusal line (the caller drops the output that does not fit). {@code quiet}: a sub-craft whose
     * caller answers for it, so a refusal logs but sends no chat line. Any refusal before a craft sets
     * {@link #LAST_CRAFT_REFUSED_FULL_PACK} so the caller does not report missing ingredients.
     */
    private static boolean makeRoomForOutput(ServerPlayerEntity bot,
                                             ServerCommandSource source,
                                             Item output,
                                             int outputCount,
                                             int reservePlanks,
                                             int reserveLogs,
                                             Map<Item, Integer> reserveItems,
                                             boolean forceOffload,
                                             boolean afterCraft,
                                             boolean quiet) {
        if (bot == null || source == null || output == null) {
            return true;
        }
        if (outputCount <= 0) {
            return true;
        }
        if (!forceOffload) {
            if (hasRoomForItem(bot, output)) {
                debugChest("Skip offload: room for output=" + output.getName().getString()
                        + " count=" + outputCount
                        + " emptySlot=" + bot.getInventory().getEmptySlot());
                return true;
            }
            if (bot.getInventory().getEmptySlot() != -1) {
                return true;
            }
        }
        debugChest("Need space for output=" + output.getName().getString()
                + " count=" + outputCount
                + " reserves(planks=" + reservePlanks
                + ", logs=" + reserveLogs
                + ", items=" + reserveItems.size() + ")"
                + " force=" + forceOffload
                + " botPos=" + bot.getBlockPos().toShortString());
        if (!CraftingStationPolicy.mayOffloadToChest(isServerThreadCall(source, bot))) {
            if (dropStackForSpace(bot,
                    stack -> keepsStackForCraft(bot, stack, reserveItems, reservePlanks, reserveLogs), true)) {
                return true;
            }
            if (!afterCraft) {
                LAST_CRAFT_REFUSED_FULL_PACK.set(Boolean.TRUE);
                sendFullPackCraftLine(bot, source, output, quiet);
            }
            return false;
        }
        offloadCheapItemsToNearbyChest(bot, source, reservePlanks, reserveLogs, reserveItems);
        debugChest("Post-offload emptySlot=" + bot.getInventory().getEmptySlot());
        return true;
    }

    /**
     * The server-thread craft refusal for a full pack: one INFO line and one chat line per bot per 30 s.
     * {@code quiet} (a sub-craft whose caller answers): the INFO line only, and the throttle is left
     * alone so the caller's own line is not swallowed.
     */
    private static void sendFullPackCraftLine(ServerPlayerEntity bot, ServerCommandSource source, Item output,
                                              boolean quiet) {
        if (quiet) {
            LOGGER.info("craft: {} has a full pack and nothing cheap to drop, not crafting {} on the server thread (sub-step)",
                    bot.getName().getString(), output.getName().getString());
            return;
        }
        long now = System.currentTimeMillis();
        if (!CraftingStationPolicy.shouldLogDecline(now, CRAFT_FULL_PACK_LINE.get(bot.getUuid()))) {
            return;
        }
        CRAFT_FULL_PACK_LINE.put(bot.getUuid(), now);
        LOGGER.info("craft: {} has a full pack and nothing cheap to drop, not crafting {} on the server thread",
                bot.getName().getString(), output.getName().getString());
        // Not held back by QUIET: the owner hears why the idle upgrade is stuck (throttled above).
        sayEvenIfQuiet(source, fullPackCraftLine(output));
    }

    public static boolean offloadCheapItemsToNearbyChest(ServerPlayerEntity bot,
                                                       ServerCommandSource source,
                                                       int reservePlanks,
                                                       int reserveLogs,
                                                       Map<Item, Integer> reserveItems) {
        return offloadCheapItemsToNearbyChestInternal(bot, source, reservePlanks, reserveLogs, reserveItems);
    }

    /** Per-bot map of item-entity UUID → expiry-tick for items the bot dropped via
     *  {@link #dropCheapStackForSpace}. {@link DropSweeper} consults this through
     *  {@link #isRecentlySelfDropped} so the bot's own drop-to-make-space output
     *  isn't immediately re-acquired by the next sweep — that's the cobblestone
     *  loop documented in the 2026-03-28 logs ("Dropped 64x Cobblestone…" → sweep
     *  picks it up → repeat every ~7s). */
    private static final ConcurrentHashMap<UUID, ConcurrentHashMap<UUID, Long>> RECENT_SELF_DROPS = new ConcurrentHashMap<>();

    /** 5 min — slightly longer than vanilla's 6000-tick item-entity despawn so the
     *  filter outlives the dropped item naturally. After this window any stragglers
     *  can be re-picked legitimately (the bot has presumably moved on by then). */
    private static final long SELF_DROP_TTL_TICKS = 6000L;

    /** 30 s: how long a valuable stack dropped for room is kept from the sweep, well inside the despawn. */
    private static final long VALUABLE_SELF_DROP_TTL_TICKS = 600L;

    /** Returns true if {@code item} was dropped by {@code bot} via
     *  {@link #dropCheapStackForSpace} within the last {@link #SELF_DROP_TTL_TICKS}
     *  ticks. Reads are self-evicting: an expired entry is removed on lookup. */
    public static boolean isRecentlySelfDropped(ServerPlayerEntity bot, ItemEntity item) {
        if (bot == null || item == null) return false;
        MinecraftServer server = bot.getCommandSource().getServer();
        if (server == null) return false;
        ConcurrentHashMap<UUID, Long> perBot = RECENT_SELF_DROPS.get(bot.getUuid());
        if (perBot == null) return false;
        Long expiry = perBot.get(item.getUuid());
        if (expiry == null) return false;
        long currentTick = server.getTicks();
        if (currentTick > expiry) {
            perBot.remove(item.getUuid());
            if (perBot.isEmpty()) {
                RECENT_SELF_DROPS.remove(bot.getUuid(), perBot);
            }
            return false;
        }
        return true;
    }

    private static void registerSelfDrop(ServerPlayerEntity bot, ItemEntity item, long ttlTicks) {
        if (bot == null || item == null) return;
        MinecraftServer server = bot.getCommandSource().getServer();
        if (server == null) return;
        long expiry = server.getTicks() + ttlTicks;
        RECENT_SELF_DROPS
                .computeIfAbsent(bot.getUuid(), k -> new ConcurrentHashMap<>())
                .put(item.getUuid(), expiry);
    }

    public static boolean dropCheapStackForSpace(ServerPlayerEntity bot,
                                                 ServerCommandSource source,
                                                 Set<Item> reservedItems) {
        return dropCheapStackForSpace(bot, source, reservedItems, false);
    }

    /**
     * Frees one slot by dropping one stack ({@link MakeRoomDropPolicy}): never food, a tool or other
     * damageable, a protected item or one of {@code reservedItems}, the smallest cheap stack first.
     * {@code cheapOnly}: drop nothing but a cheap stack (mutual aid, a server-thread craft).
     */
    public static boolean dropCheapStackForSpace(ServerPlayerEntity bot,
                                                 ServerCommandSource source,
                                                 Set<Item> reservedItems,
                                                 boolean cheapOnly) {
        return dropStackForSpace(bot,
                stack -> reservedItems != null && reservedItems.contains(stack.getItem()), cheapOnly);
    }

    private static boolean dropStackForSpace(ServerPlayerEntity bot, Predicate<ItemStack> reserved, boolean cheapOnly) {
        if (bot == null) {
            return false;
        }
        if (bot.getInventory().getEmptySlot() != -1) {
            return true;
        }
        List<MakeRoomDropPolicy.SlotView> slots = new ArrayList<>(36);
        for (int i = 0; i < 36; i++) {
            ItemStack stack = bot.getInventory().getStack(i);
            if (stack.isEmpty()) {
                continue;
            }
            slots.add(new MakeRoomDropPolicy.SlotView(i, stack.getCount(),
                    isCheapDumpItem(stack),
                    isProtectedItem(stack),
                    stack.isDamageable(),
                    reserved.test(stack),
                    // Food worth keeping: junk food (rotten flesh, spider eye) is a cheap mob drop.
                    HealingService.isSafeEdible(stack) || HealingService.isPrecious(stack),
                    stack.getComponents().contains(net.minecraft.component.DataComponentTypes.TOOL)));
        }
        int bestSlot = MakeRoomDropPolicy.pick(slots, cheapOnly);
        if (bestSlot == -1) {
            LOGGER.info("No disposable stack available to free inventory space (cheapOnly={}).", cheapOnly);
            return false;
        }
        ItemStack removed = bot.getInventory().removeStack(bestSlot);
        if (removed.isEmpty()) {
            return false;
        }
        boolean cheap = isCheapDumpItem(removed);
        ItemEntity dropped = bot.dropItem(removed, false, false);
        // A cheap drop is left behind: registered so DropSweeper does not re-acquire it (the
        // cobblestone loop). A valuable one (only without cheapOnly) is held back from the sweep
        // just long enough to break that loop, then the sweeper may recover it before it despawns.
        registerSelfDrop(bot, dropped, cheap ? SELF_DROP_TTL_TICKS : VALUABLE_SELF_DROP_TTL_TICKS);
        String name = removed.getItem().getName().getString();
        LOGGER.info("Dropped {}x {} to free inventory space (cheap={}).", removed.getCount(), name, cheap);
        return bot.getInventory().getEmptySlot() != -1;
    }

    private static boolean offloadCheapItemsToNearbyChestInternal(ServerPlayerEntity bot,
                                                                  ServerCommandSource source,
                                                                  int reservePlanks,
                                                                  int reserveLogs,
                                                                  Map<Item, Integer> reserveItems) {
        if (bot == null || source == null) {
            return false;
        }
        if (!(source.getWorld() instanceof ServerWorld world)) {
            return false;
        }
        List<BlockPos> chests = findNearbyChests(world, bot.getBlockPos(), CHEST_OFFLOAD_SEARCH_RADIUS, CHEST_OFFLOAD_SEARCH_YSPAN);
        if (chests.isEmpty()) {
            // Placing a chest may craft one, and that craft makes room by offloading again. Only the
            // outermost offload may place: a nested one uses existing chests or gives up, so a full
            // pack with no chest and no table ends in a refused craft instead of a StackOverflowError.
            if (!OffloadChestGuard.tryEnter()) {
                debugChest("Nested offload while a chest is being placed; not placing another.");
                return false;
            }
            try {
                BlockPos placed = ChestStoreService.placeChestNearBot(source, bot, false);
                if (placed != null) {
                    chests = List.of(placed.toImmutable());
                }
            } finally {
                OffloadChestGuard.exit();
            }
        }
        if (chests.isEmpty()) {
            debugChest("No nearby chests and no placeable chest; skipping offload.");
            return false;
        }
        debugChest("Offloading to " + chests.size() + " chest(s)"
                + " reserves(planks=" + reservePlanks
                + ", logs=" + reserveLogs
                + ", items=" + reserveItems.size() + ")");
        for (BlockPos pos : chests) {
            debugChest("Chest candidate pos=" + pos.toShortString()
                    + " distSq=" + bot.getBlockPos().getSquaredDistance(pos));
        }
        Set<Item> reservedItems = new HashSet<>(reserveItems.keySet());
        boolean reservePlanksNeeded = reservePlanks > 0;
        boolean reserveLogsNeeded = reserveLogs > 0;
        Predicate<ItemStack> cheapFilter = stack -> isCheapDumpItem(stack)
                && !isReservedForCraft(stack, reservedItems, reservePlanksNeeded, reserveLogsNeeded);
        for (BlockPos chestPos : chests) {
            int moved = ChestStoreService.depositMatchingWalkOnly(source, bot, chestPos, cheapFilter);
            debugChest("Offload attempt (cheap) chest=" + chestPos.toShortString() + " moved=" + moved);
            if (moved > 0) {
                return true;
            }
        }
        debugChest("Cheap offload not enough; attempting non-damageable offload.");
        Predicate<ItemStack> fallbackFilter = stack -> !isProtectedItem(stack)
                && !isReservedForCraft(stack, reservedItems, reservePlanksNeeded, reserveLogsNeeded);
        for (BlockPos chestPos : chests) {
            int moved = ChestStoreService.depositMatchingWalkOnly(source, bot, chestPos, fallbackFilter);
            debugChest("Offload attempt (fallback) chest=" + chestPos.toShortString() + " moved=" + moved);
            if (moved > 0) {
                return true;
            }
        }
        debugChest("Offload complete after fallback; empty slot=" + bot.getInventory().getEmptySlot());
        return bot.getInventory().getEmptySlot() != -1;
    }

    private static boolean isCheapDumpItem(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        if (ChestStoreService.isOffloadProtected(stack)) {
            return false;
        }
        if (stack.isIn(net.minecraft.registry.tag.ItemTags.LOGS)) {
            return true;
        }
        if (stack.isIn(net.minecraft.registry.tag.ItemTags.PLANKS)) {
            return true;
        }
        Item item = stack.getItem();
        return CHEAP_BLOCKS.contains(item) || CHEAP_MOB_DROPS.contains(item);
    }

    /**
     * The server-thread make-room drop keeps a stack of a reserved type only when dropping it would
     * leave fewer direct copies than the craft needs, so the excess of a cheap reserve may go.
     * Direct slots only: bundled copies would need a free slot to come out.
     */
    private static boolean keepsStackForCraft(ServerPlayerEntity bot,
                                              ItemStack stack,
                                              Map<Item, Integer> reserveItems,
                                              int reservePlanks,
                                              int reserveLogs) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        if (keepsStackForBatch(bot, stack, reserveItems)) {
            return true;
        }
        if (reserveItems != null && reserveItems.containsKey(stack.getItem())) {
            Integer needed = reserveItems.get(stack.getItem());
            int total = InventoryIterator.countDirect(bot, s -> s.isOf(stack.getItem()));
            if (MakeRoomDropPolicy.reservedKeepsStack(total, stack.getCount(), needed == null ? Integer.MAX_VALUE : needed)) {
                return true;
            }
        }
        if (reservePlanks > 0 && isPlank(stack)
                && MakeRoomDropPolicy.reservedKeepsStack(
                        InventoryIterator.countDirect(bot, CraftingHelper::isPlank), stack.getCount(), reservePlanks)) {
            return true;
        }
        return reserveLogs > 0 && stack.isIn(net.minecraft.registry.tag.ItemTags.LOGS)
                && MakeRoomDropPolicy.reservedKeepsStack(
                        InventoryIterator.countDirect(bot, s -> s.isIn(net.minecraft.registry.tag.ItemTags.LOGS)),
                        stack.getCount(), reserveLogs);
    }

    private static boolean isReservedForCraft(ItemStack stack,
                                              Set<Item> reservedItems,
                                              boolean reservePlanksNeeded,
                                              boolean reserveLogsNeeded) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        if (reservedItems != null && reservedItems.contains(stack.getItem())) {
            return true;
        }
        if (reservePlanksNeeded && stack.isIn(net.minecraft.registry.tag.ItemTags.PLANKS)) {
            return true;
        }
        // Logs are where planks come from: a craft that keeps its planks keeps its logs too, or a
        // make-room offload puts away the log the rest of the craft (its sticks, its head) needs.
        if (MakeRoomDropPolicy.offloadKeepsLogs(reservePlanksNeeded, reserveLogsNeeded)
                && stack.isIn(net.minecraft.registry.tag.ItemTags.LOGS)) {
            return true;
        }
        return false;
    }
    /**
     * The idle upgrade batch's reserve ({@link #BATCH_RESERVE}) on top of the current craft's: the
     * stone pool (cobblestone, cobbled deepslate, blackstone counted together), sticks, and the
     * planks that make up a stick shortfall. Empty outside a batch.
     */
    private static boolean keepsStackForBatch(ServerPlayerEntity bot, ItemStack stack, Map<Item, Integer> reserveItems) {
        StoneUpgradePolicy.BatchReserve batch = BATCH_RESERVE.get();
        if (batch == null || batch.isEmpty()) {
            return false;
        }
        if (batch.stone() > 0 && isStoneToolMaterial(stack)) {
            int current = 0;
            if (reserveItems != null) {
                for (Item poolItem : List.of(Items.COBBLESTONE, Items.COBBLED_DEEPSLATE, Items.BLACKSTONE)) {
                    current = Math.max(current, reserveItems.getOrDefault(poolItem, 0));
                }
            }
            int pool = InventoryIterator.countDirect(bot, CraftingHelper::isStoneToolMaterial);
            return MakeRoomDropPolicy.reservedKeepsStack(pool, stack.getCount(), batch.stone() + current);
        }
        if (batch.sticks() <= 0) {
            return false;
        }
        int stickNeed = batch.sticks() + (reserveItems == null ? 0 : reserveItems.getOrDefault(Items.STICK, 0));
        int sticksHeld = InventoryIterator.countDirect(bot, s -> s.isOf(Items.STICK));
        if (stack.isOf(Items.STICK)) {
            return MakeRoomDropPolicy.reservedKeepsStack(sticksHeld, stack.getCount(), stickNeed);
        }
        if (isPlank(stack)) {
            int planksNeeded = StoneUpgradePolicy.planksForSticks(stickNeed, sticksHeld);
            return MakeRoomDropPolicy.reservedKeepsStack(
                    InventoryIterator.countDirect(bot, CraftingHelper::isPlank), stack.getCount(), planksNeeded);
        }
        return false;
    }

    private static boolean isStoneToolMaterial(ItemStack stack) {
        return stack != null && (stack.isOf(Items.COBBLESTONE) || stack.isOf(Items.COBBLED_DEEPSLATE)
                || stack.isOf(Items.BLACKSTONE));
    }

    private static boolean isProtectedItem(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return true;
        }
        return ChestStoreService.isOffloadProtected(stack);
    }

    private static boolean hasRoomForItem(ServerPlayerEntity bot, Item item) {
        if (bot == null || item == null) {
            return false;
        }
        if (bot.getInventory().getEmptySlot() != -1) {
            return true;
        }
        ItemStack probe = new ItemStack(item, 1);
        // Main slots only: size() also counts armor, offhand, body and saddle (43 in 1.21.11), where
        // insertStack never puts an output, so an empty one was "room" the insert then lacked (finding 57).
        for (int i = 0; i < net.minecraft.entity.player.PlayerInventory.MAIN_SIZE; i++) {
            ItemStack stack = bot.getInventory().getStack(i);
            if (stack.isEmpty()) {
                return true;
            }
            if (ItemStack.areItemsAndComponentsEqual(stack, probe) && stack.getCount() < stack.getMaxCount()) {
                return true;
            }
        }
        return false;
    }

    private static void debugChest(String message) {
        DebugToggleService.debug(LOGGER, "[ChestDebug] {}", message);
    }

    private static int countCobble(ServerPlayerEntity bot) {
        int total = 0;
        for (int i = 0; i < bot.getInventory().size(); i++) {
            ItemStack stack = bot.getInventory().getStack(i);
            if (stack.isEmpty()) continue;
            if (stack.isOf(Items.COBBLESTONE) || stack.isOf(Items.COBBLED_DEEPSLATE) || stack.isOf(Items.BLACKSTONE)) {
                total += stack.getCount();
            }
        }
        return total;
    }

    /**
     * Server thread only, from inside a {@link #commitCraft} lambda: {@link #consumeItemOnServer}
     * for the stone pool ({@link #countCobble}). False means too few: no output is made.
     */
    private static boolean consumeCobbleOnServer(ServerPlayerEntity bot, int needed) {
        int remaining = needed;
        for (int i = 0; i < bot.getInventory().size() && remaining > 0; i++) {
            ItemStack stack = bot.getInventory().getStack(i);
            if (stack.isEmpty()) continue;
            if (!stack.isOf(Items.COBBLESTONE) && !stack.isOf(Items.COBBLED_DEEPSLATE) && !stack.isOf(Items.BLACKSTONE)) {
                continue;
            }
            int take = Math.min(stack.getCount(), remaining);
            stack.decrement(take);
            remaining -= take;
            if (stack.isEmpty()) {
                bot.getInventory().setStack(i, ItemStack.EMPTY);
            }
        }
        return reportConsumeShortfall(bot, "cobblestone", needed, remaining);
    }

    private static int findItemInInventory(ServerPlayerEntity bot, net.minecraft.item.Item item) {
        if (bot == null) return -1;
        for (int i = 0; i < bot.getInventory().size(); i++) {
            if (bot.getInventory().getStack(i).isOf(item)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean ensureSticks(ServerPlayerEntity bot, ServerCommandSource source, int needed) {
        return ensureSticks(bot, source, needed, false);
    }

    /**
     * Whether the sub-craft run since the flag was last cleared (ensureSticks, the fence's stick
     * craft) was refused for a full pack. Read once: the flag is cleared here.
     */
    /**
     * Forgets every bot's chest pull pause and pending pull. Called at SERVER_STOPPED through
     * {@link BotIdleHobbiesService#resetSession()}, so neither carries into the next world.
     */
    public static void resetSession() {
        CHEST_PULL_PAUSED_UNTIL.clear();
        CHEST_PULL_PENDING.clear();
    }

    private static boolean takeFullPackRefusal() {
        boolean refused = LAST_CRAFT_REFUSED_FULL_PACK.get();
        LAST_CRAFT_REFUSED_FULL_PACK.set(Boolean.FALSE);
        return refused;
    }

    private static String fullPackCraftLine(Item output) {
        return "My pack's full, so I can't craft " + itemLabel(output).replace('_', ' ') + " right now.";
    }

    /** {@code quiet}: see {@link #craftSticks(ServerPlayerEntity, ServerCommandSource, ServerPlayerEntity, int, boolean)}. */
    private static boolean ensureSticks(ServerPlayerEntity bot, ServerCommandSource source, int needed, boolean quiet) {
        LAST_CRAFT_REFUSED_FULL_PACK.set(Boolean.FALSE);
        int have = countItem(bot, Items.STICK);
        if (have >= needed) {
            return true;
        }
        int missing = needed - have;
        int crafted = craftSticks(bot, source, source.getPlayer(), missing, quiet);
        int after = countItem(bot, Items.STICK);
        LOGGER.info("ensureSticks: needed={} before={} crafted={} after={} planks={}",
                needed, have, crafted, after, countPlanks(bot));
        return after >= needed;
    }

    private static boolean ensurePlanksAvailable(ServerPlayerEntity bot, ServerCommandSource source, int neededPlanks) {
        if (bot == null || source == null) {
            return false;
        }
        int have = countPlanks(bot);
        if (have >= neededPlanks) {
            return true;
        }
        int missing = neededPlanks - have;
        // Pull planks first, then logs (convert to planks).
        withdrawFromNearbyChests(bot, source, s -> s.isIn(net.minecraft.registry.tag.ItemTags.PLANKS), missing,
                "planks");
        have = countPlanks(bot);
        if (have >= neededPlanks) {
            return true;
        }
        missing = neededPlanks - have;
        int logsNeeded = (int) Math.ceil(missing / 4.0);
        withdrawFromNearbyChests(bot, source, s -> s.isIn(net.minecraft.registry.tag.ItemTags.LOGS), logsNeeded,
                "logs");
        ensurePlanksFromLogs(bot, neededPlanks);
        return countPlanks(bot) >= neededPlanks;
    }

    private static void ensureCobbleAvailable(ServerPlayerEntity bot, ServerCommandSource source, int neededCobble) {
        if (bot == null || source == null) {
            return;
        }
        int have = countCobble(bot);
        if (have >= neededCobble) {
            return;
        }
        int missing = neededCobble - have;
        withdrawFromNearbyChests(bot, source,
                s -> s.isOf(Items.COBBLESTONE) || s.isOf(Items.COBBLED_DEEPSLATE) || s.isOf(Items.BLACKSTONE),
                missing, "cobble");
    }

    private static void ensureItemAvailable(ServerPlayerEntity bot, ServerCommandSource source, Item item, int needed) {
        if (bot == null || source == null || item == null) {
            return;
        }
        int have = countItem(bot, item);
        if (have >= needed) {
            return;
        }
        withdrawFromNearbyChests(bot, source, s -> s.isOf(item), needed - have,
                Registries.ITEM.getId(item).toString());
    }

    /**
     * The bot's own count of each item plus what a chest pull could be granted of it, for choosing
     * a recipe variant. Chests count only on the server thread (a block entity reads as absent
     * anywhere else, so off it this has always been the inventory alone) and, as the pull there,
     * only chests within reach. Each chest half adds what the supply policy could grant from it
     * ({@link SupplyWithdrawals#grantableEstimate}: allowlisted, above the reserve), so a variant is
     * never chosen for chest stock the bot may not take.
     */
    private static Map<Item, Integer> countItemsInInventoryAndNearbyChests(ServerPlayerEntity bot,
                                                                          ServerCommandSource source,
                                                                          List<Item> items) {
        Map<Item, Integer> totals = new HashMap<>();
        if (bot == null || source == null || items == null || items.isEmpty()) {
            return totals;
        }
        for (Item item : items) {
            totals.put(item, countItem(bot, item));
        }
        if (!(source.getWorld() instanceof ServerWorld world)) {
            return totals;
        }
        MinecraftServer server = world.getServer();
        if (server == null || !server.isOnThread()) {
            return totals;
        }
        Set<Item> itemSet = new HashSet<>(items);
        for (PullCandidate candidate : findPullCandidates(world, bot, s -> itemSet.contains(s.getItem()), true)) {
            int grantable = SupplyWithdrawals.grantableEstimate(world, candidate.sample(), candidate.count());
            if (grantable > 0) {
                totals.merge(candidate.sample().getItem(), grantable, Integer::sum);
            }
        }
        return totals;
    }

    /**
     * A chest stack worth asking for: the chest half it was seen in, the other half of a double
     * chest ({@code null} for a single chest), a one-item copy of the stack, and how many of that
     * exact item the half held when listed.
     */
    private record PullCandidate(BlockPos chestPos, BlockPos otherHalf, ItemStack sample, int count) {
        /** Whether this stack sits in the chest at {@code pos}, either half of it. */
        boolean isInChest(BlockPos pos) {
            return pos != null && (pos.equals(chestPos) || pos.equals(otherHalf));
        }
    }

    /** The chest and item a bot's open supply ticket is about, and when it was first held. */
    private record PendingPull(BlockPos chestPos, ItemStack sample, long sinceMs) {
    }

    /**
     * Takes up to {@code desired} items matching {@code match} from nearby chests into the bot,
     * through {@link SupplyWithdrawals}: the owner is asked unless a standing permission covers the
     * chest, and an item the supply policy never grants is refused without asking. Returns how many
     * moved. Every ask uses {@link SupplyWithdrawals.WaitMode#NONE}, so nothing here ever waits on
     * the owner; an unanswered prompt, or a yes the bot could not reach, leaves a ticket that the
     * next pull redeems (it asks that chest and item first).
     *
     * <p>Runs on the caller's thread. On the server thread it asks only chests already within
     * reach and never walks. Off it, per chest stack: ask, and only when the answer is permitted but
     * out of reach walk there and ask again (a refusal or an open prompt never walks). Chest stacks
     * are listed on the server thread either way (through {@link SupplyServerHop}). What each answer
     * does next — by its refusal scope, never its reason text — and when a pull pauses its material
     * for the bot, is {@link CraftChestPullPolicy}.
     *
     * @param material a short label for the pause key and the facade's log purpose, e.g. {@code "planks"}
     */
    private static int withdrawFromNearbyChests(ServerPlayerEntity bot,
                                               ServerCommandSource source,
                                               Predicate<ItemStack> match,
                                               int desired,
                                               String material) {
        if (bot == null || source == null || desired <= 0 || match == null) {
            return 0;
        }
        if (!(source.getWorld() instanceof ServerWorld world)) {
            return 0;
        }
        MinecraftServer server = world.getServer();
        if (server == null) {
            return 0;
        }
        UUID botId = bot.getUuid();
        String pauseKey = botId + "|" + material;
        if (CraftChestPullPolicy.isPaused(CHEST_PULL_PAUSED_UNTIL.get(pauseKey), System.currentTimeMillis())) {
            LOGGER.debug("Chest pull for {} paused for {}", material, bot.getName().getString());
            return 0;
        }
        boolean onServerThread = server.isOnThread();
        List<PullCandidate> candidates = onServerThread
                ? findPullCandidates(world, bot, match, true)
                : SupplyServerHop.call(server, () -> findPullCandidates(world, bot, match, false),
                        CHEST_PULL_SCAN_HOP_MS, List.of());

        PendingPull pending = CHEST_PULL_PENDING.get(botId);
        if (pending != null && System.currentTimeMillis() - pending.sinceMs()
                >= SupplyWithdrawalPolicy.ticketLifetimeMs(null)) {
            CHEST_PULL_PENDING.remove(botId, pending);
            pending = null;
        }
        // Asked first when listed; forgotten once that ask settles it, unless it holds again (below).
        boolean pendingListed = false;
        if (pending != null && match.test(pending.sample())) {
            List<PullCandidate> reordered = askedFirst(candidates, pending);
            pendingListed = reordered != null;
            if (pendingListed) {
                candidates = reordered;
            }
        }

        String purpose = "craft-" + material;
        int moved = 0;
        boolean metOwnerDecision = false;
        boolean ownerAwaySeen = false;
        boolean stoppedBusyOrFull = false;
        boolean pendingSettled = false;
        PullCandidate waitingOn = null;
        List<ItemStack> neverGranted = new ArrayList<>();
        Set<BlockPos> skippedChests = new HashSet<>();
        List<PullCandidate> skippedTargets = new ArrayList<>();
        for (PullCandidate candidate : candidates) {
            if (moved >= desired) {
                break;
            }
            if (skippedChests.contains(candidate.chestPos()) || containsSameItem(neverGranted, candidate.sample())
                    || isSkippedTarget(skippedTargets, candidate)) {
                continue;
            }
            int want = desired - moved;
            SupplyWithdrawals.Result result = SupplyWithdrawals.withdraw(bot, candidate.chestPos(),
                    candidate.sample(), want, want, purpose, SupplyWithdrawals.WaitMode.NONE, null);
            metOwnerDecision |= CraftChestPullPolicy.countsTowardPause(result.kind(), result.scope());
            ownerAwaySeen |= CraftChestPullPolicy.isOwnerAway(result.kind(), result.scope());
            CraftChestPullPolicy.Next next = CraftChestPullPolicy.afterAsk(result.kind(), result.scope(),
                    onServerThread);
            if (next == CraftChestPullPolicy.Next.WALK) {
                // Off the server thread only, and only for a permitted ticket; the second ask checks reach itself.
                moveNearBlock(bot, source, candidate.chestPos(), STATION_REACH_SQ);
                result = SupplyWithdrawals.withdraw(bot, candidate.chestPos(), candidate.sample(), want, want,
                        purpose, SupplyWithdrawals.WaitMode.NONE, null);
                metOwnerDecision |= CraftChestPullPolicy.countsTowardPause(result.kind(), result.scope());
                ownerAwaySeen |= CraftChestPullPolicy.isOwnerAway(result.kind(), result.scope());
                next = CraftChestPullPolicy.afterWalk(result.kind(), result.scope());
            }
            if (result.kind() == SupplyWithdrawals.Kind.MOVED) {
                moved += result.moved();
            }
            if (pendingListed && isSamePull(pending, candidate)
                    && CraftChestPullPolicy.settlesHeldTicket(result.kind(), result.scope())) {
                pendingSettled = true;
            }
            boolean endsPull = false;
            switch (next) {
                case SKIP_ITEM -> neverGranted.add(candidate.sample());
                case SKIP_CHEST, OWNER_AWAY -> {
                    // A double chest is one chest to the facade: its other half would answer the same.
                    skippedChests.add(candidate.chestPos());
                    if (candidate.otherHalf() != null) {
                        skippedChests.add(candidate.otherHalf());
                    }
                }
                // This item in this chest (either half: one grant covers both); its other items are still asked.
                case SKIP_TARGET -> skippedTargets.add(candidate);
                case HOLD -> {
                    waitingOn = candidate;
                    endsPull = true;
                }
                // Busy, or no room for what the owner permitted (the ticket stays): stop, no pause.
                case BUSY, FULL -> {
                    stoppedBusyOrFull = true;
                    endsPull = true;
                }
                case STOP -> endsPull = true;
                case NEXT, WALK -> {
                }
            }
            if (endsPull) {
                break;
            }
        }

        if (waitingOn != null) {
            if (!isSamePull(pending, waitingOn)) {
                CHEST_PULL_PENDING.put(botId,
                        new PendingPull(waitingOn.chestPos(), waitingOn.sample(), System.currentTimeMillis()));
            }
        } else if (pendingSettled) {
            CHEST_PULL_PENDING.remove(botId, pending);
        }
        // A ticket of this material still open (held now, not listed this time, or only hit by a
        // busy or full-inventory answer) must stay free for the next pull to redeem: no pause over it.
        PendingPull held = CHEST_PULL_PENDING.get(botId);
        boolean holdingTicket = held != null && match.test(held.sample());
        if (CraftChestPullPolicy.shouldPause(moved, holdingTicket, stoppedBusyOrFull, metOwnerDecision, ownerAwaySeen)) {
            CHEST_PULL_PAUSED_UNTIL.put(pauseKey, System.currentTimeMillis() + CraftChestPullPolicy.PAUSE_MS);
        } else {
            CHEST_PULL_PAUSED_UNTIL.remove(pauseKey);
        }
        return moved;
    }

    /**
     * Server thread only (a block entity reads as absent anywhere else). The stacks worth asking
     * for in each merged chest near the bot: nearest chest first, then slot order, one entry per
     * distinct item (id and components), each with its double chest's other half. {@code inReachOnly}
     * keeps chests the bot can use from where it stands.
     */
    private static List<PullCandidate> findPullCandidates(ServerWorld world, ServerPlayerEntity bot,
                                                          Predicate<ItemStack> match, boolean inReachOnly) {
        List<PullCandidate> candidates = new ArrayList<>();
        MinecraftServer server = world.getServer();
        if (server == null || !server.isOnThread() || bot.isRemoved()) {
            return candidates;
        }
        Set<BlockPos> visited = new HashSet<>();
        for (BlockPos chestPos : findNearbyChests(world, bot.getBlockPos(), CHEST_SEARCH_RADIUS)) {
            if (inReachOnly && !BlockInteractionService.canInteract(bot, chestPos, STATION_REACH_SQ)) {
                continue;
            }
            if (visited.contains(chestPos)) continue;
            BlockState state = world.getBlockState(chestPos);
            if (!(state.getBlock() instanceof ChestBlock chestBlock)) {
                continue;
            }
            BlockPos otherHalf = ChestStoreService.otherChestHalf(world, chestPos);
            Inventory chest = ChestBlock.getInventory(chestBlock, state, world, chestPos, true);
            if (chest == null) continue;
            // A stale double state still exposes this chest, without hiding the alleged partner.
            if (!(chest instanceof DoubleInventory)) otherHalf = null;
            visited.add(chestPos);
            if (otherHalf != null) visited.add(otherHalf);
            List<PullCandidate> inChest = new ArrayList<>();
            for (int i = 0; i < chest.size(); i++) {
                ItemStack stack = chest.getStack(i);
                if (stack.isEmpty() || !match.test(stack)) {
                    continue;
                }
                int at = indexOfSameItem(inChest, stack);
                if (at >= 0) {
                    PullCandidate first = inChest.get(at);
                    inChest.set(at, new PullCandidate(chestPos, otherHalf, first.sample(),
                            first.count() + stack.getCount()));
                } else {
                    inChest.add(new PullCandidate(chestPos, otherHalf, stack.copyWithCount(1), stack.getCount()));
                }
            }
            candidates.addAll(inChest);
        }
        return candidates;
    }

    private static int indexOfSameItem(List<PullCandidate> candidates, ItemStack stack) {
        for (int i = 0; i < candidates.size(); i++) {
            if (ItemStack.areItemsAndComponentsEqual(candidates.get(i).sample(), stack)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * {@code candidates} with the one for {@code pending}'s chest and item moved to the front, or
     * {@code null} when it is not listed (out of reach, out of range, or gone from the chest).
     */
    private static List<PullCandidate> askedFirst(List<PullCandidate> candidates, PendingPull pending) {
        for (int i = 0; i < candidates.size(); i++) {
            PullCandidate candidate = candidates.get(i);
            if (isSamePull(pending, candidate)) {
                if (i == 0) {
                    return candidates;
                }
                List<PullCandidate> reordered = new ArrayList<>(candidates.size());
                reordered.add(candidate);
                for (int j = 0; j < candidates.size(); j++) {
                    if (j != i) {
                        reordered.add(candidates.get(j));
                    }
                }
                return reordered;
            }
        }
        return null;
    }

    /** Whether {@code candidate}'s item in its chest (either half) was refused for that chest alone this pull. */
    private static boolean isSkippedTarget(List<PullCandidate> skippedTargets, PullCandidate candidate) {
        for (PullCandidate skipped : skippedTargets) {
            if (skipped.isInChest(candidate.chestPos())
                    && ItemStack.areItemsAndComponentsEqual(skipped.sample(), candidate.sample())) {
                return true;
            }
        }
        return false;
    }

    /** Whether {@code candidate} is {@code pending}'s item in {@code pending}'s chest (either half: one ticket covers both). */
    private static boolean isSamePull(PendingPull pending, PullCandidate candidate) {
        return pending != null && candidate != null && candidate.isInChest(pending.chestPos())
                && ItemStack.areItemsAndComponentsEqual(pending.sample(), candidate.sample());
    }

    private static boolean containsSameItem(List<ItemStack> stacks, ItemStack stack) {
        for (ItemStack other : stacks) {
            if (ItemStack.areItemsAndComponentsEqual(other, stack)) {
                return true;
            }
        }
        return false;
    }

    private static List<BlockPos> findNearbyChests(ServerWorld world, BlockPos origin, int radius) {
        List<BlockPos> chests = new ArrayList<>();
        if (world == null || origin == null) {
            return chests;
        }
        chests.addAll(findBlocksInBox(world, origin.add(-radius, -2, -radius), origin.add(radius, 2, radius),
                CraftingHelper::isChest, "Nearby chest", false));
        chests.sort(java.util.Comparator.comparingDouble(p -> p.getSquaredDistance(origin)));
        return chests;
    }

    private static List<BlockPos> findNearbyChests(ServerWorld world, BlockPos origin, int radius, int ySpan) {
        List<BlockPos> chests = new ArrayList<>();
        if (world == null || origin == null) {
            return chests;
        }
        chests.addAll(findBlocksInBox(world, origin.add(-radius, -ySpan, -radius), origin.add(radius, ySpan, radius),
                CraftingHelper::isChest, "Nearby chest", false));
        chests.sort(java.util.Comparator.comparingDouble(p -> p.getSquaredDistance(origin)));
        return chests;
    }

    private static boolean moveNearBlock(ServerPlayerEntity bot, ServerCommandSource source, BlockPos target, double reachSq) {
        if (bot == null || source == null || target == null) {
            return false;
        }
        if (bot.getBlockPos().getSquaredDistance(target) <= reachSq) {
            return true;
        }
        if (!(source.getWorld() instanceof ServerWorld world)) {
            return false;
        }
        BlockPos stand = target;
        List<BlockPos> standOptions = findStandableOptions(world, target, 2);
        if (!standOptions.isEmpty()) {
            stand = standOptions.get(0);
        }
        boolean allowTeleport = SkillPreferences.teleportDuringSkills(bot);
        MovementService.MovementPlan plan = new MovementService.MovementPlan(
                MovementService.Mode.DIRECT,
                stand,
                stand,
                null,
                null,
                bot.getHorizontalFacing());
        MovementService.MovementResult res = MovementService.execute(bot.getCommandSource(), bot, plan, allowTeleport, true);
        return res.success() || bot.getBlockPos().getSquaredDistance(target) <= reachSq;
    }

    private static final int PLANKS_PER_LOG = 4;

    private static void ensurePlanksFromLogs(ServerPlayerEntity bot, int neededExtra) {
        int planks = countPlanks(bot);
        if (planks >= neededExtra) {
            return;
        }
        int missing = neededExtra - planks;
        int logsNeeded = (int) Math.ceil(missing / (double) PLANKS_PER_LOG);

        // Logs stashed in a bundle are invisible to the slot loop below and cannot be decremented in
        // place — pull them into real slots first (a bundle extraction is an inventory write: server
        // thread; it moves nothing but bundle contents, so it is its own small hop).
        int reach = logsNeeded;
        if (!SupplyServerHop.call(serverOf(bot), () -> {
            reachForItem(bot, s -> !s.isEmpty() && s.isIn(net.minecraft.registry.tag.ItemTags.LOGS), reach);
            return true;
        }, CraftCommitPolicy.HOP_TIMEOUT_MS, false)) {
            LOGGER.warn("ensurePlanksFromLogs: the server did not reach into {}'s bundles in time; no logs converted",
                    bot.getName().getString());
            return;
        }

        // Each conversion (those logs out, their planks in) is one commit; see craftPlanks.
        for (int i = 0; i < bot.getInventory().size() && logsNeeded > 0; i++) {
            ItemStack stack = bot.getInventory().getStack(i);
            if (stack.isEmpty() || !stack.isIn(net.minecraft.registry.tag.ItemTags.LOGS)) {
                continue;
            }
            int convert = Math.min(stack.getCount(), logsNeeded);
            Item plankItem = mapLogToPlank(stack.getItem());
            if (plankItem != null && plankItem != Items.AIR
                    && !hasRecipePermission(CRAFT_COMMANDER.get(), serverOf(bot), plankItem)) {
                RECIPE_REFUSAL_LINE.remove(); // the craft reports its plank shortfall, not this line
                continue; // limitedCrafting: these planks are locked for the commander
            }
            CraftCommitPolicy.Outcome outcome = commitLogsToPlanks(bot, i, stack.getItem(), stack.getCount(), convert, plankItem);
            if (!CraftCommitPolicy.continueScan(outcome)) {
                break;
            }
            if (outcome != CraftCommitPolicy.Outcome.CRAFTED) {
                continue;
            }
            logsNeeded -= convert;
        }
    }

    /**
     * One log-to-plank conversion as one commit: {@code use} of {@code log} out of slot {@code slot}
     * (checked again on the server thread) and the planks they make in; room for planks that do not
     * fit is made after the logs are taken, as when the planks were handed out after the decrement.
     */
    private static CraftCommitPolicy.Outcome commitLogsToPlanks(ServerPlayerEntity bot,
                                                                int slot,
                                                                Item log,
                                                                int held,
                                                                int use,
                                                                Item plankItem) {
        int produced = use * PLANKS_PER_LOG;
        return commitCraft(bot, plankItem, produced, () -> consumeSlotOnServer(bot, slot, log, use));
    }

    private static List<BlockPos> findStandableOptions(ServerWorld world, BlockPos center, int radius) {
        List<BlockPos> options = new ArrayList<>();
        if (world == null || center == null) {
            return options;
        }
        for (BlockPos pos : BlockPos.iterate(center.add(-radius, -3, -radius), center.add(radius, 3, radius))) {
            BlockPos foot = pos.toImmutable();
            BlockPos head = foot.up();
            BlockPos below = foot.down();
            boolean solidBelow = !world.getBlockState(below).getCollisionShape(world, below).isEmpty();
            BlockState footState = world.getBlockState(foot);
            boolean footClear = footState.getCollisionShape(world, foot).isEmpty()
                    || WalkablePartialBlocks.isStandable(footState, world, foot);
            BlockState headState = world.getBlockState(head);
            boolean headClear = headState.getCollisionShape(world, head).isEmpty()
                    || WalkablePartialBlocks.isPathable(headState, world, head);
            if (solidBelow && footClear && headClear) {
                options.add(foot);
            }
        }
        options.sort(java.util.Comparator.comparingDouble(p -> p.getSquaredDistance(center)));
        return options;
    }

    private static Item mapLogToPlank(Item logItem) {
        Identifier id = Registries.ITEM.getId(logItem);
        String path = id.getPath();
        String base = path;
        for (String suffix : new String[]{"_log", "_wood", "_stem", "_hyphae"}) {
            if (path.endsWith(suffix)) {
                base = path.substring(0, path.length() - suffix.length());
                break;
            }
        }
        Identifier plankId = Identifier.of(id.getNamespace(), base + "_planks");
        Item mapped = Registries.ITEM.get(plankId);
        if (mapped == null || mapped == Items.AIR) {
            return Items.OAK_PLANKS;
        }
        return mapped;
    }

    private static boolean isMatchingPlank(Item logItem, Item targetPlank) {
        if (logItem == null || targetPlank == null) {
            return false;
        }
        return mapLogToPlank(logItem).equals(targetPlank);
    }

    private static void recordCraftHistory(ServerPlayerEntity commander, Identifier recipeId) {
        if (commander == null || recipeId == null) {
            return;
        }
        boolean newlyAdded = CraftingHistoryService.recordCraft(commander, recipeId);
        if (newlyAdded) {
            RecipeUnlockReactionService.onNewCraftedRecipe(commander, recipeId);
        }
    }

    private static void recordCraftHistory(ServerPlayerEntity commander, net.minecraft.item.Item output) {
        if (commander == null || output == null) {
            return;
        }
        recordCraftHistory(commander, Registries.ITEM.getId(output));
    }
}
