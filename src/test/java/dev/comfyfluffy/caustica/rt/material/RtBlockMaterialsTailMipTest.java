package dev.comfyfluffy.caustica.rt.material;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtBlockMaterialsTailMipTest {
    @Test
    void maxLodForCoversFullMipChainDownToOneByOne() {
        assertEquals(0, RtBlockMaterials.maxLodFor(1, 1));
        assertEquals(4, RtBlockMaterials.maxLodFor(16, 16));
        assertEquals(5, RtBlockMaterials.maxLodFor(32, 32));
        assertEquals(6, RtBlockMaterials.maxLodFor(64, 64));
        assertEquals(7, RtBlockMaterials.maxLodFor(128, 128));
        assertEquals(13, RtBlockMaterials.maxLodFor(8192, 8192));
    }

    @Test
    void tailStripConvergesToSingleTexelWithinBlock() {
        for (int size : new int[]{16, 32, 64, 128, 256}) {
            int maxLod = RtBlockMaterials.maxLodFor(size, size);
            int base = RtBlockMaterials.tailBase(size, size);
            int log2B = Integer.numberOfTrailingZeros(base);
            int stripWidth = 2 * base - 1;
            assertTrue(stripWidth <= RtBlockMaterials.TAIL_PAGE_SIZE, "strip must fit a tail page for " + size);
            assertEquals(1, RtBlockMaterials.tailSide(log2B, maxLod),
                    "tail mip chain must reach 1x1 for " + size);
            int previousOffset = -1;
            for (int mip = 4; mip <= maxLod; mip++) {
                int side = RtBlockMaterials.tailSide(log2B, mip);
                int offset = RtBlockMaterials.tailLevelOffset(log2B, mip);
                assertTrue(offset > previousOffset || mip == 4);
                assertTrue(offset + side <= stripWidth,
                        "level " + mip + " must stay inside strip for " + size);
                if (mip > 4) {
                    assertEquals(Math.max(1, RtBlockMaterials.tailSide(log2B, mip - 1) / 2), side);
                }
                previousOffset = offset;
            }
        }
    }

    @Test
    void tailInfoPacksPageDeltaCoordinatesAndBase() {
        int packed = RtBlockMaterials.packTailInfo(3, 400, 250, 5);
        assertEquals(0x80000000, packed & 0x80000000);
        assertEquals(3, (packed >>> 23) & 0xFF);
        assertEquals(400, (packed >>> 14) & 0x1FF);
        assertEquals(250, (packed >>> 5) & 0x1FF);
        assertEquals(5, packed & 0x1F);
    }

    @Test
    void decodedMipChainsConvergeToSingleTexel() {
        for (int size : new int[]{16, 64}) {
            RtBlockMaterials.Raster albedo = new RtBlockMaterials.Raster(size, size,
                    (x, y) -> ((x + y) & 1) == 0 ? 0xFFFFFFFF : 0xFF808080);
            RtBlockMaterials.Raster normal = new RtBlockMaterials.Raster(size, size,
                    (x, y) -> 0xFF8080FF);
            RtBlockMaterials.Decoded decoded = RtBlockMaterials.decode(
                    albedo, null, normal, RtMaterialRegistry.FEATURE_NORMAL);
            RtMaterialTextureData.Level last = decoded.levels().get(decoded.levels().size() - 1);
            assertEquals(size == 16 ? 5 : 7, decoded.levels().size());
            assertEquals(1, last.width());
            assertEquals(1, last.height());
        }
    }
}
