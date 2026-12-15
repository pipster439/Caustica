package dev.comfyfluffy.caustica.rt.ambient;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.light.dynamic.DynamicLightCollector;
import dev.comfyfluffy.caustica.rt.light.dynamic.DynamicLightProfile;
import dev.comfyfluffy.caustica.rt.light.dynamic.DynamicLightSourceId;
import dev.comfyfluffy.caustica.rt.weather.WeatherState;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.FluidState;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Render-thread simulator for block-driven ambient micro-ecology particles.
 *
 * <p>A bounded rotating chunk-section scanner discovers tree canopies, host plants, falling-water
 * columns, and cave ceilings around the camera. Discovered anchors drive bounded particle pools:
 * species-coloured drifting leaves, night wetland fireflies (also offered to the dynamic light
 * pool), waterfall mist puffs with volumetric mist sources, and cave drips whose water impact emits
 * ripple events consumed by the water shader. All state resets when the feature is disabled or the
 * level changes, and every pool and scan has a fixed capacity independent of world size.
 */
public final class AmbientParticleSystem {
    public static final AmbientParticleSystem INSTANCE = new AmbientParticleSystem();

    public static final int TASK_LEAVES = 1;
    public static final int TASK_HOSTS = 2;
    public static final int TASK_WATER = 4;
    public static final int TASK_CEILING = 8;

    private static final int MAX_SCAN_TASKS = 384;
    private static final int MAX_LEAF_ANCHORS = 64;
    private static final int MAX_FIREFLY_ANCHORS = 48;
    private static final int MAX_WATERFALL_ANCHORS = 8;
    private static final int MAX_DRIP_ANCHORS = 16;
    private static final float TAU = (float) (Math.PI * 2.0);
    private static final long FIREFLY_STABLE_SEED = 0x46C0FFEE1234L;
    private static final DynamicLightProfile FIREFLY_PROFILE = new DynamicLightProfile(
            AmbientParticles.FIREFLY_LIGHT_INTENSITY_CD,
            AmbientParticles.FIREFLY_LIGHT_RADIUS_BLOCKS,
            0.72f, 0.92f, 0.34f, false);
    private static final float FIREFLY_EMISSION_CD_M2 = 42.0f;
    private static final int FIREFLY_TINT = 0xFFE6F07C;
    private static final int MIST_TINT = 0xFFDCE8F2;
    private static final int DRIP_TINT = 0xFFB6D8F0;

    private static final ConcurrentHashMap<Block, String> PATH_CACHE = new ConcurrentHashMap<>();

    /** Reusable billboard description emitted once per active particle each frame. */
    public static final class Sprite {
        public int kind;
        public double x, y, z;
        public double prevX, prevY, prevZ;
        public float size;
        public int colorArgb;
        public float emission;

        void set(int kind, double x, double y, double z,
                 double prevX, double prevY, double prevZ,
                 float size, int colorArgb, float emission) {
            this.kind = kind;
            this.x = x;
            this.y = y;
            this.z = z;
            this.prevX = prevX;
            this.prevY = prevY;
            this.prevZ = prevZ;
            this.size = size;
            this.colorArgb = colorArgb;
            this.emission = emission;
        }
    }

    private static final class ScanTask {
        LevelChunkSection section;
        int mask;
        int minX, minY, minZ;
        int cursor;
    }

    private static final class LeafAnchor {
        double x, y, z;
        int colorArgb;
        float phase;
    }

    private static final class Leaf {
        double x, y, z, prevX, prevY, prevZ;
        float phase;
        float age;
        float life;
        float size;
        float floatTimer;
        float dissolveTimer;
        float surfaceY;
        int colorArgb;
        int state; // 0 falling, 1 floating, 2 dissipating
    }

    private static final class FireflyAnchor {
        double x, y, z;
    }

    private static final class Firefly {
        double ax, ay, az;
        double x, y, z, prevX, prevY, prevZ;
        float phase;
        float radius;
        float speed;
        int slot;
    }

    private static final class WaterfallAnchor {
        double x, y, z;
        float density;
        float phase;
    }

    private static final class MistPuff {
        double x, y, z, prevX, prevY, prevZ;
        float vx, vy, vz;
        float age;
        float life;
        float sizeStart;
        float sizeEnd;
        float phase;
    }

    private static final class DripAnchor {
        double x, y, z;
        double landingY;
        boolean water;
        float cooldown;
    }

    private static final class Drip {
        double x, y, z, prevX, prevY, prevZ;
        double startY;
        double landingY;
        boolean water;
        float age;
    }

    private static final class RippleState {
        double worldX, worldZ;
        float age;
        float strength;
        float radius;
        float width;
        float seed;
    }

    private final ArrayList<ScanTask> tasks = new ArrayList<>();
    private final ArrayList<ScanTask> scanTaskPool = new ArrayList<>();
    private final ArrayList<LeafAnchor> leafAnchors = new ArrayList<>();
    private final ArrayList<FireflyAnchor> fireflyAnchors = new ArrayList<>();
    private final ArrayList<WaterfallAnchor> waterfallAnchors = new ArrayList<>();
    private final ArrayList<DripAnchor> dripAnchors = new ArrayList<>();
    private final ArrayList<Leaf> leaves = new ArrayList<>();
    private final ArrayList<Firefly> fireflies = new ArrayList<>();
    private final ArrayList<MistPuff> mistPuffs = new ArrayList<>();
    private final ArrayList<Drip> drips = new ArrayList<>();
    private final ArrayList<RippleState> ripples = new ArrayList<>();

    private final ArrayList<Sprite> spritePool = new ArrayList<>();
    private int spriteCount;
    private final ArrayList<DynamicLightCollector.AmbientOffer> lightOffers = new ArrayList<>();
    private final ArrayList<RtAmbientEffectsBuffer.Ripple> rippleOutputs = new ArrayList<>();
    private final ArrayList<RtAmbientEffectsBuffer.Mist> mistOutputs = new ArrayList<>();

    private final BlockPos.MutableBlockPos cursorPos = new BlockPos.MutableBlockPos();
    private final BlockPos.MutableBlockPos cursorPos2 = new BlockPos.MutableBlockPos();
    private final Random rng = new Random(0x51A7E5L);
    private final float[] flutterScratch = new float[3];

    private ClientLevel lastLevel;
    private long lastNanos;
    private float simTime;
    private float leafAccumulator;
    private float mistAccumulator;
    private int taskCursor;
    private int lastScanBlockX = Integer.MIN_VALUE;
    private int lastScanBlockY = Integer.MIN_VALUE;
    private int lastScanBlockZ = Integer.MIN_VALUE;
    private float lastTaskRebuildTime = -100.0f;
    private float lastPruneTime = -100.0f;
    private int scanBudgetUsedLastFrame;

    private AmbientParticleSystem() {
    }

    public static String blockPath(Block block) {
        return PATH_CACHE.computeIfAbsent(block, b -> {
            Identifier id = BuiltInRegistries.BLOCK.getKey(b);
            return id == null ? "" : id.getPath();
        });
    }

    public static boolean isLeafState(BlockState state) {
        return AmbientParticles.isLeafPath(blockPath(state.getBlock()));
    }

    public static boolean isFireflyHostState(BlockState state) {
        return AmbientParticles.isFireflyHostPath(blockPath(state.getBlock()));
    }

    public static boolean isWaterState(BlockState state) {
        return state.getFluidState().is(FluidTags.WATER);
    }

    public static boolean isOpaqueCeilingState(BlockState state) {
        return state.isSolidRender() && state.getFluidState().isEmpty()
                && !isLeafState(state);
    }

    /**
     * Advances the ambient simulation for one frame. Call once on the render thread before dynamic
     * lights, particles, and world push constants are published.
     */
    public void update(ClientLevel level, double camX, double camY, double camZ,
                       WeatherState weather, float nightFactor, float deltaSeconds) {
        boolean enabled = CausticaConfig.Rt.World.AmbientParticles.ENABLED.value();
        if (!enabled || level == null) {
            clear();
            lastLevel = level;
            return;
        }
        if (level != lastLevel) {
            clear();
            lastLevel = level;
        }
        float dt = deltaSeconds;
        if (!(dt > 0.0f) || !Float.isFinite(dt)) {
            dt = 1.0f / 60.0f;
        }
        dt = Math.min(dt, 0.1f);
        simTime += dt;
        if (simTime >= 3600.0f) {
            simTime -= 3600.0f;
            lastPruneTime -= 3600.0f;
            lastTaskRebuildTime -= 3600.0f;
        }
        spriteCount = 0;
        lightOffers.clear();
        rippleOutputs.clear();
        mistOutputs.clear();

        int quality = Math.clamp(CausticaConfig.Rt.World.AmbientParticles.QUALITY.value(), 0, 2);
        float density = Math.clamp(CausticaConfig.Rt.World.AmbientParticles.DENSITY.value(), 0.0f, 2.0f);
        int radius = CausticaConfig.Rt.World.AmbientParticles.RADIUS.value();
        float qualityFactor = switch (quality) {
            case 0 -> 0.65f;
            case 2 -> 1.40f;
            default -> 1.0f;
        };
        float amount = Math.clamp(density * qualityFactor, 0.0f, 2.0f);
        boolean leavesOn = CausticaConfig.Rt.World.AmbientParticles.LEAVES.value() && density > 0.0f;
        boolean firefliesOn = CausticaConfig.Rt.World.AmbientParticles.FIREFLIES.value() && density > 0.0f;
        boolean waterfallsOn = CausticaConfig.Rt.World.AmbientParticles.WATERFALLS.value() && density > 0.0f;
        boolean dripsOn = CausticaConfig.Rt.World.AmbientParticles.CAVE_DRIPS.value() && density > 0.0f;

        float night = Math.clamp(nightFactor, 0.0f, 1.0f);
        float windX = weather == null ? 0.0f : weather.windX();
        float windZ = weather == null ? 0.0f : weather.windZ();
        float thunder = weather == null ? 0.0f : Math.clamp(weather.thunder(), 0.0f, 1.0f);
        float windSpeed = (float) Math.hypot(windX, windZ);

        scanSections(level, camX, camY, camZ, radius, quality);
        if (simTime - lastPruneTime > 0.5f) {
            lastPruneTime = simTime;
            pruneAnchors(camX, camY, camZ, radius);
        }

        if (leavesOn) {
            updateLeaves(level, dt, camX, camY, camZ, radius, amount, windX, windZ, windSpeed, thunder);
        } else {
            leaves.clear();
            leafAccumulator = 0.0f;
        }
        if (firefliesOn) {
            updateFireflies(dt, camX, camY, camZ, radius, amount, night);
        } else {
            fireflies.clear();
        }
        if (waterfallsOn) {
            updateWaterfalls(dt, windX, windZ, amount, density, quality);
        } else {
            mistPuffs.clear();
            mistAccumulator = 0.0f;
        }
        if (dripsOn) {
            updateDrips(level, dt, amount, density, quality);
        } else {
            drips.clear();
        }
        updateRipples(dt);

        for (int i = 0; i < ripples.size(); i++) {
            RippleState r = ripples.get(i);
            rippleOutputs.add(new RtAmbientEffectsBuffer.Ripple(
                    r.worldX, r.worldZ, r.age, r.strength, r.radius, r.width, r.seed));
        }
    }

    /** Drop all simulated particles and anchors (call when RT is torn down). */
    public void reset() {
        clear();
        lastLevel = null;
        lastNanos = 0L;
    }

    private void clear() {
        tasks.clear();
        leafAnchors.clear();
        fireflyAnchors.clear();
        waterfallAnchors.clear();
        dripAnchors.clear();
        leaves.clear();
        fireflies.clear();
        mistPuffs.clear();
        drips.clear();
        ripples.clear();
        lightOffers.clear();
        rippleOutputs.clear();
        mistOutputs.clear();
        spriteCount = 0;
        leafAccumulator = 0.0f;
        mistAccumulator = 0.0f;
        taskCursor = 0;
        lastScanBlockX = Integer.MIN_VALUE;
        lastScanBlockY = Integer.MIN_VALUE;
        lastScanBlockZ = Integer.MIN_VALUE;
        lastTaskRebuildTime = -100.0f;
        lastPruneTime = -100.0f;
        simTime = 0.0f;
        scanBudgetUsedLastFrame = 0;
    }

    // ---- Scanner -----------------------------------------------------------------------------

    private void scanSections(ClientLevel level, double camX, double camY, double camZ,
                              int radius, int quality) {
        int camBlockX = (int) Math.floor(camX);
        int camBlockY = (int) Math.floor(camY);
        int camBlockZ = (int) Math.floor(camZ);
        boolean moved = Math.abs(camBlockX - lastScanBlockX) > 8
                || Math.abs(camBlockY - lastScanBlockY) > 8
                || Math.abs(camBlockZ - lastScanBlockZ) > 8;
        if (tasks.isEmpty() || moved || simTime - lastTaskRebuildTime > 12.0f) {
            rebuildTasks(level, camX, camY, camZ, radius);
            lastScanBlockX = camBlockX;
            lastScanBlockY = camBlockY;
            lastScanBlockZ = camBlockZ;
            lastTaskRebuildTime = simTime;
        }
        if (tasks.isEmpty()) {
            scanBudgetUsedLastFrame = 0;
            return;
        }
        int budget = switch (quality) {
            case 0 -> 2048;
            case 2 -> 6144;
            default -> 4096;
        };
        int used = 0;
        int exhausted = 0;
        while (used < budget && !tasks.isEmpty()) {
            if (taskCursor >= tasks.size()) {
                taskCursor = 0;
            }
            ScanTask task = tasks.get(taskCursor);
            int remaining = 4096 - task.cursor;
            if (remaining <= 0) {
                taskCursor++;
                if (taskCursor >= tasks.size()) {
                    taskCursor = 0;
                }
                if (++exhausted >= tasks.size()) {
                    break;
                }
                continue;
            }
            exhausted = 0;
            int step = Math.min(Math.min(remaining, budget - used), 256);
            for (int i = 0; i < step; i++) {
                int local = task.cursor++;
                int lx = local & 15;
                int lz = (local >> 4) & 15;
                int ly = (local >> 8) & 15;
                BlockState state = task.section.getBlockState(lx, ly, lz);
                inspectBlock(level, task, task.minX + lx, task.minY + ly, task.minZ + lz,
                        state, camX, camY, camZ, radius);
            }
            used += step;
            if (task.cursor >= 4096) {
                taskCursor++;
                if (taskCursor >= tasks.size()) {
                    taskCursor = 0;
                }
            }
        }
        scanBudgetUsedLastFrame = used;
    }

    private void rebuildTasks(ClientLevel level, double camX, double camY, double camZ, int radius) {
        tasks.clear();
        taskCursor = 0;
        int camBlockX = (int) Math.floor(camX);
        int camBlockZ = (int) Math.floor(camZ);
        int camBlockY = (int) Math.floor(camY);
        int pcx = camBlockX >> 4;
        int pcz = camBlockZ >> 4;
        int pcy = camBlockY >> 4;
        int chunkRadius = Math.max(1, (int) Math.floor(radius / 16.0) + 1);
        int sectionRadiusY = chunkRadius;
        double radiusSq = (double) radius * radius;
        for (int cx = pcx - chunkRadius; cx <= pcx + chunkRadius; cx++) {
            for (int cz = pcz - chunkRadius; cz <= pcz + chunkRadius; cz++) {
                if (chunkXZDistanceSq(cx, cz, camX, camZ) > radiusSq) {
                    continue;
                }
                if (!level.getChunkSource().hasChunk(cx, cz)
                        || !(level.getChunk(cx, cz) instanceof LevelChunk chunk)) {
                    continue;
                }
                for (int sy = pcy - sectionRadiusY; sy <= pcy + sectionRadiusY; sy++) {
                    if (sy < level.getMinSectionY() || sy > level.getMaxSectionY()) {
                        continue;
                    }
                    int minX = cx << 4;
                    int minY = sy << 4;
                    int minZ = cz << 4;
                    if (sectionDistanceSq(minX, minY, minZ, camX, camY, camZ) > radiusSq) {
                        continue;
                    }
                    int index = chunk.getSectionIndexFromSectionY(sy);
                    LevelChunkSection section = chunk.getSection(index);
                    if (section == null || section.hasOnlyAir()) {
                        continue;
                    }
                    int mask = 0;
                    if (section.maybeHas(AmbientParticleSystem::isLeafState)) {
                        mask |= TASK_LEAVES;
                    }
                    if (section.maybeHas(AmbientParticleSystem::isFireflyHostState)) {
                        mask |= TASK_HOSTS;
                    }
                    if (section.maybeHas(AmbientParticleSystem::isWaterState)) {
                        mask |= TASK_WATER;
                    }
                    if (minY + 15 >= camBlockY + 1
                            && section.maybeHas(AmbientParticleSystem::isOpaqueCeilingState)) {
                        mask |= TASK_CEILING;
                    }
                    if (mask != 0) {
                        addTask(section, mask, minX, minY, minZ);
                    }
                }
            }
        }
        if (tasks.size() > MAX_SCAN_TASKS) {
            tasks.sort((a, b) -> Double.compare(
                    sectionDistanceSq(a.minX, a.minY, a.minZ, camX, camY, camZ),
                    sectionDistanceSq(b.minX, b.minY, b.minZ, camX, camY, camZ)));
            tasks.subList(MAX_SCAN_TASKS, tasks.size()).clear();
        }
    }

    private static double chunkXZDistanceSq(int cx, int cz, double camX, double camZ) {
        double minX = cx << 4;
        double minZ = cz << 4;
        double dx = camX < minX ? minX - camX : (camX > minX + 16.0 ? camX - (minX + 16.0) : 0.0);
        double dz = camZ < minZ ? minZ - camZ : (camZ > minZ + 16.0 ? camZ - (minZ + 16.0) : 0.0);
        return dx * dx + dz * dz;
    }

    private static double sectionDistanceSq(int minX, int minY, int minZ,
                                            double x, double y, double z) {
        double dx = x < minX ? minX - x : (x > minX + 16.0 ? x - (minX + 16.0) : 0.0);
        double dy = y < minY ? minY - y : (y > minY + 16.0 ? y - (minY + 16.0) : 0.0);
        double dz = z < minZ ? minZ - z : (z > minZ + 16.0 ? z - (minZ + 16.0) : 0.0);
        return dx * dx + dy * dy + dz * dz;
    }

    private void addTask(LevelChunkSection section, int mask, int minX, int minY, int minZ) {
        int poolIndex = tasks.size();
        ScanTask task;
        if (poolIndex < scanTaskPool.size()) {
            task = scanTaskPool.get(poolIndex);
        } else {
            task = new ScanTask();
            scanTaskPool.add(task);
        }
        task.section = section;
        task.mask = mask;
        task.minX = minX;
        task.minY = minY;
        task.minZ = minZ;
        task.cursor = 0;
        tasks.add(task);
    }

    private void inspectBlock(ClientLevel level, ScanTask task, int bx, int by, int bz,
                              BlockState state, double camX, double camY, double camZ, int radius) {
        double dx = bx + 0.5 - camX;
        double dy = by + 0.5 - camY;
        double dz = bz + 0.5 - camZ;
        double radiusSq = (double) radius * radius;
        if (dx * dx + dy * dy + dz * dz > radiusSq) {
            return;
        }
        if ((task.mask & TASK_LEAVES) != 0) {
            if (isLeafState(state)) {
                cursorPos.set(bx, by - 1, bz);
                if (level.getBlockState(cursorPos).isAir()) {
                    addLeafAnchor(bx, by, bz, AmbientParticles.leafArgb(blockPath(state.getBlock())));
                }
            }
        }
        if ((task.mask & TASK_HOSTS) != 0) {
            if (isFireflyHostState(state)) {
                cursorPos.set(bx, by - 1, bz);
                if (!level.getBlockState(cursorPos).isAir()) {
                    addFireflyAnchor(bx, by, bz);
                }
            }
        }
        if ((task.mask & TASK_WATER) != 0) {
            if (isWaterState(state) && isWaterfallBottom(level, bx, by, bz, state)) {
                addWaterfallAnchor(level, bx, by, bz);
            }
        }
        if ((task.mask & TASK_CEILING) != 0) {
            if (isOpaqueCeilingState(state)) {
                cursorPos.set(bx, by - 1, bz);
                if (level.getBlockState(cursorPos).isAir() && !level.canSeeSky(cursorPos)) {
                    addDripAnchor(level, bx, by, bz);
                }
            }
        }
    }

    private void addLeafAnchor(int bx, int by, int bz, int colorArgb) {
        if (leafAnchors.size() >= MAX_LEAF_ANCHORS) {
            return;
        }
        double x = bx + 0.5;
        double y = by - 0.12;
        double z = bz + 0.5;
        for (LeafAnchor a : leafAnchors) {
            double ddx = a.x - x;
            double ddy = a.y - y;
            double ddz = a.z - z;
            if (ddx * ddx + ddy * ddy + ddz * ddz < 1.6) {
                return;
            }
        }
        LeafAnchor anchor = new LeafAnchor();
        anchor.x = x;
        anchor.y = y;
        anchor.z = z;
        anchor.colorArgb = colorArgb;
        anchor.phase = rng.nextFloat() * TAU;
        leafAnchors.add(anchor);
    }

    private void addFireflyAnchor(int bx, int by, int bz) {
        if (fireflyAnchors.size() >= MAX_FIREFLY_ANCHORS) {
            return;
        }
        double x = bx + 0.5;
        double y = by + 0.85;
        double z = bz + 0.5;
        for (FireflyAnchor a : fireflyAnchors) {
            double ddx = a.x - x;
            double ddz = a.z - z;
            if (ddx * ddx + ddz * ddz < 4.0 && Math.abs(a.y - y) < 3.0) {
                return;
            }
        }
        FireflyAnchor anchor = new FireflyAnchor();
        anchor.x = x;
        anchor.y = y;
        anchor.z = z;
        fireflyAnchors.add(anchor);
    }

    private boolean isWaterfallBottom(ClientLevel level, int bx, int by, int bz, BlockState state) {
        if (!isWaterState(state)) {
            return false;
        }
        cursorPos.set(bx, by + 1, bz);
        if (!isWaterState(level.getBlockState(cursorPos))) {
            return false;
        }
        cursorPos.set(bx, by + 2, bz);
        if (!isWaterState(level.getBlockState(cursorPos))) {
            return false;
        }
        cursorPos.set(bx, by - 1, bz);
        BlockState below = level.getBlockState(cursorPos);
        if (below.isAir() || (!isWaterState(below) && !below.isSolidRender())) {
            return false;
        }
        int airNeighbors = 0;
        int checkY = by + 1;
        cursorPos.set(bx + 1, checkY, bz);
        if (level.getBlockState(cursorPos).isAir()) airNeighbors++;
        cursorPos.set(bx - 1, checkY, bz);
        if (level.getBlockState(cursorPos).isAir()) airNeighbors++;
        cursorPos.set(bx, checkY, bz + 1);
        if (level.getBlockState(cursorPos).isAir()) airNeighbors++;
        cursorPos.set(bx, checkY, bz - 1);
        if (level.getBlockState(cursorPos).isAir()) airNeighbors++;
        return airNeighbors >= 3;
    }

    private void addWaterfallAnchor(ClientLevel level, int bx, int by, int bz) {
        if (waterfallAnchors.size() >= MAX_WATERFALL_ANCHORS) {
            return;
        }
        double x = bx + 0.5;
        double y = by + 0.9;
        double z = bz + 0.5;
        for (WaterfallAnchor a : waterfallAnchors) {
            double ddx = a.x - x;
            double ddz = a.z - z;
            if (ddx * ddx + ddz * ddz < 9.0 && Math.abs(a.y - y) < 4.0) {
                return;
            }
        }
        WaterfallAnchor anchor = new WaterfallAnchor();
        anchor.x = x;
        anchor.y = y;
        anchor.z = z;
        anchor.density = 0.28f;
        anchor.phase = rng.nextFloat() * TAU;
        waterfallAnchors.add(anchor);
    }

    private void addDripAnchor(ClientLevel level, int bx, int by, int bz) {
        if (dripAnchors.size() >= MAX_DRIP_ANCHORS) {
            return;
        }
        double x = bx + 0.5 + (rng.nextFloat() - 0.5) * 0.5;
        double z = bz + 0.5 + (rng.nextFloat() - 0.5) * 0.5;
        for (DripAnchor a : dripAnchors) {
            double ddx = a.x - x;
            double ddz = a.z - z;
            if (ddx * ddx + ddz * ddz < 1.2 && Math.abs(a.y - by) < 2.0) {
                return;
            }
        }
        boolean foundWater = false;
        boolean foundSolid = false;
        double landingY = 0.0;
        for (int drop = 1; drop <= 8; drop++) {
            cursorPos.set(bx, by - drop, bz);
            BlockState below = level.getBlockState(cursorPos);
            if (below.isAir()) {
                continue;
            }
            FluidState fluid = below.getFluidState();
            if (fluid.is(FluidTags.WATER)) {
                foundWater = true;
                landingY = cursorPos.getY() + Math.max(fluid.getHeight(level, cursorPos), 0.8f);
            } else if (below.isSolidRender() || below.blocksMotion()) {
                foundSolid = true;
                landingY = cursorPos.getY() + 1.02;
            }
            break;
        }
        if (!foundWater && !foundSolid) {
            return;
        }
        DripAnchor anchor = new DripAnchor();
        anchor.x = x;
        anchor.y = by + 0.02;
        anchor.z = z;
        anchor.landingY = landingY;
        anchor.water = foundWater;
        anchor.cooldown = rng.nextFloat() * 0.8f;
        dripAnchors.add(anchor);
    }

    private void pruneAnchors(double camX, double camY, double camZ, int radius) {
        double limitSq = (double) (radius + 10) * (radius + 10);
        leafAnchors.removeIf(a -> distSq(a.x, a.y, a.z, camX, camY, camZ) > limitSq);
        fireflyAnchors.removeIf(a -> distSq(a.x, a.y, a.z, camX, camY, camZ) > limitSq);
        waterfallAnchors.removeIf(a -> distSq(a.x, a.y, a.z, camX, camY, camZ) > limitSq);
        dripAnchors.removeIf(a -> distSq(a.x, a.y, a.z, camX, camY, camZ) > limitSq);
    }

    // ---- Pools -------------------------------------------------------------------------------

    private void updateLeaves(ClientLevel level, float dt, double camX, double camY, double camZ,
                              int radius, float amount, float windX, float windZ,
                              float windSpeed, float thunder) {
        int maxLeaves = (int) Math.max(8, Math.min(160, (28 + 40 * amount) * 1.2f));
        if (!leafAnchors.isEmpty() && leaves.size() < maxLeaves) {
            float rate = 2.2f * amount * (0.45f + windSpeed * 0.06f + thunder * 0.5f);
            leafAccumulator += rate * dt;
            int spawned = 0;
            while (leafAccumulator >= 1.0f && leaves.size() < maxLeaves && spawned < 3) {
                leafAccumulator -= 1.0f;
                LeafAnchor anchor = leafAnchors.get(rng.nextInt(leafAnchors.size()));
                Leaf leaf = new Leaf();
                leaf.x = anchor.x + (rng.nextDouble() - 0.5) * 0.8;
                leaf.y = anchor.y + (rng.nextDouble() - 0.5) * 0.2;
                leaf.z = anchor.z + (rng.nextDouble() - 0.5) * 0.8;
                leaf.prevX = leaf.x;
                leaf.prevY = leaf.y;
                leaf.prevZ = leaf.z;
                leaf.colorArgb = anchor.colorArgb;
                leaf.phase = anchor.phase + rng.nextFloat() * TAU;
                leaf.size = 0.10f + rng.nextFloat() * 0.06f;
                leaf.life = 7.0f + rng.nextFloat() * 4.0f;
                leaf.age = 0.0f;
                leaf.state = 0;
                leaves.add(leaf);
                spawned++;
            }
        }
        float[] flutter = flutterScratch;
        for (int i = leaves.size() - 1; i >= 0; i--) {
            Leaf leaf = leaves.get(i);
            leaf.prevX = leaf.x;
            leaf.prevY = leaf.y;
            leaf.prevZ = leaf.z;
            leaf.age += dt;
            float scale = 1.0f;
            if (leaf.state == 0) {
                AmbientParticles.leafFlutter(simTime, leaf.phase, windSpeed, flutter);
                leaf.x += (windX * 0.30f + flutter[0]) * dt;
                leaf.z += (windZ * 0.30f + flutter[2]) * dt;
                leaf.y += (-(0.62f + 0.20f * thunder) + flutter[1]) * dt;
                cursorPos.set((int) Math.floor(leaf.x), (int) Math.floor(leaf.y - 0.04), (int) Math.floor(leaf.z));
                BlockState state = level.getBlockState(cursorPos);
                FluidState fluid = state.getFluidState();
                if (fluid.is(FluidTags.WATER)) {
                    float surfaceY = cursorPos.getY() + fluid.getHeight(level, cursorPos);
                    if (leaf.y <= surfaceY + 0.08) {
                        leaf.state = 1;
                        leaf.surfaceY = surfaceY;
                        leaf.y = surfaceY + 0.02;
                        leaf.floatTimer = 0.0f;
                    }
                } else if (!state.isAir() && (state.isSolidRender() || state.blocksMotion())
                        && leaf.y <= cursorPos.getY() + 1.06) {
                    leaf.state = 2;
                    leaf.y = Math.max(leaf.y, cursorPos.getY() + 1.03);
                    leaf.dissolveTimer = 0.55f;
                }
            } else if (leaf.state == 1) {
                leaf.floatTimer += dt;
                leaf.x += (windX * 0.045f + 0.07f * (float) Math.sin(simTime * 1.3f + leaf.phase)) * dt;
                leaf.z += (windZ * 0.045f + 0.07f * (float) Math.cos(simTime * 1.1f + leaf.phase * 1.7f)) * dt;
                leaf.y = leaf.surfaceY + 0.02f + 0.012f * (float) Math.sin(simTime * 2.2f + leaf.phase);
                cursorPos.set((int) Math.floor(leaf.x), (int) Math.floor(leaf.surfaceY - 0.1), (int) Math.floor(leaf.z));
                if (!level.getFluidState(cursorPos).is(FluidTags.WATER)) {
                    leaf.state = 2;
                    leaf.dissolveTimer = 0.45f;
                } else if (leaf.floatTimer > 3.0f) {
                    leaf.state = 2;
                    leaf.dissolveTimer = 0.6f;
                }
            } else {
                leaf.dissolveTimer -= dt;
                scale = Math.clamp(leaf.dissolveTimer / 0.6f, 0.0f, 1.0f);
                if (leaf.dissolveTimer <= 0.0f) {
                    leaves.remove(i);
                    continue;
                }
            }
            double distSq = distSq(leaf.x, leaf.y, leaf.z, camX, camY, camZ);
            if (leaf.age >= leaf.life || distSq > (double) (radius + 12) * (radius + 12)) {
                leaves.remove(i);
                continue;
            }
            emitSprite(AmbientParticles.KIND_LEAF, leaf.x, leaf.y, leaf.z,
                    leaf.prevX, leaf.prevY, leaf.prevZ,
                    leaf.size * scale, leaf.colorArgb, 0.0f);
        }
    }

    private void updateFireflies(float dt, double camX, double camY, double camZ,
                                 int radius, float amount, float night) {
        int maxFireflies = (int) Math.max(4, Math.min(AmbientParticles.MAX_FIREFLIES,
                (10 + 10 * amount) * 0.9f));
        int target = (int) Math.round(maxFireflies * Math.min(1.0f, night * 1.35f));
        double radiusSq = (double) radius * radius;
        double evictSq = (double) (radius + 8) * (radius + 8);
        if (target == 0) {
            fireflies.clear();
            return;
        }
        int visible = 0;
        for (Firefly f : fireflies) {
            if (distSq(f.x, f.y, f.z, camX, camY, camZ) <= radiusSq) {
                visible++;
            }
        }
        if (visible < target || fireflies.size() > target) {
            // Free shell fireflies (outside the render radius) when visible capacity is needed;
            // when the target is already met they stay until the radius+8 eviction boundary.
            for (int i = fireflies.size() - 1; i >= 0; i--) {
                Firefly f = fireflies.get(i);
                if (distSq(f.x, f.y, f.z, camX, camY, camZ) > radiusSq) {
                    fireflies.remove(i);
                }
            }
        }
        while (fireflies.size() > target) {
            fireflies.remove(fireflies.size() - 1);
        }
        if (fireflies.size() < target && !fireflyAnchors.isEmpty()) {
            FireflyAnchor anchor = null;
            for (int attempt = 0; attempt < 6; attempt++) {
                FireflyAnchor candidate = fireflyAnchors.get(rng.nextInt(fireflyAnchors.size()));
                if (distSq(candidate.x, candidate.y, candidate.z, camX, camY, camZ) <= radiusSq) {
                    anchor = candidate;
                    break;
                }
            }
            if (anchor != null) {
                Firefly f = new Firefly();
                f.ax = anchor.x + (rng.nextDouble() - 0.5) * 0.8;
                f.ay = anchor.y;
                f.az = anchor.z + (rng.nextDouble() - 0.5) * 0.8;
                f.x = f.ax;
                f.y = f.ay + 0.25;
                f.z = f.az;
                f.prevX = f.x;
                f.prevY = f.y;
                f.prevZ = f.z;
                f.phase = rng.nextFloat() * TAU;
                f.radius = 0.35f + rng.nextFloat() * 0.55f;
                f.speed = 0.28f + rng.nextFloat() * 0.32f;
                int slot = 0;
                boolean free = false;
                for (; slot < AmbientParticles.MAX_FIREFLIES; slot++) {
                    boolean used = false;
                    for (Firefly other : fireflies) {
                        if (other.slot == slot) {
                            used = true;
                            break;
                        }
                    }
                    if (!used) {
                        free = true;
                        break;
                    }
                }
                f.slot = free ? slot : fireflies.size() % AmbientParticles.MAX_FIREFLIES;
                fireflies.add(f);
            }
        }
        float pulseScale = 0.85f * Math.clamp(amount, 0.25f, 1.6f);
        for (int i = fireflies.size() - 1; i >= 0; i--) {
            Firefly f = fireflies.get(i);
            f.prevX = f.x;
            f.prevY = f.y;
            f.prevZ = f.z;
            float t = simTime;
            f.x = f.ax + Math.cos(t * f.speed + f.phase) * f.radius
                    + 0.22 * Math.sin(t * 0.41f + f.phase * 2.1f);
            f.y = f.ay + 0.25 + 0.22 * Math.sin(t * 0.63f + f.phase * 1.7f);
            f.z = f.az + Math.sin(t * f.speed + f.phase) * f.radius
                    + 0.22 * Math.cos(t * 0.37f + f.phase * 1.3f);
            double dist = distSq(f.x, f.y, f.z, camX, camY, camZ);
            if (dist > evictSq) {
                fireflies.remove(i);
                continue;
            }
            if (dist > radiusSq) {
                continue;
            }
            float pulse = AmbientParticles.fireflyPulse(t, f.phase);
            float emission = FIREFLY_EMISSION_CD_M2 * pulse * night;
            emitSprite(AmbientParticles.KIND_FIREFLY, f.x, f.y, f.z,
                    f.prevX, f.prevY, f.prevZ,
                    0.065f + 0.02f * pulse, FIREFLY_TINT, emission);
            lightOffers.add(new DynamicLightCollector.AmbientOffer(
                    DynamicLightSourceId.firefly(FIREFLY_STABLE_SEED, f.slot),
                    f.x, f.y, f.z, FIREFLY_PROFILE, pulse * pulseScale, night));
        }
    }

    private void updateWaterfalls(float dt, float windX, float windZ,
                                  float amount, float densityConfig, int quality) {
        int maxPuffs = (int) Math.max(8, Math.min(AmbientParticles.MAX_MIST_PUFFS,
                (24 + 28 * amount) * 1.5f));
        if (!waterfallAnchors.isEmpty() && mistPuffs.size() < maxPuffs) {
            float rate = waterfallAnchors.size() * 4.5f * Math.clamp(amount, 0.2f, 1.8f);
            mistAccumulator += rate * dt;
            int spawned = 0;
            while (mistAccumulator >= 1.0f && mistPuffs.size() < maxPuffs && spawned < 4) {
                mistAccumulator -= 1.0f;
                WaterfallAnchor anchor = waterfallAnchors.get(rng.nextInt(waterfallAnchors.size()));
                MistPuff puff = new MistPuff();
                puff.x = anchor.x + (rng.nextDouble() - 0.5) * 1.5;
                puff.y = anchor.y + rng.nextDouble() * 0.35;
                puff.z = anchor.z + (rng.nextDouble() - 0.5) * 1.5;
                puff.prevX = puff.x;
                puff.prevY = puff.y;
                puff.prevZ = puff.z;
                puff.vx = (float) ((rng.nextDouble() - 0.5) * 0.75);
                puff.vy = 0.38f + rng.nextFloat() * 0.42f;
                puff.vz = (float) ((rng.nextDouble() - 0.5) * 0.75);
                puff.age = 0.0f;
                puff.life = 1.4f + rng.nextFloat() * 0.9f;
                puff.sizeStart = 0.45f + rng.nextFloat() * 0.35f;
                puff.sizeEnd = 1.25f + rng.nextFloat() * 0.65f;
                puff.phase = rng.nextFloat() * TAU;
                mistPuffs.add(puff);
                spawned++;
            }
        }
        for (int i = mistPuffs.size() - 1; i >= 0; i--) {
            MistPuff p = mistPuffs.get(i);
            p.prevX = p.x;
            p.prevY = p.y;
            p.prevZ = p.z;
            p.age += dt;
            if (p.age >= p.life) {
                mistPuffs.remove(i);
                continue;
            }
            float tNorm = p.age / p.life;
            float swirl = 0.30f * (float) Math.sin(simTime * 1.7f + p.phase);
            p.x += (p.vx + windX * 0.04f + swirl) * dt;
            p.y += p.vy * dt;
            p.z += (p.vz + windZ * 0.04f - swirl * 0.7f) * dt;
            p.vy *= Math.max(0.0f, 1.0f - 0.55f * dt);
            float grow = 1.0f - (1.0f - tNorm) * (1.0f - tNorm);
            float fadeIn = Math.clamp(p.age / 0.15f, 0.0f, 1.0f);
            float fadeOut = 1.0f - Math.clamp((tNorm - 0.65f) / 0.35f, 0.0f, 1.0f);
            float size = (p.sizeStart + (p.sizeEnd - p.sizeStart) * grow) * fadeIn * fadeOut;
            emitSprite(AmbientParticles.KIND_MIST, p.x, p.y, p.z,
                    p.prevX, p.prevY, p.prevZ,
                    Math.max(0.05f, size), MIST_TINT, 0.0f);
        }
        float qualityBoost = switch (quality) {
            case 0 -> 0.75f;
            case 2 -> 1.25f;
            default -> 1.0f;
        };
        for (int i = 0; i < waterfallAnchors.size() && mistOutputs.size() < AmbientParticles.MAX_MIST_SOURCES; i++) {
            WaterfallAnchor a = waterfallAnchors.get(i);
            float density = a.density * Math.clamp(densityConfig, 0.3f, 2.0f) * qualityBoost;
            mistOutputs.add(new RtAmbientEffectsBuffer.Mist(
                    a.x, a.y + 0.35, a.z, 2.8f, density, 0.55f, 0.25f));
        }
    }

    private void updateDrips(ClientLevel level, float dt, float amount, float densityConfig, int quality) {
        int maxDrips = (int) Math.max(6, Math.min(AmbientParticles.MAX_DRIP_DROPS, 16 + 14 * amount));
        float qualityBoost = quality == 0 ? 0.7f : (quality == 2 ? 1.35f : 1.0f);
        float densityScale = Math.max(0.25f, densityConfig) * qualityBoost;
        for (DripAnchor anchor : dripAnchors) {
            anchor.cooldown -= dt;
            if (anchor.cooldown <= 0.0f && drips.size() < maxDrips) {
                anchor.cooldown = (0.55f + rng.nextFloat() * 0.8f) / densityScale;
                Drip drip = new Drip();
                drip.x = anchor.x + (rng.nextDouble() - 0.5) * 0.25;
                drip.startY = anchor.y;
                drip.y = drip.startY;
                drip.z = anchor.z + (rng.nextDouble() - 0.5) * 0.25;
                drip.prevX = drip.x;
                drip.prevY = drip.y;
                drip.prevZ = drip.z;
                drip.landingY = anchor.landingY;
                drip.water = anchor.water;
                drip.age = 0.0f;
                drips.add(drip);
            }
        }
        for (int i = drips.size() - 1; i >= 0; i--) {
            Drip d = drips.get(i);
            d.prevX = d.x;
            d.prevY = d.y;
            d.prevZ = d.z;
            d.age += dt;
            d.y = d.startY - AmbientParticles.dripFallDistance(d.age);
            if (d.age > 4.0f || d.y <= d.landingY) {
                if (d.water) {
                    RippleState ripple = new RippleState();
                    ripple.worldX = d.x;
                    ripple.worldZ = d.z;
                    ripple.age = 0.0f;
                    ripple.strength = 1.0f;
                    ripple.radius = 1.7f;
                    ripple.width = 0.034f;
                    ripple.seed = rng.nextFloat() * TAU;
                    ripples.add(ripple);
                    if (ripples.size() > AmbientParticles.MAX_RIPPLES) {
                        ripples.remove(0);
                    }
                }
                drips.remove(i);
                continue;
            }
            emitSprite(AmbientParticles.KIND_DRIP, d.x, d.y, d.z,
                    d.prevX, d.prevY, d.prevZ, 0.055f, DRIP_TINT, 0.0f);
        }
    }

    private void updateRipples(float dt) {
        for (int i = ripples.size() - 1; i >= 0; i--) {
            RippleState r = ripples.get(i);
            r.age += dt;
            if (r.age > AmbientParticles.RIPPLE_LIFETIME_SECONDS) {
                ripples.remove(i);
            }
        }
    }

    private void emitSprite(int kind, double x, double y, double z,
                            double prevX, double prevY, double prevZ,
                            float size, int colorArgb, float emission) {
        if (spriteCount >= spritePool.size()) {
            spritePool.add(new Sprite());
        }
        spritePool.get(spriteCount).set(kind, x, y, z, prevX, prevY, prevZ, size, colorArgb, emission);
        spriteCount++;
    }

    private static double distSq(double x, double y, double z, double cx, double cy, double cz) {
        double dx = x - cx;
        double dy = y - cy;
        double dz = z - cz;
        return dx * dx + dy * dy + dz * dz;
    }

    // ---- Outputs -----------------------------------------------------------------------------

    public int spriteCount() {
        return spriteCount;
    }

    public Sprite sprite(int index) {
        return spritePool.get(index);
    }

    public List<DynamicLightCollector.AmbientOffer> lightOffers() {
        return lightOffers;
    }

    public List<RtAmbientEffectsBuffer.Ripple> rippleOutputs() {
        return rippleOutputs;
    }

    public List<RtAmbientEffectsBuffer.Mist> mistOutputs() {
        return mistOutputs;
    }

    public boolean hasMist() {
        return !mistOutputs.isEmpty();
    }

    public boolean hasRipples() {
        return !rippleOutputs.isEmpty();
    }

    public int leafCount() {
        return leaves.size();
    }

    public int fireflyCount() {
        return fireflies.size();
    }

    public int mistPuffCount() {
        return mistPuffs.size();
    }

    public int dripCount() {
        return drips.size();
    }

    public int rippleCount() {
        return ripples.size();
    }

    public int mistSourceCount() {
        return mistOutputs.size();
    }

    public int anchorCount() {
        return leafAnchors.size() + fireflyAnchors.size() + waterfallAnchors.size() + dripAnchors.size();
    }

    public int scanTaskCount() {
        return tasks.size();
    }

    public int scanBudgetUsedLastFrame() {
        return scanBudgetUsedLastFrame;
    }

    /** Compact status string for F3 and visual-test state logs. */
    public String debugSummary() {
        return "leaves=" + leaves.size() + "/" + leafAnchors.size()
                + " fireflies=" + fireflies.size() + "/" + fireflyAnchors.size()
                + " puffs=" + mistPuffs.size() + "/" + waterfallAnchors.size()
                + " drips=" + drips.size() + " ripples=" + ripples.size()
                + " offers=" + lightOffers.size()
                + " scan=" + tasks.size() + "t/" + scanBudgetUsedLastFrame + "b";
    }
}
