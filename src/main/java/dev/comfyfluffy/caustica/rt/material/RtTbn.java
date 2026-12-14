package dev.comfyfluffy.caustica.rt.material;

/**
 * CPU reference for the tangent-space normal perturbation used by closest-hit shading. The runtime
 * performs the same math in {@code closest_hit.rchit.slang}; keeping it here lets tests validate the
 * canonical page normal convention and two-sided TBN parity deterministically.
 */
final class RtTbn {
    private static final float NORMAL_AO_STRENGTH = 0.5f;
    private static final float MIN_HORIZON_COS = 0.02f;

    private RtTbn() {
    }

    record Vec3(float x, float y, float z) {
        Vec3 add(Vec3 other) {
            return new Vec3(x + other.x, y + other.y, z + other.z);
        }

        Vec3 subtract(Vec3 other) {
            return new Vec3(x - other.x, y - other.y, z - other.z);
        }

        Vec3 scale(float factor) {
            return new Vec3(x * factor, y * factor, z * factor);
        }

        float dot(Vec3 other) {
            return x * other.x + y * other.y + z * other.z;
        }

        Vec3 cross(Vec3 other) {
            return new Vec3(y * other.z - z * other.y,
                    z * other.x - x * other.z,
                    x * other.y - y * other.x);
        }

        float lengthSquared() {
            return dot(this);
        }

        Vec3 normalize() {
            float length = (float) Math.sqrt(lengthSquared());
            if (length <= 1.0e-20f) {
                return new Vec3(0.0f, 0.0f, 0.0f);
            }
            return scale(1.0f / length);
        }
    }

    record Perturbed(Vec3 normal, float ao) {
    }

    /**
     * Perturb a hit normal with a canonical page normal/AO texel.
     *
     * @param windingNormal unflipped triangle winding normal
     * @param p0            first triangle vertex in rebased world space
     * @param p1            second triangle vertex
     * @param p2            third triangle vertex
     * @param uv0           first corner UV in sprite-local [0,1] space
     * @param uv1           second corner UV
     * @param uv2           third corner UV
     * @param vdir          unit direction from the surface toward the viewer
     * @param normalAo      canonical page texel: rg = encoded tangent X/Y (+U/+V), b = AO, a = height
     */
    static Perturbed perturb(Vec3 windingNormal, Vec3 p0, Vec3 p1, Vec3 p2,
                             float[] uv0, float[] uv1, float[] uv2, Vec3 vdir,
                             float[] normalAo) {
        float wnLengthSq = windingNormal.lengthSquared();
        if (wnLengthSq <= 1.0e-20f) {
            return new Perturbed(new Vec3(0.0f, 0.0f, 1.0f), 1.0f);
        }
        Vec3 wn = windingNormal.normalize();
        Vec3 viewerNormal = wn.dot(vdir) < 0.0f ? wn.scale(-1.0f) : wn;
        float g1x = uv1[0] - uv0[0];
        float g1y = uv1[1] - uv0[1];
        float g2x = uv2[0] - uv0[0];
        float g2y = uv2[1] - uv0[1];
        float det = g1x * g2y - g1y * g2x;
        if (Math.abs(det) <= 1.0e-12f) {
            return new Perturbed(viewerNormal, 1.0f);
        }
        float invDet = 1.0f / det;
        Vec3 e1 = p1.subtract(p0);
        Vec3 e2 = p2.subtract(p0);
        Vec3 dPdu = e1.scale(g2y).subtract(e2.scale(g1y)).scale(invDet);
        Vec3 dPdv = e2.scale(g1x).subtract(e1.scale(g2x)).scale(invDet);
        Vec3 traw = dPdu.subtract(wn.scale(wn.dot(dPdu)));
        if (traw.lengthSquared() <= 1.0e-20f) {
            return new Perturbed(viewerNormal, 1.0f);
        }
        Vec3 tangent = traw.normalize();
        Vec3 bitangent = wn.cross(tangent).normalize();
        if (bitangent.dot(dPdv) < 0.0f) {
            bitangent = bitangent.scale(-1.0f);
        }
        float nx = normalAo[0] * 2.0f - 1.0f;
        float ny = normalAo[1] * 2.0f - 1.0f;
        float nz = (float) Math.sqrt(Math.max(0.0f, 1.0f - (nx * nx + ny * ny)));
        Vec3 perturbed = tangent.scale(nx)
                .add(bitangent.scale(ny))
                .add(wn.scale(nz))
                .normalize();
        if (wn.dot(vdir) < 0.0f) {
            perturbed = perturbed.scale(-1.0f);
        }
        float noV = perturbed.dot(vdir);
        if (noV < MIN_HORIZON_COS) {
            perturbed = perturbed.add(vdir.scale(MIN_HORIZON_COS - noV)).normalize();
        }
        float ao = 1.0f + (normalAo[2] - 1.0f) * NORMAL_AO_STRENGTH;
        return new Perturbed(perturbed, ao);
    }
}
