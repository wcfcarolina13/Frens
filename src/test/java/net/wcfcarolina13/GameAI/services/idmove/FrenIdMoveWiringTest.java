package net.wcfcarolina13.GameAI.services.idmove;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** The checks around a half-changed fren sit before anything is cleared or recorded for it. */
class FrenIdMoveWiringTest {
    private static final Path MAIN = Path.of("src/main/java/net/wcfcarolina13");

    private static void inOrder(String file, String... parts) throws IOException {
        String src = Files.readString(MAIN.resolve(file));
        int at = 0;
        for (String part : parts) {
            int next = src.indexOf(part, at);
            assertTrue(next >= 0, file + ": no \"" + part + "\" after position " + at);
            at = next + part.length();
        }
    }

    @Test
    void aSummonIsRefusedBeforeTheSavedPositionIsCleared() throws IOException {
        inOrder("Commands/modCommandRegistry.java",
                "ServerPlayerEntity trySpawnCompanion(", "whyNotSpawn(alias)", "return null;", "clearState(server, alias)");
    }

    @Test
    void aRecruitmentIsRefusedBeforeItIsRecorded() throws IOException {
        inOrder("GameAI/services/SurvivalRecruitmentService.java",
                "RecruitmentAccessPolicy.authorize(", "whyNotSpawn(alias)", "return;", "createFakePlayer.createFake(", "setRecruited(true)");
    }

    @Test
    void aFrenWithAnUnreadableChangeStaysOut() throws IOException {
        inOrder("GameAI/services/idmove/FrenIdMoveService.java",
                "UNREADABLE.containsKey(FrenIdMoveQueue.fileName(alias)", "queue.aliasesOf(e.file()", "UNREADABLE.put(e.file().getFileName()");
    }

    @Test
    void theNotesAreKeptUntilAnAdminHasReadThem() throws IOException {
        inOrder("GameAI/services/idmove/FrenIdMoveService.java",
                "runWaiting(server);", ".add(List.copyOf(STARTUP_NOTES))", "onRealPlayerJoin", "player.sendMessage", ".told()");
    }
}
