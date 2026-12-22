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
        saves.sent();
        assertTrue(saves.synced());
    }

    @Test
    void theAnswerToAnEarlierClickIsNot() {
        ConfigEditTracker saves = new ConfigEditTracker();
        saves.sent();
        saves.sent();
        assertFalse(saves.synced());
        assertTrue(saves.synced());
    }

    @Test
    void anotherOperatorsChangeIsShown() {
        ConfigEditTracker saves = new ConfigEditTracker();
        assertTrue(saves.synced());
        assertTrue(saves.synced());
        saves.sent();
        saves.reset();
        assertTrue(saves.synced());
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
