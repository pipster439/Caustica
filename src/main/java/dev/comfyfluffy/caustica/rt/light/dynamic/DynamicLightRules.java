package dev.comfyfluffy.caustica.rt.light.dynamic;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure source classification and water response rules. Registry objects are resolved by the render
 * collector; this class deliberately depends only on stable resource ids so the rules are testable
 * without bootstrapping Minecraft.
 */
public final class DynamicLightRules {
    private static final float[] WARM = {1.00f, 0.62f, 0.28f};
    private static final float[] SOUL = {0.32f, 0.78f, 1.00f};
    private static final float[] COPPER = {0.38f, 1.00f, 0.55f};
    private static final float[] SEA = {0.45f, 0.92f, 1.00f};
    private static final float[] LAVA = {1.00f, 0.42f, 0.12f};
    private static final float[] BLAZE_COLOR = {1.00f, 0.72f, 0.18f};
    private static final float[] MAGMA = {1.00f, 0.38f, 0.10f};
    private static final float[] OCHRE = {1.00f, 0.75f, 0.30f};
    private static final float[] VERDANT = {0.55f, 1.00f, 0.70f};
    private static final float[] PEARL = {1.00f, 0.55f, 0.85f};
    private static final float[] SHROOM = {1.00f, 0.52f, 0.18f};
    private static final float[] REDSTONE = {1.00f, 0.10f, 0.04f};
    private static final float[] AMETHYST = {0.72f, 0.42f, 1.00f};
    private static final float[] ALLAY_COLOR = {0.45f, 0.78f, 1.00f};
    private static final float[] VEX_COLOR = {0.55f, 0.65f, 1.00f};
    private static final float[] SPECTRAL = {1.00f, 0.95f, 0.45f};
    private static final float[] WHITE = {1.00f, 1.00f, 1.00f};

    public static final float UNDERWATER_FADE_DEPTH = 0.75f;

    private static final DynamicLightProfile LAVA_BUCKET = profile(520.0f, 12.0f, LAVA, false);
    private static final DynamicLightProfile GLOWSTONE = profile(320.0f, 15.0f, WARM, false);
    private static final DynamicLightProfile GLOWSTONE_DUST = profile(24.0f, 6.0f, WARM, false);
    private static final DynamicLightProfile SEA_LANTERN = profile(260.0f, 14.0f, SEA, false);
    private static final DynamicLightProfile SHROOMLIGHT = profile(220.0f, 13.0f, SHROOM, false);
    private static final DynamicLightProfile OCHRE_FROGLIGHT = profile(180.0f, 12.0f, OCHRE, false);
    private static final DynamicLightProfile VERDANT_FROGLIGHT = profile(180.0f, 12.0f, VERDANT, false);
    private static final DynamicLightProfile PEARLESCENT_FROGLIGHT =
            profile(180.0f, 12.0f, PEARL, false);
    private static final DynamicLightProfile TORCH = profile(45.0f, 10.0f, WARM, true);
    private static final DynamicLightProfile SOUL_TORCH = profile(42.0f, 10.0f, SOUL, true);
    private static final DynamicLightProfile COPPER_TORCH = profile(55.0f, 11.0f, COPPER, true);
    private static final DynamicLightProfile REDSTONE_TORCH = profile(8.0f, 6.0f, REDSTONE, true);
    private static final DynamicLightProfile LANTERN = profile(65.0f, 11.0f, WARM, false);
    private static final DynamicLightProfile SOUL_LANTERN = profile(60.0f, 11.0f, SOUL, false);
    private static final DynamicLightProfile COPPER_LANTERN = profile(70.0f, 12.0f, COPPER, false);
    private static final DynamicLightProfile CONDUIT = profile(300.0f, 16.0f, SEA, false);
    private static final DynamicLightProfile CAMPFIRE = profile(130.0f, 12.0f, WARM, true);
    private static final DynamicLightProfile SOUL_CAMPFIRE = profile(110.0f, 12.0f, SOUL, true);
    private static final DynamicLightProfile JACK_O_LANTERN = profile(80.0f, 11.0f, WARM, true);
    private static final DynamicLightProfile CANDLE = profile(18.0f, 7.0f, WARM, true);
    private static final DynamicLightProfile COPPER_BULB = profile(120.0f, 11.0f, WARM, false);
    private static final DynamicLightProfile GLOW_LICHEN = profile(18.0f, 7.0f, SEA, false);
    private static final DynamicLightProfile SEA_PICKLE = profile(25.0f, 7.0f, SEA, false);
    private static final DynamicLightProfile MAGMA_BLOCK = profile(100.0f, 10.0f, MAGMA, false);
    private static final DynamicLightProfile MAGMA_CREAM = profile(28.0f, 6.0f, MAGMA, false);
    private static final DynamicLightProfile BLAZE_ROD = profile(45.0f, 8.0f, BLAZE_COLOR, true);
    private static final DynamicLightProfile BLAZE_POWDER = profile(24.0f, 6.0f, BLAZE_COLOR, true);
    private static final DynamicLightProfile GLOW_INK_SAC = profile(20.0f, 6.0f, SEA, false);
    private static final DynamicLightProfile GLOW_BERRIES = profile(12.0f, 5.0f, SHROOM, false);
    private static final DynamicLightProfile FIRE_CHARGE = profile(80.0f, 8.0f, BLAZE_COLOR, true);
    private static final DynamicLightProfile SPECTRAL_ARROW = profile(55.0f, 6.0f, SPECTRAL, false);
    private static final DynamicLightProfile FIREWORK_ROCKET = profile(35.0f, 7.0f, WARM, true);
    private static final DynamicLightProfile CRYING_OBSIDIAN = profile(25.0f, 8.0f, AMETHYST, false);
    private static final DynamicLightProfile RESPAWN_ANCHOR = profile(60.0f, 10.0f, AMETHYST, false);
    private static final DynamicLightProfile AMETHYST_CLUSTER = profile(20.0f, 7.0f, AMETHYST, false);
    private static final DynamicLightProfile ENDER_EYE = profile(18.0f, 6.0f, SEA, false);
    private static final DynamicLightProfile NETHER_STAR = profile(80.0f, 10.0f, WHITE, false);
    private static final DynamicLightProfile PRISMARINE_CRYSTALS = profile(15.0f, 5.0f, SEA, false);

    private static final DynamicLightProfile BLAZE = profile(180.0f, 10.0f, BLAZE_COLOR, true);
    private static final DynamicLightProfile GLOW_SQUID = profile(45.0f, 8.0f, SEA, false);
    private static final DynamicLightProfile MAGMA_CUBE = profile(110.0f, 9.0f, MAGMA, false);
    private static final DynamicLightProfile ALLAY = profile(28.0f, 6.0f, ALLAY_COLOR, false);
    private static final DynamicLightProfile VEX = profile(20.0f, 5.0f, VEX_COLOR, false);
    private static final DynamicLightProfile SMALL_FIREBALL =
            profile(90.0f, 8.0f, BLAZE_COLOR, true);
    private static final DynamicLightProfile FIREBALL =
            profile(180.0f, 11.0f, BLAZE_COLOR, true);
    private static final DynamicLightProfile DRAGON_FIREBALL = profile(140.0f, 10.0f, MAGMA, true);
    private static final DynamicLightProfile SPECTRAL_ARROW_ENTITY =
            profile(55.0f, 6.0f, SPECTRAL, false);
    private static final DynamicLightProfile EVOKER_FANGS = profile(40.0f, 7.0f, WHITE, false);
    private static final DynamicLightProfile GLOW_ITEM_FRAME = profile(15.0f, 5.0f, WARM, false);

    public static final DynamicLightProfile BURNING_ENTITY = profile(90.0f, 7.0f, LAVA, true);

    private static final Map<String, DynamicLightProfile> ITEM_PROFILES = itemProfiles();
    private static final Map<String, EntityLightProfile> ENTITY_PROFILES = entityProfiles();

    private DynamicLightRules() {
    }

    /**
     * Resolve an item's dynamic-light profile. A block item emits only while its default block state
     * has non-zero light emission; item-only entries such as lava buckets and blaze rods are not
     * gated by block state.
     */
    public static DynamicLightProfile itemProfile(String itemId, String blockId,
                                                  int blockLightEmission, boolean blockItem) {
        String id = normalizeId(itemId);
        DynamicLightProfile explicit = ITEM_PROFILES.get(id);
        if (explicit != null && (!blockItem || blockLightEmission > 0)) {
            return explicit;
        }
        if (!blockItem || blockLightEmission <= 0) {
            return null;
        }
        String itemPath = path(id);
        if (itemPath.endsWith("_candle")) {
            return CANDLE;
        }
        if (itemPath.endsWith("copper_torch")) {
            return COPPER_TORCH;
        }
        if (itemPath.endsWith("copper_lantern")) {
            return COPPER_LANTERN;
        }
        if (itemPath.endsWith("copper_bulb")) {
            return COPPER_BULB;
        }
        String block = normalizeId(blockId != null ? blockId : id);
        float light = Math.min(blockLightEmission, 15);
        float intensity = 1.25f * light * light;
        float radius = 3.5f + 0.75f * light;
        return profile(intensity, radius, colourForBlock(block), isWaterSensitiveBlock(block));
    }

    public static EntityLightProfile entityProfile(String entityTypeId) {
        return ENTITY_PROFILES.get(normalizeId(entityTypeId));
    }

    /**
     * Water-sensitive sources fade over {@link #UNDERWATER_FADE_DEPTH} blocks below the water surface.
     * Non-sensitive emitters and the disabled-extinguish setting retain full intensity.
     */
    public static float underwaterFade(boolean waterSensitive, boolean extinguish, float submergedDepth) {
        if (!waterSensitive || !extinguish || !(submergedDepth > 0.0f)) {
            return 1.0f;
        }
        if (submergedDepth >= UNDERWATER_FADE_DEPTH) {
            return 0.0f;
        }
        float t = submergedDepth / UNDERWATER_FADE_DEPTH;
        return 1.0f - t * t * (3.0f - 2.0f * t);
    }

    public static boolean isWaterSensitiveBlock(String blockId) {
        String path = path(normalizeId(blockId));
        if (path.equals("sea_lantern")) {
            return false;
        }
        return path.contains("torch")
                || path.contains("campfire")
                || path.contains("candle")
                || path.equals("jack_o_lantern")
                || path.equals("fire")
                || path.equals("soul_fire");
    }

    private static float[] colourForBlock(String blockId) {
        String path = path(blockId);
        if (path.contains("soul")) return SOUL;
        if (path.contains("redstone")) return REDSTONE;
        if (path.contains("amethyst") || path.contains("crying_obsidian")
                || path.contains("respawn_anchor") || path.contains("sculk")) return AMETHYST;
        if (path.contains("copper")) return COPPER;
        if (path.contains("ochre_froglight")) return OCHRE;
        if (path.contains("verdant_froglight")) return VERDANT;
        if (path.contains("pearlescent_froglight")) return PEARL;
        if (path.contains("shroomlight") || path.contains("glow_berries")) return SHROOM;
        if (path.contains("sea_lantern") || path.contains("prismarine")
                || path.contains("conduit") || path.contains("glow_lichen")
                || path.contains("sea_pickle")) return SEA;
        if (path.contains("magma")) return MAGMA;
        return WARM;
    }

    private static DynamicLightProfile profile(float intensity, float radius, float[] colour,
                                               boolean waterSensitive) {
        return new DynamicLightProfile(intensity, radius, colour[0], colour[1], colour[2],
                waterSensitive);
    }

    private static String normalizeId(String id) {
        if (id == null || id.isBlank()) {
            return "minecraft:";
        }
        return id.indexOf(':') >= 0 ? id : "minecraft:" + id;
    }

    private static String path(String id) {
        int separator = id.indexOf(':');
        return separator >= 0 ? id.substring(separator + 1) : id;
    }

    private static Map<String, DynamicLightProfile> itemProfiles() {
        LinkedHashMap<String, DynamicLightProfile> map = new LinkedHashMap<>();
        put(map, "minecraft:lava_bucket", LAVA_BUCKET);
        put(map, "minecraft:glowstone", GLOWSTONE);
        put(map, "minecraft:glowstone_dust", GLOWSTONE_DUST);
        put(map, "minecraft:sea_lantern", SEA_LANTERN);
        put(map, "minecraft:shroomlight", SHROOMLIGHT);
        put(map, "minecraft:ochre_froglight", OCHRE_FROGLIGHT);
        put(map, "minecraft:verdant_froglight", VERDANT_FROGLIGHT);
        put(map, "minecraft:pearlescent_froglight", PEARLESCENT_FROGLIGHT);
        put(map, "minecraft:torch", TORCH);
        put(map, "minecraft:soul_torch", SOUL_TORCH);
        put(map, "minecraft:copper_torch", COPPER_TORCH);
        put(map, "minecraft:redstone_torch", REDSTONE_TORCH);
        put(map, "minecraft:lantern", LANTERN);
        put(map, "minecraft:soul_lantern", SOUL_LANTERN);
        put(map, "minecraft:copper_lantern", COPPER_LANTERN);
        put(map, "minecraft:conduit", CONDUIT);
        put(map, "minecraft:campfire", CAMPFIRE);
        put(map, "minecraft:soul_campfire", SOUL_CAMPFIRE);
        put(map, "minecraft:jack_o_lantern", JACK_O_LANTERN);
        put(map, "minecraft:candle", CANDLE);
        put(map, "minecraft:copper_bulb", COPPER_BULB);
        put(map, "minecraft:glow_lichen", GLOW_LICHEN);
        put(map, "minecraft:sea_pickle", SEA_PICKLE);
        put(map, "minecraft:magma_block", MAGMA_BLOCK);
        put(map, "minecraft:magma_cream", MAGMA_CREAM);
        put(map, "minecraft:blaze_rod", BLAZE_ROD);
        put(map, "minecraft:blaze_powder", BLAZE_POWDER);
        put(map, "minecraft:glow_ink_sac", GLOW_INK_SAC);
        put(map, "minecraft:glow_berries", GLOW_BERRIES);
        put(map, "minecraft:fire_charge", FIRE_CHARGE);
        put(map, "minecraft:spectral_arrow", SPECTRAL_ARROW);
        put(map, "minecraft:firework_rocket", FIREWORK_ROCKET);
        put(map, "minecraft:crying_obsidian", CRYING_OBSIDIAN);
        put(map, "minecraft:respawn_anchor", RESPAWN_ANCHOR);
        put(map, "minecraft:amethyst_cluster", AMETHYST_CLUSTER);
        put(map, "minecraft:ender_eye", ENDER_EYE);
        put(map, "minecraft:nether_star", NETHER_STAR);
        put(map, "minecraft:prismarine_crystals", PRISMARINE_CRYSTALS);
        return Collections.unmodifiableMap(map);
    }

    private static Map<String, EntityLightProfile> entityProfiles() {
        LinkedHashMap<String, EntityLightProfile> map = new LinkedHashMap<>();
        put(map, "minecraft:blaze", BLAZE, DynamicLightFlags.SOURCE_MOB);
        put(map, "minecraft:glow_squid", GLOW_SQUID, DynamicLightFlags.SOURCE_MOB);
        put(map, "minecraft:magma_cube", MAGMA_CUBE, DynamicLightFlags.SOURCE_MOB);
        put(map, "minecraft:allay", ALLAY, DynamicLightFlags.SOURCE_MOB);
        put(map, "minecraft:vex", VEX, DynamicLightFlags.SOURCE_MOB);
        put(map, "minecraft:glow_item_frame", GLOW_ITEM_FRAME, DynamicLightFlags.SOURCE_MOB);
        put(map, "minecraft:small_fireball", SMALL_FIREBALL, DynamicLightFlags.SOURCE_PROJECTILE);
        put(map, "minecraft:fireball", FIREBALL, DynamicLightFlags.SOURCE_PROJECTILE);
        put(map, "minecraft:dragon_fireball", DRAGON_FIREBALL, DynamicLightFlags.SOURCE_PROJECTILE);
        put(map, "minecraft:spectral_arrow", SPECTRAL_ARROW_ENTITY,
                DynamicLightFlags.SOURCE_PROJECTILE);
        put(map, "minecraft:evoker_fangs", EVOKER_FANGS, DynamicLightFlags.SOURCE_PROJECTILE);
        return Collections.unmodifiableMap(map);
    }

    private static void put(Map<String, DynamicLightProfile> map, String id,
                            DynamicLightProfile profile) {
        map.put(id, profile);
    }

    private static void put(Map<String, EntityLightProfile> map, String id,
                            DynamicLightProfile profile, int sourceKind) {
        map.put(id, new EntityLightProfile(profile, sourceKind));
    }

    public record EntityLightProfile(DynamicLightProfile light, int sourceKind) {
    }
}
