package net.wcfcarolina13.GameAI.services.idmove;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.wcfcarolina13.GameAI.services.idmove.FrenIdRewriteRules.Edit;
import net.wcfcarolina13.GameAI.services.idmove.FrenIdRewriteRules.Ids;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** OLD is the ID a fren shares with a real player. Only the places that mean the fren may change. */
class FrenIdRewriteRulesTest {
    private static final String OLD = "11111111-1111-4111-8111-111111111111";
    private static final String NEW = "22222222-2222-4222-8222-222222222222";
    private static final String THIRD = "33333333-3333-4333-8333-333333333333";
    private static final Ids IDS = new Ids(OLD, NEW);

    private static JsonObject parse(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }

    @Test
    void aMindKeepsThePlayersMemoriesAndMovesTheFrensPlaces() {
        Edit edit = FrenIdRewriteRules.mind("""
                {"threads":[{"askerBotId":"OLD","question":"q"}],
                 "playerMemories":[{"playerId":"OLD","fact":"likes cake"}],
                 "archivedPlayerMemories":[{"playerId":"OLD","fact":"x"}],
                 "digestCursors":{"DIRECT:OLD":{"epoch":1,"nextSequence":2}},
                 "peerStances":{"THIRD":{"lastTrustDay":1},"OLD":{"lastTrustDay":4}}}
                """.replace("OLD", OLD).replace("THIRD", THIRD), IDS);
        JsonObject mind = parse(edit.text());
        assertEquals(Map.of("peerStances key", 1, "threads.askerBotId", 1), edit.fields());
        assertEquals(4, mind.getAsJsonObject("peerStances").getAsJsonObject(NEW).get("lastTrustDay").getAsInt());
        assertFalse(mind.getAsJsonObject("peerStances").has(OLD));
        for (String memories : new String[] {"playerMemories", "archivedPlayerMemories"}) {
            assertEquals(OLD, mind.getAsJsonArray(memories).get(0).getAsJsonObject().get("playerId").getAsString());
        }
        assertTrue(mind.getAsJsonObject("digestCursors").has("DIRECT:" + OLD));
    }

    @Test
    void soulStateKeepsItsConversationsWithThePlayer() {
        Edit edit = FrenIdRewriteRules.soulState("{\"botId\":\"" + OLD + "\",\"conversations\":{\"DIRECT:" + OLD + "\":{}}}", IDS);
        assertEquals("{\"botId\":\"" + NEW + "\",\"conversations\":{\"DIRECT:" + OLD + "\":{}}}", edit.text());
    }

    @Test
    void anEventsParticipantsArePlayersExceptTheFrensAfterAnInjuredOwner() {
        String talk = "{\"type\":\"DIRECT_CONVERSATION\",\"actorId\":\"" + THIRD + "\",\"participants\":[\"" + OLD + "\"]}";
        String hurtPlayer = "{\"type\":\"OWNER_DAMAGE\",\"actorId\":\"" + THIRD + "\",\"participants\":[\"" + OLD + "\",\"" + THIRD + "\"]}";
        String witness = "{\"type\":\"OWNER_DAMAGE\",\"actorId\":\"" + THIRD + "\",\"participants\":[\"" + THIRD + "\",\"" + OLD + "\"]}";
        String own = "{\"type\":\"SLEEP\",\"actorId\":\"" + OLD + "\",\"occurredAt\":1766000000.123456789,\"facts\":null}";
        Edit edit = FrenIdRewriteRules.events(String.join("\n", talk, hurtPlayer, witness, own, ""), IDS);
        assertEquals(String.join("\n", talk, hurtPlayer, witness.replace(OLD, NEW), own.replace(OLD, NEW), ""), edit.text());
        assertEquals(Map.of("actorId", 1, "participants (witness)", 1), edit.fields());
    }

    @Test
    void aSceneMovesTheFrenAndKeepsWhoItIsPrivateTo() {
        String line = "{\"content\":\"<b> it's\",\"participants\":[\"" + THIRD + "\",\"" + OLD + "\"],\"privateTo\":\"" + OLD + "\"}";
        String cutOff = "{\"participants\":[\"" + OLD;
        Edit edit = FrenIdRewriteRules.conversation(line + "\n" + cutOff, IDS);
        assertEquals("{\"content\":\"<b> it's\",\"participants\":[\"" + THIRD + "\",\"" + NEW + "\"],\"privateTo\":\"" + OLD + "\"}\n"
                + cutOff, edit.text());
    }

    @Test
    void onlyThisFrensDeathInThisWorldMoves() {
        String text = "{\"vox\":{\"w#1\":{\"uuid\":\"OLD\"},\"w#2\":{\"uuid\":\"OLD\"}},\"player:OLD\":{\"w#1\":{\"uuid\":\"OLD\"}}}"
                .replace("OLD", OLD);
        JsonObject out = parse(FrenIdRewriteRules.deathRecords(text, IDS, "Vox", "w#1").text());
        assertEquals(NEW, out.getAsJsonObject("vox").getAsJsonObject("w#1").get("uuid").getAsString());
        assertEquals(OLD, out.getAsJsonObject("vox").getAsJsonObject("w#2").get("uuid").getAsString());
        assertEquals(OLD, out.getAsJsonObject("player:" + OLD).getAsJsonObject("w#1").get("uuid").getAsString());
    }

    @Test
    void aSessionMovesItsKeyAndTheIdInsideInThisWorldOnly() {
        String text = "{\"w#1|OLD\":{\"botId\":\"OLD\"},\"w#2|OLD\":{\"botId\":\"OLD\"}}".replace("OLD", OLD);
        assertEquals("{\"w#1|" + NEW + "\":{\"botId\":\"" + NEW + "\"},\"w#2|" + OLD + "\":{\"botId\":\"" + OLD + "\"}}",
                FrenIdRewriteRules.sessions(text, IDS, "w#1").text());
        assertEquals("{\"" + NEW + "\":{\"botId\":\"" + NEW + "\"}}",
                FrenIdRewriteRules.sessions("{\"" + OLD + "\":{\"botId\":\"" + OLD + "\"}}", IDS, "w#1").text());
    }

    @Test
    void aTripMovesTheFrenAndNotItsOwner() {
        String text = ("[{\"botUuid\":\"OLD\",\"ownerUuid\":\"OLD\",\"worldKey\":\"w#1\"},"
                + "{\"botUuid\":\"OLD\",\"worldKey\":\"w#2\"}]").replace("OLD", OLD);
        assertEquals(text.replaceFirst(OLD, NEW), FrenIdRewriteRules.travels(text, IDS, "w#1").text());
    }

    @Test
    void homesMoveOnlyTheScaffoldOfThisWorldAndKeepBaseOwners() {
        String text = ("{\"worlds\":{\"w#1:minecraft:overworld\":{\"ownedSpawnScaffoldBlocks\":{\"OLD\":[]},"
                + "\"basesByLabel\":{\"home\":{\"ownerUuid\":\"OLD\"}}},"
                + "\"w#12:minecraft:overworld\":{\"ownedSpawnScaffoldBlocks\":{\"OLD\":[]}}}}").replace("OLD", OLD);
        Edit edit = FrenIdRewriteRules.homes(text, IDS, "w#1");
        assertEquals(text.replaceFirst(OLD, NEW), edit.text());
        assertEquals(Map.of("ownedSpawnScaffoldBlocks key", 1), edit.fields());
    }

    @Test
    void aFileWithNothingOfTheFrenIsLeftAloneAndABrokenOneIsReported() {
        String text = "{ \"playerMemories\" : [ {\"playerId\":\"" + OLD + "\"} ] }";
        Edit edit = FrenIdRewriteRules.mind(text, IDS);
        assertFalse(edit.changed());
        assertEquals(text, edit.text());
        assertThrows(com.google.gson.JsonParseException.class,
                () -> FrenIdRewriteRules.mind("{\"threads\":[{\"askerBotId\":\"" + OLD, IDS));
    }
}
