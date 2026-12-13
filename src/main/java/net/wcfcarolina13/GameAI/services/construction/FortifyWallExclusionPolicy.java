package net.wcfcarolina13.GameAI.services.construction;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure XZ geometry policy computing the set of block columns occupied by a saved Fortify wall
 * (corner towers, wall perimeter, gatehouse pillars/lintel, berm, and stone-lined moat).
 *
 * <p>Used to exclude a fortification's own masonry, logs, slabs, and torches from
 * {@code VillageFortificationLayoutService} structure scans during {@code drift}, {@code expand},
 * and adjacent layout generation (issue #128 item 6). Villagers, beds, and POI workstations are
 * never filtered by this set.
 *
 * <p>No {@code net.minecraft.*} imports so this policy can be unit-tested directly under JUnit.
 */
public final class FortifyWallExclusionPolicy {

    /** Default extra Chebyshev padding around planned fortification columns (0 = exact footprint). */
    public static final int DEFAULT_PAD = 0;

    /** Half-width of each 3x3 corner tower around a hull vertex (matches {@code generateTower}). */
    public static final int TOWER_HALF_EXTENT = 1;

    /**
     * Outward offset along the edge normal covering wall (0), berm (+1), moat inner face/overhang
     * (+2), and moat ditch/floor (+3 for {@code MOAT_WIDTH = 1}, matching {@code generateWallColumn}).
     */
    public static final int MOAT_OUTER_OFFSET = 3;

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
     * Computes the integer-rounded outward unit normal for edge {@code (x0,z0) -> (x1,z1)},
     * matching {@code VillageFortificationLayoutService.generateWallBlocks} for CCW hulls
     * ({@code signedAreaDoubled >= 0}) and flipping sign for CW hulls ({@code signedAreaDoubled < 0})
     * so the normal always points away from the interior.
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
     * Computes the packed XZ columns occupied by a single saved fortification hull.
     * Covers every 3x3 corner tower, traced wall perimeter, gatehouse pillars and lintel, berm,
     * and moat lining/floor band (+0..+3 along each edge's outward normal), optionally widened
     * by Chebyshev radius {@code pad}.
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

        // Identify gatehouse edge (longest edge, first wins on tie — matches generateWallBlocks).
        int longestEdgeIdx = 0;
        double longestLen = 0.0D;
        for (int i = 0; i < n; i++) {
            int[] a = hull.get(i);
            int[] b = hull.get((i + 1) % n);
            double len = Math.hypot(b[0] - a[0], b[1] - a[1]);
            if (len > longestLen) {
                longestLen = len;
                longestEdgeIdx = i;
            }
        }

        // 3x3 corner tower footprint at every hull vertex.
        for (int[] v : hull) {
            for (int dx = -TOWER_HALF_EXTENT; dx <= TOWER_HALF_EXTENT; dx++) {
                for (int dz = -TOWER_HALF_EXTENT; dz <= TOWER_HALF_EXTENT; dz++) {
                    addWithPad(v[0] + dx, v[1] + dz, pad, out);
                }
            }
        }

        // Wall, gatehouse, berm, and moat columns for every edge.
        for (int i = 0; i < n; i++) {
            int[] start = hull.get(i);
            int[] end = hull.get((i + 1) % n);
            List<int[]> traced = traceEdge(start[0], start[1], end[0], end[1]);
            int[] normal = outwardNormal(start[0], start[1], end[0], end[1], area2);

            // Always include the full traced wall line (offset 0) so diagonal tower junctions have no gap.
            for (int[] pt : traced) {
                addWithPad(pt[0], pt[1], pad, out);
            }

            int startIdx = Math.min(2, traced.size());
            int endIdx = Math.max(startIdx, traced.size() - 2);

            if (i == longestEdgeIdx && traced.size() >= 9) {
                int mid = traced.size() / 2;
                int gateStart = mid - 1;
                int gateEnd = mid + 2;

                for (int j = startIdx; j < gateStart && j < endIdx; j++) {
                    addWallAndMoatBand(traced.get(j), normal, pad, out);
                }
                if (gateStart >= startIdx && gateEnd < endIdx) {
                    int[] leftPillar = traced.get(gateStart);
                    int[] rightPillar = traced.get(gateEnd);
                    // Fresh Bresenham trace for gatehouse lintel matches generateGatehouse exactly.
                    for (int[] lp : traceEdge(leftPillar[0], leftPillar[1], rightPillar[0], rightPillar[1])) {
                        addWithPad(lp[0], lp[1], pad, out);
                    }
                }
                for (int j = gateEnd + 1; j < endIdx; j++) {
                    addWallAndMoatBand(traced.get(j), normal, pad, out);
                }
            } else {
                for (int j = startIdx; j < endIdx; j++) {
                    addWallAndMoatBand(traced.get(j), normal, pad, out);
                }
            }
        }
    }

    private static void addWallAndMoatBand(int[] pt, int[] normal, int pad, Set<Long> out) {
        for (int off = 0; off <= MOAT_OUTER_OFFSET; off++) {
            addWithPad(pt[0] + normal[0] * off, pt[1] + normal[1] * off, pad, out);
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
