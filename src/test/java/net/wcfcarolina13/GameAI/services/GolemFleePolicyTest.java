package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GolemFleePolicyTest {

    @Test
    void angryGolemThirteenBlocksAwayMakesBotFlee() {
        // T7: golem 13 blocks away on a pad, targeting the bot after a player_attack.
        assertTrue(GolemFleePolicy.shouldFlee(true, 13.0, 0.0, 0.0));
    }

    @Test
    void golemNotTargetingBotIsIgnored() {
        assertFalse(GolemFleePolicy.shouldFlee(false, 2.0, 0.0, 0.0));
    }

    @Test
    void angryGolemOutsideScanBoxIsIgnored() {
        assertFalse(GolemFleePolicy.shouldFlee(true, 17.0, 0.0, 0.0));
        assertFalse(GolemFleePolicy.shouldFlee(true, 0.0, 9.0, 0.0));
        assertTrue(GolemFleePolicy.shouldFlee(true, -16.0, -8.0, 16.0));
    }

    @Test
    void logLineIsThrottled() {
        assertTrue(GolemFleePolicy.shouldLog(-1L, 0L));
        assertFalse(GolemFleePolicy.shouldLog(1000L, 1050L));
        assertTrue(GolemFleePolicy.shouldLog(1000L, 1100L));
    }

    @Test
    void aTickFromAnEarlierServerIsStale() {
        // Ticks restart at 0 with each server in the JVM; a leftover entry must not mute the log.
        assertTrue(GolemFleePolicy.shouldLog(50_000L, 20L));
    }

    @Test
    void theFleePausesARunningTaskBeforeItMovesTheBot() throws java.io.IOException {
        // T7: the skill's worker kept steering a mining or fortifying bot against the flee.
        String src = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/net/wcfcarolina13/GameAI/BotEventHandler.java"));
        int flee = net.wcfcarolina13.SourceText.at(src, "private static boolean tickGolemFlee(");
        String body = src.substring(flee, net.wcfcarolina13.SourceText.at(src, "private static boolean engageHostiles(", flee));
        net.wcfcarolina13.SourceText.assertBefore(body, "GolemFleePolicy.stopWorker(", "FollowMovementService.moveToward(");
        net.wcfcarolina13.SourceText.assertBefore(body, "pauseWithAutoResume(", "FollowMovementService.moveToward(");
    }

    @Test
    void aRunningTaskIsPausedOnceThenItsWorkerIsInterruptedNowAndThen() {
        assertEquals(GolemFleePolicy.TaskAction.NONE, GolemFleePolicy.taskAction(false, false, 40));
        assertEquals(GolemFleePolicy.TaskAction.PAUSE, GolemFleePolicy.taskAction(true, false, 41));
        assertEquals(GolemFleePolicy.TaskAction.NONE, GolemFleePolicy.taskAction(true, true, 50));
        // Every four ticks from any start, one step per second interrupts.
        for (int start = 0; start < 4; start++) {
            int again = 0;
            for (int tick = 100 + start; tick < 200; tick += 4) {
                if (GolemFleePolicy.taskAction(true, true, tick) == GolemFleePolicy.TaskAction.INTERRUPT_AGAIN) {
                    again++;
                }
            }
            assertEquals(5, again, "start " + start);
        }
    }

    @Test
    void thePausedJobWaitsForFiveCalmSecondsAndForItsOldWorker() {
        assertFalse(GolemFleePolicy.holdsResume(-1, 500, false), "no flee, no hold");
        assertTrue(GolemFleePolicy.holdsResume(500, 500, false));
        assertTrue(GolemFleePolicy.holdsResume(500, 599, false));
        assertFalse(GolemFleePolicy.holdsResume(500, 600, false), "the hold must end");
        assertTrue(GolemFleePolicy.holdsResume(500, 600, true), "the old worker is still on its way out");
        assertFalse(GolemFleePolicy.holdsResume(500, 3, true), "a tick from an earlier server");
    }

    @Test
    void theResumePathAsksTheHoldFirst() throws java.io.IOException {
        String src = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/net/wcfcarolina13/Entity/AutoFaceEntity.java"));
        net.wcfcarolina13.SourceText.assertBefore(src,
                "if (BotEventHandler.golemFleeHoldsResume(bot, server)) {\n            return;", "tryAutoResumeAfterThreat(");
    }

    @Test
    void thePauseLineIsNotSaidTwice() {
        assertFalse(StopFeedbackPolicy.shouldEchoSkillResult(GolemFleePolicy.PAUSE_REASON));
        assertTrue(StopFeedbackPolicy.shouldEchoSkillResult("Mined 12 stone."));
    }

    @Test
    void aPausedWorkerComesOutOfItsWaitAndFreesTheSlot() throws Exception {
        java.util.UUID bot = java.util.UUID.randomUUID();
        java.util.concurrent.CountDownLatch attached = new java.util.concurrent.CountDownLatch(1);
        Thread worker = new Thread(() -> {
            TaskService.TaskTicket ticket = TaskService.beginSkill("mining", null, bot).orElseThrow();
            TaskService.attachExecutingThread(ticket, Thread.currentThread());
            attached.countDown();
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException ignored) {
                // the flee's interrupt
            }
            TaskService.complete(ticket, false);
        }, "golem-test-worker");
        worker.start();
        try {
            assertTrue(attached.await(2, java.util.concurrent.TimeUnit.SECONDS));
            TaskService.TaskTicket job = TaskService.getActiveTaskTicket(bot).orElseThrow();
            assertFalse(GolemFleePolicy.stopWorker(GolemFleePolicy.TaskAction.PAUSE, job, () -> false));
            worker.join(200);
            assertTrue(worker.isAlive(), "a refused pause interrupts nothing");
            assertTrue(GolemFleePolicy.stopWorker(GolemFleePolicy.TaskAction.PAUSE, job,
                    () -> TaskService.requestPause(bot, GolemFleePolicy.PAUSE_REASON)));
            worker.join(5_000);
            assertFalse(TaskService.hasActiveTask(bot));
        } finally {
            worker.interrupt();
            TaskService.resetAll("test-cleanup");
        }
    }

    @Test
    void theFleeGoesAroundAWallInsteadOfIntoIt() throws java.io.IOException {
        // Sandbox, 1.1.324: a bot patching a tower ran straight away from the golem into the tower and stayed there.
        String src = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/net/wcfcarolina13/GameAI/BotEventHandler.java"));
        int flee = net.wcfcarolina13.SourceText.at(src, "private static boolean tickGolemFlee(");
        String body = src.substring(flee, net.wcfcarolina13.SourceText.at(src, "private static boolean engageHostiles(", flee));
        net.wcfcarolina13.SourceText.assertBefore(body, "BotFleeService.computeTraversableFleeDirection(", "FollowMovementService.moveToward(");
    }

    @Test
    void aWorkerThatMissedTheFirstInterruptGetsAnother() throws Exception {
        java.util.UUID bot = java.util.UUID.randomUUID();
        java.util.concurrent.CountDownLatch attached = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch interrupted = new java.util.concurrent.CountDownLatch(1);
        Thread worker = new Thread(() -> {
            TaskService.TaskTicket ticket = TaskService.beginSkill("mining", null, bot).orElseThrow();
            TaskService.attachExecutingThread(ticket, Thread.currentThread());
            attached.countDown();
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException e) {
                interrupted.countDown();
            }
            TaskService.complete(ticket, false);
        }, "golem-test-worker-2");
        worker.start();
        try {
            assertTrue(attached.await(2, java.util.concurrent.TimeUnit.SECONDS));
            TaskService.TaskTicket job = TaskService.getActiveTaskTicket(bot).orElseThrow();
            assertFalse(GolemFleePolicy.stopWorker(GolemFleePolicy.TaskAction.NONE, job, () -> true));
            assertFalse(interrupted.await(200, java.util.concurrent.TimeUnit.MILLISECONDS));
            GolemFleePolicy.stopWorker(GolemFleePolicy.TaskAction.INTERRUPT_AGAIN, job, () -> true);
            assertTrue(interrupted.await(5, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            worker.interrupt();
            worker.join(5_000);
            TaskService.resetAll("test-cleanup");
        }
    }

    @Test
    void theFleeAsksForASafeRouteFirst() throws java.io.IOException {
        String src = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/net/wcfcarolina13/GameAI/BotEventHandler.java"));
        net.wcfcarolina13.SourceText.assertBefore(src,
                "FleeRoutePolicy.WALK_BACK_DROP);", "FleeRoutePolicy.NO_DAMAGE_DROP);");
        assertFalse(src.contains("computeTraversableFleeDirection(bot, List.of(closestGolem))"), "no route that ignores drops");
        net.wcfcarolina13.SourceText.assertBefore(src.substring(net.wcfcarolina13.SourceText.at(src, "FleeRoutePolicy.NO_DAMAGE_DROP);")),
                "if (away == null) {\n            BotActions.stop(bot);\n        } else {", "FollowMovementService.moveToward(bot, fleeTarget");
    }
}
