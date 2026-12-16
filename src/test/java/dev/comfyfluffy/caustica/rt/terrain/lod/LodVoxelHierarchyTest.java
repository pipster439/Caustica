package dev.comfyfluffy.caustica.rt.terrain.lod;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LodVoxelHierarchyTest {
    private static final LodVoxelMaterial STONE = LodVoxelMaterial.of(0x808080, 0x707070, 0, 200, 0, 0);
    private static final LodVoxelMaterial DIRT = LodVoxelMaterial.of(0x705030, 0x604020, 0, 230, 0, 0);
    private static final LodVoxelMaterial WATER = LodVoxelMaterial.of(0x204080, 0x204080,
            LodVoxelMaterial.FLAG_WATER, 10, 0, 0);
    private static final LodVoxelMaterial LAVA = LodVoxelMaterial.of(0xD94A00, 0xD94A00,
            LodVoxelMaterial.FLAG_LAVA | LodVoxelMaterial.FLAG_EMISSIVE, 100, 0, 2000);

    @Test
    void downsamplingMergesAverageMaterialsAcrossTwoByTwoByTwo() {
        LodVoxelMaterial a = LodVoxelMaterial.of(0x204060, 0x102030,
                LodVoxelMaterial.FLAG_EMISSIVE, 100, 50, 1000);
        LodVoxelMaterial b = LodVoxelMaterial.of(0x406080, 0x304050,
                LodVoxelMaterial.FLAG_EMISSIVE, 200, 150, 2000);
        LodVoxelHierarchy.Builder builder = new LodVoxelHierarchy.Builder(1);
        for (int y = 0; y < 2; y++) {
            for (int z = 0; z < 2; z++) {
                builder.setBlock(0, y, z, a);
                builder.setBlock(1, y, z, b);
            }
        }
        LodVoxelHierarchy hierarchy = builder.build();

        assertEquals(LodVoxelHierarchy.KIND_OPAQUE, hierarchy.kindAt(1, 0, 0, 0));
        LodVoxelMaterial level1 = hierarchy.materialAt(1, 0, 0, 0);
        assertNotNull(level1);
        assertEquals(0x305070, level1.albedo());
        assertEquals(0x203040, level1.sideAlbedo());
        assertEquals(150, level1.roughnessQ());
        assertEquals(100, level1.metalnessQ());
        assertEquals(1500, level1.emissionQ());
        assertEquals(LodVoxelMaterial.FLAG_EMISSIVE, level1.flags());

        LodVoxelMaterial level2 = hierarchy.materialAt(2, 0, 0, 0);
        assertNotNull(level2);
        assertEquals(level1, level2);
        assertEquals(level1, hierarchy.materialAt(3, 0, 0, 0));
        assertEquals(level1, hierarchy.materialAt(4, 0, 0, 0));
    }

    @Test
    void mergeAveragesOnlyOccupiedChildrenWithRounding() {
        LodVoxelMaterial a = LodVoxelMaterial.of(0x102030, 0x0A0B0C, 0, 10, 20, 100);
        LodVoxelMaterial b = LodVoxelMaterial.of(0x506070, 0x4A4B4C, 0, 250, 240, 900);
        LodVoxelHierarchy.Builder builder = new LodVoxelHierarchy.Builder(1);
        builder.setBlock(0, 0, 0, a);
        for (int i = 1; i < 8; i++) {
            builder.setBlock(i & 1, (i >> 1) & 1, (i >> 2) & 1, b);
        }
        LodVoxelHierarchy hierarchy = builder.build();

        LodVoxelMaterial merged = hierarchy.materialAt(1, 0, 0, 0);
        assertNotNull(merged);
        // Upper layer (dy == 1) consists solely of `b`, so top albedo preserves the visible crust
        // while side albedo and shading attributes average across all eight occupied children.
        assertEquals(b.albedo(), merged.albedo());
        int sr = (0x0A + 7 * 0x4A + 4) / 8;
        int sg = (0x0B + 7 * 0x4B + 4) / 8;
        int sb = (0x0C + 7 * 0x4C + 4) / 8;
        assertEquals((sr << 16) | (sg << 8) | sb, merged.sideAlbedo());
        assertEquals((10 + 7 * 250 + 4) / 8, merged.roughnessQ());
        assertEquals((20 + 7 * 240 + 4) / 8, merged.metalnessQ());
        assertEquals((100 + 7 * 900 + 4) / 8, merged.emissionQ());
        assertEquals(LodVoxelMaterial.FLAG_EMISSIVE, merged.flags());
    }

    @Test
    void downsamplingPreservesTopCrustAlbedoOverSubsurfaceLayers() {
        LodVoxelMaterial grass = LodVoxelMaterial.of(0x28A030, 0x604020, 0, 220, 0, 0);
        LodVoxelHierarchy.Builder builder = new LodVoxelHierarchy.Builder(1);
        builder.fill(0, 0, 0, 15, 6, 15, STONE);
        builder.fill(0, 7, 0, 15, 7, 15, grass);
        LodVoxelHierarchy hierarchy = builder.build();

        assertEquals(grass.albedo(), hierarchy.materialAt(1, 0, 3, 0).albedo());
        assertEquals(grass.albedo(), hierarchy.materialAt(2, 0, 1, 0).albedo());
        assertEquals(grass.albedo(), hierarchy.materialAt(3, 0, 0, 0).albedo());
        assertTrue(hierarchy.materialAt(1, 0, 3, 0).sideAlbedo() != grass.albedo());
    }

    @Test
    void waterMajorityAndLavaDominancePreserveFlags() {
        LodVoxelHierarchy.Builder waterBuilder = new LodVoxelHierarchy.Builder(1);
        int index = 0;
        for (int y = 0; y < 2; y++) {
            for (int z = 0; z < 2; z++) {
                for (int x = 0; x < 2; x++) {
                    waterBuilder.setBlock(x, y, z, index < 5 ? WATER : STONE);
                    index++;
                }
            }
        }
        LodVoxelHierarchy water = waterBuilder.build();
        assertEquals(LodVoxelHierarchy.KIND_WATER, water.kindAt(1, 0, 0, 0));
        LodVoxelMaterial waterMaterial = water.materialAt(1, 0, 0, 0);
        assertNotNull(waterMaterial);
        assertEquals(LodVoxelMaterial.FLAG_WATER, waterMaterial.flags());
        assertEquals(0x204080, waterMaterial.albedo());
        assertEquals(0x204080, waterMaterial.sideAlbedo());
        assertEquals(10, waterMaterial.roughnessQ());
        assertEquals(0, waterMaterial.metalnessQ());
        assertEquals(0, waterMaterial.emissionQ());

        LodVoxelHierarchy.Builder tieBuilder = new LodVoxelHierarchy.Builder(1);
        index = 0;
        for (int y = 0; y < 2; y++) {
            for (int z = 0; z < 2; z++) {
                for (int x = 0; x < 2; x++) {
                    tieBuilder.setBlock(x, y, z, index < 4 ? WATER : STONE);
                    index++;
                }
            }
        }
        assertEquals(LodVoxelHierarchy.KIND_WATER, tieBuilder.build().kindAt(1, 0, 0, 0));

        LodVoxelHierarchy.Builder opaqueBuilder = new LodVoxelHierarchy.Builder(1);
        index = 0;
        for (int y = 0; y < 2; y++) {
            for (int z = 0; z < 2; z++) {
                for (int x = 0; x < 2; x++) {
                    opaqueBuilder.setBlock(x, y, z, index < 3 ? WATER : STONE);
                    index++;
                }
            }
        }
        LodVoxelHierarchy opaque = opaqueBuilder.build();
        assertEquals(LodVoxelHierarchy.KIND_OPAQUE, opaque.kindAt(1, 0, 0, 0));
        LodVoxelMaterial opaqueMaterial = opaque.materialAt(1, 0, 0, 0);
        assertNotNull(opaqueMaterial);
        assertEquals(0, opaqueMaterial.flags() & LodVoxelMaterial.FLAG_WATER);
        assertEquals(0x808080, opaqueMaterial.albedo());
        assertEquals(200, opaqueMaterial.roughnessQ());

        LodVoxelHierarchy.Builder lavaBuilder = new LodVoxelHierarchy.Builder(1);
        index = 0;
        for (int y = 0; y < 2; y++) {
            for (int z = 0; z < 2; z++) {
                for (int x = 0; x < 2; x++) {
                    lavaBuilder.setBlock(x, y, z, index < 5 ? LAVA : STONE);
                    index++;
                }
            }
        }
        LodVoxelHierarchy lava = lavaBuilder.build();
        assertEquals(LodVoxelHierarchy.KIND_LAVA, lava.kindAt(1, 0, 0, 0));
        LodVoxelMaterial lavaMaterial = lava.materialAt(1, 0, 0, 0);
        assertNotNull(lavaMaterial);
        assertEquals(LodVoxelMaterial.FLAG_LAVA | LodVoxelMaterial.FLAG_EMISSIVE,
                lavaMaterial.flags());
        assertEquals((5 * 2000 + 4) / 8, lavaMaterial.emissionQ());
    }

    @Test
    void occupancyRetainsCanopyOverhangAndCliffStructure() {
        LodVoxelHierarchy.Builder builder = new LodVoxelHierarchy.Builder(2);
        builder.fill(0, 0, 0, 15, 1, 15, STONE);
        // Floating rock roof with an air gap beneath it.
        builder.fill(4, 6, 4, 7, 7, 7, STONE);
        // Tree trunk with a canopy that leaves an air gap beneath outer leaves.
        builder.fill(12, 2, 12, 12, 5, 12, DIRT);
        builder.fill(11, 6, 11, 13, 7, 13, LodVoxelMaterial.of(0x205010, 0x205010, 0, 240, 0, 0));
        LodVoxelHierarchy hierarchy = builder.build();

        // Level 1 voxel (2,3,2) covers blocks x=4..5, y=6..7, z=4..5.
        assertEquals(LodVoxelHierarchy.KIND_OPAQUE, hierarchy.kindAt(1, 2, 3, 2));
        assertEquals(LodVoxelHierarchy.KIND_EMPTY, hierarchy.kindAt(1, 2, 2, 2));
        assertEquals(LodVoxelHierarchy.KIND_EMPTY, hierarchy.kindAt(1, 2, 1, 2));
        assertNotNull(hierarchy.materialAt(1, 2, 3, 2), "overhang underside must be exposed");

        // Tree trunk (block y=2..5) is solid; canopy at y=6..7 is solid; air remains at y=4..5 outside the trunk.
        assertEquals(LodVoxelHierarchy.KIND_OPAQUE, hierarchy.kindAt(1, 6, 1, 6));
        assertEquals(LodVoxelHierarchy.KIND_OPAQUE, hierarchy.kindAt(1, 6, 3, 6));
        assertEquals(LodVoxelHierarchy.KIND_EMPTY, hierarchy.kindAt(1, 6, 2, 5));
        assertNotNull(hierarchy.materialAt(1, 6, 3, 6), "canopy underside must be exposed");

        // Coarse levels still report occupied sections.
        assertEquals(LodVoxelHierarchy.KIND_OPAQUE, hierarchy.kindAt(4, 0, 0, 0));
        assertEquals(LodVoxelHierarchy.KIND_EMPTY, hierarchy.kindAt(4, 0, 1, 0));
    }

    @Test
    void exposureStoresMaterialsOnlyForVoxelsThatCanEmitFaces() {
        LodVoxelHierarchy.Builder cubeBuilder = new LodVoxelHierarchy.Builder(2);
        cubeBuilder.fill(4, 4, 4, 9, 9, 9, STONE);
        cubeBuilder.fill(6, 6, 6, 7, 7, 7, DIRT);
        LodVoxelHierarchy cube = cubeBuilder.build();

        // Level 1 voxel (3,3,3) covers blocks x=6..7, y=6..7, z=6..7 and is fully enclosed.
        assertEquals(LodVoxelHierarchy.KIND_OPAQUE, cube.kindAt(1, 3, 3, 3));
        assertNull(cube.materialAt(1, 3, 3, 3), "enclosed solid voxel must not store a material");
        assertNotNull(cube.materialAt(1, 2, 2, 2), "outer shell voxel must store its material");

        LodVoxelHierarchy.Builder waterBuilder = new LodVoxelHierarchy.Builder(2);
        waterBuilder.fill(2, 2, 2, 11, 11, 11, STONE);
        waterBuilder.fill(4, 4, 4, 9, 9, 9, WATER);
        LodVoxelHierarchy water = waterBuilder.build();

        assertEquals(LodVoxelHierarchy.KIND_WATER, water.kindAt(1, 2, 2, 2));
        assertNull(water.materialAt(1, 2, 2, 2),
                "water against solid and water only must not store a face material");
        assertNull(water.materialAt(1, 3, 3, 3),
                "enclosed water voxel must not store a face material");
        assertEquals(LodVoxelHierarchy.KIND_OPAQUE, water.kindAt(1, 1, 2, 2));
        assertNotNull(water.materialAt(1, 1, 2, 2),
                "opaque seabed voxel next to water must store its material");

        LodVoxelHierarchy.Builder airWaterBuilder = new LodVoxelHierarchy.Builder(2);
        airWaterBuilder.fill(4, 4, 4, 5, 5, 5, WATER);
        LodVoxelHierarchy airWater = airWaterBuilder.build();
        assertEquals(LodVoxelHierarchy.KIND_WATER, airWater.kindAt(1, 2, 2, 2));
        assertNotNull(airWater.materialAt(1, 2, 2, 2), "water voxel next to air must store its material");

        LodVoxelHierarchy.Builder lavaBuilder = new LodVoxelHierarchy.Builder(1);
        lavaBuilder.fill(0, 0, 0, 1, 1, 1, STONE);
        lavaBuilder.fill(0, 2, 0, 1, 3, 1, LAVA);
        LodVoxelHierarchy lava = lavaBuilder.build();
        assertNotNull(lava.materialAt(1, 0, 0, 0),
                "solid under lava must keep its material for the emissive-off path");
        assertEquals(LodVoxelHierarchy.KIND_LAVA, lava.kindAt(1, 0, 1, 0));
        assertNotNull(lava.materialAt(1, 0, 1, 0));
    }

    @Test
    void hierarchyEqualityCoversOccupancyAndMaterials() {
        LodVoxelHierarchy.Builder first = new LodVoxelHierarchy.Builder(1);
        first.setBlock(0, 0, 0, STONE);
        LodVoxelHierarchy a = first.build();
        LodVoxelHierarchy.Builder second = new LodVoxelHierarchy.Builder(1);
        second.setBlock(0, 0, 0, STONE);
        LodVoxelHierarchy b = second.build();
        LodVoxelHierarchy.Builder third = new LodVoxelHierarchy.Builder(1);
        third.setBlock(0, 0, 0, DIRT);
        LodVoxelHierarchy c = third.build();
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertTrue(!a.equals(c));
        assertEquals(LodVoxelHierarchy.KIND_EMPTY, a.kindAt(1, -1, 0, 0));
        assertEquals(LodVoxelHierarchy.KIND_EMPTY, a.kindAt(1, 0, 100, 0));
    }
}
