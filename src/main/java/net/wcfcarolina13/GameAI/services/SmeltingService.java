package net.wcfcarolina13.GameAI.services;

import net.minecraft.block.Blocks;
import net.minecraft.block.entity.ChestBlockEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.FuelRegistry;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.recipe.AbstractCookingRecipe;
import net.minecraft.recipe.RecipeEntry;
import net.minecraft.recipe.input.SingleStackRecipeInput;
import net.minecraft.registry.Registries;
import net.minecraft.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.wcfcarolina13.ChatUtils.ChatUtils;
import net.wcfcarolina13.GameAI.BotActions;
import net.wcfcarolina13.GameAI.services.BlockInteractionService;
import net.wcfcarolina13.GameAI.skills.SkillPreferences;
import net.wcfcarolina13.GameAI.services.CraftingHelper;
import net.wcfcarolina13.GameAI.services.ReturnBaseStuckService;
import net.wcfcarolina13.PlayerUtils.InventoryIterator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Minimal smelting helper: inserts raw items into the first furnace the bot is looking at.
 * Fuel and output handling are up to the commander for now.
 */
public final class SmeltingService {
    private static final Logger LOGGER = LoggerFactory.getLogger("smelting-service");
    private static final double STATION_REACH_SQ = 4.5D * 4.5D;
    private static final int CHEST_SEARCH_RADIUS = 10;
    private static final double COMMANDER_LOOK_RANGE = 24.0D;
    private static final long COOK_BATCH_TIMEOUT_MS = 3L * 60L * 1000L;
    private static final long COOK_TOTAL_TIMEOUT_MS = 10L * 60L * 1000L;
    private static final long COOK_POLL_INTERVAL_MS = 2000L;

    private SmeltingService() {}

    public static boolean startBatchCook(ServerPlayerEntity bot, ServerCommandSource source, String itemFilter, String fuelSpec) {
        return startBatchCookInternal(bot, source, itemFilter, fuelSpec, false);
    }

    public static boolean startBatchCookFoodOnly(ServerPlayerEntity bot, ServerCommandSource source, String fuelSpec) {
        return startBatchCookInternal(bot, source, "", fuelSpec, true);
    }

    /**
     * Synchronous multi-batch cooking: cycles through ALL distinct raw food types in inventory,
     * waits for each batch to finish, refuels as needed, and eats cooked food if hungry.
     *
     * <p>Must be called from a worker thread (not the server thread). Furnace mutations are
     * dispatched to the server thread via {@code server.execute()}.
     *
     * @return true if any food was cooked
     */
    public static boolean cookAllFoodSync(ServerPlayerEntity bot,
                                           ServerCommandSource source,
                                           ServerWorld world) {
        if (bot == null || source == null || world == null) {
            return false;
        }
        var server = source.getServer();
        if (server == null || TaskService.isServerStopping()) {
            return false;
        }

        // Resolve furnace (null commander = bot-only, no commander look-at).
        // cookAllFoodSync is food-only by definition, so prefer SMOKER.
        StationTarget station = resolveFurnaceTarget(bot, null, world, FurnacePreference.FOOD);
        if (station == null) {
            LOGGER.info("cookAllFoodSync: no furnace available for {}", bot.getName().getString());
            return false;
        }
        BlockPos furnacePos = station.pos().toImmutable();
        BlockPos approachPos = station.approach().toImmutable();
        var worldKey = world.getRegistryKey();
        UUID botId = bot.getUuid();
        boolean allowTeleport = SkillPreferences.teleportDuringSkills(bot);

        // Move to furnace synchronously (we are on a worker thread)
        boolean moved = walkToFurnaceApproach(bot, approachPos, allowTeleport, "cook-sync-nudge");
        if (!moved) {
            LOGGER.info("cookAllFoodSync: {} couldn't reach furnace at {}", bot.getName().getString(), furnacePos.toShortString());
            return false;
        }

        LOGGER.info("cookAllFoodSync: {} starting cook cycle at furnace {}", bot.getName().getString(), furnacePos.toShortString());
        long totalStartMs = System.currentTimeMillis();
        boolean anyCooked = false;
        // What the fuel slot held before this cycle first fuelled it: a stop gives back only the
        // fuel the bot itself put in (FurnaceTakeBackPolicy.fuelToTakeBack).
        java.util.concurrent.atomic.AtomicReference<ItemStack> fuelBaseline = new java.util.concurrent.atomic.AtomicReference<>();
        // What the bot's own refuels put in the fuel slot this cycle, counted at each refuel (same
        // item as the slot); a player adding the same fuel mid-cycle cannot be told apart.
        java.util.concurrent.atomic.AtomicInteger fuelAddedByBot = new java.util.concurrent.atomic.AtomicInteger();
        // The food type in the input slot and how many of it the bot itself loaded (owner's same-kind
        // food already in the slot is not counted).
        java.util.concurrent.atomic.AtomicReference<Item> inputItemLoaded = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicInteger inputAddedByBot = new java.util.concurrent.atomic.AtomicInteger();
        // Cooked food that left the output slot since the last load (eaten or evacuated), and what the
        // output slot still held right after that load: together they say how much of the bot's raw
        // food has already cooked, so a stop never hands back more raw food than it has left.
        java.util.concurrent.atomic.AtomicInteger outputRemovedSinceLoad = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger outputAtLoad = new java.util.concurrent.atomic.AtomicInteger();
        // Walk-backs after losing furnace reach mid-cycle (FurnaceReachRecoveryPolicy budget).
        int walkBacksUsed = 0;

        // Gather distinct raw food item types that are cookable
        var furnaceState = world.getBlockState(furnacePos);
        Map<Item, List<ItemStack>> allCookables = findCookables(bot, world, furnaceState, "", true);
        if (allCookables.isEmpty()) {
            LOGGER.info("cookAllFoodSync: {} has no cookable food", bot.getName().getString());
            return false;
        }

        List<Item> itemTypes = new ArrayList<>(allCookables.keySet());
        for (Item rawItem : itemTypes) {
            // A /bot stop raises the abort latch without always interrupting this thread: checked
            // here too, or the cycle loaded the next food type after the stop and left it behind.
            if (Thread.currentThread().isInterrupted() || TaskService.isServerStopping()
                    || TaskService.isAbortRequested(botId)) {
                break;
            }
            if (System.currentTimeMillis() - totalStartMs > COOK_TOTAL_TIMEOUT_MS) {
                LOGGER.info("cookAllFoodSync: {} total timeout reached", bot.getName().getString());
                break;
            }

            // Re-check this item type still exists in inventory (may have been eaten)
            Map<Item, List<ItemStack>> currentCookables = findCookables(bot, world, furnaceState, "", true);
            List<ItemStack> stacks = currentCookables.get(rawItem);
            if (stacks == null || stacks.isEmpty()) {
                continue;
            }

            LOGGER.info("cookAllFoodSync: {} cooking {} ({}x stacks)",
                    bot.getName().getString(), rawItem.getName().getString(), stacks.size());

            // All furnace mutations happen on the server thread
            CompletableFuture<Boolean> loadResult = new CompletableFuture<>();
            server.execute(() -> {
                try {
                    ServerWorld liveWorld = server.getWorld(worldKey);
                    ServerPlayerEntity liveBot = server.getPlayerManager().getPlayer(botId);
                    if (liveWorld == null || liveBot == null || liveBot.isRemoved()
                            || liveBot.getEntityWorld() != liveWorld) {
                        loadResult.complete(false);
                        return;
                    }
                    var be = liveWorld.getBlockEntity(furnacePos);
                    if (!(be instanceof AbstractFurnaceBlockEntity furnace)) {
                        loadResult.complete(false);
                        return;
                    }
                    if (!ensureStationInteractable(liveBot, furnacePos, STATION_REACH_SQ)) {
                        loadResult.complete(false);
                        return;
                    }

                    // What is in the furnace now is not the bot's: it takes its own share at the end
                    // of each batch. If the output (another item, or a full stack) or a different raw
                    // food in the input would stop this food cooking, skip this food here rather than
                    // sweep someone else's food into the bot's pack.
                    ItemStack output = furnace.getStack(2);
                    var cookType = recipeTypeFor(liveWorld.getBlockState(furnacePos));
                    var cookRecipe = cookType == null ? null
                            : findMatchingCookingRecipe(new ItemStack(rawItem), liveWorld, cookType);
                    ItemStack cookResult = cookRecipe == null ? ItemStack.EMPTY
                            : cookRecipe.value().craft(new SingleStackRecipeInput(new ItemStack(rawItem)), liveWorld.getRegistryManager());
                    ItemStack existingInput = furnace.getStack(0);
                    if (FurnaceTakeBackPolicy.outputBlocksLoad(output.isEmpty(),
                            !cookResult.isEmpty() && ItemStack.areItemsAndComponentsEqual(output, cookResult),
                            output.getCount(), output.getMaxCount())
                            || (!existingInput.isEmpty() && !existingInput.isOf(rawItem))) {
                        LOGGER.info("cookAllFoodSync: {} leaves {} uncooked here: the furnace holds someone else's {}",
                                liveBot.getName().getString(), rawItem.getName().getString(),
                                (output.isEmpty() ? existingInput : output).getName().getString());
                        loadResult.complete(false);
                        return;
                    }

                    // Load all stacks of this raw food type
                    // Re-read cookables on server thread for thread safety
                    var liveFurnaceState = liveWorld.getBlockState(furnacePos);
                    Map<Item, List<ItemStack>> liveCookables = findCookables(liveBot, liveWorld, liveFurnaceState, "", true);
                    List<ItemStack> liveStacks = liveCookables.get(rawItem);
                    int inserted = 0;
                    ItemStack inputBefore = furnace.getStack(FurnaceTakeBackPolicy.INPUT_SLOT);
                    int inputCountBefore = inputBefore.isOf(rawItem) ? inputBefore.getCount() : 0;
                    if (liveStacks != null) {
                        for (ItemStack stack : liveStacks) {
                            int loadedNow = insertIntoInput(furnace, stack.copy());
                            if (loadedNow > 0) {
                                consumeFromInventory(liveBot, stack.copyWithCount(loadedNow));
                                inserted++;
                            }
                        }
                    }
                    ItemStack inputAfter = furnace.getStack(FurnaceTakeBackPolicy.INPUT_SLOT);
                    inputItemLoaded.set(rawItem);
                    inputAddedByBot.set(FurnaceTakeBackPolicy.refuelAdded(inputAfter.isOf(rawItem),
                            inputCountBefore, inputAfter.getCount()));
                    outputRemovedSinceLoad.set(0);
                    outputAtLoad.set(furnace.getStack(FurnaceTakeBackPolicy.OUTPUT_SLOT).getCount());
                    if (inserted == 0) {
                        loadResult.complete(false);
                        return;
                    }

                    // Ensure fuel
                    fuelBaseline.compareAndSet(null, furnace.getStack(FurnaceTakeBackPolicy.FUEL_SLOT).copy());
                    refuelCounting(liveBot, source, furnace, liveWorld, fuelAddedByBot);
                    loadResult.complete(true);
                } catch (Throwable t) {
                    LOGGER.warn("cookAllFoodSync: load failed: {}", t.getMessage());
                    loadResult.complete(false);
                }
            });

            if (TaskService.isServerStopping()) break;
            boolean loaded;
            try {
                loaded = loadResult.get(3, TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                LOGGER.warn("cookAllFoodSync: load future timed out");
                continue;
            } catch (Exception e) {
                LOGGER.warn("cookAllFoodSync: load future failed: {}", e.getMessage());
                continue;
            }
            if (!loaded) {
                continue;
            }

            // Poll until this batch is done
            long batchStartMs = System.currentTimeMillis();
            while (!Thread.currentThread().isInterrupted() && !TaskService.isServerStopping()) {
                if (System.currentTimeMillis() - batchStartMs > COOK_BATCH_TIMEOUT_MS) {
                    LOGGER.info("cookAllFoodSync: {} batch timeout for {}", bot.getName().getString(), rawItem.getName().getString());
                    break;
                }
                if (System.currentTimeMillis() - totalStartMs > COOK_TOTAL_TIMEOUT_MS) {
                    break;
                }

                try {
                    Thread.sleep(COOK_POLL_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }

                // Check furnace state + refuel + eat on server thread
                CompletableFuture<Boolean> pollResult = new CompletableFuture<>();
                java.util.concurrent.atomic.AtomicBoolean pollSameWorld = new java.util.concurrent.atomic.AtomicBoolean(true);
                server.execute(() -> {
                    try {
                        ServerWorld liveWorld = server.getWorld(worldKey);
                        ServerPlayerEntity liveBot = server.getPlayerManager().getPlayer(botId);
                        if (liveWorld == null || liveBot == null || liveBot.isRemoved()) {
                            pollResult.complete(true); // done — bot gone
                            return;
                        }
                        var be = liveWorld.getBlockEntity(furnacePos);
                        if (!(be instanceof AbstractFurnaceBlockEntity furnace)) {
                            pollResult.complete(true); // done — furnace gone
                            return;
                        }

                        if (liveBot.getEntityWorld() != liveWorld
                                || !ensureStationInteractable(liveBot, furnacePos, STATION_REACH_SQ)) {
                            pollSameWorld.set(liveBot.getEntityWorld() == liveWorld);
                            pollResult.cancel(false);
                            return;
                        }

                        // Eat from output if hungry
                        ItemStack output = furnace.getStack(2);
                        int eatAllowance = FurnaceTakeBackPolicy.outputAllowance(inputAddedByBot.get(), outputRemovedSinceLoad.get());
                        if (!output.isEmpty() && eatAllowance > 0 && liveBot.getHungerManager().getFoodLevel() < 18) {
                            ItemStack taken = output.copyWithCount(Math.min(output.getCount(), eatAllowance));
                            int offered = taken.getCount();
                            liveBot.getInventory().insertStack(taken);
                            int consumed = offered - taken.getCount();
                            if (consumed > 0) {
                                outputRemovedSinceLoad.addAndGet(consumed);
                                output.decrement(consumed);
                                if (output.isEmpty()) {
                                    furnace.setStack(2, ItemStack.EMPTY);
                                }
                                furnace.markDirty();
                            }
                            HealingService.autoEat(liveBot);
                        }

                        // Refuel if needed and input still has items
                        ItemStack input = furnace.getStack(0);
                        if (!input.isEmpty() && needsFuel(furnace)) {
                            refuelCounting(liveBot, source, furnace, liveWorld, fuelAddedByBot);
                        }

                        // Check if batch is done (input slot empty)
                        boolean inputEmpty = furnace.getStack(0).isEmpty();
                        pollResult.complete(inputEmpty);
                    } catch (Throwable t) {
                        LOGGER.warn("cookAllFoodSync: poll failed: {}", t.getMessage());
                        pollResult.complete(true);
                    }
                });

                if (TaskService.isServerStopping()) break;
                boolean batchDone;
                try {
                    batchDone = pollResult.get(3, TimeUnit.SECONDS);
                } catch (java.util.concurrent.TimeoutException e) {
                    LOGGER.warn("cookAllFoodSync: poll future timed out");
                    break;
                } catch (java.util.concurrent.CancellationException e) {
                    if (tryWalkBack(bot, approachPos, allowTeleport, pollSameWorld.get(), walkBacksUsed, furnacePos)) {
                        walkBacksUsed++;
                        continue;
                    }
                    LOGGER.info("cookAllFoodSync: {} can no longer interact with furnace at {}",
                            bot.getName().getString(), furnacePos.toShortString());
                    break;
                } catch (Exception e) {
                    LOGGER.warn("cookAllFoodSync: poll future failed: {}", e.getMessage());
                    break;
                }
                if (batchDone) {
                    anyCooked = true;
                    break;
                }
            }

            // Evacuate final output for this batch. A bot pushed out of reach since the last poll
            // walks back (within the cycle's budget) and tries again rather than leaving it behind.
            while (true) {
                CompletableFuture<Void> evacuateFuture = new CompletableFuture<>();
                // null = evacuated or nothing to do; TRUE/FALSE = out of reach, in the furnace's world or not.
                java.util.concurrent.atomic.AtomicReference<Boolean> evacReachLost = new java.util.concurrent.atomic.AtomicReference<>(null);
                server.execute(() -> {
                    try {
                        ServerWorld liveWorld = server.getWorld(worldKey);
                        ServerPlayerEntity liveBot = server.getPlayerManager().getPlayer(botId);
                        if (liveWorld == null || liveBot == null || liveBot.isRemoved()) {
                            evacuateFuture.complete(null);
                            return;
                        }
                        if (liveBot.getEntityWorld() != liveWorld
                                || !ensureStationInteractable(liveBot, furnacePos, STATION_REACH_SQ)) {
                            evacReachLost.set(liveBot.getEntityWorld() == liveWorld);
                            evacuateFuture.complete(null);
                            return;
                        }
                        var be = liveWorld.getBlockEntity(furnacePos);
                        if (be instanceof AbstractFurnaceBlockEntity furnace) {
                            ItemStack output = furnace.getStack(2);
                            // Only as much cooked food as the bot loaded raw: the rest cooked from the
                            // owner's food in the slot and stays in the furnace for the owner.
                            int want = Math.min(output.getCount(),
                                    FurnaceTakeBackPolicy.outputAllowance(inputAddedByBot.get(), outputRemovedSinceLoad.get()));
                            if (want > 0) {
                                ItemStack remaining = evacuateOutput(liveBot, source, output.copyWithCount(want), STATION_REACH_SQ);
                                int evacuated = remaining == null ? 0 : want - remaining.getCount();
                                if (evacuated > 0) {
                                    outputRemovedSinceLoad.addAndGet(evacuated);
                                    int left = output.getCount() - evacuated;
                                    furnace.setStack(2, left <= 0 ? ItemStack.EMPTY : output.copyWithCount(left));
                                }
                            }
                            // Eat cooked food if hungry
                            HealingService.autoEat(liveBot);
                        }
                        evacuateFuture.complete(null);
                    } catch (Throwable t) {
                        LOGGER.warn("cookAllFoodSync: evacuate failed: {}", t.getMessage());
                        evacuateFuture.complete(null);
                    }
                });
                if (TaskService.isServerStopping()) {
                    break;
                }
                try {
                    evacuateFuture.get(3, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    break;
                }
                Boolean lostInSameWorld = evacReachLost.get();
                if (lostInSameWorld == null) {
                    break;
                }
                if (!tryWalkBack(bot, approachPos, allowTeleport, lostInSameWorld, walkBacksUsed, furnacePos)) {
                    LOGGER.info("cookAllFoodSync: {} can no longer interact with furnace at {}; output left in it",
                            bot.getName().getString(), furnacePos.toShortString());
                    break;
                }
                walkBacksUsed++;
            }
        }

        boolean stoppedEarly = Thread.currentThread().isInterrupted() || TaskService.isAbortRequested(botId);
        if (FurnaceTakeBackPolicy.shouldTakeBack(stoppedEarly, TaskService.isServerStopping(), fuelBaseline.get() != null)) {
            takeBackAfterStop(bot, source, server, worldKey, botId, furnacePos, fuelBaseline.get(), fuelAddedByBot,
                    inputItemLoaded.get(), inputAddedByBot, outputRemovedSinceLoad, outputAtLoad);
        }

        if (anyCooked) {
            LOGGER.info("cookAllFoodSync: {} finished cooking cycle ({}ms)",
                    bot.getName().getString(), System.currentTimeMillis() - totalStartMs);
        }
        return anyCooked;
    }

    /** Server thread: {@link #ensureFuel} for the cook cycle, adding to {@code added} what it put in the fuel slot. */
    private static void refuelCounting(ServerPlayerEntity bot, ServerCommandSource source, AbstractFurnaceBlockEntity furnace,
                                       ServerWorld world, java.util.concurrent.atomic.AtomicInteger added) {
        ItemStack before = furnace.getStack(FurnaceTakeBackPolicy.FUEL_SLOT).copy();
        ensureFuel(bot, source, furnace, world, "auto");
        ItemStack after = furnace.getStack(FurnaceTakeBackPolicy.FUEL_SLOT);
        boolean sameItem = before.isEmpty() || ItemStack.areItemsAndComponentsEqual(before, after);
        added.addAndGet(FurnaceTakeBackPolicy.refuelAdded(sameItem, before.getCount(), after.getCount()));
    }

    /**
     * A cook cycle stopped part way (a /bot stop interrupts its thread): take the food back out of
     * the furnace, the raw input and whatever has cooked, so the bot does not walk off and leave it
     * there, and the fuel it put in itself this cycle (fuel that was there before stays). In reach only; the
     * thread's interrupt is set aside for this one short server hop and put back afterwards.
     */
    private static void takeBackAfterStop(ServerPlayerEntity bot, ServerCommandSource source,
                                          net.minecraft.server.MinecraftServer server,
                                          net.minecraft.registry.RegistryKey<net.minecraft.world.World> worldKey,
                                          UUID botId, BlockPos furnacePos, ItemStack fuelBefore,
                                          java.util.concurrent.atomic.AtomicInteger fuelAddedCounter, Item inputItem,
                                          java.util.concurrent.atomic.AtomicInteger inputAddedCounter,
                                          java.util.concurrent.atomic.AtomicInteger outputRemovedCounter,
                                          java.util.concurrent.atomic.AtomicInteger outputAtLoadCounter) {
        boolean interrupted = Thread.interrupted();
        try {
            CompletableFuture<String> done = new CompletableFuture<>();
            server.execute(() -> {
                try {
                    ServerWorld liveWorld = server.getWorld(worldKey);
                    ServerPlayerEntity liveBot = server.getPlayerManager().getPlayer(botId);
                    if (liveWorld == null || liveBot == null || liveBot.isRemoved()
                            || liveBot.getEntityWorld() != liveWorld) {
                        done.complete("bot gone");
                        return;
                    }
                    if (!(liveWorld.getBlockEntity(furnacePos) instanceof AbstractFurnaceBlockEntity furnace)) {
                        done.complete("furnace gone");
                        return;
                    }
                    if (!ensureStationInteractable(liveBot, furnacePos, STATION_REACH_SQ)) {
                        done.complete("out of reach");
                        return;
                    }
                    // Read the counters here on the server thread, where every refuel, load and eat
                    // that touched them ran, not as a snapshot taken on the worker.
                    int fuelAdded = fuelAddedCounter.get();
                    int inputAdded = inputAddedCounter.get();
                    int cookedSinceLoad = outputRemovedCounter.get() + Math.max(0,
                            furnace.getStack(FurnaceTakeBackPolicy.OUTPUT_SLOT).getCount() - outputAtLoadCounter.get());
                    int taken = 0;
                    for (int slot : FurnaceTakeBackPolicy.SLOTS) {
                        ItemStack stack = furnace.getStack(slot);
                        if (stack.isEmpty()) {
                            continue;
                        }
                        // Input: only the bot's own loading of the food it was cooking comes back.
                        int want = slot == FurnaceTakeBackPolicy.OUTPUT_SLOT
                                ? Math.min(stack.getCount(), FurnaceTakeBackPolicy.outputAllowance(inputAdded, outputRemovedCounter.get()))
                                : FurnaceTakeBackPolicy.inputToTakeBack(inputItem != null && stack.isOf(inputItem),
                                        stack.getCount(), inputAdded, cookedSinceLoad);
                        if (want <= 0) {
                            continue;
                        }
                        ItemStack part = stack.copyWithCount(want);
                        ItemStack remaining = slot == FurnaceTakeBackPolicy.OUTPUT_SLOT
                                ? evacuateOutput(liveBot, source, part, STATION_REACH_SQ)
                                : evacuateInput(liveBot, source, part, STATION_REACH_SQ);
                        int notMoved = remaining == null ? want : remaining.getCount();
                        int moved = want - notMoved;
                        taken += moved;
                        int left = stack.getCount() - moved;
                        furnace.setStack(slot, left <= 0 ? ItemStack.EMPTY : stack.copyWithCount(left));
                    }
                    if (fuelBefore != null) {
                        ItemStack fuel = furnace.getStack(FurnaceTakeBackPolicy.FUEL_SLOT);
                        int give = FurnaceTakeBackPolicy.fuelToTakeBack(fuelBefore.isEmpty(),
                                fuelBefore.isEmpty() || ItemStack.areItemsAndComponentsEqual(fuelBefore, fuel),
                                fuelBefore.getCount(), fuel.getCount(), fuelAdded);
                        if (give > 0) {
                            ItemStack back = fuel.copyWithCount(give);
                            liveBot.getInventory().insertStack(back);
                            int moved = give - back.getCount();
                            if (moved > 0) {
                                fuel.decrement(moved);
                                furnace.setStack(FurnaceTakeBackPolicy.FUEL_SLOT, fuel.isEmpty() ? ItemStack.EMPTY : fuel);
                                taken += moved;
                            }
                        }
                    }
                    furnace.markDirty();
                    done.complete("took back " + taken + " item(s)");
                } catch (Throwable t) {
                    done.complete("failed: " + t.getMessage());
                }
            });
            String outcome = done.get(3, TimeUnit.SECONDS);
            LOGGER.info("cookAllFoodSync: {} stopped mid-cook at {}: {}", bot.getName().getString(),
                    furnacePos.toShortString(), outcome);
        } catch (Exception e) {
            LOGGER.warn("cookAllFoodSync: take-back after stop failed for {}: {}", bot.getName().getString(), e.toString());
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Walks the bot to the furnace's approach cell, nudging if the planned walk falls short. Blocks;
     * worker thread only (MovementService.execute waits on server ticks).
     */
    private static boolean walkToFurnaceApproach(ServerPlayerEntity bot, BlockPos approachPos,
                                                 boolean allowTeleport, String nudgeTag) {
        boolean moved = false;
        try {
            MovementService.MovementPlan plan = new MovementService.MovementPlan(
                    MovementService.Mode.DIRECT,
                    approachPos, approachPos, null, null, bot.getHorizontalFacing());
            MovementService.MovementResult moveRes = MovementService.execute(
                    bot.getCommandSource(), bot, plan, allowTeleport, true);
            moved = moveRes.success() || bot.getBlockPos().getSquaredDistance(approachPos) <= STATION_REACH_SQ;
            if (!moved) {
                MovementService.clearRecentWalkAttempt(bot.getUuid());
                moved = MovementService.nudgeTowardUntilClose(
                        bot, approachPos, STATION_REACH_SQ, 2600L, 0.15, nudgeTag);
            }
        } catch (Exception e) {
            LOGGER.warn("cookAllFoodSync: movement failed for {}: {}", bot.getName().getString(), e.getMessage());
        }
        return moved;
    }

    /**
     * After cookAllFoodSync lost furnace reach: asks {@link FurnaceReachRecoveryPolicy} and, if it
     * allows, walks back. Returns true when the caller should retry (the walk was made, whether or
     * not it got all the way: the next reach check decides). Worker thread only.
     */
    private static boolean tryWalkBack(ServerPlayerEntity bot, BlockPos approachPos, boolean allowTeleport,
                                       boolean sameWorld, int walkBacksUsed, BlockPos furnacePos) {
        boolean stop = Thread.currentThread().isInterrupted() || TaskService.isServerStopping()
                || TaskService.isAbortRequested(bot.getUuid());
        if (FurnaceReachRecoveryPolicy.onReachLost(sameWorld, walkBacksUsed, stop)
                != FurnaceReachRecoveryPolicy.Decision.WALK_BACK) {
            return false;
        }
        LOGGER.info("cookAllFoodSync: {} lost reach of furnace at {}, walking back ({}/{})",
                bot.getName().getString(), furnacePos.toShortString(),
                walkBacksUsed + 1, FurnaceReachRecoveryPolicy.MAX_WALK_BACKS);
        walkToFurnaceApproach(bot, approachPos, allowTeleport, "cook-sync-walkback");
        return true;
    }

    private static boolean startBatchCookInternal(ServerPlayerEntity bot,
                                                  ServerCommandSource source,
                                                  String itemFilter,
                                                  String fuelSpec,
                                                  boolean foodOnly) {
        if (bot == null || source == null) {
            return false;
        }
        // A chest offload walks to (or places) a chest, which the server thread (/bot cook, FishingSkill's
        // callOnServer) must not do: there the cook goes on with what fits.
        boolean onServerThread = source.getServer() != null && source.getServer().isOnThread();
        if (bot.getInventory().getEmptySlot() == -1 && CraftingStationPolicy.mayOffloadToChest(onServerThread)) {
            CraftingHelper.offloadCheapItemsToNearbyChest(bot, source, 0, 0, Map.of());
        }
        if (!(source.getWorld() instanceof ServerWorld world)) {
            return false;
        }
        List<String> availableCookables = listCookablesForAnyStation(bot, world, foodOnly);
        if (!hasMatchingCookables(bot, world, itemFilter, foodOnly)) {
            if (availableCookables.isEmpty()) {
                ChatUtils.sendSystemMessage(source, "I have nothing cookable.");
            } else if (itemFilter == null || itemFilter.isBlank()) {
                ChatUtils.sendSystemMessage(source, "I can cook: " + String.join(", ", availableCookables) + ". Specify one (e.g., /bot cook chicken).");
            } else {
                ChatUtils.sendSystemMessage(source, "No '" + itemFilter + "' to cook. I have: " + String.join(", ", availableCookables));
            }
            return false;
        }
        var commander = source.getPlayer();
        // foodOnly variants explicitly want SMOKER preference; mixed-mode (food + ore)
        // stays ANY since we'd otherwise reject the only available station.
        FurnacePreference pref = foodOnly ? FurnacePreference.FOOD : FurnacePreference.ANY;
        StationTarget station = resolveFurnaceTarget(bot, commander, world, pref);
        if (station == null) {
            ChatUtils.sendSystemMessage(source, "I need a furnace (or similar) placed nearby.");
            return false;
        }
        BlockPos pos = station.pos();
        BlockPos approachPos = station.approach();
        var state = world.getBlockState(pos);
        if (!(state.isOf(Blocks.FURNACE) || state.isOf(Blocks.BLAST_FURNACE) || state.isOf(Blocks.SMOKER))) {
            ChatUtils.sendSystemMessage(source, "Look at a furnace, blast furnace, or smoker.");
            return false;
        }
        LOGGER.info("Smelting target={} approach={} commander={} bot={}", pos.toShortString(), approachPos.toShortString(), commander != null ? commander.getName().getString() : "bot", bot.getName().getString());
        var be = world.getBlockEntity(pos);
        if (!(be instanceof net.minecraft.block.entity.AbstractFurnaceBlockEntity)) {
            ChatUtils.sendSystemMessage(source, "That furnace is unavailable.");
            return false;
        }
        BotFurnaceRegistryService.registerFurnace(bot, pos, world, "smelt");

        Map<Item, List<ItemStack>> cookables = findCookables(bot, world, state, itemFilter, foodOnly);
        if (cookables.isEmpty()) {
            List<String> available = listCookables(bot, world, state, foodOnly);
            if (available.isEmpty()) {
                ChatUtils.sendSystemMessage(source, "I have nothing cookable.");
            } else if (itemFilter == null || itemFilter.isBlank()) {
                ChatUtils.sendSystemMessage(source, "I can cook: " + String.join(", ", available) + ". Specify one (e.g., /bot cook chicken).");
            } else {
                ChatUtils.sendSystemMessage(source, "No '" + itemFilter + "' to cook. I have: " + String.join(", ", available));
            }
            return false;
        }

        // Run movement asynchronously so we don't block the server tick thread.
        var server = source.getServer();
        var worldKey = world.getRegistryKey();
        UUID botId = bot.getUuid();
        BlockPos furnacePos = pos.toImmutable();
        BlockPos approach = approachPos.toImmutable();
        boolean allowTeleport = SkillPreferences.teleportDuringSkills(bot);

        ChatUtils.sendSystemMessage(source, "Heading to the furnace...");

        java.util.concurrent.atomic.AtomicBoolean moveSucceeded = new java.util.concurrent.atomic.AtomicBoolean(false);
        CompletableFuture.runAsync(() -> {
            try {
                MovementService.MovementPlan plan = new MovementService.MovementPlan(
                        MovementService.Mode.DIRECT,
                        approach,
                        approach,
                        null,
                        null,
                        bot.getHorizontalFacing());
                MovementService.MovementResult moveRes = MovementService.execute(bot.getCommandSource(), bot, plan, allowTeleport, true);
                moveSucceeded.set(moveRes.success() || bot.getBlockPos().getSquaredDistance(approach) <= STATION_REACH_SQ);
                if (!moveSucceeded.get()) {
                    MovementService.clearRecentWalkAttempt(botId);
                    boolean close = MovementService.nudgeTowardUntilClose(bot, approach, STATION_REACH_SQ, 2600L, 0.15, "smelt-nudge");
                    moveSucceeded.set(close || bot.getBlockPos().getSquaredDistance(approach) <= STATION_REACH_SQ);
                }
            } catch (Exception e) {
                LOGGER.warn("Smelt movement failed: {}", e.getMessage());
            }

            server.execute(() -> {
                ServerWorld liveWorld = server.getWorld(worldKey);
                ServerPlayerEntity liveBot = server.getPlayerManager().getPlayer(botId);
                if (liveWorld == null || liveBot == null || liveBot.isRemoved()) {
                    return;
                }
                var be2 = liveWorld.getBlockEntity(furnacePos);
                if (!(be2 instanceof net.minecraft.block.entity.AbstractFurnaceBlockEntity furnace)) {
                    ChatUtils.sendSystemMessage(source, "That furnace is unavailable.");
                    return;
                }
                if (!moveSucceeded.get()) {
                    ReturnBaseStuckService.tickAndCheckStuck(liveBot, Vec3d.ofCenter(furnacePos));
                }
                if (!ensureStationInteractable(liveBot, furnacePos, STATION_REACH_SQ)) {
                    ChatUtils.sendSystemMessage(source, "Couldn't get close enough to use the furnace.");
                    return;
                }

                // Checked before the output is swept or any fuel goes in: a food cook with no item
                // named leaves a furnace alone while it holds someone else's work.
                ItemStack inputNow = furnace.getStack(0);
                ItemStack outputNow = furnace.getStack(2);
                boolean inputIsBotsFood = inputNow.isEmpty() || cookables.containsKey(inputNow.getItem());
                boolean outputIsFood = outputNow.isEmpty()
                        || outputNow.getComponents().get(net.minecraft.component.DataComponentTypes.FOOD) != null;
                if (AutoCookFurnaceInputPolicy.furnaceBusyWithOtherWork(foodOnly,
                        itemFilter == null || itemFilter.isBlank(), inputIsBotsFood, outputIsFood)) {
                    LOGGER.info("Cook: {} left the furnace at {} alone, it holds {} / {}",
                            liveBot.getName().getString(), furnacePos.toShortString(),
                            inputNow.getItem().getName().getString(), outputNow.getItem().getName().getString());
                    ChatUtils.sendSystemMessage(source, "That furnace is busy with something else.");
                    return;
                }

                // The player may have changed what is in the furnace since the last look.
                observePendingAt(liveWorld, furnacePos, furnace);
                ItemStack output = furnace.getStack(2);
                if (!output.isEmpty()) {
                    // The output may be the player's, food or ingots: take only what the pending-batch
                    // ledger says this bot is owed here and leave the rest (#163).
                    int owedHere = PendingCookLedger.owed(liveBot.getUuid(), dimensionId(liveWorld), furnacePos.asLong(),
                            itemId(output.getItem()));
                    int outputCount = output.getCount();
                    PendingCookLedger.Entry ownHere = PendingCookLedger.get(liveBot.getUuid(), dimensionId(liveWorld), furnacePos.asLong());
                    ItemStack inputHere = furnace.getStack(0);
                    int ownRawLeft = ownHere != null && !inputHere.isEmpty() && ownHere.rawItem().equals(itemId(inputHere.getItem()))
                            ? inputHere.getCount() : 0;
                    int want = FurnaceOutputOwnershipPolicy.ownCooked(outputCount, owedHere, ownRawLeft);
                    if (want > 0) {
                        ItemStack remaining = evacuateOutput(liveBot, source, output.copyWithCount(want), STATION_REACH_SQ);
                        int taken = remaining == null ? 0 : want - remaining.getCount();
                        debitPendingCook(liveBot, liveWorld, furnacePos, output.getItem(), taken);
                        if (taken <= 0) {
                            ChatUtils.sendSystemMessage(source, "Inventory full. Clear furnace output first.");
                            return;
                        }
                        int left = outputCount - taken;
                        furnace.setStack(2, left <= 0 ? ItemStack.EMPTY : output.copyWithCount(left));
                        // Saved now, not with the batch below: the refusal can return before any
                        // later markDirty, and an unlit furnace would save the old output (dup).
                        furnace.markDirty();
                        ChatUtils.sendSystemMessage(source, left <= 0 ? "Cleared furnace output." : "Cleared some furnace output.");
                    }
                    int foreignLeft = outputCount - want;
                    if (foreignLeft > 0) {
                        Item batchRaw = !inputWillBeReplaced(furnace.getStack(0), itemFilter, cookables)
                                ? furnace.getStack(0).getItem() : pickDesiredCookable(cookables);
                        ItemStack batchCooked = cookedResultFor(liveWorld, furnacePos, batchRaw);
                        boolean sameItem = batchCooked != null && ItemStack.areItemsAndComponentsEqual(batchCooked, output);
                        LOGGER.info("Cook: {} left {} {} in the furnace output at {}, not its own (owed {}), batch stacks onto it: {}",
                                liveBot.getName().getString(), foreignLeft, output.getItem().getName().getString(),
                                furnacePos.toShortString(), owedHere, sameItem);
                        if (FurnaceOutputOwnershipPolicy.foreignOutputBlocksBatch(foreignLeft, sameItem)) {
                            // Neutral wording: the ledger is in memory, so after a restart this
                            // can be the bot's own leftovers.
                            ChatUtils.sendSystemMessage(source, "The furnace output holds " + foreignLeft + " "
                                    + output.getItem().getName().getString()
                                    + " I wasn't told to take, so I'm leaving it. Take it out first, or point me at another furnace.");
                            return;
                        }
                    }
                }

                ItemStack input = furnace.getStack(0);
                if (!input.isEmpty()) {
                    boolean autoCook = itemFilter == null || itemFilter.isBlank();
                    boolean filterMatchesInput = autoCook || matchesFilter(input, itemFilter);
                    if (!filterMatchesInput) {
                        Item desired = pickDesiredCookable(cookables);
                        if (desired == null || !input.isOf(desired)) {
                            PendingCookLedger.Entry own = PendingCookLedger.get(liveBot.getUuid(), dimensionId(liveWorld), furnacePos.asLong());
                            ItemStack outputLeft = furnace.getStack(2);
                            int ownInput = own == null ? 0 : FurnaceOutputOwnershipPolicy.ownInput(
                                    own.rawItem().equals(itemId(input.getItem())), input.getCount(), own.owed(),
                                    own.cookedItem().equals(itemId(outputLeft.getItem())) ? outputLeft.getCount() : 0);
                            if (ownInput < input.getCount()) {
                                // Someone else's raw items are in the slot, so this batch can't go in:
                                // leave all of it cooking (#163).
                                LOGGER.info("Cook: {} left {} {} in the furnace input at {}, not its own (own {})",
                                        liveBot.getName().getString(), input.getCount() - ownInput,
                                        input.getItem().getName().getString(), furnacePos.toShortString(), ownInput);
                                ChatUtils.sendSystemMessage(source, "The furnace is still cooking " + (input.getCount() - ownInput) + " "
                                        + input.getItem().getName().getString()
                                        + " I wasn't told to take, so I'm leaving it. Wait until it's done, or point me at another furnace.");
                                return;
                            }
                            ItemStack remaining = evacuateInput(liveBot, source, input.copyWithCount(ownInput), STATION_REACH_SQ);
                            PendingCookLedger.debitRaw(liveBot.getUuid(), dimensionId(liveWorld), furnacePos.asLong(),
                                    remaining == null ? 0 : ownInput - remaining.getCount());
                            if (remaining != null && remaining.isEmpty()) {
                                furnace.setStack(0, ItemStack.EMPTY);
                                ChatUtils.sendSystemMessage(source, "Cleared existing furnace input.");
                            } else if (remaining != null && remaining.getCount() < input.getCount()) {
                                furnace.setStack(0, remaining);
                                ChatUtils.sendSystemMessage(source, "Cleared some furnace input.");
                            } else {
                                ChatUtils.sendSystemMessage(source, "Inventory full. Clear furnace input first.");
                                return;
                            }
                        }
                    } else {
                        int fuelTopped = topUpFuelMatching(liveBot, furnace);
                        if (fuelTopped > 0) {
                            ChatUtils.sendSystemMessage(source, "Topped up fuel with " + furnace.getStack(1).getName().getString() + ".");
                        } else if (ensureFuel(liveBot, source, furnace, liveWorld, fuelSpec)) {
                            ChatUtils.sendSystemMessage(source, "Furnace already loaded, topped up fuel.");
                        } else if (needsFuel(furnace) && hasFuel(liveBot, liveWorld)) {
                            ChatUtils.sendSystemMessage(source, "Furnace already loaded, but it needs fuel.");
                        }
                        int topped = topUpInputMatching(liveBot, furnace, liveWorld, state);
                        if (topped > 0) {
                            ChatUtils.sendSystemMessage(source, "Added " + topped + " more " + input.getName().getString() + ".");
                            recordPendingCook(liveBot, liveWorld, furnacePos, input.getItem(), topped);
                            if (foodOnly && autoCook) {
                                PendingCookLedger.markAutoCook(liveBot.getUuid(), dimensionId(liveWorld), furnacePos.asLong());
                            }
                        }
                        return;
                    }
                }

                int inserted = 0;
                // Items (not stacks) of each raw item moved in, for the pending-batch ledger.
                Map<Item, Integer> movedByItem = new LinkedHashMap<>();
                for (Map.Entry<Item, List<ItemStack>> entry : cookables.entrySet()) {
                    String name = entry.getKey().getName().getString();
                    for (ItemStack stack : entry.getValue()) {
                        int moved = insertIntoInput(furnace, stack.copy());
                        if (moved > 0) {
                            consumeFromInventory(liveBot, stack.copyWithCount(moved));
                            inserted++;
                            movedByItem.merge(entry.getKey(), moved, Integer::sum);
                            ChatUtils.sendSystemMessage(source, "Added raw stack: " + name);
                        }
                    }
                }
                boolean autoCookBatch = foodOnly && (itemFilter == null || itemFilter.isBlank());
                movedByItem.forEach((raw, count) -> {
                    recordPendingCook(liveBot, liveWorld, furnacePos, raw, count);
                    if (autoCookBatch) {
                        PendingCookLedger.markAutoCook(liveBot.getUuid(), dimensionId(liveWorld), furnacePos.asLong());
                    }
                });

                if (inserted == 0) {
                    ChatUtils.sendSystemMessage(source, "No space to add raws.");
                    return;
                }
                if (ensureFuel(liveBot, source, furnace, liveWorld, fuelSpec)) {
                    ChatUtils.sendSystemMessage(source, "Loaded fuel.");
                } else if (needsFuel(furnace) && hasFuel(liveBot, liveWorld)) {
                    FuelStack spare = findCheapestFuel(liveBot, liveWorld);
                    String filterWord = itemFilter == null || itemFilter.isBlank() ? "<item>" : itemFilter.trim();
                    ChatUtils.sendSystemMessage(source, "I didn't load fuel. I have " + (spare != null ? spare.name() : "fuel")
                            + ": run '/bot cook " + filterWord + " auto' to burn it.");
                }
                ChatUtils.sendSystemMessage(source, "Added " + inserted + " raw stack" + (inserted == 1 ? "" : "s") + " to the furnace.");
            });
        });
        return true;
    }

    public static List<net.minecraft.util.Identifier> listCookableIds(ServerPlayerEntity bot,
                                                                      ServerWorld world,
                                                                      net.minecraft.block.BlockState furnaceState) {
        return listCookableIds(bot, world, furnaceState, false);
    }

    public static List<net.minecraft.util.Identifier> listCookableFoodIds(ServerPlayerEntity bot,
                                                                          ServerWorld world,
                                                                          net.minecraft.block.BlockState furnaceState) {
        return listCookableIds(bot, world, furnaceState, true);
    }

    private static List<net.minecraft.util.Identifier> listCookableIds(ServerPlayerEntity bot,
                                                                       ServerWorld world,
                                                                       net.minecraft.block.BlockState furnaceState,
                                                                       boolean foodOnly) {
        List<net.minecraft.util.Identifier> ids = new ArrayList<>();
        if (bot == null || world == null || furnaceState == null) {
            return ids;
        }
        var recipeType = recipeTypeFor(furnaceState);
        if (recipeType == null) {
            return ids;
        }
        Set<net.minecraft.util.Identifier> unique = new LinkedHashSet<>();
        for (int i = 0; i < bot.getInventory().size(); i++) {
            ItemStack stack = bot.getInventory().getStack(i);
            if (stack.isEmpty()) continue;
            if (isFuelItem(stack, world)) {
                continue;
            }
            if (matchesCookablePolicy(stack, world, recipeType, foodOnly)) {
                unique.add(Registries.ITEM.getId(stack.getItem()));
            }
        }
        ids.addAll(unique);
        return ids;
    }

    public static List<Identifier> listFuelIds(ServerPlayerEntity bot, ServerWorld world) {
        List<Identifier> out = new ArrayList<>();
        if (bot == null || world == null) {
            return out;
        }
        Set<Identifier> unique = new LinkedHashSet<>();
        for (int i = 0; i < bot.getInventory().size(); i++) {
            ItemStack stack = bot.getInventory().getStack(i);
            if (stack.isEmpty()) continue;
            if (isFuelItem(stack, world)) {
                unique.add(Registries.ITEM.getId(stack.getItem()));
            }
        }
        out.addAll(unique);
        return out;
    }

    public static boolean hasCookableFoodInventoryItems(ServerPlayerEntity bot, ServerWorld world) {
        if (bot == null || world == null) {
            return false;
        }
        return !listCookableFoodIds(bot, world, Blocks.FURNACE.getDefaultState()).isEmpty();
    }

    /** Server thread: what {@code /bot cook [item]} would find to cook, at any station type. */
    public static boolean hasCookablesForCommand(ServerPlayerEntity bot, ServerWorld world, String itemFilter) {
        return bot != null && world != null && hasMatchingCookables(bot, world, itemFilter, false);
    }

    public static boolean hasFuelForAutoCook(ServerPlayerEntity bot, ServerWorld world) {
        return bot != null && world != null && hasFuel(bot, world);
    }

    /**
     * Server thread: a food-capable station the auto-cook would walk to without placing or
     * crafting one: a valid shared furnace or smoker within 64 blocks, or a placed one within
     * {@link #COMMANDER_LOOK_RANGE} (steps 2 and 3 of {@code resolveFurnaceTarget}).
     */
    public static boolean hasFoodStationNear(ServerPlayerEntity bot, ServerWorld world) {
        if (bot == null || world == null) {
            return false;
        }
        BlockPos botPos = bot.getBlockPos();
        for (BlockPos shared : BotFurnaceRegistryService.listValidSharedFurnacePositions(bot, world, botPos, 64.0D * 64.0D)) {
            if (stationMatchesPreference(world.getBlockState(shared), FurnacePreference.FOOD)) {
                return true;
            }
        }
        BlockPos nearest = findNearestFurnace(world, botPos, 24, 4, FurnacePreference.FOOD);
        return nearest != null && botPos.getSquaredDistance(nearest) <= COMMANDER_LOOK_RANGE * COMMANDER_LOOK_RANGE;
    }

    /**
     * Goes back for the food or ingots this bot left cooking ({@link PendingCookLedger}): walks to the furnace off
     * the server thread, then on the server thread takes at most what the bot is still owed of the
     * cooked item, never the rest of the output. {@code onDone} runs on the server thread with the
     * count taken, or -1 when the bot could not get there or the furnace is gone.
     */
    public static boolean startCollectPendingCook(ServerPlayerEntity bot, ServerCommandSource source,
                                                  BlockPos furnacePos, String rawItemId, String cookedItemId,
                                                  java.util.function.IntConsumer onDone) {
        if (bot == null || source == null || furnacePos == null || onDone == null) {
            return false;
        }
        if (!(bot.getEntityWorld() instanceof ServerWorld world)) {
            return false;
        }
        BlockPos approach = chooseApproach(world, furnacePos);
        var server = source.getServer();
        if (approach == null || server == null) {
            return false;
        }
        var worldKey = world.getRegistryKey();
        UUID botId = bot.getUuid();
        BlockPos targetPos = furnacePos.toImmutable();
        BlockPos standPos = approach.toImmutable();
        boolean allowTeleport = SkillPreferences.teleportDuringSkills(bot);

        CompletableFuture.runAsync(() -> {
            try {
                MovementService.MovementPlan plan = new MovementService.MovementPlan(
                        MovementService.Mode.DIRECT, standPos, standPos, null, null, bot.getHorizontalFacing());
                MovementService.MovementResult moveRes = MovementService.execute(bot.getCommandSource(), bot, plan, allowTeleport, true);
                if (!moveRes.success() && bot.getBlockPos().getSquaredDistance(standPos) > STATION_REACH_SQ) {
                    MovementService.clearRecentWalkAttempt(botId);
                    MovementService.nudgeTowardUntilClose(bot, standPos, STATION_REACH_SQ, 2600L, 0.15, "cook-collect-nudge");
                }
            } catch (Throwable t) {
                // Throwable: the take below must always run, or the trip flag stays set.
                LOGGER.debug("Pending cook collect movement failed: {}", t.toString());
            }
            server.execute(() -> {
                int taken = -1;
                try {
                    taken = takePendingCook(server, worldKey, botId, source, targetPos, rawItemId, cookedItemId);
                } catch (Throwable t) {
                    LOGGER.warn("Auto-cook: pending collect failed: {}", t.toString());
                } finally {
                    onDone.accept(taken);
                }
            });
        });
        return true;
    }

    /** Server thread. The take half of {@link #startCollectPendingCook}; returns the count taken or -1. */
    private static int takePendingCook(net.minecraft.server.MinecraftServer server,
                                       net.minecraft.registry.RegistryKey<net.minecraft.world.World> worldKey,
                                       UUID botId, ServerCommandSource source, BlockPos furnacePos,
                                       String rawItemId, String cookedItemId) {
        ServerWorld liveWorld = server.getWorld(worldKey);
        ServerPlayerEntity liveBot = server.getPlayerManager().getPlayer(botId);
        if (liveWorld == null || liveBot == null || liveBot.isRemoved() || liveBot.getEntityWorld() != liveWorld) {
            return -1;
        }
        String dimension = dimensionId(liveWorld);
        long posKey = furnacePos.asLong();
        if (!(liveWorld.getBlockEntity(furnacePos) instanceof AbstractFurnaceBlockEntity furnace)) {
            PendingCookLedger.remove(botId, dimension, posKey);
            return -1;
        }
        if (!ensureStationInteractable(liveBot, furnacePos, STATION_REACH_SQ)) {
            return -1;
        }
        ItemStack output = furnace.getStack(FurnaceTakeBackPolicy.OUTPUT_SLOT);
        boolean outputIsCooked = !output.isEmpty() && itemId(output.getItem()).equals(cookedItemId);
        // Look again on arrival: the owner may have taken the bot's food during the walk.
        observePendingAt(liveWorld, furnacePos, furnace);
        int owed = PendingCookLedger.owed(botId, dimension, posKey, cookedItemId);
        if (owed <= 0) {
            LOGGER.info("Auto-cook: pending batch for {} at {}: closed on arrival, none of the bot's {} is left",
                    liveBot.getName().getString(), furnacePos.toShortString(), cookedItemId);
            return 0;
        }
        if (!outputIsCooked) {
            return 0;
        }
        ItemStack inputNow = furnace.getStack(FurnaceTakeBackPolicy.INPUT_SLOT);
        int rawLeft = !inputNow.isEmpty() && itemId(inputNow.getItem()).equals(rawItemId) ? inputNow.getCount() : 0;
        int want = PendingCookCollectPolicy.take(owed, FurnaceOutputOwnershipPolicy.ownCooked(output.getCount(), owed, rawLeft));
        if (want <= 0) {
            return 0;
        }
        String itemName = output.getName().getString();
        ItemStack remaining = evacuateOutput(liveBot, source, output.copyWithCount(want), STATION_REACH_SQ);
        int taken = remaining == null ? 0 : want - remaining.getCount();
        if (taken > 0) {
            int left = output.getCount() - taken;
            furnace.setStack(FurnaceTakeBackPolicy.OUTPUT_SLOT, left <= 0 ? ItemStack.EMPTY : output.copyWithCount(left));
            furnace.markDirty();
        }
        int stillOwed = PendingCookLedger.debit(botId, dimension, posKey, cookedItemId, taken);
        ItemStack input = furnace.getStack(FurnaceTakeBackPolicy.INPUT_SLOT);
        boolean inputHoldsRaw = !input.isEmpty() && itemId(input.getItem()).equals(rawItemId);
        // A take cut short (pack and chests full) keeps the entry for a later try.
        boolean closed = stillOwed > 0 && PendingCookCollectPolicy.closeAfterTake(stillOwed, inputHoldsRaw, taken < want);
        if (closed) {
            PendingCookLedger.remove(botId, dimension, posKey);
        }
        LOGGER.info("Auto-cook: collected {} {} for {}, {} still owed{}", taken, itemName,
                liveBot.getName().getString(), stillOwed,
                closed ? " (entry closed: none of the raw food is left in the furnace)" : "");
        return taken;
    }

    /**
     * Server thread. H2 multi-raw sequential queueing: immediately after collecting a finished
     * hunger auto-cook batch at {@code furnacePos}, loads the next raw food kind from {@code bot}'s
     * inventory into the same furnace without disturbing any foreign input or cooked output (#163),
     * and records the new batch in {@link PendingCookLedger} with {@code autoCook=true} (#161).
     *
     * @return true if a next raw food batch was loaded into the furnace
     */
    public static boolean tryQueueNextAutoCookBatchAt(ServerPlayerEntity bot,
                                                      ServerCommandSource source,
                                                      ServerWorld world,
                                                      BlockPos furnacePos) {
        if (bot == null || source == null || world == null || furnacePos == null || bot.isRemoved()) {
            return false;
        }
        if (!(world.getBlockEntity(furnacePos) instanceof AbstractFurnaceBlockEntity furnace)) {
            return false;
        }
        if (!ensureStationInteractable(bot, furnacePos, STATION_REACH_SQ)) {
            return false;
        }
        net.minecraft.block.BlockState state = world.getBlockState(furnacePos);
        boolean furnaceInputEmpty = furnace.getStack(FurnaceTakeBackPolicy.INPUT_SLOT).isEmpty();
        if (!furnaceInputEmpty) {
            return false;
        }
        Map<Item, List<ItemStack>> cookables = findCookables(bot, world, state, "", true);
        if (cookables.isEmpty()) {
            return false;
        }
        boolean furnaceLit = state.contains(net.minecraft.block.AbstractFurnaceBlock.LIT)
                && state.get(net.minecraft.block.AbstractFurnaceBlock.LIT);
        boolean hasFuelAvailable = !needsFuel(furnace) || furnaceLit || hasFuel(bot, world);
        if (!hasFuelAvailable) {
            return false;
        }

        // Preserve #163: never sweep foreign output. Pick the first raw food kind whose cooked
        // result is compatible with slot 2 (empty, or stacking onto the exact same cooked item).
        ItemStack output = furnace.getStack(FurnaceTakeBackPolicy.OUTPUT_SLOT);
        int foreignOutputCount = output.isEmpty() ? 0 : output.getCount();
        Item chosenRaw = null;
        ItemStack chosenCooked = null;
        for (Item candidateRaw : cookables.keySet()) {
            ItemStack candidateCooked = cookedResultFor(world, furnacePos, candidateRaw);
            if (candidateCooked == null
                    || candidateCooked.getComponents().get(net.minecraft.component.DataComponentTypes.FOOD) == null) {
                continue;
            }
            boolean outputHasRoom = output.isEmpty() || output.getCount() < output.getMaxCount();
            boolean matchesOutput = output.isEmpty()
                    || (outputHasRoom && ItemStack.areItemsAndComponentsEqual(candidateCooked, output));
            if (PendingCookCollectPolicy.shouldQueueNextAutoCookBatch(
                    true, 1, true, true, true,
                    foreignOutputCount, matchesOutput, true, true)) {
                chosenRaw = candidateRaw;
                chosenCooked = candidateCooked;
                break;
            }
        }
        if (chosenRaw == null || chosenCooked == null) {
            if (foreignOutputCount > 0) {
                LOGGER.info("Auto-cook: {} skipped queueing next raw food at {}: output holds {} {} (not its own)",
                        bot.getName().getString(), furnacePos.toShortString(),
                        foreignOutputCount, output.getItem().getName().getString());
            }
            return false;
        }

        int movedTotal = 0;
        for (ItemStack stack : cookables.get(chosenRaw)) {
            int moved = insertIntoInput(furnace, stack.copy());
            if (moved > 0) {
                consumeFromInventory(bot, stack.copyWithCount(moved));
                movedTotal += moved;
            }
        }
        if (movedTotal <= 0) {
            return false;
        }
        if (needsFuel(furnace)) {
            ensureFuel(bot, source, furnace, world, "auto");
        }
        furnace.markDirty();
        int owed = PendingCookLedger.record(bot.getUuid(), dimensionId(world), furnacePos.asLong(),
                itemId(chosenRaw), itemId(chosenCooked.getItem()), movedTotal, world.getServer().getTicks(), true);
        LOGGER.info("Auto-cook: queued next raw food batch for {}: {} {} at {} ({} owed)",
                bot.getName().getString(), movedTotal, chosenCooked.getName().getString(),
                furnacePos.toShortString(), owed);
        return true;
    }

    /** Server thread. Tells the ledger what this furnace holds now ({@link PendingCookLedger#observeFurnace}). */
    static void observePendingAt(ServerWorld world, BlockPos pos, AbstractFurnaceBlockEntity furnace) {
        ItemStack output = furnace.getStack(FurnaceTakeBackPolicy.OUTPUT_SLOT);
        ItemStack input = furnace.getStack(FurnaceTakeBackPolicy.INPUT_SLOT);
        PendingCookLedger.observeFurnace(dimensionId(world), pos.asLong(),
                output.isEmpty() ? null : itemId(output.getItem()), output.getCount(),
                input.isEmpty() ? null : itemId(input.getItem()), input.getCount());
    }

    private static String itemId(Item item) {
        return Registries.ITEM.getId(item).toString();
    }

    private static String dimensionId(ServerWorld world) {
        return world.getRegistryKey().getValue().toString();
    }

    /**
     * Server thread. Notes {@code count} raw {@code raw} the bot just loaded into the furnace at
     * {@code pos}, food or ore, so the bot comes back for it and never takes more than that (#163).
     */
    private static void recordPendingCook(ServerPlayerEntity bot, ServerWorld world, BlockPos pos, Item raw, int count) {
        if (bot == null || world == null || pos == null || raw == null || count <= 0) {
            return;
        }
        ItemStack cooked = cookedResultFor(world, pos, raw);
        if (cooked == null) {
            return;
        }
        int owed = PendingCookLedger.record(bot.getUuid(), dimensionId(world), pos.asLong(), itemId(raw),
                itemId(cooked.getItem()), count, world.getServer().getTicks());
        LOGGER.info("Auto-cook: pending batch recorded for {}: {} {} at {} ({} owed)",
                bot.getName().getString(), count, cooked.getName().getString(), pos.toShortString(), owed);
    }

    /** What {@code raw} cooks into at the station at {@code pos}, or null when it doesn't cook there. */
    private static ItemStack cookedResultFor(ServerWorld world, BlockPos pos, Item raw) {
        if (world == null || pos == null || raw == null) {
            return null;
        }
        var cookType = recipeTypeFor(world.getBlockState(pos));
        var recipe = cookType == null ? null : findMatchingCookingRecipe(new ItemStack(raw), world, cookType);
        if (recipe == null) {
            return null;
        }
        ItemStack cooked = recipe.value().craft(new SingleStackRecipeInput(new ItemStack(raw)), world.getRegistryManager());
        return cooked.isEmpty() ? null : cooked;
    }

    /**
     * Whether the input slot's item will be cleared out before loading (same test as the load path
     * below the output sweep): empty, or not the filtered item and not the first cookable.
     */
    private static boolean inputWillBeReplaced(ItemStack input, String itemFilter, Map<Item, List<ItemStack>> cookables) {
        if (input.isEmpty()) {
            return true;
        }
        boolean autoCook = itemFilter == null || itemFilter.isBlank();
        if (autoCook || matchesFilter(input, itemFilter)) {
            return false;
        }
        Item desired = pickDesiredCookable(cookables);
        return desired == null || !input.isOf(desired);
    }

    /** Server thread. The bot took {@code taken} of {@code item} from this furnace's output by another path. */
    private static void debitPendingCook(ServerPlayerEntity bot, ServerWorld world, BlockPos pos, Item item, int taken) {
        if (bot == null || world == null || pos == null || item == null || taken <= 0) {
            return;
        }
        PendingCookLedger.debit(bot.getUuid(), dimensionId(world), pos.asLong(), itemId(item), taken);
    }

    private static boolean ensureStationInteractable(ServerPlayerEntity bot, BlockPos stationPos, double reachSq) {
        if (bot == null || stationPos == null) {
            return false;
        }
        if (BlockInteractionService.canInteract(bot, stationPos, reachSq)) {
            return true;
        }
        BlockPos blockingDoor = BlockInteractionService.findBlockingDoor(bot, stationPos, reachSq);
        if (blockingDoor != null) {
            MovementService.tryOpenDoorAt(bot, blockingDoor);
            return BlockInteractionService.canInteract(bot, stationPos, reachSq);
        }
        return false;
    }

    private record StationTarget(BlockPos pos, BlockPos approach) {}

    /**
     * Caller-side preference for furnace selection. SMOKER smelts only food (2× faster
     * than a regular furnace); BLAST_FURNACE smelts only ores/metals (also 2× faster);
     * regular FURNACE handles both. We use this to bias selection to the appropriate
     * specialized station when one exists, falling back to FURNACE otherwise.
     */
    private enum FurnacePreference {
        /** Cooking food: prefer SMOKER, fall back to FURNACE; reject BLAST_FURNACE (can't cook food). */
        FOOD,
        /** Smelting ores/metals: prefer BLAST_FURNACE, fall back to FURNACE; reject SMOKER (can't smelt ores). */
        ORE,
        /** No preference; accept any furnace-like station. */
        ANY
    }

    private static boolean stationMatchesPreference(net.minecraft.block.BlockState state, FurnacePreference pref) {
        if (state == null) return false;
        if (pref == FurnacePreference.FOOD) {
            return state.isOf(Blocks.FURNACE) || state.isOf(Blocks.SMOKER);
        }
        if (pref == FurnacePreference.ORE) {
            return state.isOf(Blocks.FURNACE) || state.isOf(Blocks.BLAST_FURNACE);
        }
        return state.isOf(Blocks.FURNACE) || state.isOf(Blocks.BLAST_FURNACE) || state.isOf(Blocks.SMOKER);
    }

    private static net.minecraft.block.Block preferredBlock(FurnacePreference pref) {
        if (pref == FurnacePreference.FOOD) return Blocks.SMOKER;
        if (pref == FurnacePreference.ORE) return Blocks.BLAST_FURNACE;
        return null;
    }

    private static StationTarget resolveFurnaceTarget(ServerPlayerEntity bot, ServerPlayerEntity commander, ServerWorld world) {
        return resolveFurnaceTarget(bot, commander, world, FurnacePreference.ANY);
    }

    private static StationTarget resolveFurnaceTarget(ServerPlayerEntity bot, ServerPlayerEntity commander, ServerWorld world, FurnacePreference pref) {
        if (bot == null || world == null) return null;
        BlockPos botPos = bot.getBlockPos();

        // 1) Commander look (extended range) — must match preference (e.g. don't
        // route a food cook to a blast furnace just because the user looked at it).
        if (commander != null) {
            var hit = commander.raycast(COMMANDER_LOOK_RANGE, 1.0F, false);
            if (hit instanceof net.minecraft.util.hit.BlockHitResult bhr) {
                BlockPos p = bhr.getBlockPos();
                if (isFurnaceLike(world, p) && stationMatchesPreference(world.getBlockState(p), pref)) {
                    BlockPos approach = chooseApproach(world, p);
                    if (approach != null) {
                        return new StationTarget(p, approach);
                    }
                }
            }
        }

        // 2) Search shared tactical furnaces first (same-owner memory).
        // Two-pass: prefer the specialized station type (smoker for food,
        // blast furnace for ore), then fall back to any pref-acceptable one.
        net.minecraft.block.Block preferred = preferredBlock(pref);
        if (preferred != null) {
            for (BlockPos shared : BotFurnaceRegistryService.listValidSharedFurnacePositions(bot, world, botPos, 64.0D * 64.0D)) {
                if (!world.getBlockState(shared).isOf(preferred)) continue;
                BlockPos approach = chooseApproach(world, shared);
                if (approach != null) {
                    return new StationTarget(shared, approach);
                }
            }
        }
        for (BlockPos shared : BotFurnaceRegistryService.listValidSharedFurnacePositions(bot, world, botPos, 64.0D * 64.0D)) {
            if (!stationMatchesPreference(world.getBlockState(shared), pref)) continue;
            BlockPos approach = chooseApproach(world, shared);
            if (approach != null) {
                return new StationTarget(shared, approach);
            }
        }

        // 3) Search nearby placed stations — two-pass for the same reason.
        BlockPos nearest = findNearestFurnace(world, botPos, 24, 4, pref);
        if (nearest != null) {
            double distSq = botPos.getSquaredDistance(nearest);
            if (distSq <= COMMANDER_LOOK_RANGE * COMMANDER_LOOK_RANGE) {
                BlockPos approach = chooseApproach(world, nearest);
                if (approach != null) {
                    return new StationTarget(nearest, approach);
                }
            } else if (findInventoryFurnace(bot) != null) {
                LOGGER.info("Existing furnace far ({}). Will place inventory furnace instead.", Math.sqrt(distSq));
            }
        }

        // 4) Place from inventory if available — biased to the preferred station type
        ItemStack invFurnace = findInventoryFurnace(bot, pref);
        if (invFurnace != null) {
            BlockPos placeAt = chooseTacticalPlacementTarget(bot, world);
            boolean placed = BotActions.placeBlockAt(bot, placeAt, java.util.List.of(invFurnace.getItem()));
            if (placed) {
                LOGGER.info("Placed furnace-like {} at {}", invFurnace.getItem().getName().getString(), placeAt.toShortString());
                StationTarget placedTarget = confirmPlacedFurnace(bot, world, placeAt, botPos);
                if (placedTarget != null) return placedTarget;
            } else {
                LOGGER.info("Failed to place furnace-like {} at {}", invFurnace.getItem().getName().getString(), placeAt.toShortString());
            }
        }

        // 5) Craft furnace if possible, then place
        if (craftFurnace(bot, commander, world)) {
            ItemStack crafted = findInventoryFurnace(bot);
            if (crafted != null) {
                BlockPos placeAt = chooseTacticalPlacementTarget(bot, world);
                boolean placed = BotActions.placeBlockAt(bot, placeAt, java.util.List.of(crafted.getItem()));
                if (placed) {
                    LOGGER.info("Crafted and placed furnace at {}", placeAt.toShortString());
                    StationTarget placedTarget = confirmPlacedFurnace(bot, world, placeAt, botPos);
                    if (placedTarget != null) return placedTarget;
                } else {
                    LOGGER.info("Failed to place crafted furnace at {}", placeAt.toShortString());
                }
            }
        }
        return null;
    }

    /**
     * After {@code BotActions.placeBlockAt} returns true the block is already in the world
     * (placement runs on the server thread and finishes before returning), so check the
     * placed position directly. Fall back to a short re-scan in case placement landed on a
     * neighbouring cell. Never sleeps: callers include the server thread.
     */
    private static StationTarget confirmPlacedFurnace(ServerPlayerEntity bot, ServerWorld world, BlockPos placeAt, BlockPos botPos) {
        BlockPos confirmed = (placeAt != null && isFurnaceLike(world, placeAt))
                ? placeAt
                : findNearestFurnace(world, botPos, 4, 2);
        if (confirmed == null || !isFurnaceLike(world, confirmed)) return null;
        BotFurnaceRegistryService.registerFurnace(bot, confirmed, world, "tactical");
        BlockPos approach = chooseApproach(world, confirmed);
        return approach != null ? new StationTarget(confirmed.toImmutable(), approach) : null;
    }

    private static boolean isFurnaceLike(ServerWorld world, BlockPos pos) {
        var state = world.getBlockState(pos);
        return state.isOf(Blocks.FURNACE) || state.isOf(Blocks.BLAST_FURNACE) || state.isOf(Blocks.SMOKER);
    }

    private static BlockPos findNearestFurnace(ServerWorld world, BlockPos origin, int radius, int ySpan) {
        return findNearestFurnace(world, origin, radius, ySpan, FurnacePreference.ANY);
    }

    /**
     * Two-pass search: first finds the nearest preferred-type station (e.g. SMOKER for FOOD),
     * then falls back to any preference-compatible station (e.g. plain FURNACE).
     */
    private static BlockPos findNearestFurnace(ServerWorld world, BlockPos origin, int radius, int ySpan, FurnacePreference pref) {
        net.minecraft.block.Block preferred = preferredBlock(pref);
        BlockPos nearestPreferred = null;
        BlockPos nearestFallback = null;
        double bestPreferred = Double.MAX_VALUE;
        double bestFallback = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.iterate(origin.add(-radius, -ySpan, -radius), origin.add(radius, ySpan, radius))) {
            if (!isFurnaceLike(world, pos)) continue;
            net.minecraft.block.BlockState state = world.getBlockState(pos);
            if (!stationMatchesPreference(state, pref)) continue;
            double dist = origin.getSquaredDistance(pos);
            if (preferred != null && state.isOf(preferred)) {
                if (dist < bestPreferred) {
                    bestPreferred = dist;
                    nearestPreferred = pos.toImmutable();
                }
            } else if (dist < bestFallback) {
                bestFallback = dist;
                nearestFallback = pos.toImmutable();
            }
        }
        return nearestPreferred != null ? nearestPreferred : nearestFallback;
    }

    /**
     * Package-visible furnace scan for the fuel-offload fallback: every furnace-like station in
     * the box, sorted nearest-first. Unlike {@link #findNearestFurnace} this returns all matches
     * so the caller can skip protected or occupied furnaces.
     */
    static List<BlockPos> findNearbyFurnaces(ServerWorld world, BlockPos origin, int radius, int ySpan) {
        if (world == null || origin == null) {
            return List.of();
        }
        List<BlockPos> found = new ArrayList<>();
        for (BlockPos pos : BlockPos.iterate(origin.add(-radius, -ySpan, -radius), origin.add(radius, ySpan, radius))) {
            if (!isFurnaceLike(world, pos)) continue;
            found.add(pos.toImmutable());
        }
        found.sort(Comparator.comparingDouble(origin::getSquaredDistance));
        return found;
    }

    /** Package-visible wrapper around {@link #chooseApproach} for the fuel-offload fallback. */
    static BlockPos approachFor(ServerWorld world, BlockPos station) {
        return chooseApproach(world, station);
    }

    private static BlockPos chooseApproach(ServerWorld world, BlockPos station) {
        if (world == null || station == null) return null;
        List<BlockPos> options = findStandableOptions(world, station, 2);
        if (options.isEmpty()) {
            return station.offset(net.minecraft.util.math.Direction.NORTH).up(); // fallback best effort
        }
        return options.get(0);
    }

    private static BlockPos chooseTacticalPlacementTarget(ServerPlayerEntity bot, ServerWorld world) {
        if (bot == null || world == null) {
            return BlockPos.ORIGIN;
        }
        BlockPos chestAnchor = findSharedChestAnchor(bot, world, 20.0D * 20.0D);
        if (chestAnchor != null) {
            BlockPos nearChest = findPlacementNearAnchor(bot, world, chestAnchor, 2, true);
            if (nearChest != null) {
                return nearChest;
            }
        }

        Optional<BlockPos> bed = BotHomeService.getLastSleep(bot);
        if (bed.isPresent() && bot.getBlockPos().getSquaredDistance(bed.get()) <= 24.0D * 24.0D) {
            BlockPos nearBed = findPlacementNearAnchor(bot, world, bed.get(), 4, false);
            if (nearBed != null) {
                return nearBed;
            }
        }

        Optional<BlockPos> base = BotHomeService.findNearestBase(bot);
        if (base.isPresent() && bot.getBlockPos().getSquaredDistance(base.get()) <= 28.0D * 28.0D) {
            BlockPos nearBase = findPlacementNearAnchor(bot, world, base.get(), 5, false);
            if (nearBase != null) {
                return nearBase;
            }
        }

        BlockPos local = findPlacementNearAnchor(bot, world, bot.getBlockPos(), 3, false);
        return local != null ? local : bot.getBlockPos().offset(bot.getHorizontalFacing());
    }

    private static BlockPos findSharedChestAnchor(ServerPlayerEntity bot, ServerWorld world, double maxDistanceSq) {
        if (bot == null || world == null) {
            return null;
        }
        BlockPos origin = bot.getBlockPos();
        BlockPos best = null;
        double bestSq = Double.POSITIVE_INFINITY;
        for (BotChestRegistryService.ChestRecord record : BotChestRegistryService.listChestsForOwner(bot, world)) {
            if (record == null || record.destroyed) {
                continue;
            }
            BlockPos pos = record.toBlockPos();
            if (!world.isChunkLoaded(pos)) {
                continue;
            }
            if (!(world.getBlockState(pos).isOf(Blocks.CHEST)
                    || world.getBlockState(pos).isOf(Blocks.TRAPPED_CHEST)
                    || world.getBlockState(pos).isOf(Blocks.BARREL))) {
                continue;
            }
            double distSq = origin.getSquaredDistance(pos);
            if (maxDistanceSq > 0.0D && distSq > maxDistanceSq) {
                continue;
            }
            if (distSq < bestSq) {
                bestSq = distSq;
                best = pos.toImmutable();
            }
        }
        return best;
    }

    private static BlockPos findPlacementNearAnchor(ServerPlayerEntity bot,
                                                    ServerWorld world,
                                                    BlockPos anchor,
                                                    int radius,
                                                    boolean preferAdjacent) {
        if (bot == null || world == null || anchor == null) {
            return null;
        }
        List<BlockPos> candidates = new ArrayList<>();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                candidates.add(anchor.add(dx, 0, dz).toImmutable());
            }
        }
        candidates.sort(Comparator.comparingDouble(pos -> {
            double anchorPenalty = anchor.getSquaredDistance(pos);
            double botPenalty = bot.getBlockPos().getSquaredDistance(pos) * 0.10D;
            return anchorPenalty + botPenalty;
        }));
        if (preferAdjacent) {
            candidates.sort(Comparator.comparingDouble(anchor::getSquaredDistance));
        }
        for (BlockPos pos : candidates) {
            if (!world.isChunkLoaded(pos) || !world.isChunkLoaded(pos.down())) {
                continue;
            }
            if (!BotTerritoryAuthorizationService.authorizeBlockMutation(bot, world, pos).allowed()) {
                continue;
            }
            if (!world.getFluidState(pos).isEmpty() || !world.getFluidState(pos.down()).isEmpty()) {
                continue;
            }
            if (world.getBlockState(pos.down()).getCollisionShape(world, pos.down()).isEmpty()) {
                continue;
            }
            if (!world.getBlockState(pos).isAir() && !world.getBlockState(pos).isReplaceable() && !world.getBlockState(pos).isOf(Blocks.SNOW)) {
                continue;
            }
            if (chooseApproach(world, pos) == null) {
                continue;
            }
            return pos.toImmutable();
        }
        return null;
    }

    private static ItemStack findInventoryFurnace(ServerPlayerEntity bot) {
        return findInventoryFurnace(bot, FurnacePreference.ANY);
    }

    /**
     * Two-pass inventory scan: prefer SMOKER for FOOD or BLAST_FURNACE for ORE,
     * fall back to plain FURNACE. Reject incompatible stations (smoker for ORE,
     * blast furnace for FOOD).
     */
    private static ItemStack findInventoryFurnace(ServerPlayerEntity bot, FurnacePreference pref) {
        if (bot == null) return null;
        net.minecraft.item.Item preferredItem = null;
        if (pref == FurnacePreference.FOOD) preferredItem = Items.SMOKER;
        else if (pref == FurnacePreference.ORE) preferredItem = Items.BLAST_FURNACE;

        ItemStack fallback = null;
        for (int i = 0; i < bot.getInventory().size(); i++) {
            ItemStack s = bot.getInventory().getStack(i);
            if (s.isEmpty()) continue;
            boolean isFurnace = s.isOf(Items.FURNACE);
            boolean isSmoker = s.isOf(Items.SMOKER);
            boolean isBlast = s.isOf(Items.BLAST_FURNACE);
            if (!isFurnace && !isSmoker && !isBlast) continue;
            // Reject incompatible specialized stations.
            if (pref == FurnacePreference.FOOD && isBlast) continue;
            if (pref == FurnacePreference.ORE && isSmoker) continue;
            if (preferredItem != null && s.isOf(preferredItem)) {
                return s;
            }
            if (fallback == null) {
                fallback = s;
            }
        }
        return fallback;
    }

    private static boolean craftFurnace(ServerPlayerEntity bot, ServerPlayerEntity commander, ServerWorld world) {
        if (bot == null) return false;
        int cobble = countCobble(bot);
        if (cobble < 8) {
            return false;
        }
        // Ensure crafting table nearby/placed
        CraftingHelper.ensureCraftingStation(bot, bot.getCommandSource());
        // Consume and add furnace
        if (!consumeCobble(bot, 8)) {
            return false;
        }
        bot.getInventory().insertStack(new ItemStack(Items.FURNACE, 1));
        LOGGER.info("Crafted furnace from inventory cobble");
        return true;
    }

    private static int countCobble(ServerPlayerEntity bot) {
        int total = 0;
        for (int i = 0; i < bot.getInventory().size(); i++) {
            ItemStack stack = bot.getInventory().getStack(i);
            if (stack.isOf(Items.COBBLESTONE) || stack.isOf(Items.COBBLED_DEEPSLATE) || stack.isOf(Items.BLACKSTONE)) {
                total += stack.getCount();
            }
        }
        return total;
    }

    private static boolean consumeCobble(ServerPlayerEntity bot, int count) {
        int remaining = count;
        for (int i = 0; i < bot.getInventory().size() && remaining > 0; i++) {
            ItemStack stack = bot.getInventory().getStack(i);
            if (stack.isOf(Items.COBBLESTONE) || stack.isOf(Items.COBBLED_DEEPSLATE) || stack.isOf(Items.BLACKSTONE)) {
                int take = Math.min(stack.getCount(), remaining);
                stack.decrement(take);
                remaining -= take;
                if (stack.isEmpty()) {
                    bot.getInventory().setStack(i, ItemStack.EMPTY);
                }
            }
        }
        return remaining == 0;
    }

    private static List<BlockPos> findStandableOptions(ServerWorld world, BlockPos center, int radius) {
        List<BlockPos> options = new ArrayList<>();
        if (world == null || center == null) {
            return options;
        }
        for (BlockPos pos : BlockPos.iterate(center.add(-radius, -1, -radius), center.add(radius, 1, radius))) {
            BlockPos foot = pos.toImmutable();
            BlockPos head = foot.up();
            BlockPos below = foot.down();
            boolean solidBelow = !world.getBlockState(below).getCollisionShape(world, below).isEmpty();
            var footState = world.getBlockState(foot);
            boolean footClear = footState.getCollisionShape(world, foot).isEmpty()
                    || WalkablePartialBlocks.isStandable(footState, world, foot);
            var headState = world.getBlockState(head);
            boolean headClear = headState.getCollisionShape(world, head).isEmpty()
                    || WalkablePartialBlocks.isPathable(headState, world, head);
            if (solidBelow && footClear && headClear) {
                options.add(foot);
            }
        }
        options.sort(java.util.Comparator.comparingDouble(p -> p.getSquaredDistance(center)));
        return options;
    }

    /** Puts {@code stack} into the input slot; returns how many items went in (only those leave the bot). */
    private static int insertIntoInput(net.minecraft.block.entity.AbstractFurnaceBlockEntity furnace, ItemStack stack) {
        if (stack.isEmpty()) return 0;
        ItemStack input = furnace.getStack(0);
        if (input.isEmpty()) {
            int all = stack.getCount();
            furnace.setStack(0, stack);
            furnace.markDirty();
            return all;
        }
        int transfer = FurnaceInputPolicy.transfer(ItemStack.areItemsAndComponentsEqual(input, stack),
                input.getCount(), input.getMaxCount(), stack.getCount());
        if (transfer > 0) {
            input.increment(transfer);
            stack.decrement(transfer);
            furnace.markDirty();
            return transfer;
        }
        return 0;
    }

    private static void consumeFromInventory(ServerPlayerEntity bot, ItemStack template) {
        int remaining = template.getCount();
        for (int i = 0; i < bot.getInventory().size() && remaining > 0; i++) {
            ItemStack stack = bot.getInventory().getStack(i);
            if (!ItemStack.areItemsAndComponentsEqual(stack, template)) {
                continue;
            }
            int take = Math.min(stack.getCount(), remaining);
            stack.decrement(take);
            remaining -= take;
            if (stack.isEmpty()) {
                bot.getInventory().setStack(i, ItemStack.EMPTY);
            }
        }
    }

    private static Map<Item, List<ItemStack>> findCookables(ServerPlayerEntity bot,
                                                            ServerWorld world,
                                                            net.minecraft.block.BlockState furnaceState,
                                                            String itemFilter,
                                                            boolean foodOnly) {
        Map<Item, List<ItemStack>> found = new LinkedHashMap<>();
        var recipeType = recipeTypeFor(furnaceState);
        if (recipeType == null) {
            return found;
        }
        // Direct slots only: cookAllFoodSync moves stacks by slot index on the server thread, and a
        // bundle extraction mid-batch would shift those indices. Bundled cookables are only reported.
        int bundledCookables = 0;
        for (InventoryIterator.SlotRef<ItemStack> ref : InventoryIterator.stream(bot).toList()) {
            ItemStack stack = ref.stack();
            if (stack.isEmpty()) continue;
            if (isFuelItem(stack, world)) {
                continue;
            }
            if (!ref.isDirect()) {
                if (matchesCookablePolicy(stack, world, recipeType, foodOnly)) {
                    bundledCookables += stack.getCount();
                }
                continue;
            }
            if (!matchesFilter(stack, itemFilter)) {
                continue;
            }
            if (matchesCookablePolicy(stack, world, recipeType, foodOnly)) {
                found.computeIfAbsent(stack.getItem(), k -> new ArrayList<>()).add(stack.copy());
            }
        }
        if (bundledCookables > 0) {
            LOGGER.debug("{} has {} cookable item(s) sitting inside bundles — not queued for the furnace.",
                    bot.getName().getString(), bundledCookables);
        }
        return found;
    }

    private static List<String> listCookables(ServerPlayerEntity bot,
                                              ServerWorld world,
                                              net.minecraft.block.BlockState furnaceState,
                                              boolean foodOnly) {
        List<String> names = new ArrayList<>();
        var recipeType = recipeTypeFor(furnaceState);
        if (recipeType == null) {
            return names;
        }
        for (int i = 0; i < bot.getInventory().size(); i++) {
            ItemStack stack = bot.getInventory().getStack(i);
            if (stack.isEmpty()) continue;
            if (isFuelItem(stack, world)) {
                continue;
            }
            if (matchesCookablePolicy(stack, world, recipeType, foodOnly)) {
                String n = stack.getName().getString();
                if (names.stream().noneMatch(x -> normalizeName(x).equals(normalizeName(n)))) {
                    names.add(n);
                }
            }
        }
        return names;
    }

    private static List<String> listCookablesForAnyStation(ServerPlayerEntity bot,
                                                           ServerWorld world,
                                                           boolean foodOnly) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        names.addAll(listCookables(bot, world, Blocks.FURNACE.getDefaultState(), foodOnly));
        names.addAll(listCookables(bot, world, Blocks.BLAST_FURNACE.getDefaultState(), foodOnly));
        names.addAll(listCookables(bot, world, Blocks.SMOKER.getDefaultState(), foodOnly));
        return new ArrayList<>(names);
    }

    private static String normalizeName(String raw) {
        if (raw == null) {
            return "";
        }
        String lower = raw.toLowerCase(Locale.ROOT).replace('_', ' ').trim();
        return lower.replaceAll("\\s+", " ");
    }

    static boolean isFuelItem(ItemStack stack, ServerWorld world) {
        if (stack == null || world == null || stack.isEmpty()) {
            return false;
        }
        return getFuelTime(world, stack) > 0;
    }

    private static boolean matchesFilter(ItemStack stack, String itemFilter) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        // Name or item id, and "fish" also takes raw cod and salmon (CookFilterPolicy).
        return CookFilterPolicy.matches(itemFilter, stack.getName().getString(),
                Registries.ITEM.getId(stack.getItem()).getPath());
    }

    private static boolean hasMatchingCookables(ServerPlayerEntity bot,
                                                ServerWorld world,
                                                String itemFilter,
                                                boolean foodOnly) {
        if (bot == null || world == null) {
            return false;
        }
        for (net.minecraft.block.BlockState furnaceState : List.of(
                Blocks.FURNACE.getDefaultState(),
                Blocks.BLAST_FURNACE.getDefaultState(),
                Blocks.SMOKER.getDefaultState()
        )) {
            if (!findCookables(bot, world, furnaceState, itemFilter, foodOnly).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private record FuelStack(ItemStack stack, String name) {}

    private static boolean hasFuel(ServerPlayerEntity bot, ServerWorld world) {
        return findCheapestFuel(bot, world) != null;
    }

    private static FuelStack findCheapestFuel(ServerPlayerEntity bot, ServerWorld world) {
        if (bot == null || world == null) {
            return null;
        }
        ItemStack best = ItemStack.EMPTY;
        int bestTime = Integer.MAX_VALUE;
        String name = "";
        for (int i = 0; i < bot.getInventory().size(); i++) {
            ItemStack stack = bot.getInventory().getStack(i);
            if (stack.isEmpty() || !isAutoFuel(stack)) continue;
            int fuelCost = getFuelCost(world, stack);
            if (fuelCost == Integer.MAX_VALUE) {
                continue;
            }
            if (fuelCost < bestTime) {
                bestTime = fuelCost;
                best = stack.copy();
                best.setCount(Math.min(best.getCount(), best.getMaxCount()));
                name = stack.getName().getString();
            }
        }
        if (best.isEmpty()) {
            return null;
        }
        return new FuelStack(best, name);
    }

    /** Plain fuel the bot may burn unasked ({@link AutoFuelPolicy}): never its tools, chests or wool. */
    private static boolean isAutoFuel(ItemStack stack) {
        return AutoFuelPolicy.isAutoFuel(
                Registries.ITEM.getId(stack.getItem()).toString(),
                stack.isIn(net.minecraft.registry.tag.ItemTags.LEAVES),
                stack.isIn(net.minecraft.registry.tag.ItemTags.SAPLINGS),
                stack.isIn(net.minecraft.registry.tag.ItemTags.LOGS_THAT_BURN),
                stack.isIn(net.minecraft.registry.tag.ItemTags.PLANKS));
    }

    private static int getFuelCost(ServerWorld world, ItemStack stack) {
        int fuelTime = getFuelTime(world, stack);
        if (fuelTime <= 0) {
            return Integer.MAX_VALUE;
        }
        int cost = fuelTime;
        if (stack.isOf(Items.LEAF_LITTER)) {
            return 0;
        }
        if (stack.isIn(net.minecraft.registry.tag.ItemTags.LEAVES)
                || stack.isIn(net.minecraft.registry.tag.ItemTags.SAPLINGS)) {
            cost = Math.max(1, cost - 200);
        }
        if (stack.isIn(net.minecraft.registry.tag.ItemTags.LOGS_THAT_BURN)) {
            cost += 50000;
        }
        if (stack.isIn(net.minecraft.registry.tag.ItemTags.PLANKS)
                || stack.isOf(Items.STICK)
                || stack.isOf(Items.CHARCOAL)
                || stack.isOf(Items.COAL_BLOCK)) {
            cost += 100000;
        }
        return cost;
    }

    private static int topUpFuelMatching(ServerPlayerEntity bot,
                                         net.minecraft.block.entity.AbstractFurnaceBlockEntity furnace) {
        if (bot == null || furnace == null) {
            return 0;
        }
        ItemStack fuel = furnace.getStack(1);
        if (fuel == null || fuel.isEmpty()) {
            return 0;
        }
        int space = fuel.getMaxCount() - fuel.getCount();
        if (space <= 0) {
            return 0;
        }
        int moved = 0;
        for (int i = 0; i < bot.getInventory().size() && space > 0; i++) {
            ItemStack stack = bot.getInventory().getStack(i);
            if (stack.isEmpty()) {
                continue;
            }
            if (!ItemStack.areItemsEqual(stack, fuel) || !ItemStack.areEqual(stack, fuel)) {
                continue;
            }
            int take = Math.min(stack.getCount(), space);
            stack.decrement(take);
            fuel.increment(take);
            space -= take;
            moved += take;
            if (stack.isEmpty()) {
                bot.getInventory().setStack(i, ItemStack.EMPTY);
            }
        }
        if (moved > 0) {
            furnace.markDirty();
        }
        return moved;
    }

    private static int getFuelTime(ServerWorld world, ItemStack stack) {
        if (world == null || stack == null || stack.isEmpty()) {
            return 0;
        }
        FuelRegistry registry = world.getFuelRegistry();
        return registry != null ? registry.getFuelTicks(stack) : 0;
    }

    private static FuelStack findFuelByItem(ServerPlayerEntity bot, Item fuelItem) {
        if (bot == null || fuelItem == null) {
            return null;
        }
        for (int i = 0; i < bot.getInventory().size(); i++) {
            ItemStack stack = bot.getInventory().getStack(i);
            if (stack.isEmpty() || !stack.isOf(fuelItem)) {
                continue;
            }
            ItemStack copy = stack.copy();
            copy.setCount(Math.min(copy.getCount(), copy.getMaxCount()));
            return new FuelStack(copy, fuelItem.getName().getString());
        }
        return null;
    }

    private static boolean ensureFuel(ServerPlayerEntity bot,
                                      ServerCommandSource source,
                                      net.minecraft.block.entity.AbstractFurnaceBlockEntity furnace,
                                      ServerWorld world,
                                      String fuelSpec) {
        if (bot == null || furnace == null || world == null) {
            return false;
        }
        if (furnace.getStack(1) != null && !furnace.getStack(1).isEmpty()) {
            return false;
        }
        String spec = CookFuelFallbackPolicy.effectiveFuelSpec(fuelSpec);
        if (spec.equals("false") || spec.equals("off") || spec.equals("none")) {
            return false;
        }
        FuelStack fuel;
        if (spec.equals("true") || spec.equals("on") || spec.equals("auto") || spec.equals("use")) {
            fuel = findCheapestFuel(bot, world);
        } else {
            Item item = resolveItem(spec);
            fuel = item != null ? findFuelByItem(bot, item) : null;
            if (fuel == null && source != null) {
                ChatUtils.sendSystemMessage(source, "I don't have that fuel item.");
            }
        }
        if (fuel == null) {
            return false;
        }
        Inventory inv = furnace;
        inv.setStack(1, fuel.stack());
        consumeFromInventory(bot, fuel.stack());
        furnace.markDirty();
        return true;
    }

    private static boolean needsFuel(net.minecraft.block.entity.AbstractFurnaceBlockEntity furnace) {
        return furnace != null && furnace.getStack(1).isEmpty();
    }

    /** True when {@code raw} is an item id, with or without {@code minecraft:}, as the fuel argument reads it. */
    public static boolean namesItem(String raw) {
        return resolveItem(raw == null ? null : raw.trim().toLowerCase(Locale.ROOT)) != null;
    }

    private static Item resolveItem(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Identifier id = raw.contains(":") ? Identifier.tryParse(raw) : Identifier.tryParse("minecraft:" + raw);
        if (id == null) {
            return null;
        }
        Item item = Registries.ITEM.get(id);
        return item != null && item != Items.AIR ? item : null;
    }

    private static Item pickDesiredCookable(Map<Item, List<ItemStack>> cookables) {
        if (cookables == null || cookables.isEmpty()) {
            return null;
        }
        return cookables.keySet().iterator().next();
    }

    private static int topUpInputMatching(ServerPlayerEntity bot,
                                          net.minecraft.block.entity.AbstractFurnaceBlockEntity furnace,
                                          ServerWorld world,
                                          net.minecraft.block.BlockState furnaceState) {
        if (bot == null || furnace == null || world == null || furnaceState == null) {
            return 0;
        }
        ItemStack input = furnace.getStack(0);
        if (input.isEmpty()) {
            return 0;
        }
        int space = input.getMaxCount() - input.getCount();
        if (space <= 0) {
            return 0;
        }
        int moved = 0;
        for (int i = 0; i < bot.getInventory().size() && space > 0; i++) {
            ItemStack stack = bot.getInventory().getStack(i);
            if (stack.isEmpty()) {
                continue;
            }
            if (!ItemStack.areItemsEqual(stack, input)) {
                continue;
            }
            if (isFuelItem(stack, world)) {
                continue;
            }
            int take = Math.min(stack.getCount(), space);
            stack.decrement(take);
            input.increment(take);
            space -= take;
            moved += take;
            if (stack.isEmpty()) {
                bot.getInventory().setStack(i, ItemStack.EMPTY);
            }
        }
        if (moved > 0) {
            furnace.markDirty();
        }
        return moved;
    }

    private static ItemStack evacuateOutput(ServerPlayerEntity bot,
                                            ServerCommandSource source,
                                            ItemStack output,
                                            double reachSq) {
        if (bot == null || output == null || output.isEmpty()) {
            return ItemStack.EMPTY;
        }
        ItemStack remaining = output.copy();
        bot.getInventory().insertStack(remaining);
        if (remaining.isEmpty()) {
            return ItemStack.EMPTY;
        }
        return depositToChest(bot, source, remaining, reachSq, true);
    }

    private static ItemStack evacuateInput(ServerPlayerEntity bot,
                                           ServerCommandSource source,
                                           ItemStack input,
                                           double reachSq) {
        if (bot == null || input == null || input.isEmpty()) {
            return ItemStack.EMPTY;
        }
        ItemStack remaining = input.copy();
        bot.getInventory().insertStack(remaining);
        if (remaining.isEmpty()) {
            return ItemStack.EMPTY;
        }
        return depositToChest(bot, source, remaining, reachSq, false);
    }

    private static ItemStack depositToChest(ServerPlayerEntity bot,
                                            ServerCommandSource source,
                                            ItemStack stack,
                                            double reachSq,
                                            boolean output) {
        if (bot == null || stack == null || stack.isEmpty()) {
            return stack;
        }
        if (!(bot.getEntityWorld() instanceof ServerWorld world)) {
            return stack;
        }
        List<BlockPos> chests = findNearbyChests(world, bot.getBlockPos(), CHEST_SEARCH_RADIUS);
        ItemStack remaining = depositIntoChests(bot, stack.copy(), chests, reachSq, true);
        if (remaining.isEmpty()) {
            String verb = output ? "furnace output" : "furnace input";
            ChatUtils.sendSystemMessage(source, "Stored " + verb + " in nearby chest.");
            return ItemStack.EMPTY;
        }
        remaining = depositIntoChests(bot, remaining, chests, reachSq, false);
        if (remaining.isEmpty()) {
            String verb = output ? "furnace output" : "furnace input";
            ChatUtils.sendSystemMessage(source, "Stored " + verb + " in nearby chest.");
            return ItemStack.EMPTY;
        }
        net.minecraft.block.entity.ChestBlockEntity placed = placeChestNearBot(world, bot, reachSq);
        if (placed == null) {
            return remaining;
        }
        ItemStack afterPlaced = insertIntoInventory(placed, remaining.copy());
        if (afterPlaced.isEmpty()) {
            placed.markDirty();
            String verb = output ? "furnace output" : "furnace input";
            ChatUtils.sendSystemMessage(source, "Stored " + verb + " in nearby chest.");
        }
        return afterPlaced;
    }

    private static ItemStack depositIntoChests(ServerPlayerEntity bot,
                                               ItemStack stack,
                                               List<BlockPos> chests,
                                               double reachSq,
                                               boolean requireSameItem) {
        if (bot == null || stack == null || stack.isEmpty() || chests == null || chests.isEmpty()) {
            return stack;
        }
        for (BlockPos pos : chests) {
            if (stack.isEmpty()) {
                return ItemStack.EMPTY;
            }
            if (!(bot.getEntityWorld() instanceof ServerWorld world) || !world.isChunkLoaded(pos)) {
                continue;
            }
            var be = world.getBlockEntity(pos);
            if (!(be instanceof net.minecraft.block.entity.ChestBlockEntity chest)) {
                continue;
            }
            if (requireSameItem) {
                if (!chestContainsItem(chest, stack.getItem()) || !chestHasSpace(chest, stack.getItem())) {
                    continue;
                }
            } else if (!chestHasAnySpace(chest)) {
                continue;
            }
            if (!ensureInteractable(bot, pos, reachSq)) {
                continue;
            }
            int before = stack.getCount();
            ItemStack remaining = insertIntoInventory(chest, stack.copy());
            if (remaining.getCount() != before) {
                chest.markDirty();
            }
            stack = remaining;
        }
        return stack;
    }

    private static net.minecraft.block.entity.ChestBlockEntity placeChestNearBot(ServerWorld world,
                                                                                 ServerPlayerEntity bot,
                                                                                 double reachSq) {
        if (world == null || bot == null) {
            return null;
        }
        if (findInventoryChest(bot) == null) {
            return null;
        }
        BlockPos origin = bot.getBlockPos();
        for (BlockPos pos : findChestPlacementOptions(world, origin)) {
            if (!BlockInteractionService.canInteract(bot, pos, reachSq)) {
                continue;
            }
            if (BotActions.placeBlockAt(bot, pos, java.util.List.of(Items.CHEST))
                    && world.getBlockState(pos).isOf(Blocks.CHEST)) {
                var be = world.getBlockEntity(pos);
                if (be instanceof ChestBlockEntity chest) {
                    ChatUtils.sendSystemMessage(bot.getCommandSource(), "Placed a chest to store items.");
                    return chest;
                }
            }
        }
        return null;
    }

    private static boolean ensureInteractable(ServerPlayerEntity bot, BlockPos target, double reachSq) {
        if (bot == null || target == null) {
            return false;
        }
        if (BlockInteractionService.canInteract(bot, target, reachSq)) {
            return true;
        }
        if (!(bot.getEntityWorld() instanceof ServerWorld world)) {
            return false;
        }
        List<BlockPos> standOptions = findStandableOptions(world, target, 2);
        if (standOptions.isEmpty()) {
            standOptions = List.of(target);
        }
        boolean allowTeleport = SkillPreferences.teleportDuringSkills(bot);
        for (BlockPos stand : standOptions) {
            MovementService.MovementPlan plan = new MovementService.MovementPlan(
                    MovementService.Mode.DIRECT,
                    stand,
                    stand,
                    null,
                    null,
                    bot.getHorizontalFacing());
            MovementService.MovementResult res = MovementService.execute(bot.getCommandSource(), bot, plan, allowTeleport, true);
            if (res.success() || bot.getBlockPos().getSquaredDistance(target) <= reachSq) {
                if (BlockInteractionService.canInteract(bot, target, reachSq)) {
                    return true;
                }
            }
        }
        return BlockInteractionService.canInteract(bot, target, reachSq);
    }

    private static List<BlockPos> findNearbyChests(ServerWorld world, BlockPos origin, int radius) {
        List<BlockPos> chests = new ArrayList<>();
        if (world == null || origin == null) {
            return chests;
        }
        for (BlockPos pos : BlockPos.iterate(origin.add(-radius, -2, -radius), origin.add(radius, 2, radius))) {
            if (!world.isChunkLoaded(pos)) {
                continue;
            }
            var state = world.getBlockState(pos);
            if (state.isOf(Blocks.CHEST) || state.isOf(Blocks.TRAPPED_CHEST)) {
                chests.add(pos.toImmutable());
            }
        }
        chests.sort(java.util.Comparator.comparingDouble(p -> p.getSquaredDistance(origin)));
        return chests;
    }

    private static ItemStack findInventoryChest(ServerPlayerEntity bot) {
        if (bot == null) {
            return null;
        }
        for (int i = 0; i < bot.getInventory().size(); i++) {
            ItemStack stack = bot.getInventory().getStack(i);
            if (stack.isOf(Items.CHEST)) {
                return stack;
            }
        }
        return null;
    }

    private static List<BlockPos> findChestPlacementOptions(ServerWorld world, BlockPos origin) {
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
            if (!state.isAir() && !state.isReplaceable() && !state.isOf(Blocks.SNOW)) {
                continue;
            }
            valid.add(pos.toImmutable());
        }
        valid.sort(java.util.Comparator.comparingDouble(p -> p.getSquaredDistance(origin)));
        return valid;
    }

    private static boolean chestContainsItem(Inventory chest, Item item) {
        for (int i = 0; i < chest.size(); i++) {
            ItemStack stack = chest.getStack(i);
            if (!stack.isEmpty() && stack.isOf(item)) {
                return true;
            }
        }
        return false;
    }

    private static boolean chestHasSpace(Inventory chest, Item item) {
        for (int i = 0; i < chest.size(); i++) {
            ItemStack stack = chest.getStack(i);
            if (stack.isEmpty()) {
                return true;
            }
            if (stack.isOf(item) && stack.getCount() < stack.getMaxCount()) {
                return true;
            }
        }
        return false;
    }

    private static boolean chestHasAnySpace(Inventory chest) {
        for (int i = 0; i < chest.size(); i++) {
            ItemStack stack = chest.getStack(i);
            if (stack.isEmpty()) {
                return true;
            }
            if (stack.getCount() < stack.getMaxCount()) {
                return true;
            }
        }
        return false;
    }

    private static ItemStack insertIntoInventory(Inventory inv, ItemStack stack) {
        ItemStack remaining = stack.copy();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack slot = inv.getStack(i);
            if (slot.isEmpty()) {
                inv.setStack(i, remaining);
                return ItemStack.EMPTY;
            }
            if (ItemStack.areItemsEqual(slot, remaining) && ItemStack.areEqual(slot, remaining) && slot.getCount() < slot.getMaxCount()) {
                int canAdd = Math.min(slot.getMaxCount() - slot.getCount(), remaining.getCount());
                slot.increment(canAdd);
                remaining.decrement(canAdd);
                if (remaining.isEmpty()) {
                    return ItemStack.EMPTY;
                }
            }
        }
        return remaining;
    }

    private static boolean matchesCookablePolicy(ItemStack stack,
                                                 ServerWorld world,
                                                 net.minecraft.recipe.RecipeType<? extends AbstractCookingRecipe> recipeType,
                                                 boolean foodOnly) {
        RecipeEntry<? extends AbstractCookingRecipe> recipe = findMatchingCookingRecipe(stack, world, recipeType);
        if (recipe == null) {
            return false;
        }
        if (!foodOnly) {
            return true;
        }
        ItemStack output = recipe.value().craft(new SingleStackRecipeInput(stack), world.getRegistryManager());
        return output.getComponents().get(net.minecraft.component.DataComponentTypes.FOOD) != null;
    }

    @SuppressWarnings("unchecked")
    private static RecipeEntry<? extends AbstractCookingRecipe> findMatchingCookingRecipe(ItemStack stack,
                                                                                          ServerWorld world,
                                                                                          net.minecraft.recipe.RecipeType<? extends AbstractCookingRecipe> recipeType) {
        var input = new SingleStackRecipeInput(stack);
        for (RecipeEntry<?> entry : world.getRecipeManager().values()) {
            if (!entry.value().getType().equals(recipeType)) {
                continue;
            }
            if (entry.value() instanceof AbstractCookingRecipe cooking && cooking.matches(input, world)) {
                return (RecipeEntry<? extends AbstractCookingRecipe>) entry;
            }
        }
        return null;
    }

    private static net.minecraft.recipe.RecipeType<? extends AbstractCookingRecipe> recipeTypeFor(net.minecraft.block.BlockState state) {
        if (state.isOf(Blocks.BLAST_FURNACE)) {
            return net.minecraft.recipe.RecipeType.BLASTING;
        }
        if (state.isOf(Blocks.SMOKER)) {
            return net.minecraft.recipe.RecipeType.SMOKING;
        }
        if (state.isOf(Blocks.FURNACE)) {
            return net.minecraft.recipe.RecipeType.SMELTING;
        }
        return null;
    }
}
