package dev.comfyfluffy.caustica.rt.terrain;

import net.minecraft.core.Direction;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ConnectedTexturesTest {
    @Test
    void patternMatchingSupportsPathNamespaceAndWildcards() {
        List<String> defaults = List.of("minecraft:glass", "*_glass", "minecraft:bookshelf",
                "minecraft:sea_lantern", "minecraft:redstone_lamp", "minecraft:glowstone",
                "minecraft:shroomlight", "minecraft:copper_bulb", "*_froglight");
        assertTrue(ConnectedTextures.matchesAny("minecraft:glass", defaults));
        assertTrue(ConnectedTextures.matchesAny("minecraft:white_stained_glass", defaults));
        assertTrue(ConnectedTextures.matchesAny("mymod:clear_glass", defaults));
        assertTrue(ConnectedTextures.matchesAny("minecraft:bookshelf", defaults));
        assertTrue(ConnectedTextures.matchesAny("minecraft:ochre_froglight", defaults));
        assertFalse(ConnectedTextures.matchesAny("minecraft:glass_pane", defaults));
        assertFalse(ConnectedTextures.matchesAny("minecraft:stone", defaults));
        assertTrue(ConnectedTextures.matchesPattern("minecraft:bookshelf", "bookshelf"));
        assertTrue(ConnectedTextures.matchesPattern("minecraft:glowstone", "minecraft:glow*"));
        assertTrue(ConnectedTextures.matchesPattern("minecraft:glowstone", "*stone"));
        assertTrue(ConnectedTextures.matchesPattern("minecraft:glowstone", "*"));
        assertTrue(ConnectedTextures.matchesPattern("minecraft:redstone_lamp", "*stone*"));
        assertFalse(ConnectedTextures.matchesPattern("minecraft:bookshelf", "minecraft:stone"));
        assertFalse(ConnectedTextures.matchesPattern(null, "*_glass"));
    }

    @Test
    void faceAxesMapToTangentsAndNeighborDirections() {
        assertEquals(1, ConnectedTextures.tangentA(0));
        assertEquals(2, ConnectedTextures.tangentB(0));
        assertEquals(0, ConnectedTextures.tangentA(1));
        assertEquals(2, ConnectedTextures.tangentB(1));
        assertEquals(0, ConnectedTextures.tangentA(2));
        assertEquals(1, ConnectedTextures.tangentB(2));
        assertEquals(Direction.EAST, ConnectedTextures.directionFor(0, true));
        assertEquals(Direction.WEST, ConnectedTextures.directionFor(0, false));
        assertEquals(Direction.UP, ConnectedTextures.directionFor(1, true));
        assertEquals(Direction.DOWN, ConnectedTextures.directionFor(1, false));
        assertEquals(Direction.SOUTH, ConnectedTextures.directionFor(2, true));
        assertEquals(Direction.NORTH, ConnectedTextures.directionFor(2, false));
        assertEquals(2, ConnectedTextures.dominantFaceAxis(0.01f, -0.02f, 0.99f));
        assertEquals(1, ConnectedTextures.dominantFaceAxis(0.1f, -0.95f, 0.2f));
        assertEquals(0, ConnectedTextures.dominantFaceAxis(0.98f, 0.1f, -0.1f));
    }

    @Test
    void connectedEdgesCropOneTexelInward() {
        float[] local = {
                0, 0, 1,
                1, 0, 1,
                1, 1, 1,
                0, 1, 1
        };
        float[] uv = {
                0, 0,
                1, 0,
                1, 1,
                0, 1
        };
        ConnectedTextures.insetConnectedEdges(local, uv, 0, 1,
                false, true, false, false, 16, 16, 1.0f);
        assertArrayEquals(new float[]{0, 0, 15f / 16f, 0, 15f / 16f, 1, 0, 1}, uv, 1.0e-6f);
    }

    @Test
    void bothConnectedEdgesCropBothSides() {
        float[] local = {
                0, 0, 1,
                1, 0, 1,
                1, 1, 1,
                0, 1, 1
        };
        float[] uv = {
                0, 0,
                1, 0,
                1, 1,
                0, 1
        };
        ConnectedTextures.insetConnectedEdges(local, uv, 0, 1,
                true, true, true, true, 16, 16, 1.0f);
        assertArrayEquals(new float[]{
                1f / 16f, 1f / 16f,
                15f / 16f, 1f / 16f,
                15f / 16f, 15f / 16f,
                1f / 16f, 15f / 16f
        }, uv, 1.0e-6f);
    }

    @Test
    void flippedUvInsetStaysInsideTheSprite() {
        float[] local = {
                0, 0, 1,
                1, 0, 1,
                1, 1, 1,
                0, 1, 1
        };
        // Reversed U mapping: local X=1 edge is at u=0.
        float[] uv = {
                1, 0,
                0, 0,
                0, 1,
                1, 1
        };
        ConnectedTextures.insetConnectedEdges(local, uv, 0, 1,
                false, true, false, false, 16, 16, 1.0f);
        assertArrayEquals(new float[]{
                1, 0,
                1f / 16f, 0,
                1f / 16f, 1,
                1, 1
        }, uv, 1.0e-6f);
    }

    @Test
    void higherResolutionSpriteUsesItsOwnTexelWidth() {
        float[] local = {
                0, 0, 1,
                1, 0, 1,
                1, 1, 1,
                0, 1, 1
        };
        float[] uv = {
                0, 0,
                1, 0,
                1, 1,
                0, 1
        };
        ConnectedTextures.insetConnectedEdges(local, uv, 0, 1,
                true, false, false, false, 32, 32, 1.0f);
        assertArrayEquals(new float[]{
                1f / 32f, 0,
                1, 0,
                1, 1,
                1f / 32f, 1
        }, uv, 1.0e-6f);
    }

    @Test
    void rotatedUvCropsAlongEachEdgeDirection() {
        float[] local = {
                0, 0, 1,
                1, 0, 1,
                1, 1, 1,
                0, 1, 1
        };
        // 90-degree rotation: local X maps to -V, local Y maps to +U.
        float[] uv = {
                0, 1,
                0, 0,
                1, 0,
                1, 1
        };
        ConnectedTextures.insetConnectedEdges(local, uv, 0, 1,
                false, true, false, true, 16, 16, 1.0f);
        float inset = 1f / 16f;
        assertArrayEquals(new float[]{
                0, 1,
                0, inset,
                1 - inset, inset,
                1 - inset, 1
        }, uv, 1.0e-6f);
    }

    @Test
    void unconnectedQuadLeavesUvsUntouched() {
        float[] local = {
                0, 0, 1,
                1, 0, 1,
                1, 1, 1,
                0, 1, 1
        };
        float[] uv = {
                0, 0,
                1, 0,
                1, 1,
                0, 1
        };
        ConnectedTextures.insetConnectedEdges(local, uv, 0, 1,
                false, false, false, false, 16, 16, 1.0f);
        assertArrayEquals(new float[]{0, 0, 1, 0, 1, 1, 0, 1}, uv, 1.0e-6f);
    }
}
