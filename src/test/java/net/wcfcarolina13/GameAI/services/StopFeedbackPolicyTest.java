package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StopFeedbackPolicyTest {

    @Test
    void reasonNamesNoCommandAndNoDashOrSemicolon() {
        String reason = StopFeedbackPolicy.MANUAL_STOP_REASON;
        assertFalse(reason.contains("/bot"));
        assertFalse(reason.contains("—"));
        assertFalse(reason.contains(";"));
    }

    @Test
    void manualStopIsRecognisedWithLegacyFormatting() {
        assertTrue(StopFeedbackPolicy.isManualStop(StopFeedbackPolicy.MANUAL_STOP_REASON));
        assertTrue(StopFeedbackPolicy.isManualStop("§c" + StopFeedbackPolicy.MANUAL_STOP_REASON + "§r "));
        assertFalse(StopFeedbackPolicy.isManualStop("§cCurrent task aborted due to respawn."));
        assertFalse(StopFeedbackPolicy.isManualStop(null));
    }

    @Test
    void skillEchoIsSuppressedOnlyForManualStop() {
        assertFalse(StopFeedbackPolicy.shouldEchoSkillResult(StopFeedbackPolicy.MANUAL_STOP_REASON));
        assertTrue(StopFeedbackPolicy.shouldEchoSkillResult("Skill 'woodcut' paused due to nearby threat."));
        assertTrue(StopFeedbackPolicy.shouldEchoSkillResult("Collected 12 logs."));
        assertTrue(StopFeedbackPolicy.shouldEchoSkillResult(null));
    }

    @Test
    void creeperAbortReasonIsAPlainChatLineNotAKey() {
        String reason = CreeperEvasionPolicy.ABORT_REASON;
        assertFalse(reason.isBlank());
        assertFalse(reason.contains("-"));
        assertFalse(reason.contains("—"));
        assertFalse(reason.contains(";"));
        assertFalse(reason.matches("^[a-z]+(-[a-z]+)+$"));
        assertFalse(StopFeedbackPolicy.isManualStop(reason));
    }

    @Test
    void skillEchoIsSuppressedForTheCreeperAbort() {
        assertFalse(StopFeedbackPolicy.shouldEchoSkillResult(CreeperEvasionPolicy.ABORT_REASON));
        assertFalse(StopFeedbackPolicy.shouldEchoSkillResult("§c" + CreeperEvasionPolicy.ABORT_REASON + " "));
        assertTrue(StopFeedbackPolicy.isCreeperBackoff(CreeperEvasionPolicy.ABORT_REASON));
        assertFalse(StopFeedbackPolicy.isCreeperBackoff("creeper-fuse"));
        assertFalse(StopFeedbackPolicy.isCreeperBackoff(null));
    }

    @Test
    void skillEchoIsSuppressedForTheDimensionExitAbort() {
        String reason = RespawnResetPolicy.DIMENSION_TASK_ABORT;
        assertFalse(StopFeedbackPolicy.shouldEchoSkillResult(reason));
        assertFalse(StopFeedbackPolicy.shouldEchoSkillResult(reason + "§r "));
        assertFalse(StopFeedbackPolicy.shouldEchoSkillResult("Task ended: changed dimension."));
        assertTrue(StopFeedbackPolicy.isDimensionExit(reason));
        assertFalse(StopFeedbackPolicy.isDimensionExit(RespawnResetPolicy.DEATH_TASK_ABORT));
        assertFalse(StopFeedbackPolicy.isDimensionExit(null));
    }

    @Test
    void skillEchoIsSuppressedForTheDeathPause() {
        String reason = RespawnResetPolicy.DEATH_PAUSE_ABORT;
        assertFalse(StopFeedbackPolicy.shouldEchoSkillResult(reason));
        assertFalse(StopFeedbackPolicy.shouldEchoSkillResult("Skill paused: bot died. "));
        assertTrue(StopFeedbackPolicy.isDeathPause(reason));
        assertFalse(StopFeedbackPolicy.isDeathPause("Skill 'woodcut' paused due to nearby threat."));
        assertFalse(StopFeedbackPolicy.isDeathPause(null));
    }

    @Test
    void otherRespawnAndSkillResultsStillEcho() {
        assertTrue(StopFeedbackPolicy.shouldEchoSkillResult(RespawnResetPolicy.DEATH_TASK_ABORT));
        assertTrue(StopFeedbackPolicy.shouldEchoSkillResult(RespawnResetPolicy.DEATH_LATE_ABORT));
        assertTrue(StopFeedbackPolicy.shouldEchoSkillResult("Mining complete! Collected 3 out of 10 requested."));
    }

    @Test
    void deathPauseKeepsPausedWording() {
        // The death prompt offers to resume the job, so the reason stays a pause, not a stop.
        String lower = RespawnResetPolicy.DEATH_PAUSE_ABORT.toLowerCase(Locale.ROOT);
        assertTrue(lower.contains("paused"));
        assertFalse(lower.contains("stop"));
    }
}
