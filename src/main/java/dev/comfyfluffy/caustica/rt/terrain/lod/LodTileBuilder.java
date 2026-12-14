package dev.comfyfluffy.caustica.rt.terrain.lod;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;

import java.util.List;

import static org.lwjgl.vulkan.KHRSynchronization2.VK_ACCESS_2_ACCELERATION_STRUCTURE_READ_BIT_KHR;
import static org.lwjgl.vulkan.KHRSynchronization2.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR;
import static org.lwjgl.vulkan.KHRSynchronization2.VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR;
import static org.lwjgl.vulkan.KHRSynchronization2.vkCmdPipelineBarrier2KHR;
import static org.lwjgl.vulkan.VK13.VK_ACCESS_2_SHADER_READ_BIT;
import static org.lwjgl.vulkan.VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT;
import static org.lwjgl.vulkan.VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT;

/** Worker-owned buffer allocation/fill and BLAS preparation for one far-terrain tile. */
final class LodTileBuilder {
    /** Consumers of the copied device buffers: BLAS build reads positions/indices, shaders read prims. */
    static final long UPLOAD_DST_STAGE_MASK = VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR
            | VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR;
    static final long UPLOAD_DST_ACCESS_MASK = VK_ACCESS_2_SHADER_READ_BIT
            | VK_ACCESS_2_ACCELERATION_STRUCTURE_READ_BIT_KHR;

    private LodTileBuilder() {
    }

    static PreparedTile prepare(RtContext ctx, LodTileKey key, LodMesher.LodTileMesh mesh, String label) {
        if (mesh.isEmpty()) {
            throw new IllegalArgumentException("Cannot prepare an empty LOD tile");
        }
        int vertexCount = mesh.positions().length / 3;
        int indexCount = mesh.indices().length;
        int triangleCount = indexCount / 3;
        if (vertexCount == 0 || triangleCount != mesh.triangleCount()
                || mesh.primWords().length != triangleCount * 8) {
            throw new IllegalArgumentException("LOD tile geometry is inconsistent");
        }

        int asInput = org.lwjgl.vulkan.KHRAccelerationStructure
                .VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;
        int transferDst = VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT;
        RtBuffer positions = null;
        RtBuffer indices = null;
        RtBuffer prims = null;
        RtBuffer upload = null;
        RtAccel.PreparedBlas blas = null;
        try {
            long positionsBytes = (long) mesh.positions().length * Float.BYTES;
            long indicesBytes = (long) mesh.indices().length * Integer.BYTES;
            long primBytes = (long) mesh.primWords().length * Integer.BYTES;
            positions = ctx.createAsyncBuffer(positionsBytes, asInput | transferDst, false,
                    label + " positions");
            indices = ctx.createAsyncBuffer(indicesBytes, asInput | transferDst, false,
                    label + " indices");
            prims = ctx.createAsyncBuffer(primBytes, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | transferDst,
                    false, label + " prims");
            upload = ctx.createUploadBuffer(positionsBytes + indicesBytes + primBytes, label + " upload");

            long cursor = upload.mapped;
            MemoryUtil.memFloatBuffer(cursor, mesh.positions().length).put(mesh.positions());
            cursor += positionsBytes;
            MemoryUtil.memIntBuffer(cursor, mesh.indices().length).put(mesh.indices());
            cursor += indicesBytes;
            MemoryUtil.memIntBuffer(cursor, mesh.primWords().length).put(mesh.primWords());
            upload.flush();

            int solidTriangles = mesh.solidTriangleCount();
            int waterTriangles = triangleCount - solidTriangles;
            if (solidTriangles < 0 || waterTriangles < 0) {
                throw new IllegalArgumentException("LOD tile bucket counts are inconsistent");
            }
            int[] bucketTris = {solidTriangles, 0, 0, waterTriangles};
            blas = RtAccel.prepareLodBlas(ctx, positions, vertexCount, indices, bucketTris,
                    label + " BLAS");
            return new PreparedTile(key, positions, indices, prims, upload, blas,
                    mesh.baseX(), mesh.baseY(), mesh.baseZ(), triangleCount, solidTriangles);
        } catch (Throwable t) {
            if (blas != null) {
                RtAccel.freeBlasScratch(List.of(blas));
                blas.accel.destroy();
            }
            if (upload != null) upload.destroy();
            if (prims != null) prims.destroy();
            if (indices != null) indices.destroy();
            if (positions != null) positions.destroy();
            throw t;
        }
    }

    /** Copy staging data into device-local build/shader buffers and make both consumers visible. */
    static void recordUpload(VkCommandBuffer cmd, PreparedTile tile) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, stack);
            long sourceOffset = 0L;
            copy(cmd, tile.upload, tile.positions, sourceOffset, region);
            sourceOffset += tile.positions.size;
            copy(cmd, tile.upload, tile.indices, sourceOffset, region);
            sourceOffset += tile.indices.size;
            copy(cmd, tile.upload, tile.prims, sourceOffset, region);

            VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack);
            barrier.get(0).sType$Default()
                    .srcStageMask(VK_PIPELINE_STAGE_2_TRANSFER_BIT)
                    .srcAccessMask(VK_ACCESS_2_TRANSFER_WRITE_BIT)
                    .dstStageMask(UPLOAD_DST_STAGE_MASK)
                    .dstAccessMask(UPLOAD_DST_ACCESS_MASK);
            VkDependencyInfo dependency = VkDependencyInfo.calloc(stack).sType$Default()
                    .pMemoryBarriers(barrier);
            vkCmdPipelineBarrier2KHR(cmd, dependency);
        }
    }

    private static void copy(VkCommandBuffer cmd, RtBuffer upload, RtBuffer destination,
                             long sourceOffset, VkBufferCopy.Buffer region) {
        region.get(0).srcOffset(sourceOffset).dstOffset(0L).size(destination.size);
        VK10.vkCmdCopyBuffer(cmd, upload.handle, destination.handle, region);
    }

    static final class PreparedTile {
        final LodTileKey key;
        final RtBuffer positions;
        final RtBuffer indices;
        final RtBuffer prims;
        final RtBuffer upload;
        final RtAccel.PreparedBlas blas;
        final int baseX;
        final int baseY;
        final int baseZ;
        final int triangleCount;
        final int waterTriBase;
        private boolean buildInputsReleased;

        private PreparedTile(LodTileKey key, RtBuffer positions, RtBuffer indices, RtBuffer prims,
                             RtBuffer upload, RtAccel.PreparedBlas blas,
                             int baseX, int baseY, int baseZ, int triangleCount,
                             int waterTriBase) {
            this.key = key;
            this.positions = positions;
            this.indices = indices;
            this.prims = prims;
            this.upload = upload;
            this.blas = blas;
            this.baseX = baseX;
            this.baseY = baseY;
            this.baseZ = baseZ;
            this.triangleCount = triangleCount;
            this.waterTriBase = waterTriBase;
        }

        synchronized void releaseBuildInputs() {
            if (buildInputsReleased) {
                return;
            }
            buildInputsReleased = true;
            RtAccel.freeBlasScratch(List.of(blas));
            upload.destroy();
            indices.destroy();
            positions.destroy();
        }

        void destroy() {
            synchronized (this) {
                if (!buildInputsReleased) {
                    buildInputsReleased = true;
                    RtAccel.freeBlasScratch(List.of(blas));
                    upload.destroy();
                    indices.destroy();
                    positions.destroy();
                }
            }
            blas.accel.destroy();
            prims.destroy();
        }
    }
}
