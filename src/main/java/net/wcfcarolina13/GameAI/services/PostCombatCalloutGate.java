package net.wcfcarolina13.GameAI.services;

import net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorPolicy;
import net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService;

import java.util.UUID;

/**
 * Speech-floor gate for the post-combat lines of {@code BotCombatCalloutService} (1.1.309, #58).
 *
 * <p>Those lines had only a per-bot cooldown, so when a fight ended for three companions at once
 * each said its own "That was easy." in the same second. A post-combat line is flavour, not a
 * warning, so it now goes through the same floor as the scripted ambient lanes: the first bot to
 * speak to an audience closes the floor for {@link SpeechFloorPolicy#SCRIPTED_LINE_FLOOR_MS},
 * and the others in that window stay quiet. It also holds off during a soul scene. Threat,
 * engagement, damage and kill callouts are not gated.
 *
 * <p>Separate from {@code BotCombatCalloutService} because that class's static init loads sound
 * events, which fails under JUnit. No Minecraft types; a null audience (unowned bot, owner
 * offline) has no floor and is always open.
 */
public final class PostCombatCalloutGate {

    private PostCombatCalloutGate() {
    }

    /** True when a post-combat line may be spoken to {@code audienceId} now. */
    public static boolean maySpeak(UUID audienceId) {
        return SpeechFloorService.isFloorOpen(audienceId, SpeechFloorPolicy.Source.SCRIPTED_AMBIENT);
    }

    /** Closes {@code audienceId}'s floor after a post-combat line was actually delivered. */
    public static void noteSpoken(UUID audienceId) {
        SpeechFloorService.noteSpeech(audienceId, SpeechFloorPolicy.Source.SCRIPTED_AMBIENT);
    }
}
