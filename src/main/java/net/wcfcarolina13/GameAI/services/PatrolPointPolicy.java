package net.wcfcarolina13.GameAI.services;

/**
 * Patrol point choice (1.1.311, pit fall lane). A patrol may pick points below its centre
 * (Bradley's pick 2026-11-08: patrol judges drops from where it stands), so on a slope it walks
 * down to them. A point on the floor of a hole is different: the sandbox patrol picked the floor
 * of a 3-deep pit beside its centre and walked in on purpose. A point counts as in a hole when it
 * is two or more blocks below where the bot stands and two or more of its four sides are walls
 * two blocks high, which a bot cannot jump up (a jump clears about 1.25 blocks). A point at the
 * foot of a straight cliff (one such side), and a tunnel, corridor or room at the bot's own level
 * (not below it), stay allowed.
 */
public final class PatrolPointPolicy {

    /** Two-high walls around a point at which it can count as a hole. */
    public static final int HOLE_WALLS = 2;

    /** How far below the bot's feet a point must be to count as a hole. */
    public static final int HOLE_DEPTH = 2;

    /** Points in a hole skipped in a row before the patrol walks back to its centre instead. */
    public static final int MAX_HOLE_REROLLS = 6;

    private PatrolPointPolicy() {}

    /**
     * @param twoHighWalls sides (of four) whose feet and head cells both block movement
     * @param pointFeetY   the feet level the point would be stood at
     * @param botFeetY     the bot's own feet level
     */
    public static boolean isHole(int twoHighWalls, int pointFeetY, int botFeetY) {
        return twoHighWalls >= HOLE_WALLS && botFeetY - pointFeetY >= HOLE_DEPTH;
    }

    /** After this many hole points in a row the patrol takes its centre as the next point. */
    public static boolean fallBackToCentre(int missesInARow) {
        return missesInARow >= MAX_HOLE_REROLLS;
    }
}
