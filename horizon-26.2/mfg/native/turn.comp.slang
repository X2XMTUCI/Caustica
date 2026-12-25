#include "border.hlsli"
// Rotation-only late reprojection. Caustica's pre-UI colour image is bottom-up.
// The first three arguments are the X, Y, W columns of the MFG target-to-drawn transform.
struct View {
    float4 x;
    float4 y;
    float4 w;
    float4 size;
};
[[vk::push_constant]] View view;
[[vk::binding(0,0)]] [format("rgba8")] RWTexture2D<float4> outputScene;
[[vk::binding(1,0)]] Sampler2D<float4> inputScene;
[shader("compute")]
[numthreads(16,16,1)]
void main(uint3 id : SV_DispatchThreadID) {
    if (any(id.xy >= uint2(view.size.xy))) return;
    float2 pos = (float2(id.xy)+0.5f) * view.size.zw;
    float4 target = float4(pos*2.0f-1.0f,0.5f,1.0f);
    float2 clip = float2(dot(target,view.x),dot(target,view.y)) / max(0.01f,dot(target,view.w));
    outputScene[id.xy] = inputScene.SampleLevel(boundedTurn(target.xy,clip)*0.5f+0.5f,0);
}
