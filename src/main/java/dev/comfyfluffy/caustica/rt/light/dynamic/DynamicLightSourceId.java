package dev.comfyfluffy.caustica.rt.light.dynamic;

import java.util.UUID;

/**
 * Stable 64-bit source ids. The kind and variant separate simultaneous emitters owned by the same
 * entity, such as a main-hand torch and an offhand glowstone.
 */
public final class DynamicLightSourceId {
    public static final int KIND_HELD = 1;
    public static final int KIND_DROPPED = 2;
    public static final int KIND_BURNING = 3;
    public static final int KIND_MOB = 4;
    public static final int KIND_PROJECTILE = 5;
    public static final int KIND_FIREFLY = 6;

    private static final long GOLDEN = 0x9E3779B97F4A7C15L;

    private DynamicLightSourceId() {
    }

    public static long held(UUID player, int handIndex) {
        return of(KIND_HELD, player.getMostSignificantBits(), player.getLeastSignificantBits(),
                handIndex);
    }

    public static long dropped(UUID entity) {
        return of(KIND_DROPPED, entity.getMostSignificantBits(), entity.getLeastSignificantBits(), 0);
    }

    public static long burning(UUID entity) {
        return of(KIND_BURNING, entity.getMostSignificantBits(), entity.getLeastSignificantBits(), 0);
    }

    public static long entity(int kind, UUID entity) {
        return of(kind, entity.getMostSignificantBits(), entity.getLeastSignificantBits(), 0);
    }

    /** Stable id for one ambient firefly slot; the slot index keeps it distinct across emissive particles. */
    public static long firefly(long stableSeed, int slotIndex) {
        return of(KIND_FIREFLY, stableSeed, 0L, slotIndex);
    }

    static long of(int kind, long most, long least, int variant) {
        long mixed = mix64(most ^ Long.rotateLeft(least, 29)
                ^ ((long) kind * GOLDEN)
                ^ ((long) variant * 0xD1B54A32D192ED03L));
        return mixed != 0L ? mixed : 1L;
    }

    private static long mix64(long value) {
        value ^= value >>> 30;
        value *= 0xBF58476D1CE4E5B9L;
        value ^= value >>> 27;
        value *= 0x94D049BB133111EBL;
        return value ^ (value >>> 31);
    }
}
