package net.wcfcarolina13.GameAI.services.construction;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure XZ geometry policy computing the set of block columns occupied by a saved Fortify wall
 * (corner towers, wall perimeter, gatehouse pillars/lintel, berm, stone-lined moat, and the
 * exterior-only moat/clearance band up to {@link #MOAT_EXTERIOR_BAND} blocks outside the hull).
 *
 * <p>Used to exclude a fortification's own masonry, logs, slabs, torches, and exterior moat-bank
 * footing cobblestone from {@code VillageFortificationLayoutService} structure scans during
 * {@code drift}, {@code expand}, and adjacent layout generation (issue #128 item 6). Strictly
 * interior columns are never excluded by the exterior band (keeping {@code DEFAULT_PAD = 0}), and
 * villagers, beds, and POI workstations are never filtered by this set.
 *
 * <p>No {@code net.minecraft.*} imports so this policy can be unit-tested directly under JUnit.
 */
public final class FortifyWallExclusionPolicy {

    /** Maximum superseded hulls retained per fortification across expand/merge cycles. */
    public static final int MAX_PRIOR_HULLS = 16;

    /** Default extra Chebyshev padding around planned fortification columns (0 = exact footprint). */
    public static final int DEFAULT_PAD = 0;

    /** Half-width of each 3x3 corner tower around a hull vertex (matches {@code generateTower}). */
    public static final int TOWER_HALF_EXTENT = 1;

    /**
     * Outward offset along the edge normal covering wall (0), berm (+1), moat inner face/overhang
     * (+2), and moat ditch/floor (+3 for {@code MOAT_WIDTH = 1}, matching {@code generateWallColumn}).
     */
    public static final int MOAT_OUTER_OFFSET = 3;

    /**
     * Exterior-only Chebyshev band radius around wall/vertex columns matching
     * {@code EXTERIOR_CLEAR = 3 + MOAT_WIDTH = 4}. Covers diagonal checkerboard gaps
     * ({@code normal=(±1,±1)}), corner-vertex moat notches, and outer moat-bank footing/escape
     * cobblestone without excluding any strictly interior column inside the hull.
     */
    public static final int MOAT_EXTERIOR_BAND = 4;

    private FortifyWallExclusionPolicy() {}

    /** Packs an XZ coordinate pair into a {@code long} (matches {@code VillageFortificationLayoutService.packXZ}). */
    public static long packXZ(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    /**
     * Returns twice the signed area of the polygon in the (x, z) plane (shoelace formula).
     * Positive for counter-clockwise winding (as produced by {@code computeConvexHull}), negative
     * for clockwise winding, and zero for degenerate/collinear inputs.
     */
    public static long signedAreaDoubled(List<int[]> hullVertices) {
        if (hullVertices == null || hullVertices.size() < 3) {
            return 0L;
        }
        long area2 = 0L;
        int n = hullVertices.size();
        for (int i = 0; i < n; i++) {
            int[] a = hullVertices.get(i);
            int[] b = hullVertices.get((i + 1) % n);
            if (a == null || b == null || a.length < 2 || b.length < 2) {
                return 0L;
            }
            area2 += (long) a[0] * b[1] - (long) b[0] * a[1];
        }
        return area2;
    }

    /**
     * Computes the integer-rounded outward unit normal for edge {@code (x0,z0) -> (x1,z1)}.
     *
     * <p>{@code VillageFortificationLayoutService} assumes CCW hulls produced by
     * {@code computeConvexHull}/{@code expandHull}/{@code mergeHulls} ({@code signedAreaDoubled > 0}),
     * where rotating edge direction {@code (dx, dz)} 90° clockwise gives the outward normal
     * {@code (round(dz/len), round(-dx/len))} (matching {@code generateWallBlocks}).
     * {@code FortifyWallExclusionPolicy} matches that exact formula on CCW hulls and defensively
     * flips the sign when {@code signedAreaDoubled < 0} (CW hulls) so exclusion columns always
     * extend outward away from the village interior.
     */
    public static int[] outwardNormal(int x0, int z0, int x1, int z1, long signedAreaDoubled) {
        double dx = x1 - x0;
        double dz = z1 - z0;
        double len = Math.sqrt(dx * dx + dz * dz);
        if (len < 0.001D) {
            return new int[] {0, 0};
        }
        double sign = signedAreaDoubled < 0L ? -1.0D : 1.0D;
        int nx = (int) Math.round((sign * dz) / len);
        int nz = (int) Math.round((-sign * dx) / len);
        return new int[] {nx, nz};
    }

    /** Bresenham 2D line trace matching {@code VillageFortificationLayoutService.traceEdge}. */
    public static List<int[]> traceEdge(int x0, int z0, int x1, int z1) {
        List<int[]> result = new ArrayList<>();
        int dx = Math.abs(x1 - x0);
        int dz = Math.abs(z1 - z0);
        int sx = x0 < x1 ? 1 : -1;
        int sz = z0 < z1 ? 1 : -1;
        int err = dx - dz;
        int cx = x0;
        int cz = z0;

        while (true) {
            result.add(new int[] {cx, cz});
            if (cx == x1 && cz == z1) {
                break;
            }
            int e2 = 2 * err;
            if (e2 > -dz) {
                err -= dz;
                cx += sx;
            }
            if (e2 < dx) {
                err += dx;
                cz += sz;
            }
        }
        return result;
    }

    /**
     * Returns {@code true} iff {@code (x, z)} lies strictly inside the simple polygon defined by
     * {@code polygon} (convex or concave, CW or CCW). Any point on a vertex or polygon edge
     * segment returns {@code false}. Uses exact integer arithmetic (no floating-point rounding).
     */
    public static boolean pointStrictlyInsidePolygon(List<int[]> polygon, int x, int z) {
        if (polygon == null || polygon.size() < 3) {
            return false;
        }
        int n = polygon.size();
        boolean inside = false;
        for (int i = 0, j = n - 1; i < n; j = i++) {
            int[] a = polygon.get(j);
            int[] b = polygon.get(i);
            if (a == null || b == null || a.length < 2 || b.length < 2) {
                return false;
            }
            int x1 = a[0];
            int z1 = a[1];
            int x2 = b[0];
            int z2 = b[1];

            // Boundary check: any point on vertex or edge segment is NOT strictly inside.
            long cross = (long) (x2 - x1) * (z - z1) - (long) (z2 - z1) * (x - x1);
            if (cross == 0L
                    && x >= Math.min(x1, x2) && x <= Math.max(x1, x2)
                    && z >= Math.min(z1, z2) && z <= Math.max(z1, z2)) {
                return false;
            }

            // Half-open horizontal ray cast toward +X using exact long cross-multiplication.
            if ((z1 > z) != (z2 > z)) {
                long dz = (long) z2 - z1;
                long lhs = (long) (x - x1) * dz;
                long rhs = (long) (z - z1) * (x2 - x1);
                boolean crosses = dz > 0L ? (lhs < rhs) : (lhs > rhs);
                if (crosses) {
                    inside = !inside;
                }
            }
        }
        return inside;
    }

    /**
     * Computes the packed XZ columns occupied by a single saved fortification hull.
     * Covers every 3x3 corner tower, traced wall perimeter, gatehouse pillars and lintel, and an
     * exterior-only Chebyshev band of radius {@link #MOAT_EXTERIOR_BAND} (never excluding strictly
     * interior columns inside the hull), optionally widened by Chebyshev radius {@code pad}.
     */
    public static Set<Long> excludedColumnsForHull(List<int[]> hullVertices, int pad) {
        if (hullVertices == null || hullVertices.size() < 3) {
            return Set.of();
        }
        List<int[]> valid = new ArrayList<>(hullVertices.size());
        for (int[] v : hullVertices) {
            if (v != null && v.length >= 2) {
                valid.add(v);
            }
        }
        if (valid.size() < 3) {
            return Set.of();
        }

        int effectivePad = Math.max(0, pad);
        Set<Long> excluded = new HashSet<>();
        addHullColumns(valid, effectivePad, excluded);
        return Collections.unmodifiableSet(excluded);
    }

    /**
     * Appends {@code supersededHull} to {@code existingPriorHulls} for retention across expand/merge
     * cycles. Null/invalid hulls (fewer than 3 valid {@code [x,z]} pairs) are ignored, exact
     * duplicates are skipped, vertex arrays are defensively copied, and when the result exceeds
     * {@code maxHistory} the oldest entries are dropped first.
     */
    public static List<List<int[]>> appendPriorHull(List<List<int[]>> existingPriorHulls,
                                                    List<int[]> supersededHull,
                                                    int maxHistory) {
        if (maxHistory <= 0) {
            return List.of();
        }
        List<List<int[]>> result = new ArrayList<>();
        if (existingPriorHulls != null) {
            for (List<int[]> prior : existingPriorHulls) {
                List<int[]> sanitized = sanitizeHull(prior);
                if (sanitized != null && !containsExactHull(result, sanitized)) {
                    result.add(sanitized);
                }
            }
        }
        List<int[]> added = sanitizeHull(supersededHull);
        if (added != null && !containsExactHull(result, added)) {
            result.add(added);
        }
        if (result.size() > maxHistory) {
            result = new ArrayList<>(result.subList(result.size() - maxHistory, result.size()));
        }
        return result.isEmpty() ? List.of() : Collections.unmodifiableList(result);
    }

    private static List<int[]> sanitizeHull(List<int[]> hull) {
        if (hull == null || hull.size() < 3) {
            return null;
        }
        List<int[]> copy = new ArrayList<>(hull.size());
        for (int[] pair : hull) {
            if (pair != null && pair.length >= 2) {
                copy.add(new int[] {pair[0], pair[1]});
            }
        }
        return copy.size() >= 3 ? copy : null;
    }

    private static boolean containsExactHull(List<List<int[]>> hulls, List<int[]> candidate) {
        for (List<int[]> existing : hulls) {
            if (hullsEqualExact(existing, candidate)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hullsEqualExact(List<int[]> a, List<int[]> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            int[] pa = a.get(i);
            int[] pb = b.get(i);
            if (pa[0] != pb[0] || pa[1] != pb[1]) {
                return false;
            }
        }
        return true;
    }

    /** Unions {@link #excludedColumnsForHull(List, int)} across multiple saved hulls. */
    public static Set<Long> excludedColumnsForHulls(Collection<List<int[]>> hulls, int pad) {
        if (hulls == null || hulls.isEmpty()) {
            return Set.of();
        }
        int effectivePad = Math.max(0, pad);
        Set<Long> excluded = new HashSet<>();
        for (List<int[]> hull : hulls) {
            if (hull == null || hull.size() < 3) {
                continue;
            }
            List<int[]> valid = new ArrayList<>(hull.size());
            for (int[] v : hull) {
                if (v != null && v.length >= 2) {
                    valid.add(v);
                }
            }
            if (valid.size() >= 3) {
                addHullColumns(valid, effectivePad, excluded);
            }
        }
        return excluded.isEmpty() ? Set.of() : Collections.unmodifiableSet(excluded);
    }

    private static void addHullColumns(List<int[]> hull, int pad, Set<Long> out) {
        int n = hull.size();
        long area2 = signedAreaDoubled(hull);
        // VillageFortificationLayoutService produces CCW hulls (area2 > 0). If a caller passes a
        // CW hull (area2 < 0), reverse a local copy to canonical CCW so outward normals, Bresenham
        // traces, and gatehouse indices match the CCW hull identically.
        List<int[]> ordered = hull;
        if (area2 < 0L) {
            ordered = new ArrayList<>(hull);
            Collections.reverse(ordered);
            area2 = -area2;
        }

        // Identify gatehouse edge (longest edge, first wins on tie — matches generateWallBlocks).
        int longestEdgeIdx = 0;
        double longestLen = 0.0D;
        for (int i = 0; i < n; i++) {
            int[] a = ordered.get(i);
            int[] b = ordered.get((i + 1) % n);
            double len = Math.hypot(b[0] - a[0], b[1] - a[1]);
            if (len > longestLen) {
                longestLen = len;
                longestEdgeIdx = i;
            }
        }

        // 3x3 corner tower footprint at every hull vertex, plus exterior-only moat/clearance band.
        int exteriorRadius = MOAT_EXTERIOR_BAND + pad;
        for (int[] v : ordered) {
            for (int dx = -TOWER_HALF_EXTENT; dx <= TOWER_HALF_EXTENT; dx++) {
                for (int dz = -TOWER_HALF_EXTENT; dz <= TOWER_HALF_EXTENT; dz++) {
                    addWithPad(v[0] + dx, v[1] + dz, pad, out);
                }
            }
            addExteriorBand(ordered, v[0], v[1], exteriorRadius, out);
        }

        // Wall, gatehouse, and exterior moat/clearance band for every edge.
        for (int i = 0; i < n; i++) {
            int[] start = ordered.get(i);
            int[] end = ordered.get((i + 1) % n);
            List<int[]> traced = traceEdge(start[0], start[1], end[0], end[1]);

            // Include every traced wall column (offset 0) and its exterior-only Chebyshev band
            // (gated by !pointStrictlyInsidePolygon so strictly interior columns stay unexcluded).
            for (int[] pt : traced) {
                addWithPad(pt[0], pt[1], pad, out);
                addExteriorBand(ordered, pt[0], pt[1], exteriorRadius, out);
            }

            int startIdx = Math.min(2, traced.size());
            int endIdx = Math.max(startIdx, traced.size() - 2);

            if (i == longestEdgeIdx && traced.size() >= 9) {
                int mid = traced.size() / 2;
                int gateStart = mid - 1;
                int gateEnd = mid + 2;
                if (gateStart >= startIdx && gateEnd < endIdx) {
                    int[] leftPillar = traced.get(gateStart);
                    int[] rightPillar = traced.get(gateEnd);
                    // Fresh Bresenham trace for gatehouse lintel matches generateGatehouse exactly.
                    for (int[] lp : traceEdge(leftPillar[0], leftPillar[1], rightPillar[0], rightPillar[1])) {
                        addWithPad(lp[0], lp[1], pad, out);
                        addExteriorBand(ordered, lp[0], lp[1], exteriorRadius, out);
                    }
                }
            }
        }
    }

    /**
     * Adds every column within Chebyshev radius {@code radius} of {@code (px, pz)} that is NOT
     * strictly inside {@code polygon}. Closes diagonal checkerboard gaps, corner-vertex moat
     * notches, and outer moat-bank footing blocks while leaving interior columns untouched.
     */
    private static void addExteriorBand(List<int[]> polygon, int px, int pz, int radius, Set<Long> out) {
        for (int dx = -radius; dx <= radius; dx++) {
            int cx = px + dx;
            for (int dz = -radius; dz <= radius; dz++) {
                int cz = pz + dz;
                if (!pointStrictlyInsidePolygon(polygon, cx, cz)) {
                    out.add(packXZ(cx, cz));
                }
            }
        }
    }

    private static void addWithPad(int x, int z, int pad, Set<Long> out) {
        if (pad <= 0) {
            out.add(packXZ(x, z));
            return;
        }
        for (int dx = -pad; dx <= pad; dx++) {
            for (int dz = -pad; dz <= pad; dz++) {
                out.add(packXZ(x + dx, z + dz));
            }
        }
    }
}
