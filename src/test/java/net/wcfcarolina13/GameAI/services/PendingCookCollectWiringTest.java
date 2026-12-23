package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static net.wcfcarolina13.SourceText.at;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The pending-batch collect runs before the hunger gate, and the ledger is cleared with the session. */
class PendingCookCollectWiringTest {

    private static String read(String rel) throws IOException {
        return Files.readString(Path.of("src/main/java/net/wcfcarolina13/" + rel));
    }

    @Test
    void pendingCollectRunsBeforeTheHungerGate() throws IOException {
        String src = read("GameAI/services/BotAutoCookingService.java");
        int tick = at(src, "public static void onServerTick(");
        int pending = src.indexOf("tryCollectPendingBatch(server, bot, world, source, nowTick, hunger)", tick);
        int gate = src.indexOf("if (hunger > COOK_HUNGER_THRESHOLD) {", tick);
        assertTrue(pending > tick && gate > pending, "pending collect sits before the hunger rules");
        int reset = src.indexOf("public static void resetSession()");
        int clear = src.indexOf("PendingCookLedger.clear();", reset);
        assertTrue(reset > 0 && clear > reset && clear < src.indexOf("private BotAutoCookingService()"),
                "resetSession clears the ledger");
    }

    @Test
    void everyLoadRecordsAndEveryOtherTakeDebits() throws IOException {
        String src = read("GameAI/services/SmeltingService.java");
        int batch = src.indexOf("private static boolean startBatchCookInternal(");
        int end = src.indexOf("public static List<net.minecraft.util.Identifier> listCookableIds(", batch);
        String body = src.substring(batch, end);
        assertTrue(body.contains("recordPendingCook(liveBot, liveWorld, furnacePos, input.getItem(), topped);"), "top-up records");
        assertTrue(body.contains("recordPendingCook(liveBot, liveWorld, furnacePos, raw, count)"), "fresh load records");
        assertTrue(body.contains("debitPendingCook(liveBot, liveWorld, furnacePos, output.getItem(),"), "pre-load sweep debits");
    }

    /** #161: the hungry collect took any food output nearby, the player's too; it now goes through the ledger. */
    @Test
    void hungryCollectTakesOnlyLedgerFoodAndBacksOffAfterAFailedTrip() throws IOException {
        String smelt = read("GameAI/services/SmeltingService.java");
        assertTrue(!smelt.contains("startCollectFinishedFood(") && !smelt.contains("findReadyFoodFurnace(")
                        && !smelt.contains("hasReadyFoodOutput("),
                "no collect path takes food output the ledger does not name");
        String src = read("GameAI/services/BotAutoCookingService.java");
        int tick = src.indexOf("public static void onServerTick(");
        int tickEnd = src.indexOf("private static boolean startFuelGatherThenCook(", tick);
        assertTrue(!src.substring(tick, tickEnd).contains("SmeltingService.startCollect"),
                "the tick starts no collect of its own");
        int pending = at(src, "private static boolean tryCollectPendingBatch(");
        int backoff = src.indexOf("if (nowTick < NEXT_PENDING_TICK.getOrDefault(id, 0L)) {", pending);
        int hungry = src.indexOf("pendingDecisionForHunger(waitOrNot, hunger, ready)", pending);
        int trip = src.indexOf("SmeltingService.startCollectPendingCook(", pending);
        assertTrue(backoff > pending && hungry > backoff && trip > hungry,
                "the hungry take sits after the retry back-off and goes through the pending trip");
    }

    @Test
    void ownerTakesAreObservedForEveryBotBeforeTheEligibilityGate() throws IOException {
        String src = read("GameAI/services/BotAutoCookingService.java");
        int tick = at(src, "public static void onServerTick(");
        int observe = src.indexOf("observePendingFurnaces(server, bot, nowTick);", tick);
        int eligible = src.indexOf("ineligibleReason(bot)", tick);
        assertTrue(observe > tick && eligible > observe, "the observation runs before the eligibility gate");
        int reset = at(src, "public static void resetSession()");
        assertTrue(src.indexOf("NEXT_PENDING_OBSERVE_TICK.clear();", reset) > reset, "resetSession clears the throttle");
    }

    @Test
    void stopClearsTheLedger() throws IOException {
        String reg = read("Commands/modCommandRegistry.java");
        int stop = reg.indexOf("private static int executeStop(");
        int stopEnd = reg.indexOf("static int executeSkillTargets(", stop);
        assertTrue(reg.substring(stop, stopEnd).contains("PendingCookLedger.clearBot(bot.getUuid());"), "/bot stop clears");
    }

    @Test
    void h2SequentialNextRawQueueingRunsOnlyAfterFinishedAutoCookCollect() throws IOException {
        String auto = read("GameAI/services/BotAutoCookingService.java");
        int collect = auto.indexOf("private static boolean tryCollectPendingBatch(");
        int done = auto.indexOf("SmeltingService.startCollectPendingCook(", collect);
        int end = auto.indexOf("public static boolean canCookRawMeatSoon(", done);
        String body = auto.substring(done, end);
        assertTrue(body.contains("PendingCookCollectPolicy.shouldQueueNextAutoCookBatch("),
                "H2 continuation must check PendingCookCollectPolicy");
        assertTrue(body.contains("SmeltingService.tryQueueNextAutoCookBatchAt("),
                "H2 continuation must queue next raw kind at the same furnace");

        String smelt = read("GameAI/services/SmeltingService.java");
        int nextMethod = smelt.indexOf("public static boolean tryQueueNextAutoCookBatchAt(");
        int nextEnd = smelt.indexOf("private static String itemId(", nextMethod);
        assertTrue(nextMethod > 0 && nextEnd > nextMethod, "tryQueueNextAutoCookBatchAt must exist");
        String nextBody = smelt.substring(nextMethod, nextEnd);
        assertTrue(nextBody.contains("PendingCookCollectPolicy.shouldQueueNextAutoCookBatch("),
                "H2 loader must honour foreign-output #163 policy");
        assertTrue(nextBody.contains("PendingCookLedger.record(") && nextBody.contains(", true)"),
                "H2 loader must record the new batch in PendingCookLedger as autoCook=true");
    }

    /** #163 owner ruling (1.1.324): ore cooks go through the ledger too, output and input alike. */
    @Test
    void anOreCookTakesOnlyWhatTheLedgerSaysIsTheBots() throws IOException {
        String src = read("GameAI/services/SmeltingService.java");
        int batch = at(src, "private static boolean startBatchCookInternal(");
        String body = src.substring(batch, at(src, "public static List<net.minecraft.util.Identifier> listCookableIds(", batch));
        assertTrue(!body.contains("evacuateInput(liveBot, source, input.copy()"),
                "the whole input stack is never taken: it may be the player's ore");
        int record = at(src, "private static void recordPending");
        String recordBody = src.substring(record, at(src, "\n    }\n", record));
        assertTrue(!recordBody.contains("DataComponentTypes.FOOD"), "ore loads are recorded as well as food");
    }

    @Test
    void everyTakeCountsOnlyWhatTheBotsOwnRawItemsHaveBecome() throws IOException {
        String smelt = Files.readString(Path.of("src/main/java/net/wcfcarolina13/GameAI/services/SmeltingService.java"));
        String auto = Files.readString(Path.of("src/main/java/net/wcfcarolina13/GameAI/services/BotAutoCookingService.java"));
        assertTrue(smelt.contains("int want = FurnaceOutputOwnershipPolicy.ownCooked(outputCount, owedHere, ownRawLeft);"));
        assertTrue(smelt.contains("take(owed, FurnaceOutputOwnershipPolicy.ownCooked(output.getCount(), owed, rawLeft));"));
        assertTrue(auto.contains("int ready = FurnaceOutputOwnershipPolicy.ownCooked(view.outputCooked(), owed, view.inputRaw());"));
    }
}
