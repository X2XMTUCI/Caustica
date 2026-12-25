// A reconnection reservoir in camera-relative coordinates. Four 16-byte lanes
// match the device buffer stride. The stored radiance leaves the second vertex.
public struct PathReservoir {
    public float4 receiver;   // first vertex, solid angle per unit area at the endpoint
    public float4 endpoint;   // second vertex, reservoir weight in solid angle measure
    public float4 radiance;   // incident radiance at the first vertex, effective sample count
    public uint4 sample;     // packed normals, path ID, endpoint material/NEE flag/8-bit birth frame
};

public struct PathSelection {
    public PathReservoir path;
    public float weightSum;
    public float count;
    public float target;
};

public uint packPathNormal(float3 n) {
    uint3 q = uint3(round(saturate(n * 0.5 + 0.5) * 1023.0));
    return q.x | (q.y << 10u) | (q.z << 20u);
}

public float3 unpackPathNormal(uint packed) {
    uint3 q = uint3(packed, packed >> 10u, packed >> 20u) & 1023u;
    return normalize(float3(q) * (2.0 / 1023.0) - 1.0);
}

public float pathGeometry(float3 first, float3 second, float3 normal) {
    float3 edge = second - first;
    float distance2 = dot(edge, edge);
    return distance2 > 1e-6 ? max(0.0, dot(normal, -edge * rsqrt(distance2))) / distance2 : 0.0;
}

public void selectPath(inout PathSelection selection, PathReservoir path, float target, float jacobian, float random) {
    // Limit inherited confidence so newly traced samples propagate after a lighting edit.
    float count = min(path.radiance.w, 4.0);
    float w = target * path.endpoint.w * jacobian * count;
    if (!(w > 0.0) || !isfinite(w)) return;
    selection.weightSum += w;
    selection.count += count;
    if (random * selection.weightSum < w) {
        selection.path = path;
        selection.target = target;
    }
}
