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
        assertFalse(saves.synced(null, false));
        assertTrue(saves.synced(null, false));
        saves.sent();
        saves.reset();
        assertTrue(saves.synced(null, false));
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
        int told = client.indexOf("onSettingsSynced()", sync);
        assertTrue(sync >= 0 && told > sync && told < client.indexOf("registerGlobalReceiver(OpenConfigPayload.ID"),
                "the config sync has to reach the open screen");
        for (String screen : new String[] {"BotControlScreen", "ConfigureTextCategoriesScreen", "DialogueSettingsScreen"}) {
            assertTrue(Files.readString(main.resolve("GraphicalUserInterface/" + screen + ".java"))
                    .contains("class " + screen + " extends Screen implements SettingsScreen"), screen);
        }
    }
}
