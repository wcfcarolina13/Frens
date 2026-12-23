package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import static net.wcfcarolina13.GameAI.services.ResumeFreshnessPolicy.AUTO_RESUME_WINDOW_MS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResumeFreshnessPolicyTest {

    private static final long PAUSED = 1_000_000L;

    @Test
    void windowIsTenMinutes() {
        assertEquals(600_000L, AUTO_RESUME_WINDOW_MS);
    }

    @Test
    void resumesWithinTheWindow() {
        assertTrue(ResumeFreshnessPolicy.shouldAutoResume(PAUSED, PAUSED, AUTO_RESUME_WINDOW_MS));
        assertTrue(ResumeFreshnessPolicy.shouldAutoResume(PAUSED, PAUSED + 30_000L, AUTO_RESUME_WINDOW_MS));
        assertTrue(ResumeFreshnessPolicy.shouldAutoResume(PAUSED, PAUSED + AUTO_RESUME_WINDOW_MS, AUTO_RESUME_WINDOW_MS));
    }

    @Test
    void doesNotResumeAPauseOlderThanTheWindow() {
        assertFalse(ResumeFreshnessPolicy.shouldAutoResume(PAUSED, PAUSED + AUTO_RESUME_WINDOW_MS + 1L, AUTO_RESUME_WINDOW_MS));
        // Finding 23: a woodcut that finished 45 minutes before the threat.
        assertFalse(ResumeFreshnessPolicy.shouldAutoResume(PAUSED, PAUSED + 45L * 60_000L, AUTO_RESUME_WINDOW_MS));
    }

    @Test
    void missingPauseTimeIsNeverFresh() {
        assertFalse(ResumeFreshnessPolicy.shouldAutoResume(0L, 5_000L, AUTO_RESUME_WINDOW_MS));
        assertFalse(ResumeFreshnessPolicy.shouldAutoResume(-1L, 5_000L, AUTO_RESUME_WINDOW_MS));
    }

    @Test
    void clockBehindThePauseCountsAsFresh() {
        assertTrue(ResumeFreshnessPolicy.shouldAutoResume(PAUSED, PAUSED - 2_000L, AUTO_RESUME_WINDOW_MS));
    }

    @Test
    void nonPositiveWindowNeverResumes() {
        assertFalse(ResumeFreshnessPolicy.shouldAutoResume(PAUSED, PAUSED, 0L));
    }

    @Test
    void finishedRunClearsItsRecordWhenNothingWantsIt() {
        assertTrue(ResumeFreshnessPolicy.shouldClearOnCompletion(true, false, false, false));
    }

    @Test
    void threatPausedRunKeepsItsRecord() {
        assertFalse(ResumeFreshnessPolicy.shouldClearOnCompletion(true, true, false, false));
    }

    @Test
    void continuePromptKeepsTheRecord() {
        assertFalse(ResumeFreshnessPolicy.shouldClearOnCompletion(true, false, true, false));
    }

    @Test
    void sunsetHoldKeepsTheRecord() {
        assertFalse(ResumeFreshnessPolicy.shouldClearOnCompletion(true, false, false, true));
    }

    @Test
    void anOlderRunNeverClearsANewerRecord() {
        assertFalse(ResumeFreshnessPolicy.shouldClearOnCompletion(false, false, false, false));
    }

    @Test
    void freshThreatClearResumes() {
        assertEquals(ResumeFreshnessPolicy.ThreatClearedAction.RESUME,
                ResumeFreshnessPolicy.onThreatCleared(PAUSED, PAUSED + 60_000L, AUTO_RESUME_WINDOW_MS, false, false));
        assertEquals(ResumeFreshnessPolicy.ThreatClearedAction.RESUME,
                ResumeFreshnessPolicy.onThreatCleared(PAUSED, PAUSED + 60_000L, AUTO_RESUME_WINDOW_MS, true, true));
    }

    @Test
    void staleThreatClearDropsTheRecordSoALaterThreatCannotReviveIt() {
        // Finding 23 again: a 12-minute-old woodcut pause must not leave a record to re-arm.
        assertEquals(ResumeFreshnessPolicy.ThreatClearedAction.DROP_REQUEST_AND_RECORD,
                ResumeFreshnessPolicy.onThreatCleared(PAUSED, PAUSED + 12L * 60_000L, AUTO_RESUME_WINDOW_MS, false, false));
    }

    @Test
    void staleThreatClearLeavesASunriseHoldAlone() {
        assertEquals(ResumeFreshnessPolicy.ThreatClearedAction.LEAVE_FOR_SUNRISE,
                ResumeFreshnessPolicy.onThreatCleared(PAUSED, PAUSED + 12L * 60_000L, AUTO_RESUME_WINDOW_MS, true, false));
        assertEquals(ResumeFreshnessPolicy.ThreatClearedAction.LEAVE_FOR_SUNRISE,
                ResumeFreshnessPolicy.onThreatCleared(PAUSED, PAUSED + 12L * 60_000L, AUTO_RESUME_WINDOW_MS, true, true));
    }

    @Test
    void staleThreatClearKeepsTheRecordWhileThePlayerIsAsked() {
        assertEquals(ResumeFreshnessPolicy.ThreatClearedAction.DROP_REQUEST_KEEP_RECORD,
                ResumeFreshnessPolicy.onThreatCleared(PAUSED, PAUSED + 12L * 60_000L, AUTO_RESUME_WINDOW_MS, false, true));
    }

    @Test
    void pauseArmsOnlyTheRecordedSkill() {
        assertTrue(ResumeFreshnessPolicy.pausedTaskOwnsRecord("skill:woodcut", false, "woodcut"));
        assertFalse(ResumeFreshnessPolicy.pausedTaskOwnsRecord("skill:hangout", false, "woodcut"),
                "a threat pausing an unrelated task must not re-arm an old woodcut");
        assertFalse(ResumeFreshnessPolicy.pausedTaskOwnsRecord("skill:woodcut", true, "woodcut"),
                "a woodcut hobby is not the recorded /bot skill woodcut");
        assertFalse(ResumeFreshnessPolicy.pausedTaskOwnsRecord("woodcut", false, "woodcut"));
        assertFalse(ResumeFreshnessPolicy.pausedTaskOwnsRecord("post_task_return", false, "woodcut"));
    }

    @Test
    void pauseArmsNothingWithoutATaskOrARecord() {
        assertFalse(ResumeFreshnessPolicy.pausedTaskOwnsRecord(null, false, "woodcut"));
        assertFalse(ResumeFreshnessPolicy.pausedTaskOwnsRecord("skill:woodcut", false, null));
        assertFalse(ResumeFreshnessPolicy.pausedTaskOwnsRecord("skill:", false, ""));
    }

    @Test
    void aJobAThreatPausedComesBackBesideADropOrWhileAnotherBotWorks() {
        // Review of 1.1.324: a bot that stopped at an edge, or while another bot had a long job, waited for a calm tick.
        assertTrue(ResumeFreshnessPolicy.asksForJob(false, false, false, true));
        assertTrue(ResumeFreshnessPolicy.asksForJob(false, false, true, true));
    }

    @Test
    void aPausedJobStillWaitsForHostilesAndForTheBotsOwnWork() {
        for (boolean calm : new boolean[]{true, false}) {
            assertFalse(ResumeFreshnessPolicy.asksForJob(true, false, calm, true), "hostiles near");
            assertFalse(ResumeFreshnessPolicy.asksForJob(false, true, calm, true), "refused as busy, and lost");
        }
    }

    @Test
    void aResumeNoThreatAskedForStillWaitsForACalmTick() {
        assertFalse(ResumeFreshnessPolicy.asksForJob(false, false, false, false));
        assertTrue(ResumeFreshnessPolicy.asksForJob(false, false, true, false));
    }

    @Test
    void theBotSaysWhichJobItDropped() {
        assertEquals("I've been held up too long, so I'm not going back to my collect dirt job. Ask me again if you still want it.",
                ResumeFreshnessPolicy.droppedJobLine("collect_dirt"));
    }

    @Test
    void aDroppedJobIsSaidOnceAndOnlyWhenItsRecordIsGone() throws java.io.IOException {
        String src = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/net/wcfcarolina13/GameAI/services/SkillResumeService.java"));
        int start = net.wcfcarolina13.SourceText.at(src, "public static void tryAutoResumeAfterThreat(");
        String body = src.substring(start, net.wcfcarolina13.SourceText.at(src, "\n    }\n", start));
        // The request is gone before the line, so the next tick finds nothing to say.
        net.wcfcarolina13.SourceText.assertBefore(body, "if (!AUTO_RESUME_PENDING.remove(uuid, arm)) {", "droppedJobLine(");
        net.wcfcarolina13.SourceText.assertBefore(body, "if (dropRecord) {", "droppedJobLine(");
        // Not sendChatMessages: that one is dropped when the bot is out of the player's sight or its chat text is off.
        net.wcfcarolina13.SourceText.assertBefore(body, "if (dropRecord) {", "ChatUtils.sendSystemMessage(bot.getCommandSource(),");
    }

    @Test
    void theResumeIsAskedAfterEveryFacingBranchNotInsideTheCalmOne() throws java.io.IOException {
        String src = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/net/wcfcarolina13/Entity/AutoFaceEntity.java"));
        int danger = net.wcfcarolina13.SourceText.at(src, "Triggering handler for danger zone case");
        int resume = net.wcfcarolina13.SourceText.at(src, "\n        resumePausedWork(bot, server, calm);\n    }\n", danger);
        assertFalse(src.substring(danger, resume).contains("return;"), "the danger and busy branches reach the resume");
        String step = src.substring(net.wcfcarolina13.SourceText.at(src, "private static void resumePausedWork("));
        assertTrue(step.contains("TaskService.hasActiveTask(bot.getUuid()) || PathTracer.isMoving(bot.getUuid())"),
                "the bot's own work, not the flags all bots share");
    }

    private static String method(String file, String signature) throws java.io.IOException {
        String src = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/java/net/wcfcarolina13/" + file));
        int start = net.wcfcarolina13.SourceText.at(src, signature);
        return src.substring(start, net.wcfcarolina13.SourceText.at(src, "\n    }\n", start));
    }

    @Test
    void aBotThatDiesWithItsJobPausedWaitsForTheAnswer() throws java.io.IOException {
        String body = method("GameAI/services/SkillResumeService.java", "public static void handleDeath(");
        String asked = "AWAITING_DECISION.put(bot.getUuid(), Boolean.TRUE);";
        String dropped = "AUTO_RESUME_PENDING.remove(bot.getUuid());";
        // Asked first: a worker finishing between the two would find neither and clear the job's record.
        assertTrue(body.indexOf(dropped, net.wcfcarolina13.SourceText.at(body, asked)) >= 0,
                "the threat's resume request must not outlive the bot, or the job starts again unanswered");
        net.wcfcarolina13.SourceText.assertBefore(body, dropped, "Should I continue with the last job? (yes/no)");
    }

    @Test
    void aThreatPauseIsWhatTheResumeStepReadsAsPausedByThreat() throws java.io.IOException {
        String service = "GameAI/services/SkillResumeService.java";
        String pause = method(service, "public static boolean pauseWithAutoResume(");
        net.wcfcarolina13.SourceText.assertBefore(pause, "Arm arm = newArm(true);", "AUTO_RESUME_PENDING.put(uuid, arm)");
        assertTrue(method(service, "private static Arm newArm(boolean byThreat)").contains("ARM_IDS.incrementAndGet(), byThreat)"));
        assertTrue(method(service, "public static boolean hasThreatPausedJob(").contains("return arm != null && arm.byThreat();"));
        assertTrue(method(service, "public static void requestAutoResume(").contains("newArm(false)"),
                "a resume no threat asked for still waits for a calm tick");
        String step = method("Entity/AutoFaceEntity.java", "private static void resumePausedWork(");
        net.wcfcarolina13.SourceText.assertBefore(step,
                "boolean pausedByThreat = SkillResumeService.hasThreatPausedJob(bot.getUuid());",
                "asksForJob(!hostileEntities.isEmpty(), ownWork, calm, pausedByThreat)");
    }
}
