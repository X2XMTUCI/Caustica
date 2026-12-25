#include "border.hlsli"
// DLSS-G guides already have Vulkan presentation row order. Motion itself is still in
// bottom-up render pixels. A is late camera -> drawn camera, B is previous drawn -> late.
struct History {
    float4 ax, ay, az, aw;
    float4 bx, by, bz, bw;
};
[[vk::push_constant]] History hist;
[[vk::binding(0,0)]] [format("r32f")] RWTexture2D<float> srcZ;
[[vk::binding(1,0)]] [format("rg16f")] RWTexture2D<float2> srcMotion;
[[vk::binding(2,0)]] [format("r32f")] RWTexture2D<float> dstZ;
[[vk::binding(3,0)]] [format("rg16f")] RWTexture2D<float2> dstMotion;
// In the tapered strip, distance b from the source edge is a/3+a^2/(9D)
// at distance a in the output for shift D. Solve it in a stable form.
// Outside the strip the original homography is exact.
float2 undoEdge(float2 drawn, float2 shift) {
    float2 mag=abs(shift);
    float2 b=clamp(1.0f-sign(shift)*drawn,0.0f,2.0f*mag);
    float2 a=6.0f*b/(1.0f+sqrt(1.0f+4.0f*b/max(mag,1.e-7f)));
    return drawn-sign(shift)*(a-b);
}
float2 previousLate(float2 drawn,float2 projected) {
    float2 shift=drawn-projected;
    if(all(1.0f-sign(shift)*drawn>=2.0f*abs(shift))) return projected;
    float2 corrected=undoEdge(drawn,shift);
    // The shift changes with position. Invert the previous 2D projective
    // transform to refine the shift at the recovered output coordinate.
    float3 x=hist.bx.xyw, y=hist.by.xyw, w=hist.bw.xyw;
    float3 a=cross(y,w), b=cross(w,x), c=cross(x,y);
    [unroll] for(int i=0;i<2;++i) {
        float3 v=corrected.x*a+corrected.y*b+c;
        corrected=undoEdge(drawn,v.xy/max(1.e-6f,v.z)-corrected);
    }
    return corrected;
}
[shader("compute")]
[numthreads(16,16,1)]
void main(uint3 id : SV_DispatchThreadID) {
    uint w,h;
    dstZ.GetDimensions(w,h);
    if(id.x>=w || id.y>=h) return;
    float2 size=float2(w,h);
    float2 p=((float2(id.xy)+0.5f)/size - 0.5f)*float2(2,-2);
    float4 at=float4(p,0,1);
    float scale=dot(hist.aw,at);
    float2 q=float2(dot(hist.ax,at),dot(hist.ay,at))/max(scale,0.01f);
    float2 sampleNdc=boundedTurn(p,q);
    int2 readPos=int2(clamp((sampleNdc*float2(0.5f,-0.5f)+0.5f)*size,float2(0),size-1.0f));
    float z=srcZ[readPos];
    float den=hist.az.z-z*hist.aw.z;
    float newZ=abs(den)>1e-6f ? saturate((z*scale-dot(hist.az,at))/den):z;
    dstZ[id.xy]=z<=0?0:newZ;
    // Keep the sub-pixel offset when transforming the end of the motion vector.
    float2 flow=srcMotion[readPos];
    // Preserve Caustica's no-history marker only for unprojectable source
    // surfaces. Outside the image use the edge camera transform in this case.
    bool exposed=any(abs(q)>1.0f);
    bool invalid=all(flow==2.0f*size)||any(!isfinite(flow));
    float2 old=sampleNdc+(invalid?float2(0,0):flow*2.0f/size);
    float4 prev=float4(old,z,1);
    float d=dot(hist.bw,prev);
    float2 late=float2(dot(hist.bx,prev),dot(hist.by,prev))/max(0.01f,d);
    if (!invalid && d>0.01f) late=previousLate(old,late);
    float2 motion=(late-p)*0.5f*size;
    bool lost=d<=0.01f||any(!isfinite(motion))||scale<=0.01f;
    if (exposed && (lost||any(abs(motion)>size))) motion=(sampleNdc-p)*0.5f*size;
    dstMotion[id.xy]=(!exposed&&(invalid||lost)) ? size*2.0f : clamp(motion,-2.0f*size,2.0f*size);
}
