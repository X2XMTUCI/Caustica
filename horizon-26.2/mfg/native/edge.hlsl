#include "border.hlsli"
// MFG's post-NGX compute pass. The scene is available here without the HUD.
Texture2D<float4> Source : register(t0);
RWTexture2D<float4> Out : register(u0);
SamplerState Linear : register(s0);
cbuffer Params : register(b0) {
    row_major float4x4 to_drawn;
    uint2 size;
    float far_z;
    uint flags;
};
[numthreads(8,8,1)]
void main(uint3 id : SV_DispatchThreadID) {
    if (any(id.xy >= size)) return;
    float2 uv = (float2(id.xy) + 0.5) / float2(size);
    float2 at = (uv - 0.5) * float2(2,-2);
    float4 p = mul(float4(at, far_z, 1), to_drawn);
    float2 drawn = p.xy / max(p.w, 0.01);
    float2 travel = drawn - at;
    // Cover NGX's unresolved taps on both sides of the footprint as well
    // as the exposed strip. Keep the NGX result elsewhere.
    float2 guard = min(float2(0.125,0.125), 72.0 / float2(size));
    if (all(1.0 - sign(travel)*at >= 3.0*abs(travel)) &&
        all(max(abs(at),abs(drawn)) < 1.0 - guard)) return;
    float2 src = boundedTurn(at,drawn) * float2(0.5,-0.5) + 0.5;
    float4 colour = Source.SampleLevel(Linear,src,0);
    if ((flags & 64) != 0) colour.rgb = lerp(colour.rgb, float3(1,0.5,0),0.6);
    Out[id.xy] = colour;
}
