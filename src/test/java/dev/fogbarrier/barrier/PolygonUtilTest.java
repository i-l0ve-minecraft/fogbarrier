package dev.fogbarrier.barrier;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PolygonUtilTest {
    private static final List<BarrierPoint> SQUARE = List.of(
            new BarrierPoint(-100, -100),
            new BarrierPoint(100, -100),
            new BarrierPoint(100, 100),
            new BarrierPoint(-100, 100)
    );

    // Concave L-shape: the notch at (60, 60) is OUTSIDE the polygon.
    private static final List<BarrierPoint> L_SHAPE = List.of(
            new BarrierPoint(0, 0),
            new BarrierPoint(100, 0),
            new BarrierPoint(100, 40),
            new BarrierPoint(40, 40),
            new BarrierPoint(40, 100),
            new BarrierPoint(0, 100)
    );

    @Test
    void containsInsideOutsideAndBoundary() {
        assertTrue(PolygonUtil.contains(SQUARE, 0, 0));
        assertTrue(PolygonUtil.contains(SQUARE, 99.9, -99.9));
        assertFalse(PolygonUtil.contains(SQUARE, 100.1, 0));
        assertFalse(PolygonUtil.contains(SQUARE, 0, -101));
        assertTrue(PolygonUtil.contains(SQUARE, 100, 0)); // exactly on edge
        assertTrue(PolygonUtil.contains(SQUARE, -100, 100)); // corner
    }

    @Test
    void containsConcave() {
        assertTrue(PolygonUtil.contains(L_SHAPE, 20, 20));
        assertTrue(PolygonUtil.contains(L_SHAPE, 80, 20));
        assertTrue(PolygonUtil.contains(L_SHAPE, 20, 80));
        assertFalse(PolygonUtil.contains(L_SHAPE, 80, 80)); // notch
        assertFalse(PolygonUtil.contains(L_SHAPE, 41, 41));
    }

    @Test
    void distanceAndArea() {
        assertEquals(10.0, PolygonUtil.distanceToEdge(SQUARE, 90, 0), 1e-9);
        assertEquals(0.0, PolygonUtil.distanceToEdge(SQUARE, 100, 50), 1e-9);
        assertEquals(10.0, PolygonUtil.distanceToEdge(SQUARE, 90, 90), 1e-9);
        assertEquals(40000.0, PolygonUtil.area(SQUARE), 1e-9);
        assertEquals(100 * 40 + 40 * 60, PolygonUtil.area(L_SHAPE), 1e-9);
    }

    @Test
    void simplePolygonValidation() {
        assertTrue(PolygonUtil.isSimple(SQUARE));
        assertTrue(PolygonUtil.isSimple(L_SHAPE));
        assertNull(PolygonUtil.validate(SQUARE, true));
        assertNull(PolygonUtil.validate(List.of(SQUARE.get(0), SQUARE.get(1)), false));
        assertNotNull(PolygonUtil.validate(List.of(SQUARE.get(0), SQUARE.get(1)), true));
        assertNotNull(PolygonUtil.validate(List.of(), true));
        assertNull(PolygonUtil.validate(List.of(), false));

        final List<BarrierPoint> bowtie = List.of(
                new BarrierPoint(0, 0),
                new BarrierPoint(10, 10),
                new BarrierPoint(10, 0),
                new BarrierPoint(0, 10)
        );
        assertFalse(PolygonUtil.isSimple(bowtie));
        assertNotNull(PolygonUtil.validate(bowtie, false));

        final List<BarrierPoint> duplicate = List.of(
                new BarrierPoint(0, 0),
                new BarrierPoint(10, 0),
                new BarrierPoint(10, 10),
                new BarrierPoint(0, 0)
        );
        assertFalse(PolygonUtil.isSimple(duplicate));
    }

    @Test
    void clampInsideSquareAndConcave() {
        final double[] p = PolygonUtil.clampInside(SQUARE, 150, 20, null, null, 0.75);
        assertTrue(PolygonUtil.contains(SQUARE, p[0], p[1]));
        assertTrue(p[0] <= 100 && p[0] > 98, "should be near the nearest edge, got " + p[0]);
        assertEquals(20.0, p[1], 0.01);

        // Outside point near the concave notch must be moved into an actual interior area.
        final double[] q = PolygonUtil.clampInside(L_SHAPE, 60, 60, null, null, 0.75);
        assertTrue(PolygonUtil.contains(L_SHAPE, q[0], q[1]), "not inside: " + q[0] + "," + q[1]);

        // Falling back to a known inside point when no local candidate works should stay inside.
        final double[] r = PolygonUtil.clampInside(SQUARE, 500, 500, 10.0, 10.0, 0.75);
        assertTrue(PolygonUtil.contains(SQUARE, r[0], r[1]));
    }
}
