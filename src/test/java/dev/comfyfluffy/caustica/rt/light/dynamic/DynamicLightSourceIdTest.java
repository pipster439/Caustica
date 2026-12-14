package dev.comfyfluffy.caustica.rt.light.dynamic;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

final class DynamicLightSourceIdTest {
    private static final UUID OWNER = new UUID(0x0123456789ABCDEFL, 0x0FEDCBA987654321L);

    @Test
    void heldIdsAreStablePerOwnerAndHand() {
        assertEquals(DynamicLightSourceId.held(OWNER, 0), DynamicLightSourceId.held(OWNER, 0));
        assertNotEquals(DynamicLightSourceId.held(OWNER, 0), DynamicLightSourceId.held(OWNER, 1));
        assertNotEquals(DynamicLightSourceId.held(OWNER, 0), DynamicLightSourceId.dropped(OWNER));
        assertNotEquals(DynamicLightSourceId.held(OWNER, 0), 0L);
    }

    @Test
    void entityKindsRemainDistinctForTheSameOwner() {
        assertNotEquals(DynamicLightSourceId.burning(OWNER),
                DynamicLightSourceId.entity(DynamicLightSourceId.KIND_MOB, OWNER));
        assertNotEquals(DynamicLightSourceId.entity(DynamicLightSourceId.KIND_MOB, OWNER),
                DynamicLightSourceId.entity(DynamicLightSourceId.KIND_PROJECTILE, OWNER));
        assertEquals(DynamicLightSourceId.dropped(OWNER), DynamicLightSourceId.dropped(
                new UUID(OWNER.getMostSignificantBits(), OWNER.getLeastSignificantBits())));
    }
}
