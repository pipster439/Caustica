package dev.comfyfluffy.caustica.rt.light.dynamic;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;

import java.util.IdentityHashMap;
import java.util.List;

/**
 * Render-thread collector for point-light emitters that are not part of the static block-light
 * hierarchy. Registry ids are resolved once per item/type and then cached by identity; the per-frame
 * path only walks the loaded client entities and fills the reusable accumulator.
 */
public final class DynamicLightCollector {
    private static final double MAX_DISCOVERY_DISTANCE = 128.0;
    private static final double MAX_DISCOVERY_DISTANCE_SQUARED =
            MAX_DISCOVERY_DISTANCE * MAX_DISCOVERY_DISTANCE;
    private static final double HELD_LIGHT_FORWARD = 0.72;
    private static final double HELD_LIGHT_MIN_HORIZ_FORWARD = 0.65;
    private static final double HELD_LIGHT_RIGHT = 0.36;
    private static final double HELD_LIGHT_DOWN = 0.16;
    private static final float HELD_LIGHT_EXCLUSION_RADIUS = 0.20f;
    private static final double ENTITY_LIGHT_TOP_MARGIN = 0.05;
    private static final float ENTITY_LIGHT_EXCLUSION_MARGIN = 0.08f;

    private final DynamicLightAccumulator accumulator = new DynamicLightAccumulator();
    private static final IdentityHashMap<Item, Integer> HELD_EMISSION_CACHE = new IdentityHashMap<>();
    private final IdentityHashMap<Item, ItemRule> itemRules = new IdentityHashMap<>();
    private final IdentityHashMap<EntityType<?>, EntityRule> entityRules = new IdentityHashMap<>();
    private final BlockPos.MutableBlockPos fluidPos = new BlockPos.MutableBlockPos();

    /**
     * External point-light proposal (ambient fireflies) supplied by another per-frame producer.
     * Positions are world-space; {@code fade} scales intensity for pulse/smooth fade without
     * changing the finite support radius.
     */
    public record AmbientOffer(long sourceId, double x, double y, double z,
                               DynamicLightProfile profile, float intensityScale, float fade) {
    }

    public DynamicLightAccumulator collect(ClientLevel level,
                                           double camX, double camY, double camZ,
                                           int originX, int originY, int originZ,
                                           int maxCount, float brightness,
                                           float rangeMultiplier, boolean underwaterExtinguish) {
        return collect(level, camX, camY, camZ, originX, originY, originZ, maxCount, brightness,
                rangeMultiplier, underwaterExtinguish, List.of());
    }

    public DynamicLightAccumulator collect(ClientLevel level,
                                           double camX, double camY, double camZ,
                                           int originX, int originY, int originZ,
                                           int maxCount, float brightness,
                                           float rangeMultiplier, boolean underwaterExtinguish,
                                           List<AmbientOffer> ambientOffers) {
        RenderSystem.assertOnRenderThread();
        accumulator.begin(maxCount, brightness, rangeMultiplier,
                camX, camY, camZ, originX, originY, originZ);
        if (level == null || maxCount <= 0) {
            return accumulator;
        }
        if (ambientOffers != null) {
            for (AmbientOffer offer : ambientOffers) {
                if (offer == null || offer.profile() == null) {
                    continue;
                }
                accumulator.offer(offer.sourceId(), offer.x(), offer.y(), offer.z(),
                        offer.profile(), offer.intensityScale(), offer.fade(), 0.02f, 0);
            }
        }

        float partialTick = Minecraft.getInstance().getDeltaTracker()
                .getGameTimeDeltaPartialTick(false);
        partialTick = Math.clamp(partialTick, 0.0f, 1.0f);

        for (AbstractClientPlayer player : level.players()) {
            if (player.isRemoved() || player.isSpectator() || !player.isAlive()) {
                continue;
            }
            double x = player.getX(partialTick);
            double y = player.getY(partialTick);
            double z = player.getZ(partialTick);
            if (distanceSquared(x, y, z, camX, camY, camZ) > MAX_DISCOVERY_DISTANCE_SQUARED) {
                continue;
            }

            // Place the held emitter forward and laterally clear of the player's torso even at
            // steep look pitches so CULL_SECONDARY casts a clean body shadow without self-blocking
            // the emitter origin or camera view.
            Vec3 eye = player.getEyePosition(partialTick);
            Vec3 forward = player.getViewVector(partialTick);
            double horizontalLength = Math.sqrt(forward.x * forward.x + forward.z * forward.z);
            double horizFwdX;
            double horizFwdZ;
            if (horizontalLength > 1.0e-5) {
                horizFwdX = forward.x / horizontalLength;
                horizFwdZ = forward.z / horizontalLength;
            } else {
                double yawRad = Math.toRadians(player.getViewYRot(partialTick));
                horizFwdX = -Math.sin(yawRad);
                horizFwdZ = Math.cos(yawRad);
            }
            double rightX = -horizFwdZ;
            double rightZ = horizFwdX;
            double forwardHorizDist = Math.max(horizontalLength * HELD_LIGHT_FORWARD,
                    HELD_LIGHT_MIN_HORIZ_FORWARD);
            double handY = Math.clamp(eye.y + forward.y * HELD_LIGHT_FORWARD - HELD_LIGHT_DOWN,
                    eye.y - 0.55, eye.y + 0.25);
            offerItem(level, player.getMainHandItem(),
                    DynamicLightSourceId.held(player.getUUID(), 0),
                    eye.x + horizFwdX * forwardHorizDist + rightX * HELD_LIGHT_RIGHT,
                    handY,
                    eye.z + horizFwdZ * forwardHorizDist + rightZ * HELD_LIGHT_RIGHT,
                    HELD_LIGHT_EXCLUSION_RADIUS, DynamicLightFlags.SOURCE_HELD,
                    underwaterExtinguish);
            offerItem(level, player.getOffhandItem(),
                    DynamicLightSourceId.held(player.getUUID(), 1),
                    eye.x + horizFwdX * forwardHorizDist - rightX * HELD_LIGHT_RIGHT,
                    handY,
                    eye.z + horizFwdZ * forwardHorizDist - rightZ * HELD_LIGHT_RIGHT,
                    HELD_LIGHT_EXCLUSION_RADIUS, DynamicLightFlags.SOURCE_HELD,
                    underwaterExtinguish);
            if (player.isOnFire()) {
                double sourceY = player.getY(partialTick) + player.getBbHeight()
                        + ENTITY_LIGHT_TOP_MARGIN;
                offer(level, DynamicLightSourceId.burning(player.getUUID()),
                        x, sourceY, z, DynamicLightRules.BURNING_ENTITY, 1.0f,
                        entityExclusionRadius(player.getBbWidth(), player.getBbHeight()),
                        DynamicLightFlags.SOURCE_BURNING, underwaterExtinguish);
            }
        }

        for (Entity entity : level.entitiesForRendering()) {
            if (entity instanceof Player || entity.isRemoved() || !entity.isAlive()) {
                continue;
            }
            double x = entity.getX(partialTick);
            double y = entity.getY(partialTick);
            double z = entity.getZ(partialTick);
            if (distanceSquared(x, y, z, camX, camY, camZ) > MAX_DISCOVERY_DISTANCE_SQUARED) {
                continue;
            }
            // Emit above the rendered bounds and exclude a sphere sized from the box half-extents,
            // rather than placing the point inside the entity where its own geometry casts a shadow.
            double sourceY = y + entity.getBbHeight() + ENTITY_LIGHT_TOP_MARGIN;
            float exclusionRadius = entityExclusionRadius(
                    entity.getBbWidth(), entity.getBbHeight());

            if (entity instanceof ItemEntity itemEntity) {
                offerItem(level, itemEntity.getItem(),
                        DynamicLightSourceId.dropped(itemEntity.getUUID()),
                        x, sourceY, z, exclusionRadius,
                        DynamicLightFlags.SOURCE_DROPPED,
                        underwaterExtinguish);
            }

            if (entity.isOnFire()) {
                offer(level, DynamicLightSourceId.burning(entity.getUUID()),
                        x, sourceY, z, DynamicLightRules.BURNING_ENTITY, 1.0f,
                        exclusionRadius,
                        DynamicLightFlags.SOURCE_BURNING, underwaterExtinguish);
            }

            EntityRule rule = entityRule(entity.getType());
            if (rule.light != null) {
                int idKind = rule.sourceKind == DynamicLightFlags.SOURCE_PROJECTILE
                        ? DynamicLightSourceId.KIND_PROJECTILE
                        : DynamicLightSourceId.KIND_MOB;
                offer(level, DynamicLightSourceId.entity(idKind, entity.getUUID()),
                        x, sourceY, z, rule.light, 1.0f, exclusionRadius, rule.sourceKind,
                        underwaterExtinguish);
            }
        }
        return accumulator;
    }

    public int lightLevelAt(double worldX, double worldY, double worldZ) {
        return accumulator.lightLevelAt(worldX, worldY, worldZ);
    }

    /**
     * Vanilla block-light level ({@code 0..15}) contributed by an item held in hand. Block items use
     * their state light emission; item-only profiles such as glowstone dust or blaze rods count as
     * full-bright held emitters so the first-person item does not render black in a dark room.
     */
    public static int heldItemLightLevel(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return 0;
        }
        Item item = stack.getItem();
        Integer cached = HELD_EMISSION_CACHE.get(item);
        if (cached != null) {
            return cached;
        }
        String itemId = String.valueOf(BuiltInRegistries.ITEM.getKey(item));
        String blockId = itemId;
        int lightEmission = 0;
        boolean blockItem = item instanceof BlockItem;
        if (blockItem) {
            Block block = ((BlockItem) item).getBlock();
            blockId = String.valueOf(BuiltInRegistries.BLOCK.getKey(block));
            lightEmission = block.defaultBlockState().getLightEmission();
        }
        DynamicLightProfile profile = DynamicLightRules.itemProfile(
                itemId, blockId, lightEmission, blockItem);
        int level = profile != null ? 15 : 0;
        HELD_EMISSION_CACHE.put(item, level);
        return level;
    }

    /**
     * Resolve the dynamic-light emission profile for a held item stack, or {@code null} when the
     * item does not emit light. Used by the HDR first-person hand composite to drive item emission.
     */
    public static DynamicLightProfile heldItemLightProfile(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        Item item = stack.getItem();
        String itemId = String.valueOf(BuiltInRegistries.ITEM.getKey(item));
        String blockId = itemId;
        int lightEmission = 0;
        boolean blockItem = item instanceof BlockItem;
        if (blockItem) {
            Block block = ((BlockItem) item).getBlock();
            blockId = String.valueOf(BuiltInRegistries.BLOCK.getKey(block));
            lightEmission = block.defaultBlockState().getLightEmission();
        }
        return DynamicLightRules.itemProfile(itemId, blockId, lightEmission, blockItem);
    }

    private void offerItem(ClientLevel level, ItemStack stack, long sourceId,
                           double x, double y, double z,
                           float exclusionRadius, int sourceFlags,
                           boolean underwaterExtinguish) {
        if (stack.isEmpty()) {
            return;
        }
        ItemRule rule = itemRule(stack.getItem());
        if (rule.light == null) {
            return;
        }
        float stackScale = 1.0f + Math.min(0.2f * Math.max(0, stack.getCount() - 1), 1.0f);
        offer(level, sourceId, x, y, z, rule.light, stackScale, exclusionRadius, sourceFlags,
                underwaterExtinguish);
    }

    private void offer(ClientLevel level, long sourceId, double x, double y, double z,
                       DynamicLightProfile profile, float intensityScale, float exclusionRadius,
                       int sourceFlags,
                       boolean underwaterExtinguish) {
        float fade = waterFade(level, x, y, z, profile.waterSensitive(), underwaterExtinguish);
        accumulator.offer(sourceId, x, y, z, profile, intensityScale, fade, exclusionRadius,
                sourceFlags);
    }

    /**
     * Half-extent diagonal plus a small margin. The light point is placed just above the box top, so
     * this radius bounds the source-exclusion sphere without expanding it to the full entity volume.
     */
    private static float entityExclusionRadius(double width, double height) {
        double halfWidth = width * 0.5;
        double halfHeight = height * 0.5;
        return (float) (Math.sqrt(halfWidth * halfWidth + halfHeight * halfHeight
                + halfWidth * halfWidth) + ENTITY_LIGHT_EXCLUSION_MARGIN);
    }

    private float waterFade(ClientLevel level, double x, double y, double z,
                            boolean waterSensitive, boolean underwaterExtinguish) {
        if (!waterSensitive || !underwaterExtinguish) {
            return 1.0f;
        }
        fluidPos.set((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        FluidState fluid = level.getFluidState(fluidPos);
        if (!fluid.is(FluidTags.WATER)) {
            return 1.0f;
        }
        double surfaceY = fluidPos.getY() + fluid.getHeight(level, fluidPos);
        if (y >= surfaceY) {
            return 1.0f;
        }
        return DynamicLightRules.underwaterFade(true, true, (float) (surfaceY - y));
    }

    private ItemRule itemRule(Item item) {
        ItemRule cached = itemRules.get(item);
        if (cached != null) {
            return cached;
        }
        String itemId = String.valueOf(BuiltInRegistries.ITEM.getKey(item));
        String blockId = itemId;
        int lightEmission = 0;
        boolean blockItem = item instanceof BlockItem;
        if (blockItem) {
            Block block = ((BlockItem) item).getBlock();
            blockId = String.valueOf(BuiltInRegistries.BLOCK.getKey(block));
            lightEmission = block.defaultBlockState().getLightEmission();
        }
        DynamicLightProfile profile = DynamicLightRules.itemProfile(
                itemId, blockId, lightEmission, blockItem);
        ItemRule rule = profile != null ? new ItemRule(profile) : ItemRule.NONE;
        itemRules.put(item, rule);
        return rule;
    }

    private EntityRule entityRule(EntityType<?> type) {
        EntityRule cached = entityRules.get(type);
        if (cached != null) {
            return cached;
        }
        String typeId = String.valueOf(EntityType.getKey(type));
        DynamicLightRules.EntityLightProfile profile = DynamicLightRules.entityProfile(typeId);
        EntityRule rule = profile != null
                ? new EntityRule(profile.light(), profile.sourceKind()) : EntityRule.NONE;
        entityRules.put(type, rule);
        return rule;
    }

    private static double distanceSquared(double x, double y, double z,
                                          double camX, double camY, double camZ) {
        double dx = x - camX;
        double dy = y - camY;
        double dz = z - camZ;
        return dx * dx + dy * dy + dz * dz;
    }

    private record ItemRule(DynamicLightProfile light) {
        private static final ItemRule NONE = new ItemRule(null);
    }

    private record EntityRule(DynamicLightProfile light, int sourceKind) {
        private static final EntityRule NONE = new EntityRule(null, 0);
    }
}
