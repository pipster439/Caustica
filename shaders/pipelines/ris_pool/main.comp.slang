// Tile RIS candidate pool. One workgroup per 16x16 screen tile samples a 128-entry pool of light
// candidates using stratified pixel depths inside the tile and jittered light-grid lookups, and
// records each candidate's light index and exact per-slot mixture proposal PDF. Each slot flips an
// independent local/global coin so its stored proposalPdf is exact for that individual entry,
// keeping multi-tile dithered reads in the indirect pass mathematically unbiased.
import world_common;
import rng;
import light_sampling;
import bindings;

[shader("compute")]
[numthreads(128, 1, 1)]
void main(uint3 groupId : SV_GroupID, uint3 lane : SV_GroupThreadID) {
    uint tileX = groupId.x;
    uint tileY = groupId.y;
    uint slot = lane.x;
    if (slot >= pc.poolSize) {
        return;
    }
    uint tilesX = (pc.renderWidth - 1u) / pc.tileSize + 1u;
    uint tilesY = (pc.renderHeight - 1u) / pc.tileSize + 1u;
    if (tileX >= tilesX || tileY >= tilesY || pc.lightBufAddr == 0) {
        return;
    }
    WorldPush push = ConstPtr<WorldPush>(pc.worldPushAddr)[0];

    uint slotSeed = tileX * 1973u + tileY * 9277u + 26699u
            ^ push.frameIndex * 2654435761u ^ slot * 2246822519u;
    slotSeed = pcg(slotSeed);

    // Sample a per-slot pixel inside the tile so tiles straddling depth discontinuities represent
    // every visible layer instead of locking all 128 entries to the single center texel.
    uint2 size = uint2(pc.renderWidth, pc.renderHeight);
    uint subX = slotSeed & (pc.tileSize - 1u);
    uint subY = (slotSeed >> 4u) & (pc.tileSize - 1u);
    int2 samplePix = int2(min(tileX * pc.tileSize + subX, pc.renderWidth - 1u),
            min(tileY * pc.tileSize + subY, pc.renderHeight - 1u));
    float depth = gDepth[samplePix];
    float2 uv = (float2(samplePix) + 0.5) / float2(size);
    float2 ndc = (uv + push.jitter / float2(size)) * 2.0 - 1.0;
    float3 tilePos = push.camOffset;
    if (depth > 1.0e-6) {
        float4 hitH = mul(push.invViewProj, float4(ndc, depth, 1.0));
        if (hitH.w > 1.0e-6) {
            float3 candidate = hitH.xyz / hitH.w + push.camOffset;
            if (all(isfinite(candidate))) {
                tilePos = candidate;
            }
        }
    }

    LightSampleEnv env = makeLightSampleEnv(pc, push);
    float3 gridLookup = tilePos;
    if (env.lightGridCellAddr != 0) {
        // Stochastically blend across hard section boundaries matching the per-pixel RIS path.
        gridLookup += (float3(rndf(slotSeed), rndf(slotSeed), rndf(slotSeed)) - 0.5)
                * env.lightGridCellSize;
    }
    LightGridCell cell;
    int3 cellCoord;
    bool hasCell = findLightGridCell(env, gridLookup, cell, cellCoord);
    uint poolSize = pc.poolSize;
    uint globalCandidateCount = hasCell ? max(1u, (poolSize + 2u) / 4u) : poolSize;
    float localProbability = float(poolSize - globalCandidateCount) / float(poolSize);

    // Independent per-slot mixture draw so each entry's marginal distribution equals proposalPdf
    // even when slots inside one tile or neighboring tiles sample different light-grid cells.
    bool useLocal = hasCell && rndf(slotSeed) < localProbability;
    uint lightIndex = 0u;
    selectLightGridLight(env, cell, useLocal, slotSeed, lightIndex);
    Light light = ConstPtr<Light>(pc.lightBufAddr)[lightIndex];
    float3 le = lightRadiance(light);
    RisPoolEntry entry;
    entry.lightIndex = lightIndex;
    entry.proposalPdf = proposalPdf(env, light, le, cell, cellCoord, localProbability);
    DevicePtr<RisPoolEntry>(pc.risPoolAddr)[(tileY * tilesX + tileX) * poolSize + slot] = entry;
}
