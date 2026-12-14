package dev.comfyfluffy.caustica.rt.light.dynamic;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DynamicLightRulesTest {
    private static final float EPSILON = 1.0e-6f;

    @Test
    void blockItemsUseDefaultStateEmissionWhenNoExplicitRuleExists() {
        DynamicLightProfile profile = DynamicLightRules.itemProfile(
                "minecraft:test_lamp", "minecraft:test_lamp", 15, true);

        assertNotNull(profile);
        assertTrue(profile.intensityCd() > 0.0f);
        assertFalse(profile.waterSensitive());
        assertNull(DynamicLightRules.itemProfile(
                "minecraft:test_lamp", "minecraft:test_lamp", 0, true));
        assertNull(DynamicLightRules.itemProfile(
                "minecraft:test_item", "minecraft:test_item", 0, false));
    }

    @Test
    void torchesAreWaterSensitiveWhileLanternsAndSealedEmittersRemainLit() {
        assertTrue(profile("minecraft:torch").waterSensitive());
        assertTrue(profile("minecraft:soul_torch").waterSensitive());
        assertTrue(profile("minecraft:copper_torch").waterSensitive());
        assertTrue(profile("minecraft:red_candle").waterSensitive());

        assertFalse(profile("minecraft:lantern").waterSensitive());
        assertFalse(profile("minecraft:soul_lantern").waterSensitive());
        assertFalse(profile("minecraft:copper_lantern").waterSensitive());
        assertFalse(profile("minecraft:waxed_exposed_copper_lantern").waterSensitive());
        assertFalse(profile("minecraft:sea_lantern").waterSensitive());
        assertFalse(profile("minecraft:conduit").waterSensitive());
        assertFalse(profile("minecraft:glowstone").waterSensitive());
        assertFalse(profile("minecraft:shroomlight").waterSensitive());
        assertFalse(profile("minecraft:ochre_froglight").waterSensitive());
        assertFalse(profile("minecraft:verdant_froglight").waterSensitive());
        assertFalse(profile("minecraft:pearlescent_froglight").waterSensitive());
        assertFalse(DynamicLightRules.isWaterSensitiveBlock("minecraft:sea_lantern"));
        assertFalse(DynamicLightRules.isWaterSensitiveBlock("minecraft:lantern"));
        assertFalse(DynamicLightRules.isWaterSensitiveBlock("minecraft:soul_lantern"));
        assertFalse(DynamicLightRules.isWaterSensitiveBlock("minecraft:copper_lantern"));
        assertTrue(DynamicLightRules.isWaterSensitiveBlock("minecraft:torch"));
        assertTrue(DynamicLightRules.isWaterSensitiveBlock("minecraft:jack_o_lantern"));
    }

    @Test
    void itemOnlyEmittersAndWeatheredCopperVariantsAreRecognised() {
        assertNotNull(DynamicLightRules.itemProfile(
                "minecraft:lava_bucket", "minecraft:lava_bucket", 0, false));
        assertNotNull(DynamicLightRules.itemProfile(
                "minecraft:glowstone_dust", "minecraft:glowstone_dust", 0, false));
        assertNotNull(DynamicLightRules.itemProfile(
                "minecraft:blaze_rod", "minecraft:blaze_rod", 0, false));
        assertNotNull(DynamicLightRules.itemProfile(
                "minecraft:waxed_oxidized_copper_torch",
                "minecraft:waxed_oxidized_copper_torch", 15, true));
        assertNotNull(DynamicLightRules.itemProfile(
                "minecraft:waxed_exposed_copper_bulb",
                "minecraft:waxed_exposed_copper_bulb", 15, true));
    }

    @Test
    void unlitBlockItemsDoNotEmit() {
        assertNull(DynamicLightRules.itemProfile(
                "minecraft:candle", "minecraft:candle", 0, true));
        assertNull(DynamicLightRules.itemProfile(
                "minecraft:copper_bulb", "minecraft:copper_bulb", 0, true));
        assertNull(DynamicLightRules.itemProfile(
                "minecraft:respawn_anchor", "minecraft:respawn_anchor", 0, true));
        assertNull(DynamicLightRules.itemProfile(
                "minecraft:glowstone", "minecraft:glowstone", 0, true));

        assertNotNull(DynamicLightRules.itemProfile(
                "minecraft:candle", "minecraft:candle", 3, true));
        assertNotNull(DynamicLightRules.itemProfile(
                "minecraft:copper_bulb", "minecraft:copper_bulb", 15, true));
        assertNotNull(DynamicLightRules.itemProfile(
                "minecraft:respawn_anchor", "minecraft:respawn_anchor", 15, true));
        assertNotNull(DynamicLightRules.itemProfile(
                "minecraft:lava_bucket", "minecraft:lava_bucket", 0, false));
    }

    @Test
    void mobAndProjectileProfilesCarryTheirSourceCategory() {
        DynamicLightRules.EntityLightProfile blaze =
                DynamicLightRules.entityProfile("minecraft:blaze");
        DynamicLightRules.EntityLightProfile squid =
                DynamicLightRules.entityProfile("minecraft:glow_squid");
        DynamicLightRules.EntityLightProfile fireball =
                DynamicLightRules.entityProfile("minecraft:small_fireball");
        DynamicLightRules.EntityLightProfile magmaCube =
                DynamicLightRules.entityProfile("minecraft:magma_cube");
        DynamicLightRules.EntityLightProfile allay =
                DynamicLightRules.entityProfile("minecraft:allay");
        DynamicLightRules.EntityLightProfile vex =
                DynamicLightRules.entityProfile("minecraft:vex");

        assertNotNull(blaze);
        assertNotNull(squid);
        assertNotNull(fireball);
        assertNotNull(magmaCube);
        assertNotNull(allay);
        assertNotNull(vex);
        assertNotNull(DynamicLightRules.entityProfile("minecraft:fireball"));
        assertNotNull(DynamicLightRules.entityProfile("minecraft:dragon_fireball"));
        assertNotNull(DynamicLightRules.entityProfile("minecraft:spectral_arrow"));
        assertNotNull(DynamicLightRules.entityProfile("minecraft:evoker_fangs"));
        assertEquals(DynamicLightFlags.SOURCE_MOB, blaze.sourceKind());
        assertEquals(DynamicLightFlags.SOURCE_MOB, squid.sourceKind());
        assertEquals(DynamicLightFlags.SOURCE_PROJECTILE, fireball.sourceKind());
        assertTrue(blaze.light().waterSensitive());
        assertFalse(squid.light().waterSensitive());
        assertFalse(magmaCube.light().waterSensitive());
        assertFalse(allay.light().waterSensitive());
        assertFalse(vex.light().waterSensitive());
        assertTrue(fireball.light().waterSensitive());
        assertFalse(DynamicLightRules.entityProfile("minecraft:spectral_arrow")
                .light().waterSensitive());
    }

    @Test
    void underwaterFadeIsSmoothAndOnlyAppliesToSensitiveSources() {
        assertEquals(1.0f, DynamicLightRules.underwaterFade(true, true, 0.0f), EPSILON);
        assertEquals(1.0f, DynamicLightRules.underwaterFade(false, true, 10.0f), EPSILON);
        assertEquals(1.0f, DynamicLightRules.underwaterFade(true, false, 10.0f), EPSILON);
        assertEquals(0.0f, DynamicLightRules.underwaterFade(
                true, true, DynamicLightRules.UNDERWATER_FADE_DEPTH), EPSILON);

        float halfDepth = DynamicLightRules.underwaterFade(
                true, true, DynamicLightRules.UNDERWATER_FADE_DEPTH * 0.5f);
        assertTrue(halfDepth > 0.0f && halfDepth < 1.0f);
    }

    private static DynamicLightProfile profile(String id) {
        DynamicLightProfile profile = DynamicLightRules.itemProfile(id, id, 15, true);
        assertNotNull(profile, id);
        return profile;
    }
}
