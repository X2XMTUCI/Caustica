// Only odd (x+y+frame) pixels tagged by primary visibility are written.
// All samples have the opposite parity. No temporal history or in-place feedback.
import world_common;
struct OpticsArgs {
    uint64_t address;
    uint frame;
    uint width;
};
[[vk::push_constant]] OpticsArgs ctrl;
[[vk::binding(0, 0)]] [format("rgba16f")] RWTexture2D<float4> outImage;
[[vk::binding(1, 0)]] [format("rgba16f")] RWTexture2D<float4> gNormal;
[[vk::binding(2, 0)]] [format("rgba16f")] RWTexture2D<float4> gAlbedo;
[[vk::binding(3, 0)]] [format("r32f")]    RWTexture2D<float>  gDepth;
[[vk::binding(4, 0)]] [format("rg16f")]   RWTexture2D<float2> gMotion;
[[vk::binding(5, 0)]] [format("rgba16f")] RWTexture2D<float4> gSpecAlbedo;
[[vk::binding(6, 0)]] [format("rg16f")]   RWTexture2D<float2> gSpecMotion;
bool opticsMatch(uint t, uint center, float dist) {
    return ((t^center)&31u)==0u && abs(asfloat(t & ~31u)-dist)<(0.004+dist*.024);
}
float pairCost(float a,float b,float3 c,float3 d) {
    // Prefer the axis parallel to edges; depth is reversed Z.
    return abs(a-b)/max(max(abs(a),abs(b)),1e-6) + .05*length(c-d);
}

[shader("compute")]
[numthreads(16,16,1)]
void main(uint3 gid : SV_DispatchThreadID) {
    uint w,h;
    gDepth.GetDimensions(w,h);
    int2 p=int2(gid.x*2u+((gid.y ^ ctrl.frame ^ 1u)&1u),gid.y);
    if(p.x<=0 || p.y<=0 || p.x>=int(w)-1 || p.y>=int(h)-1) return;
    ConstPtr<uint> keys=ConstPtr<uint>(ctrl.address);
    int id=p.y*int(ctrl.width)+p.x;
    uint center=keys[id];
    if(center==0u) return;

    float dist=asfloat(center&~31u);
    int dy=int(ctrl.width);
    bool ml=opticsMatch(keys[id-1],center,dist),mr=opticsMatch(keys[id+1],center,dist);
    bool mu=opticsMatch(keys[id-dy],center,dist),md=opticsMatch(keys[id+dy],center,dist);
    int2 l=p-int2(1,0),r=p+int2(1,0),u=p-int2(0,1),d=p+int2(0,1);
    float4 al=gAlbedo[l],ar=gAlbedo[r],au=gAlbedo[u],ad=gAlbedo[d];
    float zl=gDepth[l],zr=gDepth[r],zu=gDepth[u],zd=gDepth[d];
    float ch=pairCost(zl,zr,al.xyz,ar.xyz);
    float cv=pairCost(zu,zd,au.xyz,ad.xyz);
    // Favour a coherent pair. Move to a single sample for boundaries.
    bool horizontal=ch+float(!ml)+float(!mr)<cv+float(!mu)+float(!md);
    int2 a=horizontal?l:u, b=horizontal?r:d;
    if (!(ml && mr) && !(mu && md)) {
        if (ml || mr || mu || md) a=b=ml?l:(mr?r:(mu?u:d));
        else {
            // Search thin features on the next opposite-parity ring.
            // Isolated subpixel hits with no compatible sample use the
            // more continuous of the two closest pairs.
            if (p.x>=3 && p.y>=3 && p.x<int(w)-3 && p.y<int(h)-3) {
                [unroll] for(int i=0;i<4;i++){
                    int2 offset=(i==0?int2(3,0):(i==1?int2(-3,0):(i==2?int2(0,3):int2(0,-3))));
                    if(opticsMatch(keys[id+offset.y*dy+offset.x],center,dist)) a=b=p+offset;
                }
            }
        }
    }
    float4 aa=gAlbedo[a],ab=gAlbedo[b];
    float2 ma=gMotion[a],mb=gMotion[b];
    float4 na=gNormal[a],nb=gNormal[b];
    // Avoid blending a sky guide and a surface guide, or two moving layers.
    if ((aa.w<0)!=(ab.w<0) || dot(ma-mb,ma-mb)>2.0 ||
            dot(na.xyz-nb.xyz,na.xyz-nb.xyz)>.24) {
        b=a; ab=aa; mb=ma; nb=na;
    }
    float4 normal=(na+nb)*.5;
    if(dot(normal.xyz,normal.xyz)>.25) normal.xyz=normalize(normal.xyz);
    float4 albedo=(aa+ab)*.5;
    float4 color=(outImage[a]+outImage[b])*.5;

    outImage[p]=float4(min(color.xyz,float3(65504)),1.0);
    gAlbedo[p]=albedo;
    gNormal[p]=normal;
    gSpecAlbedo[p]=(gSpecAlbedo[a]+gSpecAlbedo[b])*.5;
    gDepth[p]=(gDepth[a]+gDepth[b])*.5;
    gMotion[p]=(ma+mb)*.5;
    gSpecMotion[p]=(gSpecMotion[a]+gSpecMotion[b])*.5;
}
