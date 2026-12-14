// Stateless random-number and luminance helpers shared by the ray-tracing lighting code and the
// RIS candidate pool compute pass. Imports only world_common so compute passes can use the same
// stream without pulling in ray-tracing bindings.

module rng;

import world_common;

public float luminance(float3 c) { return dot(c, ACESCG_LUMA); }

// PCG hash RNG.
public uint pcg(inout uint s) {
    s = s * 747796405u + 2891336453u;
    uint w = ((s >> ((s >> 28u) + 4u)) ^ s) * 277803737u;
    return (w >> 22u) ^ w;
}

public float rndf(inout uint s) {
    // Convert the high 24 bits, which are exactly representable as float. Converting all 32 bits first
    // lets the top 128 uint values round to 2^32, incorrectly returning 1.0 and breaking `< probability`
    // tests (most seriously the F == 1 total-internal-reflection branch).
    return float(pcg(s) >> 8u) * (1.0 / 16777216.0);
}
