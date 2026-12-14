package net.wcfcarolina13.GameAI.services;

import net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorPolicy;
import net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 1.1.309 (#58): one post-combat line per audience when a fight ends for several bots at once. */
class PostCombatCalloutGateTest {

    @Test
    void secondBotInTheSameMomentStaysQuiet() {
        UUID owner = UUID.randomUUID();
        assertTrue(PostCombatCalloutGate.maySpeak(owner), "first bot speaks");
        PostCombatCalloutGate.noteSpoken(owner);
        assertFalse(PostCombatCalloutGate.maySpeak(owner), "second bot in the same second is dropped");
        SpeechFloorService.clear(owner);
    }

    @Test
    void anotherOwnersBotsAreUnaffected() {
        UUID owner = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        PostCombatCalloutGate.noteSpoken(owner);
        assertTrue(PostCombatCalloutGate.maySpeak(other));
        SpeechFloorService.clear(owner);
    }

    @Test
    void holdsOffWhileASoulSceneIsGenerating() {
        UUID owner = UUID.randomUUID();
        SpeechFloorService.noteSpeech(owner, SpeechFloorPolicy.Source.SOUL_SCENE_PENDING);
        assertFalse(PostCombatCalloutGate.maySpeak(owner));
        SpeechFloorService.clear(owner);
    }

    @Test
    void noAudienceMeansNoFloor() {
        PostCombatCalloutGate.noteSpoken(null);
        assertTrue(PostCombatCalloutGate.maySpeak(null));
    }
}
