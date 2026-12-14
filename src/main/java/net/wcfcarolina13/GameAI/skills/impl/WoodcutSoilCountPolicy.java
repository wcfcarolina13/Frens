package net.wcfcarolina13.GameAI.skills.impl;

/**
 * How the woodcut detect scan counts logs that do not stand on soil (field row U5). Every log above
 * a trunk's lowest one sits on another log, so counting those as soil failures made a dense forest
 * read "soilFail 53/65" while its trees were fine. The diagnostic counts only logs that sit on
 * neither soil nor a log; logs stacked on logs are counted apart. Tree selection never read this
 * counter. No Minecraft imports.
 */
final class WoodcutSoilCountPolicy {

    private WoodcutSoilCountPolicy() {
    }

    /** A log whose block below is neither soil nor another log: a real soil failure. */
    static boolean soilFail(boolean belowIsSoil, boolean belowIsLog) {
        return !belowIsSoil && !belowIsLog;
    }

    /**
     * The no-target relocation gate, unchanged from before: every log in range is off soil (a
     * stacked log is off soil too), so there is no grounded trunk to cut here.
     */
    static boolean noLogOnSoil(int soilFail, int stackedLogs, int totalLogs) {
        return totalLogs > 0 && soilFail + stackedLogs >= totalLogs;
    }
}
