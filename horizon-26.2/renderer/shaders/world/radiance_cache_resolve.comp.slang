// Resolve pass of the world radiance cache: blend this frame's Update samples into the resolved value
// (bounded moving average), clear the accumulator and evict entries that stopped receiving samples.
import radiance_cache;

struct ResolvePush {
    uint64_t entries;
    uint64_t accum;
    uint64_t resolved;
    uint64_t meta;
    uint capacity;
    uint maxFrames;   // history length of the moving average
    uint staleFrames; // evict after this many frames without samples
    uint clear;       // 1 = wipe everything (world/dimension change)
};
[[vk::push_constant]] ResolvePush rp;

bool resolveSlot(uint i) {
    RcPtr<uint> entries = RcPtr<uint>(rp.entries);
    RcPtr<uint> accum = RcPtr<uint>(rp.accum);
    RcPtr<float4> resolved = RcPtr<float4>(rp.resolved);
    RcPtr<uint> meta = RcPtr<uint>(rp.meta);
    uint b = i * 4u;
    uint count = accum[b + 3u];
    if (count > 0u) {
        float4 r = resolved[i];
        float3 sample = float3(accum[b], accum[b + 1u], accum[b + 2u]) / (RC_RADIANCE_SCALE * float(count));
        float frames = min(r.w + 1.0, float(rp.maxFrames));
        r.xyz = r.w > 0.0 ? lerp(r.xyz, sample, 1.0 / frames) : sample;
        r.w = frames;
        resolved[i] = r;
        meta[i] = 0u;
        accum[b] = 0u; accum[b + 1u] = 0u; accum[b + 2u] = 0u; accum[b + 3u] = 0u;
    } else {
        uint stale = meta[i] + 1u;
        if (stale > rp.staleFrames) {
            entries[i] = 0u; resolved[i] = float4(0.0); meta[i] = 0u;
            return false;
        } else {
            meta[i] = stale;
        }
    }
    return true;
}

[shader("compute")]
[numthreads(256, 1, 1)]
void main(uint3 id : SV_DispatchThreadID) {
    uint i = id.x;
    if (i >= rp.capacity / 32u) return;
    uint base = ((i >> 5u) << 10u) | (i & 31u);
    RcPtr<uint> entries = RcPtr<uint>(rp.entries);
    if (rp.clear != 0u) {
        entries[rp.capacity + i] = 0u;
        for (uint bit = 0u; bit < 32u; ++bit) {
            uint slot = base + (bit << 5u);
            entries[slot] = 0u;
            RcPtr<uint4>(rp.accum)[slot] = uint4(0u);
            RcPtr<float4>(rp.resolved)[slot] = float4(0.0);
            RcPtr<uint>(rp.meta)[slot] = 0u;
        }
        return;
    }
    uint occupied = entries[rp.capacity + i];
    uint keep = occupied;
    for (uint remaining = occupied; remaining != 0u; remaining &= remaining - 1u) {
        uint bit = firstbitlow(remaining);
        if (!resolveSlot(base + (bit << 5u))) keep &= ~(1u << bit);
    }
    if (keep != occupied) entries[rp.capacity + i] = keep;
}
