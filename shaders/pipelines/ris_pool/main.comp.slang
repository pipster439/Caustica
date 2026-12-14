// Tile RIS candidate pool. One workgroup per 16x16 screen tile samples a fixed pool of light
// candidates from the tile's representative primary-hit proposal distribution and records each
// candidate's light index and exact mixture proposal PDF. The indirect pass resamples from the
// tile pool, removing per-pixel grid traversal (span -> section alias -> light) from the RIS loop
// while keeping the estimator unbiased: each pool slot is a stratified draw from the same
// local/global mixture q = alpha*qCell + (1-alpha)*qGlobal that the per-pixel path evaluates.
import world_common;
import rng;
import light_sampling;
import bindings;

[shader("compute")]
[numthreads(32, 1, 1)]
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

    // Representative primary hit for the tile: unproject the tile-centre depth through the same
    // jittered view-projection the primary pass used. Sky/miss pixels fall back to the camera
    // position, which still gives a valid full-support global proposal.
    uint2 size = uint2(pc.renderWidth, pc.renderHeight);
    int2 tileCenter = int2(min(tileX * pc.tileSize + pc.tileSize / 2u, pc.renderWidth - 1u),
            min(tileY * pc.tileSize + pc.tileSize / 2u, pc.renderHeight - 1u));
    float depth = gDepth[tileCenter];
    float2 uv = (float2(tileCenter) + 0.5) / float2(size);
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
    LightGridCell cell;
    int3 cellCoord;
    bool hasCell = findLightGridCell(env, tilePos, cell, cellCoord);
    uint poolSize = pc.poolSize;
    uint globalCandidateCount = hasCell ? max(1u, (poolSize + 2u) / 4u) : poolSize;
    float localProbability = float(poolSize - globalCandidateCount) / float(poolSize);

    // Match risInitial's stratified schedule: each slot is deterministically local or global, and
    // uniform slot selection by the pixel makes the marginal distribution exactly the mixture
    // proposalPdf evaluates.
    uint globalsBefore = (slot * globalCandidateCount) / poolSize;
    uint globalsAfter = ((slot + 1u) * globalCandidateCount) / poolSize;
    bool useLocal = hasCell && globalsAfter == globalsBefore;
    uint slotSeed = tileX * 1973u + tileY * 9277u + 26699u
            ^ push.frameIndex * 2654435761u ^ slot * 2246822519u;
    slotSeed = pcg(slotSeed);
    uint lightIndex = 0u;
    selectLightGridLight(env, cell, useLocal, slotSeed, lightIndex);
    Light light = ConstPtr<Light>(pc.lightBufAddr)[lightIndex];
    float3 le = lightRadiance(light);
    RisPoolEntry entry;
    entry.lightIndex = lightIndex;
    entry.proposalPdf = proposalPdf(env, light, le, cell, cellCoord, localProbability);
    DevicePtr<RisPoolEntry>(pc.risPoolAddr)[(tileY * tilesX + tileX) * poolSize + slot] = entry;
}
