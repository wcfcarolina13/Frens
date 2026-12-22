package net.wcfcarolina13.network;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** An open settings screen shows what the server answered, but not while a later click is still on its way. */
class ConfigEditTrackerTest {
    @Test
    void theAnswerToTheOnlySaveIsShown() {
        ConfigEditTracker saves = new ConfigEditTracker();
        int number = saves.next();
        saves.sent();
        assertTrue(saves.synced(number, true));
    }

    @Test
    void theAnswerToAnEarlierClickIsNot() {
        ConfigEditTracker saves = new ConfigEditTracker();
        int first = saves.next();
        saves.sent();
        int second = saves.next();
        saves.sent();
        assertFalse(saves.synced(first, true));
        assertTrue(saves.synced(second, true));
    }

    /** A bot spawning sends a sync too. It was made before the server saw the click, so it still has the old value. */
    @Test
    void aSyncForAnotherReasonIsNoAnswer() {
        ConfigEditTracker saves = new ConfigEditTracker();
        int number = saves.next();
        saves.sent();
        assertTrue(saves.isOutdated(null, true));
        assertFalse(saves.isOutdated(number, true));
        assertFalse(saves.isOutdated(null, false), "an older server gives no hint");
        assertFalse(saves.synced(null, true));
        assertTrue(saves.synced(number, true));
        assertFalse(saves.isOutdated(null, true));
        assertTrue(saves.synced(null, true), "with nothing waiting, another operator's change is shown");
    }

    @Test
    void anOlderServerAnswersEachSaveWithOneSync() {
        ConfigEditTracker saves = new ConfigEditTracker();
        saves.sent();
        saves.sent();
        assertFalse(saves.accepts("answer 1", null, false), "it can't have the second click");
        assertFalse(saves.synced(null, false));
        assertTrue(saves.accepts("answer 2", null, false));
        assertTrue(saves.synced(null, false));
        saves.sent();
        saves.reset();
        assertTrue(saves.synced(null, false));
    }

    /** Two quick clicks. The answer to the first one was made before the server saw the second, so it lacks it. */
    @Test
    void theAnswerToAnEarlierClickDoesNotReplaceALaterOne() {
        ConfigEditTracker saves = new ConfigEditTracker();
        int first = saves.next();
        saves.sent();
        int second = saves.next();
        saves.sent();
        assertFalse(saves.accepts("answer 1", first, true));
        assertFalse(saves.synced(first, true));
        assertTrue(saves.accepts("answer 2", second, true));
        assertTrue(saves.synced(second, true));
        assertNull(saves.takeOverdue(), "answer 2 has everything answer 1 had");
    }

    private long now;

    @Test
    void aSaveThatIsNeverAnsweredHoldsNothingUpForLong() {
        ConfigEditTracker saves = new ConfigEditTracker(() -> now);
        saves.sent();
        assertFalse(saves.accepts("a bot spawned", null, true));
        assertFalse(saves.accepts("another one", null, true));
        now += ConfigEditTracker.ANSWER_WAIT_MS - 1;
        assertNull(saves.takeOverdue(), "the answer can still come");
        now += 1;
        assertEquals("another one", saves.takeOverdue(), "the newest settings held back are shown after all");
        assertNull(saves.takeOverdue());
        assertTrue(saves.accepts("a third", null, true));
        assertTrue(saves.synced(null, true), "and the open screen follows");
        int next = saves.next();
        saves.sent();
        assertFalse(saves.accepts("a fourth", null, true), "the next save is waited for again");
        assertTrue(saves.accepts("answer", next, true));
        assertTrue(saves.synced(next, true));
    }

    /** Giving up on an answer must not bring the first problem back on a slow server. */
    @Test
    void aLateAnswerToAnEarlierClickStillDoesNotReplaceALaterOne() {
        ConfigEditTracker saves = new ConfigEditTracker(() -> now);
        int first = saves.next();
        saves.sent();
        int second = saves.next();
        saves.sent();
        now += ConfigEditTracker.ANSWER_WAIT_MS * 2;
        assertFalse(saves.accepts("answer 1", first, true));
        assertFalse(saves.synced(first, true), "the server is answering, so the second answer is due");
        assertNull(saves.takeOverdue());
        now += ConfigEditTracker.ANSWER_WAIT_MS;
        assertEquals("answer 1", saves.takeOverdue(), "the second save got lost, so the first answer is what the server has");
        assertTrue(saves.accepts("answer 2", second, true));
    }

    @Test
    void oneLostAnswerFromAnOlderServerDoesNotDelayTheNextOnes() {
        ConfigEditTracker saves = new ConfigEditTracker(() -> now);
        saves.sent();
        now += ConfigEditTracker.ANSWER_WAIT_MS;
        saves.sent();
        assertTrue(saves.accepts("answer 2", null, false));
        assertTrue(saves.synced(null, false));
    }

    @Test
    void nothingIsKeptFromTheServerThePlayerLeft() {
        ConfigEditTracker saves = new ConfigEditTracker(() -> now);
        saves.sent();
        saves.accepts("old server", null, true);
        saves.reset();
        now += ConfigEditTracker.ANSWER_WAIT_MS;
        assertNull(saves.takeOverdue());
    }

    @Test
    void theClientAsksTheTrackerBeforeItAppliesASync() throws IOException {
        String client = Files.readString(Path.of("src/main/java/net/wcfcarolina13/FrensClient.java"));
        int sync = client.indexOf("registerGlobalReceiver(net.wcfcarolina13.network.ConfigSyncPayload.ID");
        int asked = client.indexOf("SAVES.accepts(", sync);
        int applied = client.indexOf("showServerSettings(", sync);
        assertTrue(sync >= 0 && asked > sync && applied > asked);
        int overdue = client.indexOf("SAVES.takeOverdue()");
        assertTrue(overdue > 0 && overdue < client.indexOf("if (client.currentScreen != null) {\n                return;"),
                "settings held back for an answer that never came, also while a screen is open");
    }

    @Test
    void theNumberTravelsInTheJson() {
        assertEquals(7, ConfigJsonUtil.saveNumberOf(ConfigJsonUtil.withSaveNumber("{\"a\":1}", 7)));
        assertEquals("{\"a\":1}", ConfigJsonUtil.withSaveNumber("{\"a\":1}", null));
        assertNull(ConfigJsonUtil.saveNumberOf("{\"saveNumber\":\"x\"}"));
        assertFalse(ConfigJsonUtil.answersByNumber("{}"));
        assertTrue(ConfigJsonUtil.answersByNumber("{\"mergesBotControls\":true}"));
    }

    @Test
    void everySettingsScreenFollowsTheServer() throws IOException {
        Path main = Path.of("src/main/java/net/wcfcarolina13");
        String client = Files.readString(main.resolve("FrensClient.java"));
        int sync = client.indexOf("registerGlobalReceiver(net.wcfcarolina13.network.ConfigSyncPayload.ID");
        int shows = client.indexOf("showServerSettings(", sync);
        assertTrue(sync >= 0 && shows > sync && shows < client.indexOf("registerGlobalReceiver(OpenConfigPayload.ID")
                        && client.contains("shown.onSettingsSynced()"),
                "the config sync has to reach the open screen");
        for (String screen : new String[] {"BotControlScreen", "ConfigureTextCategoriesScreen", "DialogueSettingsScreen"}) {
            assertTrue(Files.readString(main.resolve("GraphicalUserInterface/" + screen + ".java"))
                    .contains("class " + screen + " extends Screen implements SettingsScreen"), screen);
        }
    }
}
