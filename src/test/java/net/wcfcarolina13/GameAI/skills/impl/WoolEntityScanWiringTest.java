package net.wcfcarolina13.GameAI.skills.impl;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The wool skill runs on a worker, and the game changes its entity lists every tick, so a scan on the
 * worker threw ConcurrentModificationException (2 of 5 runs on 1.1.319). Every entity scan it makes,
 * and the one in the drop sweep it calls, goes through the server thread.
 */
class WoolEntityScanWiringTest {

    private static final Path ROOT = Path.of("src/main/java/net/wcfcarolina13/GameAI");

    @Test
    void everyWoolEntityScanRunsOnTheServerThread() throws IOException {
        String src = Files.readString(ROOT.resolve("skills/impl/WoolSkill.java"));
        int scans = 0;
        for (int at = src.indexOf("getEntitiesByClass("); at >= 0; at = src.indexOf("getEntitiesByClass(", at + 1)) {
            int hop = src.lastIndexOf("SupplyServerHop.call(", at);
            assertTrue(hop >= 0 && !src.substring(hop, at).contains("SCAN_TIMEOUT_MS"),
                    "an entity scan at offset " + at + " is not inside a server hop");
            scans++;
        }
        assertTrue(scans >= 2, "expected the sheep scan and the drop check, found " + scans);
    }

    @Test
    void theDropSweepLooksForItemsOnTheServerThread() throws IOException {
        String src = Files.readString(ROOT.resolve("DropSweeper.java"));
        int start = src.indexOf("private static ItemEntity findClosestDrop(");
        String body = src.substring(start, src.indexOf("\n    }", start));
        assertTrue(body.contains("SupplyServerHop.call(world.getServer()") && !body.contains("getEntitiesByClass("),
                "findClosestDrop scans on the caller's thread");
    }
}
