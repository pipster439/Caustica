package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.CausticaMod;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;

import java.nio.LongBuffer;
import java.util.Locale;

/**
 * Opt-in Vulkan GPU timestamp profiler for the RT composite frame. Gated by {@link RtFrameStats#enabled()};
 * allocates query pools lazily and reads completed ring slots without stalling the graphics queue.
 */
final class RtGpuProfiler {
    private static final int RING_SLOTS = 6;
    private static final int MAX_QUERIES = 32;
    private static final long LOG_INTERVAL_NANOS = 1_000_000_000L;

    static final String[] PASS_NAMES = {
            "tlas", "skyLut", "cloudMap", "primary", "fogHalf", "risPool",
            "restirGi", "camMedia", "indirect", "dlssRr", "rain", "exposure", "hand", "bloom", "display", "copy"
    };

    private static final int QUERY_COUNT = PASS_NAMES.length + 1;

    private final long[] pools = new long[RING_SLOTS];
    private final boolean[] recorded = new boolean[RING_SLOTS];
    private final int[] passCount = new int[RING_SLOTS];
    private final double[] passMsSum = new double[PASS_NAMES.length];
    private double totalMsSum;
    private int samplesInWindow;
    private long lastLogNanos;
    private int cursor;
    private boolean initialized;
    private boolean unsupported;
    private int activeSlot = -1;
    private int activeQueryIndex;
    private int lastRenderW;
    private int lastRenderH;
    private int lastDisplayW;
    private int lastDisplayH;

    void beginFrame(RtContext ctx, VkCommandBuffer cmd, int renderW, int renderH, int displayW, int displayH) {
        activeSlot = -1;
        activeQueryIndex = 0;
        if (!RtFrameStats.enabled() || unsupported || ctx == null) {
            return;
        }
        float period = ctx.timestampPeriod();
        if (!Float.isFinite(period) || period <= 0.0f) {
            unsupported = true;
            return;
        }
        if (!initialized) {
            createPools(ctx);
        }
        lastRenderW = renderW;
        lastRenderH = renderH;
        lastDisplayW = displayW;
        lastDisplayH = displayH;

        int slot = cursor;
        cursor = (cursor + 1) % RING_SLOTS;
        if (recorded[slot]) {
            if (!tryCollect(ctx, slot, period)) {
                return;
            }
            recorded[slot] = false;
        }
        VK10.vkCmdResetQueryPool(cmd, pools[slot], 0, QUERY_COUNT);
        VK10.vkCmdWriteTimestamp(cmd, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, pools[slot], 0);
        activeSlot = slot;
        activeQueryIndex = 1;
    }

    void mark(VkCommandBuffer cmd, int passIndex) {
        if (activeSlot < 0) {
            return;
        }
        int targetQuery = passIndex + 1;
        while (activeQueryIndex <= targetQuery && activeQueryIndex < QUERY_COUNT) {
            VK10.vkCmdWriteTimestamp(cmd, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                    pools[activeSlot], activeQueryIndex);
            activeQueryIndex++;
        }
    }

    void endFrame(VkCommandBuffer cmd) {
        if (activeSlot < 0) {
            return;
        }
        while (activeQueryIndex < QUERY_COUNT) {
            VK10.vkCmdWriteTimestamp(cmd, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                    pools[activeSlot], activeQueryIndex);
            activeQueryIndex++;
        }
        passCount[activeSlot] = QUERY_COUNT;
        recorded[activeSlot] = true;
        activeSlot = -1;
    }

    void destroy(RtContext ctx) {
        if (initialized && ctx != null) {
            for (int i = 0; i < pools.length; i++) {
                if (pools[i] != 0L) {
                    VK10.vkDestroyQueryPool(ctx.vk(), pools[i], null);
                    pools[i] = 0L;
                }
                recorded[i] = false;
            }
        }
        initialized = false;
        unsupported = false;
        activeSlot = -1;
        samplesInWindow = 0;
        totalMsSum = 0.0;
        for (int i = 0; i < passMsSum.length; i++) {
            passMsSum[i] = 0.0;
        }
    }

    private void createPools(RtContext ctx) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkQueryPoolCreateInfo ci = VkQueryPoolCreateInfo.calloc(stack).sType$Default()
                    .queryType(VK10.VK_QUERY_TYPE_TIMESTAMP)
                    .queryCount(MAX_QUERIES);
            LongBuffer pPool = stack.mallocLong(1);
            for (int i = 0; i < RING_SLOTS; i++) {
                RtContext.check(VK10.vkCreateQueryPool(ctx.vk(), ci, null, pPool), "vkCreateQueryPool(gpuProfiler)");
                pools[i] = pPool.get(0);
            }
        }
        initialized = true;
        lastLogNanos = System.nanoTime();
    }

    private boolean tryCollect(RtContext ctx, int slot, float periodNs) {
        int count = passCount[slot];
        if (count < 2) {
            return true;
        }
        long[] values = new long[count];
        int rc = VK10.vkGetQueryPoolResults(ctx.vk(), pools[slot], 0, count, values, Long.BYTES,
                VK10.VK_QUERY_RESULT_64_BIT);
        if (rc == VK10.VK_NOT_READY) {
            return false;
        }
        if (rc != VK10.VK_SUCCESS) {
            return true;
        }
        double nsToMs = periodNs * 1.0e-6;
        double frameMs = Math.max(0.0, (values[count - 1] - values[0]) * nsToMs);
        totalMsSum += frameMs;
        for (int i = 0; i < PASS_NAMES.length && i + 1 < count; i++) {
            long delta = values[i + 1] - values[i];
            if (delta > 0L) {
                passMsSum[i] += delta * nsToMs;
            }
        }
        samplesInWindow++;
        long now = System.nanoTime();
        if (now - lastLogNanos >= LOG_INTERVAL_NANOS && samplesInWindow > 0) {
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(Locale.ROOT,
                    "RT GPU timings (avg %d frames, render=%dx%d display=%dx%d): total=%.2fms",
                    samplesInWindow, lastRenderW, lastRenderH, lastDisplayW, lastDisplayH,
                    totalMsSum / samplesInWindow));
            for (int i = 0; i < PASS_NAMES.length; i++) {
                double avg = passMsSum[i] / samplesInWindow;
                if (avg >= 0.02) {
                    sb.append(String.format(Locale.ROOT, " %s=%.2f", PASS_NAMES[i], avg));
                }
                passMsSum[i] = 0.0;
            }
            CausticaMod.LOGGER.info(sb.toString());
            totalMsSum = 0.0;
            samplesInWindow = 0;
            lastLogNanos = now;
        }
        return true;
    }
}
