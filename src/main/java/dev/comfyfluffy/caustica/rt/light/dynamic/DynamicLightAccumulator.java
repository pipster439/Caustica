package dev.comfyfluffy.caustica.rt.light.dynamic;

import java.nio.ByteBuffer;

/**
 * Reusable nearest-source accumulator. Positions are converted from world space to the frame's
 * rebased terrain space while camera distance is measured in world space. The fixed arrays make
 * steady-state collection allocation-free.
 */
public final class DynamicLightAccumulator {
    public static final int MAX_CAPACITY = 256;
    public static final float MAX_INTENSITY_CD = 100_000.0f;
    public static final float MIN_RADIUS = 0.25f;
    public static final float MAX_RADIUS = 64.0f;
    public static final float MIN_BRIGHTNESS = 0.0f;
    public static final float MAX_BRIGHTNESS = 4.0f;
    public static final float MIN_RANGE_MULTIPLIER = 0.25f;
    public static final float MAX_RANGE_MULTIPLIER = 4.0f;

    private final long[] ids = new long[MAX_CAPACITY];
    private final float[] x = new float[MAX_CAPACITY];
    private final float[] y = new float[MAX_CAPACITY];
    private final float[] z = new float[MAX_CAPACITY];
    private final float[] radius = new float[MAX_CAPACITY];
    private final float[] r = new float[MAX_CAPACITY];
    private final float[] g = new float[MAX_CAPACITY];
    private final float[] b = new float[MAX_CAPACITY];
    private final int[] flags = new int[MAX_CAPACITY];
    private final double[] distanceSquared = new double[MAX_CAPACITY];
    private final float[] weights = new float[MAX_CAPACITY];
    private final double[] aliasScaled = new double[MAX_CAPACITY];
    private final int[] aliasIndex = new int[MAX_CAPACITY];
    private final int[] aliasSmall = new int[MAX_CAPACITY];
    private final int[] aliasLarge = new int[MAX_CAPACITY];

    private int count;
    private int limit;
    private double camX;
    private double camY;
    private double camZ;
    private double originX;
    private double originY;
    private double originZ;
    private float brightness;
    private float rangeMultiplier;

    public void begin(int limit, float brightness, float rangeMultiplier,
                      double camX, double camY, double camZ,
                      double originX, double originY, double originZ) {
        this.limit = Math.clamp(limit, 0, MAX_CAPACITY);
        if (!Double.isFinite(camX) || !Double.isFinite(camY) || !Double.isFinite(camZ)
                || !Double.isFinite(originX) || !Double.isFinite(originY)
                || !Double.isFinite(originZ)) {
            this.limit = 0;
        }
        this.brightness = Float.isFinite(brightness)
                ? Math.clamp(brightness, MIN_BRIGHTNESS, MAX_BRIGHTNESS) : MIN_BRIGHTNESS;
        this.rangeMultiplier = Float.isFinite(rangeMultiplier)
                ? Math.clamp(rangeMultiplier, MIN_RANGE_MULTIPLIER, MAX_RANGE_MULTIPLIER) : 1.0f;
        this.camX = camX;
        this.camY = camY;
        this.camZ = camZ;
        this.originX = originX;
        this.originY = originY;
        this.originZ = originZ;
        this.count = 0;
    }

    /**
     * Offer one source. {@code fade} is the water response multiplier; {@code sourceFlags} carries the
     * source-category bits and is combined with the active/water/fading bits here.
     * {@code exclusionRadius} is packed into the flags' high byte so the NEE shader can stop its
     * shadow ray before the emitter's own geometry.
     */
    public boolean offer(long id, double worldX, double worldY, double worldZ,
                         DynamicLightProfile profile, float intensityScale, float fade,
                         float exclusionRadius, int sourceFlags) {
        if (limit <= 0 || profile == null) {
            return false;
        }
        if (!Double.isFinite(worldX) || !Double.isFinite(worldY) || !Double.isFinite(worldZ)) {
            return false;
        }
        if (!Float.isFinite(intensityScale) || intensityScale <= 0.0f
                || !Float.isFinite(fade) || fade <= 0.0f
                || !Float.isFinite(exclusionRadius) || exclusionRadius < 0.0f) {
            return false;
        }
        float intensity = profile.intensityCd() * brightness * intensityScale * fade;
        if (!Float.isFinite(intensity) || intensity <= 0.0f) {
            return false;
        }
        intensity = Math.min(intensity, MAX_INTENSITY_CD);
        float lightRadius = Math.clamp(profile.radiusBlocks() * rangeMultiplier,
                MIN_RADIUS, MAX_RADIUS);

        double dx = worldX - camX;
        double dy = worldY - camY;
        double dz = worldZ - camZ;
        double distance2 = dx * dx + dy * dy + dz * dz;
        if (!Double.isFinite(distance2)) {
            return false;
        }
        if (indexOfId(id) >= 0) {
            return false;
        }

        int destination = count < limit ? count : farthestSlot();
        if (destination < 0) {
            return false;
        }
        if (count >= limit) {
            boolean closer = distance2 < distanceSquared[destination]
                    || distance2 == distanceSquared[destination] && id < ids[destination];
            if (!closer) {
                return false;
            }
        } else {
            count++;
        }

        float luma = 0.27222872f * profile.r()
                + 0.67408177f * profile.g()
                + 0.05368952f * profile.b();
        float scale = luma > 1.0e-6f ? intensity / luma : intensity;

        ids[destination] = id;
        x[destination] = (float) (worldX - originX);
        y[destination] = (float) (worldY - originY);
        z[destination] = (float) (worldZ - originZ);
        radius[destination] = lightRadius;
        r[destination] = profile.r() * scale;
        g[destination] = profile.g() * scale;
        b[destination] = profile.b() * scale;
        int lightFlags = sourceFlags | DynamicLightFlags.ACTIVE;
        if (profile.waterSensitive()) {
            lightFlags |= DynamicLightFlags.WATER_SENSITIVE;
        }
        if (fade < 0.999f) {
            lightFlags |= DynamicLightFlags.FADING;
        }
        lightFlags = DynamicLightFlags.packSourceRadius(lightFlags, exclusionRadius);
        flags[destination] = lightFlags;
        distanceSquared[destination] = distance2;
        return true;
    }

    public int count() {
        return count;
    }

    /**
     * Sample the retained point lights at a world-space position and return a vanilla-compatible block
     * light level in {@code [0, 15]}. Used to drive screen-fixed first-person hand lighting from the
     * same dynamic emitters that illuminate the ray-traced scene.
     */
    public int lightLevelAt(double worldX, double worldY, double worldZ) {
        if (count <= 0 || !Double.isFinite(worldX) || !Double.isFinite(worldY)
                || !Double.isFinite(worldZ)) {
            return 0;
        }
        float best = 0.0f;
        for (int i = 0; i < count; i++) {
            double dx = (x[i] + originX) - worldX;
            double dy = (y[i] + originY) - worldY;
            double dz = (z[i] + originZ) - worldZ;
            double distanceSquared = dx * dx + dy * dy + dz * dz;
            float r = radius[i];
            if (!(r > 0.0f) || distanceSquared >= (double) r * r) {
                continue;
            }
            double distance = Math.sqrt(distanceSquared);
            float t = (float) (distance / r);
            float window = t <= 0.80f ? 1.0f : 1.0f - smoothstep(0.80f, 1.0f, t);
            float luma = 0.27222872f * this.r[i] + 0.67408177f * this.g[i]
                    + 0.05368952f * this.b[i];
            float strength = Math.clamp(0.55f + 0.45f * (float) Math.sqrt(luma / 320.0f),
                    0.55f, 1.0f);
            float level = 15.0f * (1.0f - t) * window * strength;
            if (level > best) {
                best = level;
            }
        }
        return Math.clamp(Math.round(best), 0, 15);
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        float t = Math.clamp((x - edge0) / (edge1 - edge0), 0.0f, 1.0f);
        return t * t * (3.0f - 2.0f * t);
    }

    public int limit() {
        return limit;
    }

    public boolean fadeActive() {
        for (int i = 0; i < count; i++) {
            if ((flags[i] & DynamicLightFlags.FADING) != 0) {
                return true;
            }
        }
        return false;
    }

    public void writeTo(ByteBuffer dst) {
        int required = count * DynamicLightPacker.BYTES;
        if (dst.capacity() < required) {
            throw new IllegalArgumentException("dynamic-light buffer is too small: " + dst.capacity());
        }
        sortByDistance();
        for (int i = 0; i < count; i++) {
            DynamicLightPacker.write(dst, i * DynamicLightPacker.BYTES,
                    x[i], y[i], z[i], radius[i], r[i], g[i], b[i], flags[i]);
        }
    }

    /**
     * Build and write the Vose alias table after the light records. Each light's proposal weight
     * combines emitted luminance, finite support radius, and camera distance so nearby bright
     * lights dominate sampling while every included light keeps a strictly positive probability.
     * Layout matches {@link DynamicLightAliasLayout} and the shader-side lookup.
     */
    public void writeAliasTo(ByteBuffer dst, int capacity) {
        if (capacity <= 0 || capacity < count) {
            throw new IllegalArgumentException("dynamic-light alias capacity " + capacity
                    + " cannot hold " + count + " lights");
        }
        int required = DynamicLightAliasLayout.totalBytes(capacity);
        if (dst.capacity() < required) {
            throw new IllegalArgumentException("dynamic-light buffer is too small: " + dst.capacity());
        }
        sortByDistance();
        double weightSum = 0.0;
        for (int i = 0; i < count; i++) {
            float luma = 0.27222872f * r[i] + 0.67408177f * g[i] + 0.05368952f * b[i];
            double r2 = (double) radius[i] * (double) radius[i];
            double weight = Math.max(0.0, luma) * r2 / (distanceSquared[i] + r2 + 1.0e-4);
            if (!(weight > 0.0) || !Double.isFinite(weight)) {
                weight = 1.0e-12;
            }
            float weightF = (float) weight;
            if (!(weightF > 0.0f)) {
                weightF = Float.MIN_NORMAL;
            }
            weights[i] = weightF;
            weightSum += weightF;
        }
        int header = DynamicLightAliasLayout.headerOffset(capacity);
        float invWeightSum = weightSum > 0.0 ? (float) (1.0 / weightSum) : 0.0f;
        dst.putFloat(header + DynamicLightAliasLayout.INV_WEIGHT_SUM_OFFSET, invWeightSum);
        dst.putInt(header + DynamicLightAliasLayout.INV_WEIGHT_SUM_OFFSET + 4, 0);
        if (count == 0) {
            return;
        }
        int smallCount = 0;
        int largeCount = 0;
        for (int i = 0; i < count; i++) {
            aliasScaled[i] = weights[i] * (double) count / weightSum;
            if (aliasScaled[i] < 1.0) {
                aliasSmall[smallCount++] = i;
            } else {
                aliasLarge[largeCount++] = i;
            }
        }
        while (smallCount > 0 && largeCount > 0) {
            int small = aliasSmall[--smallCount];
            int large = aliasLarge[--largeCount];
            aliasIndex[small] = large;
            aliasScaled[large] = aliasScaled[large] + aliasScaled[small] - 1.0;
            if (aliasScaled[large] < 1.0) {
                aliasSmall[smallCount++] = large;
            } else {
                aliasLarge[largeCount++] = large;
            }
        }
        while (largeCount > 0) {
            int large = aliasLarge[--largeCount];
            aliasIndex[large] = large;
            aliasScaled[large] = 1.0;
        }
        while (smallCount > 0) {
            int small = aliasSmall[--smallCount];
            aliasIndex[small] = small;
            aliasScaled[small] = 1.0;
        }
        for (int i = 0; i < count; i++) {
            float accept = (float) Math.clamp(aliasScaled[i], 0.0, 1.0);
            DynamicLightAliasPacker.write(dst, DynamicLightAliasLayout.aliasEntryOffset(capacity, i),
                    aliasIndex[i], accept);
            dst.putFloat(DynamicLightAliasLayout.weightOffset(capacity, i), weights[i]);
        }
    }

    private int indexOfId(long id) {
        for (int i = 0; i < count; i++) {
            if (ids[i] == id) {
                return i;
            }
        }
        return -1;
    }

    private int farthestSlot() {
        if (count == 0) {
            return -1;
        }
        int farthest = 0;
        for (int i = 1; i < count; i++) {
            if (distanceSquared[i] > distanceSquared[farthest]
                    || distanceSquared[i] == distanceSquared[farthest] && ids[i] > ids[farthest]) {
                farthest = i;
            }
        }
        return farthest;
    }

    private void sortByDistance() {
        for (int i = 1; i < count; i++) {
            long keyId = ids[i];
            float keyX = x[i];
            float keyY = y[i];
            float keyZ = z[i];
            float keyRadius = radius[i];
            float keyR = r[i];
            float keyG = g[i];
            float keyB = b[i];
            int keyFlags = flags[i];
            double keyDistance = distanceSquared[i];
            int j = i - 1;
            while (j >= 0 && (distanceSquared[j] > keyDistance
                    || distanceSquared[j] == keyDistance && ids[j] > keyId)) {
                ids[j + 1] = ids[j];
                x[j + 1] = x[j];
                y[j + 1] = y[j];
                z[j + 1] = z[j];
                radius[j + 1] = radius[j];
                r[j + 1] = r[j];
                g[j + 1] = g[j];
                b[j + 1] = b[j];
                flags[j + 1] = flags[j];
                distanceSquared[j + 1] = distanceSquared[j];
                j--;
            }
            ids[j + 1] = keyId;
            x[j + 1] = keyX;
            y[j + 1] = keyY;
            z[j + 1] = keyZ;
            radius[j + 1] = keyRadius;
            r[j + 1] = keyR;
            g[j + 1] = keyG;
            b[j + 1] = keyB;
            flags[j + 1] = keyFlags;
            distanceSquared[j + 1] = keyDistance;
        }
    }
}
