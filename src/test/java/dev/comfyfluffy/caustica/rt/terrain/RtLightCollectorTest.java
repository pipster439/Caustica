package dev.comfyfluffy.caustica.rt.terrain;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

final class RtLightCollectorTest {
    @Test
    void mergesContiguousCoplanarPoolWithinExtentCapAndConservesPower() {
        List<RtLightCollector.CoplanarRect> input = new ArrayList<>();
        // 8x8 coplanar +Y lava pool at y = 5.889: 64 quads -> four 4x4 merged area lights.
        for (int z = 0; z < 8; z++) {
            for (int x = 0; x < 8; x++) {
                input.add(new RtLightCollector.CoplanarRect(
                        2, 10, 5.888889f,
                        x, x + 1.0f, z, z + 1.0f,
                        120.0f, 45.0f, 12.0f));
            }
        }
        List<RtLightCollector.CoplanarRect> merged = RtLightCollector.mergeCoplanarRects(input);
        assertEquals(4, merged.size());
        float totalArea = 0.0f;
        float totalPowerR = 0.0f;
        for (RtLightCollector.CoplanarRect r : merged) {
            assertEquals(4.0f, r.uMax - r.uMin, 1.0e-4f);
            assertEquals(4.0f, r.vMax - r.vMin, 1.0e-4f);
            assertEquals(16.0f, r.area, 1.0e-4f);
            totalArea += r.area;
            totalPowerR += r.area * r.leR;
        }
        assertEquals(64.0f, totalArea, 1.0e-4f);
        assertEquals(64.0f * 120.0f, totalPowerR, 1.0e-2f);
    }

    @Test
    void separatesDifferentMaterialsColorsPlanesAndNormals() {
        List<RtLightCollector.CoplanarRect> input = List.of(
                // Glowstone +Y at y=1, x=[0..1], z=[0..1]
                new RtLightCollector.CoplanarRect(2, 10, 1.0f, 0f, 1f, 0f, 1f, 100f, 80f, 20f),
                // Adjacent glowstone +Y at y=1, x=[1..2], z=[0..1] -> merges with first
                new RtLightCollector.CoplanarRect(2, 10, 1.0f, 1f, 2f, 0f, 1f, 100f, 80f, 20f),
                // Adjacent sea lantern (different materialId) -> must NOT merge
                new RtLightCollector.CoplanarRect(2, 11, 1.0f, 2f, 3f, 0f, 1f, 40f, 90f, 110f),
                // Same materialId, different plane -> must NOT merge
                new RtLightCollector.CoplanarRect(2, 10, 2.0f, 0f, 1f, 0f, 1f, 100f, 80f, 20f),
                // Same materialId, opposite normal (-Y) -> must NOT merge
                new RtLightCollector.CoplanarRect(3, 10, 1.0f, 0f, 1f, 0f, 1f, 100f, 80f, 20f)
        );
        List<RtLightCollector.CoplanarRect> merged = RtLightCollector.mergeCoplanarRects(input);
        assertEquals(4, merged.size());
    }

    @Test
    void buildsCoplanarRectOnlyForAxisAlignedQuads() {
        RtLightCollector.CoplanarRect aligned = RtLightCollector.tryBuildCoplanarRect(
                2.5f, 3.0f, 4.5f, 1.0f,
                0.0f, 1.0f, 0.0f, 7,
                0.5f, 0.0f, 0.0f,
                0.0f, 0.0f, 0.5f,
                50.0f, 40.0f, 10.0f);
        assertNotNull(aligned);
        assertEquals(2, aligned.faceDir);
        assertEquals(2.0f, aligned.uMin, 1.0e-5f);
        assertEquals(3.0f, aligned.uMax, 1.0e-5f);
        assertEquals(4.0f, aligned.vMin, 1.0e-5f);
        assertEquals(5.0f, aligned.vMax, 1.0e-5f);

        // Tilted quad (e.g. torch flame / sloped fluid) must stay unmerged.
        RtLightCollector.CoplanarRect tilted = RtLightCollector.tryBuildCoplanarRect(
                2.5f, 3.0f, 4.5f, 1.0f,
                0.0f, 0.7071f, 0.7071f, 7,
                0.5f, 0.0f, 0.0f,
                0.0f, 0.3535f, -0.3535f,
                50.0f, 40.0f, 10.0f);
        assertNull(tilted);

        // Small skewed quad must be rejected by relative area tolerance rather than passing a 1.0 floor.
        RtLightCollector.CoplanarRect skewedSmall = RtLightCollector.tryBuildCoplanarRect(
                0.5f, 0.5f, 0.5f, 0.01f,
                0.0f, 1.0f, 0.0f, 7,
                0.05f, 0.0f, 0.0f,
                0.0f, 0.0f, 0.08f,
                50.0f, 40.0f, 10.0f);
        assertNull(skewedSmall);
    }

    @Test
    void mergesEighthBlockAlignedQuadsAndConservesPowerAcrossSubMillimeterOverlap() {
        // 1/8-block coordinates (0.125, 0.375) with tiny float jitter must land in the same key
        // bucket and conserve exact total power against the emitted geometric area.
        RtLightCollector.CoplanarRect a = new RtLightCollector.CoplanarRect(
                2, 5, 1.1249999f,
                0.0f, 1.0005f, 0.1249999f, 0.8750001f,
                100.0f, 60.0f, 20.0f);
        RtLightCollector.CoplanarRect b = new RtLightCollector.CoplanarRect(
                2, 5, 1.1250001f,
                1.0f, 2.0f, 0.1250001f, 0.8749999f,
                100.0f, 60.0f, 20.0f);
        float expectedPowerR = a.area * a.leR + b.area * b.leR;

        List<RtLightCollector.CoplanarRect> merged = RtLightCollector.mergeCoplanarRects(List.of(a, b));
        assertEquals(1, merged.size());
        RtLightCollector.CoplanarRect r = merged.get(0);
        float geomArea = (r.uMax - r.uMin) * (r.vMax - r.vMin);
        assertEquals(geomArea, r.area, 1.0e-5f);
        assertEquals(expectedPowerR, geomArea * r.leR, 1.0e-3f);
    }
}
