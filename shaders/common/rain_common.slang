// Push constants for the post-DLSS precipitation composite (rain streaks, splashes, and snow).
// World state (wind, density, wetness, camera matrices) is reached through worldPushAddr so the
// composite pass consumes exactly the frame the path tracer shaded. heightmapAddr points at the
// current frame's host-published column heights.
public struct RainPush {
    public uint64_t worldPushAddr;
    public uint64_t dynamicLightAddr;
    public uint64_t lightBufAddr;
    public uint64_t lightGridCellAddr;
    public uint64_t lightGridSpanAddr;
    public uint64_t lightLocalAliasAddr;
    public uint64_t heightmapAddr;
    public uint renderWidth;
    public uint renderHeight;
    public uint displayWidth;
    public uint displayHeight;
    public uint flags;
    public uint frameIndex;
};
