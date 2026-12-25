// Perspective path tracer. invViewProj = inverse(proj * viewRot) maps clip to camera-relative world.
// Primary rays are reconstructed from two unprojected points (near and far plane) rather than assuming
// the eye is at the origin: Minecraft bakes view bobbing into the projection, so the effective eye comes
// from the matrix. camOffset shifts camera-relative space into the terrain's rebased coordinates. Depth
// is reversed-Z (near=1, far=0).
//
// Lighting is an iterative path-tracing loop in raygen, not recursion from closest-hit, so
// maxRayRecursionDepth stays 1. At each surface vertex:
//   * NEE toward the sun 鈥?a single analytic directional light, gated by one hit-object visibility query
//     (TerminateOnFirstHit | SkipClosestHit). Lambertian BRDF = albedo/PI.
//   * one Lambertian continuation ray, cosine/cone-guided near torches with its exact PDF weight.
// Sky / ambient light needs no separate AO pass: continuation rays that escape land in world.rmiss,
// which returns sky radiance 鈥?so soft sky fill and contact AO both fall out of the path integral.
// Russian roulette terminates deep paths. Output is HDR (R16G16B16A16_SFLOAT); the HDR -> LDR tonemap
// happens later at the display.comp seam.
//
// SER: the build emits EXT and NV shader-invocation-reorder variants from this source.
//
// Each frame emits a single SPP-averaged (still noisy) estimate; temporal convergence is the denoiser's
// job. With RR disabled the output is the raw noisy path trace 鈥?a reference view, not a converged image.
import world_common;
import glass_optics;
import radiance_cache;
import mirror_guides;
import environment_effects;
import end_environment;
import itrp_clouds;
import itrp_atmosphere;
import itrp_volumetric;
#ifdef CAUSTICA_RESTIR_PT
import restir_pt;
#endif

[[vk::push_constant]] WorldPushConstants pc;

[[vk::binding(0, 0)]] RaytracingAccelerationStructure topLevelAS;
// HDR trace target: linear radiance, may exceed 1. Tonemap happens later at the display.comp seam.
[[vk::binding(1, 0)]] [format("rgba16f")] RWTexture2D<float4> outImage;
// Guide buffers 鈥?first-hit (primary-visibility) attributes consumed by the denoiser/DLSS-RR. Written
// every frame regardless of accumulation. gNormal.w carries roughness; gDepth carries HW reversed-Z depth.
[[vk::binding(3, 0)]] [format("rgba16f")] RWTexture2D<float4> gNormal;     // xyz world normal, w roughness
[[vk::binding(4, 0)]] [format("rgba16f")] RWTexture2D<float4> gAlbedo;     // rgb diffuse albedo
[[vk::binding(5, 0)]] [format("r32f")]    RWTexture2D<float>  gDepth;      // HW reversed-Z depth
[[vk::binding(6, 0)]] [format("rg16f")]   RWTexture2D<float2> gMotion;     // screen-space motion (render px)
[[vk::binding(7, 0)]] [format("rgba16f")] RWTexture2D<float4> gSpecAlbedo; // specular albedo (0 鈥?diffuse-only)
[[vk::binding(8, 0)]] [format("rg16f")]   RWTexture2D<float2> gSpecMotion; // reflection MVs for RR

// Immutable frame fields are read from their existing std430 BDA buffer at their use sites.
// Avoid keeping the entire frame structure live across hit-object invocation boundaries.
// The End light adjustment remains invocation-local, exactly as in the original path.
static ConstPtr<WorldPush> framePtr;
#define worldPush framePtr[0]
static float3 activeLightRadiance;

// Ray payloads. Module-level statics so the helper functions (visibility / refractedGuideHit /
// specularReflectionMotion / tracePath) can share them, mirroring the GLSL rayPayloadEXT globals.
static Payload payload;
static bool gv_farLod;
// Debug view 15 (lighting probe of the visible surface): R = sun shadow-ray visibility (0 when facing away),
// G = back-light (SSS) shadow-ray visibility, B = shading-normal N.L. Blue marks surfaces facing away.
static float3 gv_dbgLight;
// Debug view 16: first glass face on the camera line. R=reflected path taken, G=Fresnel F,
// B=1 reflection reached sky / 0.35 reflection hit geometry; magenta = non-block glass (entity/overlay).
static float3 gv_dbgGlass;
static bool gv_dbgGlassSet;
// Debug view 20: what stands between the first opaque surface and the main held light. R = player's own body
// (held owner) on a full-mask ray, G = lit through the held-light shadow mask (4), B = any other geometry.
static float3 gv_dbgShadow;
static float3 gv_dbgSnow; // debug view 21: what the primary ray hit (weather snow / particle / rain), dim = no motion
static bool gv_dbgSnowSet;
static bool gv_dbgShadowSet;
// Debug view 26: block light parallax shadow on the camera surface. White = the sampled lamp reaches it, black =
// its own relief hides the lamp, blue = relief surface without a sampled lamp, dim = no relief here.
static float3 gv_dbgRelief;
static float gv_queryDepth=-2.0; // view 31: relief depth the last visibility query worked with
static bool gv_dbgReliefSet;
// Debug view 32: what the camera surface's continuation ray brought back. Kind 1 = guided cone diffuse,
// 2 = plain cosine diffuse, 3 = GGX specular; gv_contL = L before that ray, so L - gv_contL is all it added.
static uint gv_contKind;
static float3 gv_contL;
// View 32 split of what came back after the camera surface: emitter hits by an unguided ray / a guided ray.
static float gv_srcUnguided;
static float gv_srcGuided;
static float gv_srcUngNear;   // part of gv_srcUngListed: hit within the 32-block guide reach
static float gv_srcSpec;      // view 32: emitter hits by a specular/mirror continuation (no guide, no cap)
static float gv_srcNoHint;    // view 32: part of gv_srcUngNear where the cell offered no usable guide hint
static uint gv_guideHints;    // usable guide hints at the last diffuse continuation (0..2)
static float gv_srcUngListed; // part of gv_srcUnguided: emitter IS in the light list, but the previous vertex ran no RIS
static uint gv_risStage; // view 26: where block-light RIS stopped (shadeReservoir)
static uint gv_risNan;   // view 26: which factor of the block light is NaN/inf (bit0 BRDF, bit1 shadow ray, bit2 weight)
static bool gv_risSeen;
static uint gv_candFace, gv_candBack; // view 26: candidates rejected because the lamp face points away / the surface faces away
static bool gv_risProbe;  // view 26: this shadeReservoir call is the camera relief pixel
static float3 gv_risBlock; // view 26: colour for what blocked the block-light shadow ray
#ifdef CAUSTICA_DH
[[vk::binding(0, 1)]] Sampler2D dhInputTextures[];
static bool dhCandidate;
static float3 dhCandidatePosition,dhCandidateColor,dhCandidateNormal;
static float dhCandidateAlpha;
#endif
static float3 shadowGlassDepth; // first, last, index
static float3 shadowGlass;      // outward first surface normal
static float3 shadowGlassFilter;
static float4 shadowVis; // rgb = transmittance; a = nearest water-crossing t (-1 = none)

// First-hit (primary-visibility) guide attributes, captured at bounce 0 of tracePath. The primary ray
// is deterministic (no AA jitter yet), so every SPP sample's bounce 0 yields identical values.
static float3 gv_normal;
static float3 gv_albedo;
static float3 gv_specAlb; // specular albedo fed to DLSS-RR for specular demodulation (0 = pure diffuse).
static float gv_rough;
static float gv_waterReflection; // static distance, 0 dynamic/unknown, -1 sky
static float gv_emission;
static uint gv_emissionSource;
// Linear VIEW-SPACE depth guide inputs; sky resolves to a large far value (no negative sentinel).
static float gv_depth;
static float3 gv_hitCamRel;       // primary-surface hit position relative to the current camera
static float3 gv_motionHitCamRel; // opaque/particle guide position, or refracted content for albedo
static bool gv_motionUseRefracted; // primary water has a refracted content guide
// World-space displacement of the motion-guide surface since the previous frame (0 for static
// terrain/sky, an entity's per-vertex/object motion for a dynamic hit).
static float3 gv_motionObjDisp;

uint payloadMaterial() { return payload.flags & PAYLOAD_MATERIAL_MASK; }
uint payloadEmissionSource() {
    return (payload.flags >> PAYLOAD_EMISSION_SOURCE_SHIFT) & PAYLOAD_EMISSION_SOURCE_MASK;
}
// Set by world.rchit only on a MATERIAL_WATER hit (see PAYLOAD_WATER_ENTERING) 鈥?whether the ray was
// travelling into the water volume (vs. out of it) at this hit's face.
bool payloadWaterEntering() { return (payload.flags & PAYLOAD_WATER_ENTERING) != 0u; }
float payloadRoughness() { return unpackHalf2(payload.roughMetal).x; }
float payloadMetalness() { return unpackHalf2(payload.roughMetal).y; }
float payloadEmission() { return unpackHalf2(payload.emissionSss).x; }
float3 payloadEmissionColor() {
    uint packed = payload.emissiveColor;
    return float3(packed & 255u, (packed >> 8u) & 255u, (packed >> 16u) & 255u) / 255.0;
}
float payloadSss() { return unpackHalf2(payload.emissionSss).y; }
float payloadIor() { return unpackHalf2(payload.iorTransmission & ~FIRST_PERSON_RECEIVER).x; }
float payloadTransmission() { return unpackHalf2(payload.iorTransmission).y; }
void payloadSetTraceState(bool showCelestial, float rayConeWidth, float rayConeSpread) {
    payload.flags = showCelestial ? PAYLOAD_SHOW_CELESTIAL : 0u;
    payload.rayCone = packHalf2(float2(rayConeWidth, rayConeSpread));
}

static const float PI = 3.14159265359;
static const float INV_PI = 0.31830988618;

// The analytic sky (gradient + sun/moon discs + stars) is computed in world.rmiss. On a miss, raygen
// reads payload.albedo and accumulates that sky radiance. The directional NEE light is pushed separately
// as worldPush.lightDir / worldPush.lightRadiance / worldPush.sunDir.
static const float EMISSIVE_STRENGTH = 5.0; // HDR radiance of a full (level-15) emitter, modulated by albedo
static const float SURF_BIAS = 0.005;  // offset secondary-ray origins along the normal (anti-acne)
static const float RAY_TMIN = 0.001;   // tiny tmin: the normal offset already clears the surface

// Water is a smooth dielectric. IOR 1.333; absorption is per-block Beer-Lambert extinction.
static const float WATER_IOR = 1.333;
static const float3 SKY_SPEC_ALBEDO = float3(0.5, 0.5, 0.5); // RR guide default for sky pixels.
static const float3 SKY_DIFF_ALBEDO = float3(0.5, 0.5, 0.5);

// Stained glass / ice (material 3): a thin colored dielectric. IOR ~1.5 (soda-lime glass).
// Transmitted-ray origin offset when crossing a glass face. Must be SMALLER than the terrain-side
// TRANSLUCENT_INSET (RtTerrain, 2e-4 blocks): glass is recessed into its block by that inset, so a face
// touching a slab/stair leaves a tiny gap before the neighbour's surface. A large bias (SURF_BIAS) would
// restart the ray past that neighbour and see through it; this lands the ray inside the gap so the
// neighbour is still hit, while still clearing the glass surface to avoid self-intersection.
static const float GLASS_TRANSMIT_BIAS = 1.0e-4;
// The fluid mesher separates partial-block boundaries by 1/4096 block.
// Stay inside that gap so a secondary ray still intersects the adjacent model.
static const float WATER_BOUNDARY_BIAS = 1.0e-4;
static const float WATER_BOUNDARY_TMIN = 1.0e-5;

// Ray-cone texture LOD: raygen tracks a one-pixel footprint along the path, and closest-hit converts it
// to texture mip levels from the local UV/world-space scale. Diffuse/glossy bounces widen the cone so
// indirect texture fetches don't keep sampling mip 0 through broad lobes.
static const float RAY_CONE_MIN_SPREAD = 1.0e-5;
static const float RAY_CONE_MIN_WIDTH = 1.0e-5;
static const float RAY_CONE_DIFFUSE_SPREAD = 0.25;
static const float RAY_CONE_GLOSSY_SPREAD_SCALE = 0.35;

// Per-channel Beer鈥揕ambert extinction from a water body's biome tint (carried in payload.albedo for
// water hits, or worldPush.waterParams.xyz for the camera's own biome when starting submerged). A blue ocean
// tint (low red) absorbs red fastest 鈫?bluer with depth; swamp green-brown shifts the hue. The floor
// keeps even a white-tinted body very slightly absorbing so deep water never reads as clear vacuum.
static const float WATER_DENSITY = 0.05;
static const float3 WATER_ABSORB_FLOOR = float3(0.015, 0.010, 0.008);
float3 waterExtinction(float3 tint) {
    // ITRP look: WaterFog.glsl's fixed exp2(-WATER_ATTENUATION*d), ATTENUATION=(.35,.13,.11), as ln2-scaled extinction.
    if((worldPush.flags & 512u)!=0u)return max(worldPush.waterLook0.xyz,float3(0,0,0))*0.693147;
    return WATER_ABSORB_FLOOR + WATER_DENSITY * (float3(1.0, 1.0, 1.0) - clamp(tint, 0.0, 1.0));
}

// Animated surface waves 鈥?a directional wave spectrum, gradient-only (the surface stays geometrically
// flat; only the normal tilts). Three things make it read as water rather than animated glass:
//  * Sharp-crested profile: each component is h = a路exp(S路(sin 蠁 鈭?1)) 鈥?peaked crests, wide flat
//    troughs (pure sines look like rolling jelly). Still C鈭?smooth with an exact analytic gradient.
//  * Real deep-water dispersion 蠅 = 鈭?g路k): long swell strides past (位=14 m 鈫?~4.7 m/s) while short
//    chop flutters nearly in place 鈥?wrong relative speeds are the biggest tell of fake water.
//  * Wind + meander: headings spread around a fixed wind direction (tight for the swell, wide for the
//    chop), and the largest components' phase is modulated along their crest (chain-ruled into the
//    gradient) so wavefronts wander instead of ruling straight periodic lines across the sea.
// The domain is world-anchored (see applyWaterWaves) so the pattern is pinned in world space, and the
// caustics (waterCaustic) differentiate this same field, so they stay in sync with the visible ripples.
static const float WATER_WAVE_STRENGTH = 0.3;  // slope scale (higher = choppier glints / more broken reflections)
static const float WAVE_SPEED = 0.8;           // global time scale; dispersion keeps relative speeds physical
static const int   WAVE_COUNT = 10;            // 位 = 14 m 鈥?0.38 m (each octave 1.5脳 shorter)
static const float WAVE_G = 9.81;
static const float2 WAVE_WIND = normalize(float2(1.0, 0.35)); // dominant travel direction
static const float WAVE_MEANDER = 1.1;         // crest phase-wobble amplitude (rad) on the long components
// ITRP-look water: a stack of stretched, rotated smooth-noise layers (two broad swells, one with a rounded
// crest, plus three distorted detail layers) instead of a sine spectrum. Tuned against ITRP's look: same
// layer scales/weights, the same ~400-block calm/rough modulation, and a matched RMS slope (top faces).
float3 itrpWaveNoiseD(float2 uv) { // smooth value noise, mean 0.65, std ~0.14, ~9.5 lattice cells per unit/13.5
    float2 x = uv * 13.4737, i = floor(x), f = x - i;
    float2 df = (6.0 * 13.4737 * 0.65) * f * (1.0 - f);
    f = f * f * (3.0 - 2.0 * f);
    int2 c = int2(i);
    float4 h;
    [unroll] for (int k = 0; k < 4; k++) {
        uint n = uint(c.x + (k & 1)) * 374761393u + uint(c.y + (k >> 1)) * 668265263u;
        n = (n ^ (n >> 13)) * 1274126177u; n ^= n >> 16;
        h[k] = float(n & 0xFFFFFFu) * (1.0 / 16777216.0);
    }
    float v = lerp(lerp(h.x, h.y, f.x), lerp(h.z, h.w, f.x), f.y);
    return float3(0.65 + (v - 0.5) * 0.65,
                 df.x * lerp(h.y-h.x, h.w-h.z, f.y), df.y * lerp(h.z-h.x, h.w-h.y, f.x));
}
float2 itrpWaveSlope(float2 p, float2 tm, float bw) {
    static const float4 LAYER[5] = { // (scale step, cross-stretch, weight, phase sign)
        float4(1.0, 0.6, 16.0, 1.0), float4(2.0, 0.3, 12.0, -1.0), float4(1.8, 0.4, 2.0, 1.0),
        float4(1.4, 0.4, 0.75, 1.0), float4(1.4, 0.6, 1.25, 1.0) };
    const float2x2 turn = float2x2(-0.737369, -0.675490, 0.675490, -0.737369); // golden-angle rotation
    float2 c = p * 0.022222;
    float2 cx = float2(0.022222,0), cy = float2(0,0.022222);
    float2 ds = float2(0), dw = float2(0);
    float sum = 0.0, warp = 0.0;
    [unroll] for (int i = 0; i < 5; i++) {
        float4 L = LAYER[i];
        if (i > 0) {
            c = mul(turn,c * L.x);
            cx = mul(turn,cx * L.x);
            cy = mul(turn,cy * L.x);
        }
        if (i == 2) { warp = sum * 0.02; dw = ds * 0.02; c -= tm * 0.2; }
        float2 q = c * float2(1.0, L.y) + L.w * tm + (i == 0 ? 0.4 * bw : (i == 1 ? -0.3 * bw : warp));
        float3 v = itrpWaveNoiseD(q);
        float2 dq = v.yz * float2(1.0,L.y);
        float2 dn = float2(dot(dq,cx),dot(dq,cy)) + (v.y + v.z) * dw;
        if (i == 1) { dn *= 2.0 * (1.0-v.x); v.x = 1.0 - (v.x-1.0)*(v.x-1.0); }
        sum += v.x * L.z;
        ds += dn * L.z;
    }
    // A slope over 0.1 blocks, as in the original forward differences.
    return ds * (-0.1 / 32.0);
}
float2 itrpWaveGrad(float2 p, float t) {
    float2 tm = t * float2(0.03, 0.01);
    float bw = itrpWaveNoiseD(p * 0.0025 + tm * 0.01).x;
    float2 d = itrpWaveSlope(p + 0.05, tm, bw);
    // 6.48 = ITRP's top-face normal gain (18 * 0.36); 1.51 matches its RMS slope with this smoother noise.
    return d * (6.48 * 1.51) * (saturate(bw * 2.0 - 0.7) * 0.7 + 0.3);
}
float2 waterWaveGrad(float2 p, float t,float localRain) {
    if ((worldPush.flags & 512u) != 0u) {
        float2 pw = p / clamp(worldPush.waterLook2.y, 0.25, 4.0);
        return itrpWaveGrad(pw, t * max(worldPush.waterLook2.z, 0.0)) * max(worldPush.waterLook2.x, 0.0)
                + rainRippleGradient(p, t, localRain * worldPush.dimensionControl.w, worldPush.waterAnchor.z, worldPush.waterAnchor.w);
    }
    // Per-wave steepness a路k: gentle in the long swell, concentrated in the mid/short chop.
    const float Q[WAVE_COUNT] = { 0.030, 0.035, 0.042, 0.050, 0.060, 0.065, 0.065, 0.058, 0.048, 0.038 };
    float rippleT = t;
    t *= WAVE_SPEED * max(worldPush.waterLook2.z, 0.0);
    float2 pRipple = p;
    p /= clamp(worldPush.waterLook2.y, 0.25, 4.0); // wave size: slopes kept, wavelengths stretched
    float2 g = float2(0.0, 0.0);
    float lambda = 14.0;
    for (int i = 0; i < WAVE_COUNT; i++) {
        float k = 2.0 * PI / lambda;
        float w = sqrt(WAVE_G * k);   // deep-water dispersion: phase speed 鈭?g/k)
        // Heading: deterministic irregular spread about the wind, widening down the spectrum.
        float spread = (0.15 + 0.11 * float(i)) * sin(float(i) * 2.4 + 1.3);
        float cs = cos(spread), sn = sin(spread);
        float2 d = float2(WAVE_WIND.x * cs - WAVE_WIND.y * sn, WAVE_WIND.x * sn + WAVE_WIND.y * cs);
        float ph = k * dot(d, p) - w * t + 1.7 * float(i) * float(i);
        float2 dph = k * d;
        if (i < 4) { // meander only the components whose fronts are long enough to read as lines
            float2 pd = float2(-d.y, d.x);
            float wph = 0.4 * k * dot(pd, p) + 0.5 * w * t;
            ph += WAVE_MEANDER * sin(wph);
            dph += (WAVE_MEANDER * cos(wph) * 0.4 * k) * pd;
        }
        float S = 1.2 + 0.12 * float(i); // crest sharpness: the short chop is choppier
        float e = exp(S * (sin(ph) - 1.0));
        g += (Q[i] / k) * (S * cos(ph) * e) * dph; // a = Q/k; 鈭噃 = a路S路cos 蠁路e^{S(sin 蠁鈭?)}路鈭囅?        lambda /= 1.5;
    }
    // ITRP look: WaterWaves.glsl scales the whole wave field by a slow ~400-block noise,
    // (saturate(bw*2-0.7)*0.7+0.3), so a lake reads as calm stretches and rougher bands. The noise is
    // emulated by three incommensurate low-frequency sines drifting like its waveTime*0.01 term.
    if ((worldPush.flags & 512u) != 0u) {
        float2 q = p * 0.0025 + t * float2(-0.0009, -0.0003);
        float bw = 0.5 + 0.5 * (0.5 * sin(q.x * 6.2832 + 1.3) * cos(q.y * 5.1 + 0.4)
                + 0.3 * sin((q.x * 0.8 - q.y) * 9.7 + 2.1) + 0.2 * sin((q.x + q.y * 1.3) * 15.3 + 4.0));
        g *= saturate(bw * 2.0 - 0.7) * 0.7 + 0.3;
    }
    return g * (WATER_WAVE_STRENGTH * max(worldPush.waterLook2.x, 0.0)) + rainRippleGradient(pRipple,rippleT,localRain*worldPush.dimensionControl.w,
            worldPush.waterAnchor.z,worldPush.waterAnchor.w);
}

// Perturb a (near-)horizontal water surface normal by the wave field. Flowing side faces (|n.y| small)
// keep their flat geometric normal. `worldXZ` must be a world-stable coordinate (rebased hit + the pushed
// anchor) so the ripples stay pinned in the world. `nGeo` is already oriented toward the viewer, so the
// down-viewed underside (n.y < 0) takes the mirrored slope (-up).
float3 applyWaterWaves(float3 nGeo, float2 worldXZ, float t,float localRain) {
    if (abs(nGeo.y) < 0.5) return nGeo;
    float2 grad = waterWaveGrad(worldXZ, t,localRain);
    float side=nGeo.y>=0.0?1.0:-1.0;
    float3 up=nGeo*side;
    float2 authoredSlope=-up.xz/max(up.y,.05);
    up=normalize(float3(-authoredSlope.x-grad.x,1.0,-authoredSlope.y-grad.y));
    return side*up;
}

// ---- Water caustics. Sunlight refracting through the waved surface converges/diverges before it
// reaches an underwater receiver; the analytic wave field makes the true focusing factor computable
// instead of faked with a scrolling texture. Where the shadow ray of an underwater NEE vertex crossed
// water (recorded by world.rahit in shadowVis.a), evaluate the horizontal landing position of the
// refracted sun ray as a function of surface position and finite-difference it: the caustic intensity is
// the inverse Jacobian determinant of that surface鈫抐loor mapping (area compression = brightening, real
// fold caustics where det 鈫?0). Because this uses the SAME wave field as the visible surface normals,
// the caustic pattern stays in sync with the ripples, and the per-sample sun-quad jitter (sampleSquare)
// shifts the pattern per sample 鈫?caustics physically blur with depth under DLSS-RR accumulation.
static const float CAUSTIC_EPS = 0.25; // finite-difference step (m); also low-passes sub-step wave detail
static const float CAUSTIC_MAX = 6.0;  // focusing clamp: keeps fold-line singularities from becoming fireflies

// Horizontal landing offset of a refracted sun ray entering the surface at world-stable xz, intersected
// with the receiver plane h metres below. inc = sunlight travel direction (downward, unit).
float2 causticLanding(float2 xz, float t, float3 inc, float h) {
    float2 g = waterWaveGrad(xz, t,worldPush.mediumParams.y);
    float3 nw = normalize(float3(-g.x, 1.0, -g.y));
    float3 rdw = refract(inc, nw, 1.0 / WATER_IOR); // air鈫抴ater: never TIR
    return xz + rdw.xz * (h / max(-rdw.y, 0.05));
}

float waterCaustic(float3 exitPos, float3 lightDir, float waterDist) {
    // Grazing light: the receiver-plane intersection degenerates and caustics vanish in reality anyway
    // (long slant paths absorb + the pattern smears out) 鈥?fade the effect to neutral 1.0.
    float fade = smoothstep(0.06, 0.18, lightDir.y);
    if (fade <= 0.0) return 1.0;
    float h = max(waterDist * lightDir.y, 0.05); // vertical depth of the receiver below the exit point
    float t = worldPush.waterParams.w;
    float3 inc = -lightDir;
    float2 base = exitPos.xz + worldPush.waterAnchor.xy;  // world-stable wave domain (same as applyWaterWaves)
    float2 p0 = causticLanding(base, t, inc, h);
    float2 px = causticLanding(base + float2(CAUSTIC_EPS, 0.0), t, inc, h);
    float2 pz = causticLanding(base + float2(0.0, CAUSTIC_EPS), t, inc, h);
    float det = abs((px.x - p0.x) * (pz.y - p0.y) - (px.y - p0.y) * (pz.x - p0.x));
    // Flat water 鈬?all landings displace identically 鈬?det = eps虏 鈬?focus = 1 (energy-neutral); the
    // clamp bounds the fold-line spikes whose energy the surrounding darkening already paid for.
    float focus = (CAUSTIC_EPS * CAUSTIC_EPS) / max(det, 1.0e-5);
    return lerp(1.0, min(focus, CAUSTIC_MAX), fade);
}

// GGX BRDF. Roughness is clamped away from 0 so the delta sun's specular highlight stays finite
// and the VNDF sample is well-conditioned. alpha = roughness^2 (perceptual -> GGX) throughout.
static const float MIN_ROUGH = 0.045;

float luminance(float3 c) { return dot(c, float3(0.2126, 0.7152, 0.0722)); }

// GGX normal distribution.
float ggxD(float ndh, float rough) {
    float a = rough * rough;
    float a2 = a * a;
    float d = ndh * ndh * (a2 - 1.0) + 1.0;
    return a2 / (PI * d * d + 1.0e-7);
}

// Smith GGX masking term for one direction (separable form; G2 = G1(v) * G1(l)).
float ggxG1(float ndx, float rough) {
    float a = rough * rough;
    float a2 = a * a;
    return 2.0 * ndx / (ndx + sqrt(a2 + (1.0 - a2) * ndx * ndx) + 1.0e-7);
}

float3 fresnelSchlick(float cosT, float3 f0) {
    // Explicit zero reflectivity is an index-matched interface. Schlick's grazing limit is invalid here.
    if(max(f0.r,max(f0.g,f0.b))<=0.0)return float3(0);
    float m = clamp(1.0 - cosT, 0.0, 1.0);
    float m2 = m * m;
    return f0 + (1.0 - f0) * (m2 * m2 * m);
}

// Henyey鈥揋reenstein phase function (with 4蟺 normalisation so it integrates to 1 over the sphere).
// g=0 鈫?isotropic; g>0 鈫?forward-scatter peak at cosT=1 (light and view aligned through a thin slab).
static const float SSS_G        = 0.6; // forward-scatter anisotropy; leaves/grass are quite directional
static const float SSS_STRENGTH = 1.0; // 1.0 鈮?2.5脳 the Lambertian at peak (sss=1, cosT=1, backNdl=1)
static const int   MAX_SSS_BOUNCE = 1; // fire the transmission shadow ray on primary + first indirect hit only
float hg(float cosT, float g) {
    float g2 = g * g;
    return (1.0 - g2) / (4.0 * PI * pow(max(0.0, 1.0 + g2 - 2.0 * g * cosT), 1.5));
}

// NVIDIA RR guide-buffer helper: integrated/view-dependent specular reflectivity, not raw F0.
// alpha is GGX alpha (perceptual roughness squared), NoV is the first-hit view cosine.
float3 rrSpecularAlbedo(float3 specularColor, float alpha, float NoV) {
    if(max(specularColor.r,max(specularColor.g,specularColor.b))<=0.0)return float3(0);
    NoV = abs(NoV);
    float NoV2 = NoV * NoV;
    float alpha2 = alpha * alpha;
    float4 X = float4(1.0, NoV, NoV2, NoV * NoV2);
    float4 Y = float4(1.0, alpha, alpha2, alpha * alpha2);

    float2 m1 = float2(
            dot(float2(0.99044, -1.28514), X.xy),
            dot(float2(1.29678, -0.755907), X.xy));
    float3 Xxyw = float3(X.x, X.y, X.w);
    float3 m2 = float3(
            dot(float3(1.0, 2.92338, 59.4188), Xxyw),
            dot(float3(20.3225, -27.0302, 222.592), Xxyw),
            dot(float3(121.563, 626.13, 316.627), Xxyw));
    float bias = dot(m1, Y.xy) / max(dot(m2, float3(Y.x, Y.y, Y.w)), 1.0e-7);

    float2 m3 = float2(
            dot(float2(0.0365463, 3.32707), X.xy),
            dot(float2(9.0632, -9.04756), X.xy));
    float3 Xxzw = float3(X.x, X.z, X.w);
    float3 m4 = float3(
            dot(float3(1.0, 3.59685, -1.36772), Xxzw),
            dot(float3(9.04401, -16.3174, 9.22949), Xxzw),
            dot(float3(5.56589, 19.7886, -20.2123), Xxzw));
    float scale = dot(m3, Y.xy) / max(dot(m4, float3(Y.x, Y.y, Y.w)), 1.0e-7);

    bias *= clamp(specularColor.g * 50.0, 0.0, 1.0);
    return specularColor * max(0.0, scale) + float3(max(0.0, bias), max(0.0, bias), max(0.0, bias));
}

// Exact (unpolarized) Fresnel reflectance for a dielectric interface. cosI is the incidence cosine on
// the incoming side; etaI/etaT are the IORs the ray travels from / into. Returns 1.0 on total internal
// reflection (sin of the transmitted angle >= 1), which matches refract() returning the zero vector 鈥?// so reflect/refract selection and TIR stay consistent.
float fresnelDielectric(float cosI, float etaI, float etaT) {
    float sinT2 = (etaI * etaI) / (etaT * etaT) * max(0.0, 1.0 - cosI * cosI);
    if (sinT2 >= 1.0) {
        return 1.0;
    }
    float cosT = sqrt(1.0 - sinT2);
    float rs = (etaI * cosI - etaT * cosT) / (etaI * cosI + etaT * cosT);
    float rp = (etaI * cosT - etaT * cosI) / (etaI * cosT + etaT * cosI);
    return 0.5 * (rs * rs + rp * rp);
}

// PCG hash RNG.
uint pcg(inout uint s) {
    s = s * 747796405u + 2891336453u;
    uint w = ((s >> ((s >> 28u) + 4u)) ^ s) * 277803737u;
    return (w >> 22u) ^ w;
}
float rndf(inout uint s) {
    // High 24 bits are exact in float; converting all 32 lets the top values round to 1.0 and break
    // `< probability` tests (upstream Caustica #26).
    return float(pcg(s) >> 8u) * (1.0 / 16777216.0);
}

// Digitally shifted base-2 radical inverse: every pixel sees the same evenly distributed
// Fresnel decisions over time, with a different fixed ordering per pixel. This changes neither
// the path probability nor its throughput; it only avoids long random reflection streaks at 1 SPP.
float glassFresnelSample(uint2 pixel, uint ordinal) {
    uint scramble = pixel.x * 0x9E3779B9u ^ pixel.y * 0x85EBCA6Bu;
    // Use pcg's HASH, not its advanced LCG state: reversebits makes the state's lowest bits the most
    // significant, and an LCG's low bits are nearly periodic, so neighbouring pixels made the same
    // reflect/refract choice in regular stripes that RR smeared into streaks across slime and glass.
    scramble = pcg(scramble);
    return float(reversebits(ordinal ^ scramble) >> 8u) * (1.0 / 16777216.0); // never rounds up to 1.0
}

float3 primaryRayDir(float2 ndc) {
    float4 nearH = mul(worldPush.invViewProj, float4(ndc.x, ndc.y, 1.0, 1.0));
    float4 farH = mul(worldPush.invViewProj, float4(ndc.x, ndc.y, 0.0, 1.0));
    float3 nearP = nearH.xyz / nearH.w;
    float3 farP = farH.xyz / farH.w;
    return normalize(farP - nearP);
}

float primaryRayConeSpread(float2 ndc, float2 size, float3 dir) {
    float2 onePixelNdc = 2.0 / size;
    float3 dx = primaryRayDir(ndc + float2(onePixelNdc.x, 0.0));
    float3 dy = primaryRayDir(ndc + float2(0.0, onePixelNdc.y));
    return max(max(length(cross(dir, dx)), length(cross(dir, dy))), RAY_CONE_MIN_SPREAD);
}

// Cosine-weighted hemisphere sample about n (Malley's method). For a Lambertian BRDF this is the
// importance-sampling match: BRDF*cos/pdf = (albedo/PI)*cos / (cos/PI) = albedo, so the continuation
// throughput is just *= albedo with no PI/cos bookkeeping left over.
float3 cosineDir(float3 n, inout uint s) {
    float u1 = rndf(s);
    float u2 = rndf(s);
    float r = sqrt(u1);
    float phi = 6.2831853 * u2;
    float3 t = normalize(abs(n.x) > 0.9 ? float3(0.0, 1.0, 0.0) : float3(1.0, 0.0, 0.0));
    float3 b = normalize(cross(n, t));
    t = cross(b, n);
    float3 local = float3(r * cos(phi), r * sin(phi), sqrt(max(0.0, 1.0 - u1)));
    return normalize(local.x * t + local.y * b + local.z * n);
}

// Uniform sphere sample (pdf = 1 / (4 * PI)) for isotropic volumetric particles (smoke/cloud).
float3 uniformSphereDir(inout uint s) {
    float z = 1.0 - 2.0 * rndf(s);
    float r = sqrt(max(0.0, 1.0 - z * z));
    float phi = 6.2831853 * rndf(s);
    return float3(r * cos(phi), r * sin(phi), z);
}

// Guide cone toward one hint sphere (centre relative to the grid origin, radius w). False when p is inside it.
bool guideCone(float4 hint, float3 p, out float3 axis, out float cosMax, out float oneMinusCos, out float dist) {
    float3 delta = worldPush.torchGuideOrigin.xyz + hint.xyz - p;
    float d2 = dot(delta, delta);
    float r2 = hint.w * hint.w;
    axis = float3(0.0, 0.0, 1.0); cosMax = 1.0; oneMinusCos = 0.0; dist = sqrt(d2);
    if (d2 <= r2) return false;
    axis = delta * rsqrt(d2);
    cosMax = sqrt(max(0.0, 1.0 - r2 / d2));
    oneMinusCos = (r2 / d2) / (1.0 + cosMax); // stable 1-cos(theta) for a small distant emitter
    return true;
}

// Importance-guide an EXISTING diffuse continuation ray; never add another ray or a light term.
// The 50% cosine component covers the entire upper hemisphere, including emitters absent from the grid.
// Multiplying by (cos/PI)/q preserves the original Lambertian integral and bounds the weight by two.
float3 torchGuidedDiffuse(float3 p, float3 n, inout uint seed, out float weight) {
    weight = 1.0;
    gv_guideHints = 0u;
    if (worldPush.torchGuideAddr == 0) return cosineDir(n, seed);
    // The grid's 4-block cells switch the sampling strategy at their faces: inside a cell with a hint
    // half the rays aim at its emitter, next door none do. Each is unbiased on its own, but cache records
    // and the denoiser do not treat both noise shapes alike, so every cell face showed as a hard straight
    // line across floors and walls. Pick the cell from a point jittered by up to half a cell: the strategy
    // now blends across each face, and the estimate stays unbiased because the hint is chosen
    // independently of the direction and the weight below uses that same hint.
    float3 jitter = (float3(rndf(seed), rndf(seed), rndf(seed)) - 0.5) * worldPush.torchGuideOrigin.w;
    int3 cell = int3(floor((p + jitter - worldPush.torchGuideOrigin.xyz) / worldPush.torchGuideOrigin.w));
    if (any(cell < 0) || any(cell >= 16)) return cosineDir(n, seed);
    uint index = uint((cell.z * 16 + cell.y) * 16 + cell.x);
    ConstPtr<float4> hints = (ConstPtr<float4>)worldPush.torchGuideAddr;
    float4 hint0 = hints[index];
    if (hint0.w == 0.0) return cosineDir(n, seed);
    float4 hint1 = hints[index + 4096u]; // the cell's nearest pile of lights, else its second-nearest emitter
    // Cone of each hint: axis + cos of its half angle; a hint the point sits inside is unusable.
    float3 axis0 = float3(0.0), axis1 = float3(0.0); float cosMax0 = 1.0, cosMax1 = 1.0, omc0 = 0.0, omc1 = 0.0;
    float dist0 = 1.0e9, dist1 = 1.0e9;
    bool ok0 = guideCone(hint0, p, axis0, cosMax0, omc0, dist0);
    bool ok1 = hint1.w > 0.0 && guideCone(hint1, p, axis1, cosMax1, omc1, dist1);
    if (!ok0 && !ok1) return cosineDir(n, seed);
    gv_guideHints = (ok0 ? 1u : 0u) + (ok1 ? 1u : 0u);
    // Cones carry half the proposal, split evenly over the usable hints. One-sample MIS over the whole
    // mixture (cosine + every cone), so any direction's weight is the same however it was drawn.
    // A far light gets fewer rays (0.5 of them within 12 blocks, 0.25 beyond 24): the cosine part keeps the
    // rest of the lighting sampled. The share depends on p only, so the mixture pdf below stays exact.
    float coneShare = lerp(0.5, 0.25, smoothstep(12.0, 24.0, min(ok0 ? dist0 : 1.0e9, ok1 ? dist1 : 1.0e9)));
    float c0 = ok0 ? (ok1 ? 0.5 : 1.0) * coneShare : 0.0;
    float c1 = ok1 ? (ok0 ? 0.5 : 1.0) * coneShare : 0.0;
    float3 direction;
    float u = rndf(seed);
    if (u < c0 + c1) {
        bool first = u < c0;
        float3 axis = first ? axis0 : axis1;
        float oneMinusCos = first ? omc0 : omc1;
        float c = 1.0 - rndf(seed) * oneMinusCos;
        float phi = 6.28318530718 * rndf(seed);
        float3 tangent = normalize(cross(axis, abs(axis.y) < 0.9 ? float3(0,1,0) : float3(1,0,0)));
        float3 bitangent = cross(axis, tangent);
        float s = sqrt(max(0.0, 1.0 - c * c));
        direction = normalize(axis * c + s * (cos(phi) * tangent + sin(phi) * bitangent));
    } else direction = cosineDir(n, seed);
    float cosinePdf = max(0.0, dot(n, direction)) / 3.14159265359;
    float pdf0 = ok0 && dot(axis0, direction) >= cosMax0 ? 1.0 / (6.28318530718 * omc0) : 0.0;
    float pdf1 = ok1 && dot(axis1, direction) >= cosMax1 ? 1.0 / (6.28318530718 * omc1) : 0.0;
    guideCutouts = pdf0 > 0.0 || pdf1 > 0.0;
    float pdf = (1.0 - coneShare) * cosinePdf + c0 * pdf0 + c1 * pdf1;
    weight = pdf > 0.0 ? cosinePdf / pdf : 0.0;
    return direction;
}

// Debug view 26 only: direction from p to the torch head the guide grid aims at (no jitter); zero = no hint.
float3 torchHintAxis(float3 p) {
    if (worldPush.torchGuideAddr == 0) return float3(0.0);
    int3 cell = int3(floor((p - worldPush.torchGuideOrigin.xyz) / worldPush.torchGuideOrigin.w));
    if (any(cell < 0) || any(cell >= 16)) return float3(0.0);
    float4 hint = ((ConstPtr<float4>)worldPush.torchGuideAddr)[uint((cell.z * 16 + cell.y) * 16 + cell.x)];
    if (hint.w == 0.0) return float3(0.0);
    float3 delta = worldPush.torchGuideOrigin.xyz + hint.xyz - p;
    return dot(delta, delta) > hint.w * hint.w ? normalize(delta) : float3(0.0);
}

// Soft shadows: sample a direction within the light's SQUARE angular extent about `axis`. MC's
// sun/moon are square quads, so the NEE shadow ray samples a square (not a cone) 鈥?the same square the
// visible disc in world.rmiss uses, built from the same celestial tangent frame (right = arc-travel
// direction, from worldPush.celestial.xyz). Averaged over frames by DLSS-RR this yields soft penumbrae that
// widen with occluder distance (contact-hardening) for free. halfAngle <= 0 鈬?exact direction (hard).
float3 sampleSquare(float3 axis, float halfAngle, inout uint s) {
    float3 right = normalize(cross(axis, float3(0.0, worldPush.celestial.yz)));
    float3 up = cross(right, axis);
    float t = tan(halfAngle);
    float u = (rndf(s) * 2.0 - 1.0) * t;
    float v = (rndf(s) * 2.0 - 1.0) * t;
    return normalize(axis + u * right + v * up);
}

// Sample a GGX visible-normal (VNDF, Heitz 2018) about geometric normal n for view ve, returning the
// sampled microfacet normal (half-vector) in world space. alpha = rough^2. Paired with the separable
// Smith term, the importance-sampling weight reduces to F * G1(NdotL) (applied by the caller).
float3 sampleGGXVNDF(float3 n, float3 ve, float rough, inout uint s) {
    float3 t = normalize(abs(n.x) > 0.9 ? float3(0.0, 1.0, 0.0) : float3(1.0, 0.0, 0.0));
    float3 b = normalize(cross(n, t));
    t = cross(b, n);
    float3 Ve = float3(dot(ve, t), dot(ve, b), dot(ve, n)); // view in tangent space (z = n)
    float a = rough * rough;
    float3 Vh = normalize(float3(a * Ve.x, a * Ve.y, Ve.z));
    float lensq = Vh.x * Vh.x + Vh.y * Vh.y;
    float3 T1 = lensq > 0.0 ? float3(-Vh.y, Vh.x, 0.0) * rsqrt(lensq) : float3(1.0, 0.0, 0.0);
    float3 T2 = cross(Vh, T1);
    float u1 = rndf(s);
    float u2 = rndf(s);
    float r = sqrt(u1);
    float phi = 6.2831853 * u2;
    float p1 = r * cos(phi);
    float p2 = r * sin(phi);
    float ss = 0.5 * (1.0 + Vh.z);
    p2 = (1.0 - ss) * sqrt(1.0 - p1 * p1) + ss * p2;
    float3 Nh = p1 * T1 + p2 * T2 + sqrt(max(0.0, 1.0 - p1 * p1 - p2 * p2)) * Vh;
    float3 Ne = normalize(float3(a * Nh.x, a * Nh.y, max(0.0, Nh.z))); // microfacet normal, tangent space
    return normalize(Ne.x * t + Ne.y * b + Ne.z * n);                 // -> world space
}

// TLAS instance-mask bits (set on the Java side, ANDed against these per-ray cull masks):
//   bit 0 (0x01) 鈥?secondary rays: shadows, GI bounces, reflections.
//   bit 1 (0x02) 鈥?the primary camera ray.
// Terrain / entities / block entities keep 0xFF (both bits). Particles use 0x02: primary-visible
// receiver billboards only. The first-person camera owner uses 0x01 (secondary only).
static const float NIGHT_VISION_AMBIENT = 0.03;
static const uint CULL_SECONDARY = 0x01u;
static const uint CULL_PRIMARY = 0x02u;
// Ordinary scene instances carry this bit; the camera owner's first-person body (mask=1) does not.
static const uint CULL_HAND_WORLD = 0x08u;
// Particles and rain (mask 0x12) seen through glass or water. They are camera-facing billboards, so a
// reflection would show them edge-on and turning with the camera: mirrors, GI and shadows skip them.
static const uint CULL_SPECULAR_PARTICLES = 0x10u;
// Optional headless First Person Model pose; its full pose remains secondary-only.
static const uint CULL_CAMERA_BODY = 0x20u;
static const uint CULL_WATER_BODY = 0x40u;
static bool throughTransmission = false; // the next ray continues straight through glass or water
static uint secondaryReceiverMask = CULL_SECONDARY;
[[vk::constant_id(0)]] const bool rc_update = false;
static bool firstPersonReceiver = false;
static const uint TERRAIN_BUCKETS = 4u;
static const uint SBT_RADIANCE = 0u;
static const uint SBT_SHADOW = TERRAIN_BUCKETS;
static const uint SBT_STRIDE_BUCKET = 1u;

RayDesc makeRay(float3 origin, float tmin, float3 dir, float tmax) {
    RayDesc r;
    r.Origin = origin;
    r.TMin = tmin;
    r.Direction = dir;
    r.TMax = tmax;
    return r;
}

// SER radiance trace: trace into a hit object, reorder threads by hit coherence, THEN invoke the
// hit/miss shader 鈥?this is where the divergent Section/Prim shading work (world.rchit/world.rahit)
// actually happens, so reordering before it is what pays for the reorder's own cost.
// Only the two trace-input words (flags, ray cone) span the reorder: traversal runs world.rahit alone,
// which never writes a radiance payload, so the payload is rebuilt on each side instead of being saved
// and restored around ReorderThread (upstream Caustica #27, ~60 fewer load/stores per radiance trace).
// Every closest-hit/miss path writes the fields its consumers read; the rest start zeroed, not stale.
Payload makeRadiancePayload(uint flags, uint rayCone) {
    Payload p = makeShadowPayload();
    p.albedo = float3(0.0, 0.0, 0.0);
    p.flags = flags;
    p.rayCone = rayCone;
    return p;
}

static bool afterDiffuse=false;
static bool preserveCharacterCutouts=false;
// The next continuation ray points into an emitter's guide cone. Cutout emitters (torches: two crossed
// full-block planes, lanterns, campfires) are mostly transparent texels: force-opaque made those planes
// a solid wall, so the flame was hidden from every direction but straight along a plane (the dark X
// under a torch). Decided by direction alone, so both proposal strategies see the same integrand.
static bool guideCutouts=false;
// True while shading the vertex the camera ray landed on (bounce 0). The held emitter may light its own
// first-person hand there, and a rain veil there belongs to the camera's own line of sight.
static bool heldSelfVertex=false;
// True while the current iteration is the camera's own straight line of sight (bounce 0, after a rain veil
// or through clear static glass). Rain is a camera-space veil: it must never shade secondary paths.
static bool primaryCamRay=true;
HitObject traceRadianceReordered(uint cullMask, float3 ro, float tmin, float3 rd, float tmax, bool guideOnly=false) {
    uint traceFlags = payload.flags;
    uint traceCone = payload.rayCone;
    Payload tracePayload = makeRadiancePayload(traceFlags, traceCone);
    HitObject hObj = HitObject::TraceRay(topLevelAS, afterDiffuse && !preserveCharacterCutouts && !guideCutouts ? RAY_FLAG_FORCE_OPAQUE : RAY_FLAG_NONE, cullMask,
            SBT_RADIANCE, SBT_STRIDE_BUCKET, 0u, makeRay(ro, tmin, rd, tmax), tracePayload);
#if !defined(CAUSTICA_DISABLE_REORDER)
    // Optional coherence hint (cacheFlags bit 2): also group by path stage (primary / indirect, specular
    // or diffuse continuation), whose raygen shading after the hit differs.
    if ((worldPush.cacheFlags & 4u) != 0u) ReorderThread(hObj, ser_hint, 2u);
    else ReorderThread(hObj);
#endif
    payload = makeRadiancePayload(traceFlags, traceCone);
    if (guideOnly && hObj.IsMiss()) payload.hitT = -1.0;
    else HitObject::Invoke(topLevelAS, hObj, payload);
    return hObj;
}

// Invoke the SAME receiver hit with a visibility-only payload: no TraceRay, no new pass,
// no extra BVH traversal, and no cross-stage payload expansion. Original ray/cone/classification
// reproduce the same height hit; only the proposed outgoing direction changes.
// x: visibility along direction; y: along direction2 (a block light picked by RIS; zero vector = none).
// Both answered by one closest-hit run, so block-light relief shadows add no shader invocation.
float2 outgoingReliefVisibility(HitObject receiver, float3 direction, uint cone, uint cameraFlag, float depth,
        float3 direction2 = float3(0.0)) {
    Payload query=(Payload)0;
    query.flags=PAYLOAD_RELIEF_QUERY | cameraFlag;
    query.normal=direction;
    query.f0=direction2;
    query.rayCone=cone;
    query.hitT=depth; // full precision displaced depth from the ordinary hit; no second smooth search
    query.albedo=float3(1.0);
    HitObject::Invoke(topLevelAS,receiver,query);
    gv_queryDepth=query.albedo.z;
    return saturate(query.albedo.xy);
}

// Vulkan requires one payload structure for every stage a trace can reach, so shadow rays carry the full
// Payload: albedo = accumulated transmittance, hitT = nearest water crossing (-1 = none). shadowVis keeps
// that result for the caustic/medium code below.
Payload makeShadowPayload() {
    Payload p;
    p.albedo = float3(1.0, 1.0, 1.0);
    p.hitT = -1.0;
    p.normal = float3(0.0, 0.0, 0.0);
    p.motionPrev = float3(0.0, 0.0, 0.0);
    p.f0 = float3(0.0, 0.0, 0.0);
    p.flags = 0u;
    p.roughMetal = 0u;
    p.emissionSss = 0u;
    p.iorTransmission = 0u;
    p.rayCone = 0u;
    p.emissiveColor = 0u;
    return p;
}

float3 visibilityMasked(float3 origin, float3 dir, float tmax,uint mask) {
    Payload shadowPayload = makeShadowPayload();
    // Shadow SBT records run any-hit only for cutout/translucent/water. Cutout alpha-tests; translucent
    // and water tint shadowVis.rgb and pass through. Solid blocks terminate traversal. There is no closest
    // or miss shader worth executing, so use a hit object only as the traversal result.
    HitObject hObj = HitObject::TraceRay(topLevelAS,
            RAY_FLAG_ACCEPT_FIRST_HIT_AND_END_SEARCH | RAY_FLAG_SKIP_CLOSEST_HIT_SHADER,
            mask, SBT_SHADOW, SBT_STRIDE_BUCKET, 0u,
            makeRay(origin, RAY_TMIN, dir, tmax), shadowPayload);
    shadowVis = float4(shadowPayload.albedo, shadowPayload.hitT);
    shadowGlassDepth = shadowPayload.motionPrev;
    shadowGlass = shadowPayload.normal;
    shadowGlassFilter = shadowPayload.f0;
#ifdef CAUSTICA_DH
    // Only far terrain absent from the exact near RT scene; no second hardware visibility query.
    if(hObj.IsMiss() && (mask==CULL_SECONDARY || mask==CULL_HAND_WORLD)) {
        float distance,alpha;float3 color;
        if(dhSecondarySurface(origin,dir,tmax,distance,color,alpha))return shadowVis.rgb*(1.0-alpha);
    }
#endif
    return hObj.IsMiss() ? shadowVis.rgb : float3(0.0, 0.0, 0.0);
}

// Connect a diffuse receiver back to the sun through a parallel dielectric.
// For a voxel a transmitted ray leaves the opposite face parallel to the
// incident ray. Each side wall with total internal reflection toggles one
// tangential sign. Tracing those inverse directions produces distinct, sometimes
// overlapping footprints, even when the viewer cannot see the glass itself.
float3 glassSunPath(float3 surface, float3 direction, float3 face, float index, float3 filter,
                    float3 sun, bool folded, float3 fallback) {
    float cosine = -dot(face,direction);
    if (cosine <= 0.035 || index <= 1.001) return fallback;
    float3 ray = refract(direction,face,1.0 / index);
    float3 origin = surface - face * GLASS_TRANSMIT_BIAS;
    float path = 0.0;
    float3 gain = glassBoundaryTransmission(filter,1.0) * (1.0-fresnelDielectric(cosine,1.0,index));
    [loop] for (int step=0; step<3; step++) {
        Payload q = makeRadiancePayload(PAYLOAD_SKIP_MOTION | PAYLOAD_GLASS_QUERY,0u);
        HitObject hit = HitObject::TraceRay(topLevelAS,RAY_FLAG_NONE,CULL_SECONDARY,
                SBT_RADIANCE,SBT_STRIDE_BUCKET,0u,makeRay(origin,0.00005,ray,6.0),q);
        if (hit.IsMiss()) return fallback;
        if ((hit.GetInstanceID() & (ENTITY_BIT|PARTICLE_BIT))!=0u) return float3(0);
        HitObject::Invoke(topLevelAS,hit,q);
        if ((q.flags & PAYLOAD_MATERIAL_MASK)!=MATERIAL_GLASS) return float3(0);
        // Missing faces at contacts and disconnected thin sheets have no
        // well-defined interior. Leave their ordinary filtered visibility intact.
        if ((q.flags & PAYLOAD_WATER_ENTERING)!=0u || q.hitT <= 0.0) return fallback;
        path += q.hitT;
        float3 point = origin + ray*q.hitT;
        float3 normal = q.f0;
        float3 outRay = refract(ray,normal,index);
        if (dot(outRay,outRay) > 0.5) {
            if (dot(outRay,sun) < 0.9997 || (folded && step==0)) return float3(0);
            float3 exitGain = glassBoundaryTransmission(q.albedo,unpackHalf2(q.iorTransmission).y);
            gain *= exitGain * (1.0-fresnelDielectric(saturate(-dot(ray,normal)),index,1.0));
            // Beer absorption for the extra distance in a column or a folded path.
            gain *= pow(max(filter, float3(.001)), min(2.0,max(0.0,path-1.0))*.70);
            float3 vis = visibilityMasked(point - normal*GLASS_TRANSMIT_BIAS,sun,10000.0,CULL_SECONDARY);
            return vis * gain;
        }
        // The unflipped solar direction cannot connect after an odd side bounce.
        // Another inverse direction below owns that part of the footprint.
        if (!folded) return float3(0.0);
        ray = reflect(ray,normal);
        origin = point + normal*GLASS_TRANSMIT_BIAS;
    }
    return float3(0);
}

// A finite area light subtends a larger solid angle through a slab. The
// tangential and sagittal derivatives of Snell's law give the two magnifications.
// Minecraft omits the back face against a solid light, and the visibility ray
// ends just shy of the sampled emitter. In either case the second interface
// is the emitter face itself. Cap this one-sided estimate at a cube diagonal.
float glassEmitterFocus(float3 dir,float distance,float3 depths,float3 face) {
    float span = depths.y - depths.x;
    if (depths.x <= 0.0 || distance < .04) return 1.0;
    float c = saturate(-dot(face,dir));
    if (c < .06) return 1.0;
    float index = max(1.0,depths.z);
    if (index <= 1.001) return 1.0;
    bool contact = span <= .003;
    if (contact) {
        span = distance-depths.x;
        if (span > 1.74 || span < .003) return 1.0;
    }
    float ct = sqrt(max(.01, 1.0 - (1.0-c*c)/(index*index)));
    float ratio = c/ct;
    float f = min(.80,span/distance);
    float area = lerp(1.0,ratio/index,f) * lerp(1.0,ratio*ratio*ratio/index,f);
    float fresnel = 1.0-fresnelDielectric(c,1.0,index);
    // The ordinary shadow already includes normal-incidence Fresnel loss.
    float f0 = (index-1.0)/(index+1.0);
    fresnel /= max(1.0-f0*f0,.01);
    return clamp((contact ? fresnel : fresnel*fresnel) / max(area,.16),.32,2.50);
}


// Inverse specular connection for block faces. A source must actually be the first
// hit along reflect(L,M), with its sun-facing side exposed to the directional light.
// Only the coarse mask is read on ordinary terrain. No stochastic axis selection.
uint opticalCell(float3 pos) {
    int3 cell = int3(floor((pos - worldPush.reflectorOrigin.xyz) * 0.25));
    if (any(cell < 0) || any(cell >= 16)) return 0u;
    uint i = uint(cell.x + 16 * cell.y + 256 * cell.z);
    return (worldPush.reflectorMask[i >> 3u] >> ((i & 7u) * 4u)) & 15u;
}

// Opaque micromaps can terminate a shadow query at a glass boundary before
// any-hit runs. Walk the finite ray in closest-hit order only when the cheap
// path failed or a hand shadow omitted the glass. Never skip solid blockers.
float3 glassLampVisibility(float3 origin, float3 dir, float distance, float3 vis, uint visibilityMask) {
    if (any(vis>0.0) && (shadowGlassDepth.x>0.0 || visibilityMask!=4u))
        return vis*glassEmitterFocus(dir,distance,shadowGlassDepth,shadowGlass);
    if ((opticalCell(origin+dir*(.5*distance))&8u)==0u) return vis;
    float start=RAY_TMIN;
    float end=distance*.999;
    float3 depths=float3(0), face=float3(0), filter=float3(1);
    bool inside=false;
    [loop] for (int step=0;step<5;++step) {
        Payload q=makeRadiancePayload(PAYLOAD_SKIP_MOTION | PAYLOAD_GLASS_QUERY,0u);
        HitObject hit=HitObject::TraceRay(topLevelAS,RAY_FLAG_NONE,visibilityMask,
                SBT_RADIANCE,SBT_STRIDE_BUCKET,0u,makeRay(origin,start,dir,end),q);
        if (hit.IsMiss()) {
            if(depths.x<=0.0 || (inside && distance-depths.y>1.74)) return vis;
            float3 result=filter*glassEmitterFocus(dir,distance,depths,face);
            // Preserve pre-existing coloured filters from non-glass shadow layers.
            return any(vis>0.0) ? result*vis : result;
        }
        if ((hit.GetInstanceID() & (ENTITY_BIT|PARTICLE_BIT))!=0u) return vis;
        HitObject::Invoke(topLevelAS,hit,q);
        if ((q.flags&PAYLOAD_MATERIAL_MASK)!=MATERIAL_GLASS || q.hitT<start) return vis;
        bool front=(q.flags&PAYLOAD_WATER_ENTERING)!=0u;
        float2 optics=unpackHalf2(q.iorTransmission);
        if (step==0) {
            if (!front) return vis;
            depths.x=q.hitT;
            depths.z=optics.x;
            face=q.f0;
        }
        inside=front;
        depths.y=q.hitT;
        filter*=glassShadowBoundary(q.albedo,optics.x,optics.y);
        start=q.hitT+.0001;
        if(start>=end) return vis;
    }
    return vis;
}

// Static, very shallow rolled relief in the tangent plane of the reflector.
// Model h as a sum of waves. Each term contributes k*k^T*cos(k.u) to
// the slope derivative. A parallel incident bundle maps to the receiver as
// J = I + 2*t*(c*I + l*l^T/c)*H. A small determinant concentrates a band
// of light. Regularize the folds to represent a finite sun and surface finish.
float conductorFocus(float2 uv, float2 l, float c, float t, float rough) {
    // Integral harmonics give a continuous 16-block sheet, including negative
    // coordinates and the wrapped terrain origin. A slow bend breaks up long arcs.
    float2 q = frac(uv / 16.0) * (2.0 * PI);
    q += .019 * sin(float2(dot(q,float2(8,11)),dot(q,float2(-13,6))) + float2(1.7,0.3));
    float a = sin(dot(q, float2(16,31)) + 0.9);
    float b = sin(dot(q, float2(-36,14)) + 2.7);
    float d = sin(dot(q, float2(45,35)) + 0.4);
    float e = sin(dot(q, float2(-23,63)) + 1.8);
    float f = sin(dot(q, float2(72,-23)) + 3.1);
    float3 h = float3(.2704,.5356,1.0609)*a + float3(1.3689,-.5382,.2116)*b*.75
             + float3(2.1904,1.7168,1.3456)*d*.25 + float3(.5476,-1.5318,4.2849)*e*.12
             + float3(5.5696,-1.77,.5625)*f*.08;
    h *= 0.275;
    float3 m = float3(c,0,c) + float3(l.x*l.x,l.x*l.y,l.y*l.y) / c;
    float s = 2.0 * t;
    float trace = m.x*h.x + 2.0*m.y*h.y + m.z*h.z;
    float det = 1.0 + s*trace + s*s*(h.x*h.z - h.y*h.y);
    float blur = 0.14 + 0.23*rough + t*(0.012 + worldPush.lightDir.w);
    float focus = rsqrt(det*det + blur*blur);
    return 0.20 + 0.83 * min(5.0, max(0.0, focus - 0.62));
}

// One bit per block directly after WorldPush. The fixed prefix is shared by
// previously compiled stages. Use the same cell/voxel order as the mesher.
bool opticalVoxel(float3 inside) {
    int3 b=int3(floor(inside-worldPush.reflectorOrigin.xyz));
    if (any(b<0) || any(b>=64)) return false;
    uint cell=uint((b.x>>2)+((b.y>>2)<<4)+((b.z>>2)<<8));
    uint bit=uint((b.x&3)+((b.y&3)<<2)+((b.z&3)<<4));
    uint word=ConstPtr<uint>(pc.worldPushAddr+3424uL)[cell*2u+(bit>>5u)];
    return (word & (1u<<(bit&31u)))!=0u;
}

bool nearOptics(float3 p) {
    if (worldPush.reflectorOrigin.w<.5 || rc_update || firstPersonReceiver) return false;
    float3 delta=p-worldPush.camOffset;
    return dot(delta,delta)<24.0*24.0;
}

// A point on a luminaire and a receiver have a virtual straight connection
// when one endpoint is reflected across a block face. Test only planes on
// the same side of both points. For a path <=8 there are at most four planes
// per side. The nearest eligible footprint wins one two-segment visibility test.
float3 mirrorConnection(float3 p, float3 n, float3 light, float3 emitterNormal,
                        bool hand, float radius) {
    float3 delta=light-p;
    float d2=dot(delta,delta);
    if (d2>=64.0 || d2<.0004 || (opticalCell((p+light)*.5)&8u)==0u) return float3(0);
    float best=0.0, receiverT=0.0, path=0.0;
    float3 N=float3(0), wi=float3(0);
    uint faceAxis=0u;
    [loop] for (uint side=0u;side<6u;++side) {
        uint axis=side>>1u;
        float3 M=axis==0u?float3(1,0,0):(axis==1u?float3(0,1,0):float3(0,0,1));
        if ((side&1u)!=0u) M=-M;
        float a=dot(p,M), b=dot(light,M);
        float first=floor(min(a,b)-.008);
        float3 tangent=delta-M*(b-a);
        float tangential2=dot(tangent,tangent);
        float feasible=sqrt(max(0.0,64.0-tangential2));
        if (dot(n,M) >= .999) continue;
        [loop] for(int j=0;j<4;++j) {
            float plane=first-float(j);
            float normalTravel=(a-plane)+(b-plane);
            if(normalTravel>=feasible) break;
            float3 v=tangent-normalTravel*M;
            float receive=dot(n,v);
            if(receive<=.005) continue;
            float emit=hand?1.0:dot(emitterNormal,-reflect(v,M));
            if(emit<=0.0) continue;
            float fraction=(a-plane)/normalTravel;
            float3 foot=p+fraction*v;
            if(!opticalVoxel(foot-.015*M)) continue;
            float len=sqrt(normalTravel*normalTravel+tangential2);
            float G=(receive/len)*(hand?heldFalloff(len,radius):emit/(len*len*len));
            G*=smoothstep(.055,.20,normalTravel/len)*(1.0-smoothstep(5.5,8.0,len));
            if(G<=best || fraction*len<.017) continue;
            best=G;
            receiverT=fraction*len;
            path=len;
            wi=v/len;
            N=M;
            faceAxis=axis;
        }
    }
    if(best<=0.0) return float3(0);
    Payload q=makeRadiancePayload(PAYLOAD_SKIP_MOTION,0u);
    HitObject h=HitObject::TraceRay(topLevelAS,RAY_FLAG_NONE,secondaryReceiverMask,
            SBT_RADIANCE,SBT_STRIDE_BUCKET,0u,makeRay(p,RAY_TMIN,wi,receiverT+.032),q);
    if(h.IsMiss() || (h.GetInstanceID() & (ENTITY_BIT|PARTICLE_BIT))!=0u) return float3(0);
    HitObject::Invoke(topLevelAS,h,q);
    if(q.hitT<=.01 || abs(q.hitT-receiverT)>.03) return float3(0);
    float3 foot=p+q.hitT*wi;
    float3 dir=reflect(wi,N);
    float c=dot(dir,N);
    uint modes=uint(worldPush.reflectorOrigin.w);
    uint mat=q.flags & PAYLOAD_MATERIAL_MASK;
    float3 filter=float3(0);
    if(mat==MATERIAL_GLASS && (modes&2u)!=0u && dot(q.f0,N)>.995
          && (q.flags&PAYLOAD_WATER_ENTERING)!=0u && ((worldPush.flags>>FRAME_GLASS_REFLECTION_SHIFT)&3u)!=0u) {
        filter=float3(fresnelDielectric(c,1.0,max(1.0,unpackHalf2(q.iorTransmission).x)));
    } else if(mat==MATERIAL_OPAQUE && (modes&1u)!=0u && dot(q.normal,N)>.9) {
        float2 rm=saturate(unpackHalf2(q.roughMetal));
        float3 tint=saturate(q.f0);
        float spec=saturate(worldPush.surfaceControl.x);
        float peak=max(tint.x,max(tint.y,tint.z));
        float gloss=max(smoothstep(.12,.85,rm.y)*(1.0-smoothstep(.31,.61,rm.x)),
                        smoothstep(.055,.20,peak)*(1.0-smoothstep(.12,.32,rm.x)));
        if(gloss<.01 || peak<.008) return float3(0);
        if(rm.y>.99 && abs(rm.x-.30)<.001 && spec>.001 && all(abs(tint-q.albedo*spec)<.001)) {
            float3 base=tint/peak;
            tint=lerp(float3(1),base,smoothstep(.12,.52,1.0-min(base.r,min(base.g,base.b))))
                    *(.32+.68*saturate(peak/spec))*spec;
        }
        float3 world=foot+float3(worldPush.waterAnchor.x,
                round(worldPush.cloudWorld.y-worldPush.camOffset.y),worldPush.waterAnchor.y);
        float2 uv=faceAxis==0u?world.yz:(faceAxis==1u?world.zx:world.xy);
        float2 slope=faceAxis==0u?dir.yz:(faceAxis==1u?dir.zx:dir.xy);
        // Diverging wavefronts reduce the effective distance to the harmonic
        // combination of the two segments, approaching q.hitT for a remote light.
        float lever=receiverT*(path-receiverT)/path;
        filter=tint*gloss*conductorFocus(uv,slope,c,lever,rm.x);
    } else return float3(0);
    float3 start=foot+N*SURF_BIAS;
    float3 toLight=light-start;
    float len=length(toLight);
    if(len<.012) return float3(0);
    Payload shadow=makeShadowPayload();
    HitObject block=HitObject::TraceRay(topLevelAS,
        RAY_FLAG_ACCEPT_FIRST_HIT_AND_END_SEARCH | RAY_FLAG_SKIP_CLOSEST_HIT_SHADER,
        hand?4u:secondaryReceiverMask,SBT_SHADOW,SBT_STRIDE_BUCKET,0u,
        makeRay(start,RAY_TMIN,toLight/len,len*.999),shadow);
    if(!block.IsMiss()) return float3(0);
    float3 fromCamera=p-worldPush.camOffset;
    return filter*shadow.albedo*(best*(1.0-smoothstep(256.0,576.0,dot(fromCamera,fromCamera))));
}

float3 reflectedSun(float3 pos, float3 n, float3 sunSample, uint axes) {
    float3 L = worldPush.lightDir.xyz;
    float3 result = float3(0);
    // Keep a single traversal site in the compiled raygen shader.
    [loop] for (uint axis = 0u; axis < 3u; ++axis) {
        if ((axes & (1u << axis)) == 0u) continue;
        float3 M = axis == 0u ? float3(1,0,0) : (axis == 1u ? float3(0,1,0) : float3(0,0,1));
        float cosine = dot(M,L);
        M *= sign(cosine);
        float c = abs(cosine);
        if (c < 0.075) continue;
        // Jitter just the footprint of the finite solar disc. The relief itself
        // is fixed to the block, independent of the camera and the water clock.
        float3 toMirror = reflect(normalize(lerp(L,sunSample,0.72)),M);
        float receive = dot(n,toMirror);
        if (receive < 0.025) continue;
        Payload source = makeRadiancePayload(PAYLOAD_SKIP_MOTION, 0u);
        HitObject h = HitObject::TraceRay(topLevelAS, RAY_FLAG_NONE, CULL_SECONDARY,
                SBT_RADIANCE, SBT_STRIDE_BUCKET, 0u, makeRay(pos, RAY_TMIN, toMirror, 8.0), source);
        if (h.IsMiss()) continue;
        if ((h.GetInstanceID() & (ENTITY_BIT | PARTICLE_BIT)) != 0u) continue;
        HitObject::Invoke(topLevelAS, h, source);
        uint modes = uint(worldPush.reflectorOrigin.w);
        if ((source.flags & PAYLOAD_MATERIAL_MASK)==MATERIAL_GLASS && (modes & 2u)!=0u
                && (source.flags & PAYLOAD_WATER_ENTERING)!=0u && source.hitT > .01) {
            float3 point = pos + toMirror*source.hitT;
            float2 optics = unpackHalf2(source.iorTransmission);
            float3 light = float3(0);
            if (dot(source.f0,M) > .995) {
                // Reflection from the front interface is untinted. Inside paths
                // can flip a tangent component only, never the entry axis.
                if (((worldPush.flags >> FRAME_GLASS_REFLECTION_SHIFT)&3u)!=0u)
                    light = fresnelDielectric(c,1.0,optics.x) *
                            visibilityMasked(point + M*SURF_BIAS,sunSample,10000.0,CULL_SECONDARY);
            } else {
                light = glassSunPath(point,toMirror,source.f0,optics.x,source.albedo*optics.y,
                                     sunSample,true,float3(0));
            }
            result += light * receive * (1.0-smoothstep(5.5,8.0,source.hitT));
            continue;
        }
        if ((modes & 1u)==0u) continue;
        if ((source.flags & PAYLOAD_MATERIAL_MASK) != MATERIAL_OPAQUE || source.hitT <= 0.015
                || dot(source.normal,M) < 0.90) continue;
        float2 rm = saturate(unpackHalf2(source.roughMetal));
        float3 tint = saturate(source.f0);
        float reflectance = max(tint.x,max(tint.y,tint.z));
        float smoothMetal = smoothstep(0.12,0.85,rm.y) * (1.0 - smoothstep(0.31,0.61,rm.x));
        float polish = smoothstep(0.055,0.20,reflectance) * (1.0 - smoothstep(0.12,0.32,rm.x));
        float gloss = max(smoothMetal,polish);
        if (gloss < 0.01 || reflectance < 0.008) continue;
        // Unmapped conductor textures double as the F0 fallback. Preserve their
        // hue, but compensate for baked shadows on dark, engraved metal packs.
        // Leave authored reflectance and the global specular control untouched.
        float spec = saturate(worldPush.surfaceControl.x);
        if (rm.y > 0.99 && abs(rm.x - 0.30) < 0.001 && spec > 0.001
                && all(abs(tint - source.albedo * spec) < 0.001)) {
            float peak = reflectance / spec;
            float3 base = tint / reflectance;
            float3 chroma = lerp(float3(1), base, smoothstep(0.12,0.52,1.0-min(base.r,min(base.g,base.b))));
            tint = chroma * (0.32 + 0.68*saturate(peak)) * spec;
        }
        float t = source.hitT;
        float3 foot = pos + toMirror*t;
        float3 lit = visibilityMasked(foot + M*SURF_BIAS, sunSample, 10000.0, CULL_SECONDARY);
        if (!any(lit > 0.0)) continue;
        float3 local = foot + float3(worldPush.waterAnchor.x,
                round(worldPush.cloudWorld.y - worldPush.camOffset.y),worldPush.waterAnchor.y);
        float2 uv = axis == 0u ? local.yz : (axis == 1u ? local.zx : local.xy);
        float2 l = axis == 0u ? L.yz : (axis == 1u ? L.zx : L.xy);
        float gain = conductorFocus(uv,l,c,t,rm.x);
        float falloff = smoothstep(0.015,0.16,t) * (1.0-smoothstep(4.0,8.0,t));
        float edge = smoothstep(0.075,0.22,c) * smoothstep(0.90,0.99,dot(source.normal,M));
        result += lit * tint * (gain * receive * gloss * falloff * edge);
    }
    return result;
}


static const float NO_CAUSTIC_WATER = -1.0e20;
static const float REFLECT_CAUSTIC_HEIGHT = 5.0;
static const float REFLECT_CAUSTIC_RANGE = 18.0;

float probeWaterSurface(float3 origin, float3 dir, float limit) {
    Payload q = makeShadowPayload();
    q.flags = SHADOW_WATER_SURFACE_QUERY;
    HitObject::TraceRay(topLevelAS, RAY_FLAG_CULL_OPAQUE | RAY_FLAG_SKIP_CLOSEST_HIT_SHADER,
            CULL_SECONDARY, SBT_SHADOW, SBT_STRIDE_BUCKET, 0u, makeRay(origin, RAY_TMIN, dir, limit), q);
    return q.hitT;
}

float causticWaterPlane(float3 p, float3 n) {
    // Sample just inside the shoreline so a wall's receiver can see the pool at its foot.
    float3 dir = normalize(float3(n.x * 0.45, -1.0, n.z * 0.45));
    float t = probeWaterSurface(p + n * SURF_BIAS, dir, REFLECT_CAUSTIC_HEIGHT);
    return t > 0.0 ? p.y + n.y * SURF_BIAS + dir.y * t : NO_CAUSTIC_WATER;
}

float3 waterMirrorPoint(float3 p, float plane) {
    return float3(p.x, 2.0 * plane - p.y, p.z);
}

float2 reflectedLandingOffset(float2 p, float2 slope, float3 light, float height, float surface) {
    float3 incoming = float3(p.x - light.x, surface - light.y, p.y - light.z);
    float3 reflected = reflect(incoming, normalize(float3(-slope.x * 1.65, 1.0, -slope.y * 1.65)));
    return height * (reflected.xz / max(reflected.y, 0.07) - incoming.xz / -incoming.y);
}

float3 reflectedWaterCaustic(float3 p, float3 n, float3 light, float plane, uint mask) {
    float height = p.y - plane;
    float lightHeight = light.y - plane;
    float3 mirror = waterMirrorPoint(light, plane) - p;
    float pathLength = length(mirror);
    if (height <= 0.04 || lightHeight <= 0.12 || pathLength > REFLECT_CAUSTIC_RANGE
            || dot(n, mirror) <= 0.0) return float3(0.0);
    float scale = 1.0 + height / lightHeight;
    float2 foot = p.xz + mirror.xz * (height / (height + lightHeight));
    float2 anchor = worldPush.waterAnchor.xy;
    float time = worldPush.waterParams.w;
    float2 s0 = waterWaveGrad(foot + anchor, time, worldPush.mediumParams.y);
    // One bounded inverse step keeps the focused sheet near its geometric receiving point.
    foot -= clamp(reflectedLandingOffset(foot, s0, light, height, plane) / scale, -0.5, 0.5) * 0.6;
    float baseDepth = probeWaterSurface(float3(foot.x, plane + 0.20, foot.y), float3(0,-1,0), 0.36);
    if (baseDepth <= 0.0) return float3(0.0);
    float3 water = float3(foot.x, plane + 0.20 - baseDepth + 0.018, foot.y);
    float3 origin = p + n * SURF_BIAS;
    float3 outLeg = water - origin;
    float outLength = length(outLeg);
    float3 inLeg = light - water;
    float inLength = length(inLeg);
    if (min(outLength, inLength) <= 0.03 || dot(n, outLeg) <= 0.0) return float3(0.0);
    float3 visible = visibilityMasked(origin, outLeg / outLength, outLength - 0.006, mask);
    if (!any(visible > 0.0)) return float3(0.0);
    visible *= visibilityMasked(water, inLeg / inLength, inLength - 0.006, mask);
    if (!any(visible > 0.0)) return float3(0.0);

    float step = 0.095;
    s0 = waterWaveGrad(foot + anchor, time, worldPush.mediumParams.y);
    float2 sx = waterWaveGrad(foot + anchor + float2(step,0), time, worldPush.mediumParams.y);
    float2 sz = waterWaveGrad(foot + anchor + float2(0,step), time, worldPush.mediumParams.y);
    float2 d0 = reflectedLandingOffset(foot,s0,light,height,plane);
    float2 jx = float2(1,0) + (reflectedLandingOffset(foot + float2(step,0),sx,light,height,plane) - d0) / (step * scale);
    float2 jz = float2(0,1) + (reflectedLandingOffset(foot + float2(0,step),sz,light,height,plane) - d0) / (step * scale);
    float det = jx.x * jz.y - jx.y * jz.x;
    float focus = rsqrt(det * det + 0.0225);
    // Keep unfocused reflections subdued and lift the narrow folds, with a finite peak for RR.
    float ridge = min(7.5, 2.8 * pow(max(focus - 0.82, 0.0), 1.35));
    float cosine = saturate(dot(inLeg / inLength, normalize(float3(-s0.x,1,-s0.y))));
    float fresnel = 0.0204 + 0.9796 * pow(1.0 - cosine, 5.0);
    float fade = (1.0 - smoothstep(2.5, REFLECT_CAUSTIC_HEIGHT, height))
        * (1.0 - smoothstep(12.0, REFLECT_CAUSTIC_RANGE, pathLength));

    // Broaden the brightest wave bands at the shore so temporal denoising retains their motion.
    float2 phasePoint = foot + anchor;
    float bend = sin(dot(phasePoint,float2(-1.9,3.8)) + time * 0.95);
    float phase = dot(phasePoint,float2(3.9,2.1)) + height * 7.0 - time * 2.25 + 0.9 * bend;
    float crossPhase = dot(phasePoint,float2(-2.7,4.2)) + height * 5.5 + time * 1.4;
    float crests = pow(saturate(0.5 + 0.5 * cos(phase)), 7.0);
    crests += 0.55 * pow(saturate(0.5 + 0.5 * cos(crossPhase + 0.5 * sin(phase))), 8.0);
    float shore = 1.0 - smoothstep(1.4, 3.2, height);
    float sharp = min(1.0, fresnel * 3.2) * (0.22 + ridge);
    float resolved = min(1.0, 0.22 + fresnel * 4.5) * (8.0 * shore * crests);
    return visible * (fade * (sharp + resolved));
}

static const uint RAIN_VEIL_FLAG = 1u << 20;
static const uint CULL_RAIN_VEIL = 0x80u;
// Rain columns stand within the weather radius around the camera (at most 10 blocks out and up); this
// bound keeps the query short for sky and distant hits.
static const float RAIN_VEIL_MAX_DISTANCE = 48.0;
float rainVeilTransmittance(float3 origin, float tmin, float3 dir, float tmax, uint cone, float opacityScale) {
    if (tmax <= tmin) return 1.0;
    Payload q = makeShadowPayload();
    q.hitT = RAIN_VEIL_QUERY;
    q.rayCone = cone;
    q.albedo = float3(1.0, opacityScale, 0.0);
    // Traversal only: any-hit accumulates and ignores every streak; the hit object is never invoked.
    HitObject::TraceRay(topLevelAS, RAY_FLAG_SKIP_CLOSEST_HIT_SHADER, CULL_RAIN_VEIL, SBT_RADIANCE, SBT_STRIDE_BUCKET, 0u,
            makeRay(origin, tmin, dir, tmax), q);
    return saturate(q.albedo.x);
}

// Short silhouette probe for sunlight rims. Respect cutout alpha, like the lit surface itself.
bool probeHit(float3 origin, float3 dir, float tmax) {
    Payload shadowPayload = makeShadowPayload();
    HitObject hObj = HitObject::TraceRay(topLevelAS,
            RAY_FLAG_ACCEPT_FIRST_HIT_AND_END_SEARCH | RAY_FLAG_SKIP_CLOSEST_HIT_SHADER,
            secondaryReceiverMask, SBT_SHADOW, SBT_STRIDE_BUCKET, 0u, makeRay(origin, RAY_TMIN, dir, tmax), shadowPayload);
    return !hObj.IsMiss();
}

static float pathCloudShadow=-1.0;
// Back-light transmission visibility. Tagged foliage attenuates the ray (world.rahit) rather than ending it:
// packs that paint leaves fully opaque have no holes, so every neighbouring leaf block blocked the light and
// the canopy read as dark solid cubes. FORCE_NON_OPAQUE keeps opaque leaf geometry / OMM states visible to
// the any-hit stage. Ordinary sun shadows are unchanged.
float3 visibilitySss(float3 origin, float3 dir, float tmax) {
    Payload q = makeShadowPayload();
    q.roughMetal = SSS_QUERY_MARK;
    HitObject hObj = HitObject::TraceRay(topLevelAS,
            RAY_FLAG_ACCEPT_FIRST_HIT_AND_END_SEARCH | RAY_FLAG_SKIP_CLOSEST_HIT_SHADER | RAY_FLAG_FORCE_NON_OPAQUE,
            secondaryReceiverMask, SBT_SHADOW, SBT_STRIDE_BUCKET, 0u,
            makeRay(origin, RAY_TMIN, dir, tmax), q);
    shadowVis = float4(q.albedo, q.hitT);
    if (!hObj.IsMiss()) return float3(0.0, 0.0, 0.0);
    float3 vis = q.albedo;
    if (!any(vis > 0.0)) return vis;
    if ((lookSwitches(worldPush.torchControl.w) & LOOK_SWITCH_NO_CLOUD_SHADOW) != 0u) return vis;
    if (pathCloudShadow < 0.0) pathCloudShadow = itrpCloudShadow(worldPush, origin, dir);
    return vis * pathCloudShadow;
}

float3 visibility(float3 origin,float3 dir,float tmax) {
    float3 vis=visibilityMasked(origin,dir,tmax,secondaryReceiverMask);
    // An occluded sample stays 0 whatever the clouds do: skip the cloud-deck noise lookups for it.
    if(!any(vis>0.0))return vis;
    // The cloud deck is far above and soft, so the path's first lookup also stands for its later vertices.
    if((lookSwitches(worldPush.torchControl.w)&LOOK_SWITCH_NO_CLOUD_SHADOW)!=0u)return vis;
    if(pathCloudShadow<0.0)pathCloudShadow=itrpCloudShadow(worldPush,origin,dir);
    return vis*pathCloudShadow;
}

// What a dielectric surface reflects along dir, split so nothing is estimated: a ray that escapes returns the sky
// exactly and without noise (true). A ray that hits something returns false, and the caller follows that surface as an
// ordinary path with some probability, so its shadows and indirect light are path traced like everything else.
// Traversal only, no hit shading; the path payload is preserved.
bool reflectedSky(float3 origin, float3 dir, uint reflectionMask, float tmin, out float3 sky, bool recordMotion = false) {
    sky = float3(0.0, 0.0, 0.0);
    Payload saved = payload;
    payload.hitT = -1.0;
    payloadSetTraceState(!afterDiffuse, RAY_CONE_MIN_WIDTH, RAY_CONE_MIN_SPREAD);
    uint flags = recordMotion ? RAY_FLAG_NONE
            : (RAY_FLAG_ACCEPT_FIRST_HIT_AND_END_SEARCH | RAY_FLAG_SKIP_CLOSEST_HIT_SHADER);
    HitObject hObj = HitObject::TraceRay(topLevelAS, flags,
            reflectionMask, SBT_RADIANCE, SBT_STRIDE_BUCKET, 0u,
            makeRay(origin, tmin, dir, 10000.0), payload);
    bool miss = hObj.IsMiss();
    if (miss) {
        HitObject::Invoke(topLevelAS, hObj, payload);
        sky = max(payload.albedo, float3(0.0, 0.0, 0.0));
        if (recordMotion) gv_waterReflection = -1.0;
    } else if (recordMotion) {
        payload = makeRadiancePayload(PAYLOAD_REFLECTION_GUIDE, 0u);
        HitObject::Invoke(topLevelAS, hObj, payload);
        gv_waterReflection = payloadMaterial()==MATERIAL_OPAQUE && any(payload.motionPrev!=0.0) ? 0.0 : payload.hitT;
    }
    payload = saved;
    return miss;
}

// As reflectedSky where it escapes, and otherwise the sun on the reflected surface, so the part of a reflection that holds
// most of its energy needs no random choice. shaded: that surface is diffuse enough for this to replace its own sun sample.
bool reflectedDirect(float3 origin, float3 dir, inout uint seed, out float3 radiance, out bool shaded) {
    radiance = float3(0.0, 0.0, 0.0);
    shaded = false;
    Payload saved = payload;
    payload.hitT = -1.0;
    payloadSetTraceState(!afterDiffuse, RAY_CONE_MIN_WIDTH, RAY_CONE_MIN_SPREAD);
    HitObject hObj = HitObject::TraceRay(topLevelAS, RAY_FLAG_NONE, secondaryReceiverMask, SBT_RADIANCE, SBT_STRIDE_BUCKET, 0u,
            makeRay(origin, RAY_TMIN, dir, 10000.0), payload);
    HitObject::Invoke(topLevelAS, hObj, payload);
    bool miss = payload.hitT < 0.0;
    if (miss) {
        radiance = max(payload.albedo, float3(0.0, 0.0, 0.0));
    } else if (payloadMaterial() == MATERIAL_OPAQUE && payloadMetalness() < 0.5) {
        shaded = true;
        float3 albedo = max(payload.albedo, float3(0.0, 0.0, 0.0)) * (1.0 - payloadMetalness());
        float3 hitNormal = payload.normal;
        float3 hitPos = origin + dir * payload.hitT + hitNormal * SURF_BIAS;
        float3 lightDir = worldPush.lightDir.xyz;
        if (worldPush.lightDir.w > 0.0) lightDir = sampleSquare(lightDir, worldPush.lightDir.w, seed);
        float ndl = dot(hitNormal, lightDir);
        if (ndl > 0.0) radiance = albedo * INV_PI * activeLightRadiance * ndl * visibility(hitPos, lightDir, 10000.0);
        // A lamp seen in a pane is the reflection people notice most; its own glow costs no extra ray.
        float emission = payloadEmission();
        if (emission > 0.0 && payloadEmissionSource() != EMISSION_SOURCE_PORTAL) {
            float3 emitterColor = max(payload.albedo, float3(0.0, 0.0, 0.0));
            if ((worldPush.flags & 1024u) != 0u) {
                uint source = payloadEmissionSource();
                if (source == 6u) emitterColor = luminance(emitterColor) * worldPush.warmLightTint.rgb * 1.52;
                else if (source == 7u) emitterColor = luminance(emitterColor) * pow(float3(1, .2, .17), float3(2.2)) * 4.0;
            }
            radiance += emitterColor * emission * EMISSIVE_STRENGTH * worldPush.visualLight.x;
        }
    }
    payload = saved;
    return miss;
}

float3 heldLighting(float3 hitPos,float3 n,float3 v,float3 diffAlb,float3 F0,float rough,
        bool pbr,float2 localVisibility,bool inWater,float3 extinction,float waterPlane,inout uint seed,bool isotropic=false) {
    // The hand/first-person item owns the held emitters, so shading it with them used to be skipped
    // outright to avoid the torch blowing out the pixels two centimetres from it. That also left the hand
    // and the held block unlit, which is the reported bug. Open it only for the camera ray's own hand
    // (first person, bounce 0): the third-person body, reflections and shadows keep the exemption.
    if(pc.debugView==19u)return float3(0,0,0); // A/B: no analytic held light at all
    if((payload.flags & PAYLOAD_HELD_OWNER)!=0u && !(heldSelfVertex && firstPersonReceiver))return float3(0,0,0);
    float weight0=luminance(worldPush.mainLightColor.xyz)*heldFalloff(length(worldPush.mainLightPosition.xyz-hitPos),worldPush.mainLightPosition.w);
    float weight1=luminance(worldPush.offLightColor.xyz)*heldFalloff(length(worldPush.offLightPosition.xyz-hitPos),worldPush.offLightPosition.w);
    float total=weight0+weight1;
    if(total<=0)return float3(0,0,0);
    bool main=rndf(seed)*total<weight0;
    float probability=(main?weight0:weight1)/total;
    float4 lp=main?worldPush.mainLightPosition:worldPush.offLightPosition;
    // Shared radius in main.w, ITRP shadow floor in off.w; no push-layout expansion.
    float sourceRadius=worldPush.mainLightColor.w;
    if(sourceRadius>0) {
        float z=rndf(seed)*2-1,angle=rndf(seed)*6.28318530718;
        float radial=sqrt(max(1-z*z,0.0)),radius=sourceRadius*pow(rndf(seed),1.0/3.0);
        lp.xyz+=radius*float3(radial*cos(angle),z,radial*sin(angle));
    }
    float3 intensity=main?worldPush.mainLightColor.xyz:worldPush.offLightColor.xyz;
    float3 caustic = float3(0.0);
    if (waterPlane != NO_CAUSTIC_WATER) {
        float3 mirror = waterMirrorPoint(lp.xyz, waterPlane) - hitPos;
        float len = length(mirror);
        float gain = heldFalloff(len, lp.w) * max(dot(n, mirror) / max(len, 0.01), 0.0);
        if (gain > 0.0) caustic = diffAlb * INV_PI * intensity * (gain / max(probability,1e-20))
            * reflectedWaterCaustic(hitPos, n, lp.xyz, waterPlane, 4u);
    }
    bool localPath=!isotropic && !afterDiffuse && !inWater && nearOptics(hitPos);
    if(localPath && any(diffAlb>0.0)) {
        float3 bounce=mirrorConnection(hitPos+n*SURF_BIAS,n,lp.xyz,float3(0),true,lp.w);
        caustic+=diffAlb*INV_PI*intensity*bounce/max(probability,1e-20);
    }
    float3 delta=lp.xyz-hitPos;float distance=length(delta);
    float attenuation=heldFalloff(distance,lp.w);
    if(attenuation<=0 || distance<=0.01)return caustic;
    float3 ld=delta/distance;float cosine=isotropic?0.25:max(dot(n,ld),0.0);
    if(cosine<=0)return caustic;
    float3 shadowOrigin=isotropic?hitPos:(hitPos+n*SURF_BIAS);
    float3 vis=visibilityMasked(shadowOrigin,normalize(lp.xyz-shadowOrigin),max(length(lp.xyz-shadowOrigin)-.002,RAY_TMIN),4u);
    if(localPath && (uint(worldPush.reflectorOrigin.w)&2u)!=0u) {
        float3 segment=lp.xyz-shadowOrigin;
        float len=length(segment);
        if(len>.04 && len<8.0 && (shadowGlassDepth.x>0.0 || (opticalCell(shadowOrigin+segment*.5)&8u)!=0u)) {
            float3 focused=glassLampVisibility(shadowOrigin,segment/len,len,vis,4u);
            vis=lerp(focused,vis,smoothstep(5.5,8.0,len));
        }
    }
    // ITRP HeldLight.glsl: shadow * 0.85 + 0.15. Zero restores full physical occlusion.
    vis=lerp(float3(worldPush.offLightColor.w),float3(1.0),vis*(main?localVisibility.x:localVisibility.y));
    if(inWater)vis*=exp(-extinction*min(distance,shadowVis.a>0?shadowVis.a:distance));
    float3 brdf=diffAlb*INV_PI;
    if(pbr) {
        float3 sum=ld+v;float3 halfDir=sum/max(length(sum),1e-6);float nv=max(dot(n,v),1e-4);
        float D=ggxD(max(dot(n,halfDir),0.0),rough);
        float G=ggxG1(nv,rough)*ggxG1(cosine,rough);
        brdf+=D*G*fresnelSchlick(max(dot(v,halfDir),0.0),F0)/(4*nv*cosine);
    }
    return caustic + brdf*intensity*(attenuation*cosine/max(probability,1e-20))*vis;
}

// One point-light/celestial sample of single scattering, with categorical PDF compensation.
// This is a bounded visual approximation, not the reference's multiple-scattering volume integrator.
float3 volumeLighting(float3 position,float3 viewRay,float g,float3 extinction,bool water,inout uint seed) {
    float a=luminance(activeLightRadiance)*hgPhase(dot(viewRay,worldPush.lightDir.xyz),g);
    float3 toMain=worldPush.mainLightPosition.xyz-position,toOff=worldPush.offLightPosition.xyz-position;
    float b=luminance(worldPush.mainLightColor.xyz)*heldFalloff(length(toMain),worldPush.mainLightPosition.w)
            *hgPhase(dot(viewRay,toMain/max(length(toMain),1e-5)),g);
    float c=luminance(worldPush.offLightColor.xyz)*heldFalloff(length(toOff),worldPush.offLightPosition.w)
            *hgPhase(dot(viewRay,toOff/max(length(toOff),1e-5)),g);
    float total=a+b+c;if(total<=0)return float3(0,0,0);
    float choose=rndf(seed)*total;
    float3 ld=worldPush.lightDir.xyz,intensity=activeLightRadiance;
    float probability=a/total,distance=10000.0,attenuation=1.0;
    if(choose>=a) {
        bool main=choose<a+b;
        float4 lp=main?worldPush.mainLightPosition:worldPush.offLightPosition;
        float3 delta=lp.xyz-position;distance=length(delta);
        attenuation=heldFalloff(distance,lp.w);
        if(distance<0.01 || attenuation<=0)return float3(0,0,0);
        ld=delta/distance;intensity=main?worldPush.mainLightColor.xyz:worldPush.offLightColor.xyz;
        probability=(main?b:c)/total;
    }
    float3 vis=visibilityMasked(position,ld,max(distance-.002,RAY_TMIN),choose>=a?4u:secondaryReceiverMask);
    if(choose<a && any(vis>0.0) && (lookSwitches(worldPush.torchControl.w)&LOOK_SWITCH_NO_CLOUD_SHADOW)==0u)vis*=itrpCloudShadow(worldPush,position,ld);
    // Underwater shafts: the sun reaching a point in the water was focused by the waves above it. Applying the
    // same refraction caustic the floor gets turns the in-scatter into light shafts along the sun direction.
    if(water && choose<a && shadowVis.a>0.0 && (worldPush.flags & FRAME_FLAG_WATER_CAUSTICS)!=0u && (worldPush.flags & FRAME_FLAG_NO_REFRACTION)==0u && any(vis>0.0))
        vis*=waterCaustic(position+ld*shadowVis.a,ld,shadowVis.a);
    float mediumDistance=water?min(distance,shadowVis.a>0?shadowVis.a:32.0):min(distance,128.0);
    return intensity*(attenuation*hgPhase(dot(viewRay,ld),g)/max(probability,1e-20))
            *exp(-extinction*mediumDistance)*vis;
}

// Overworld air: what the fog takes away from a far surface comes back as the horizon sky in that direction
// (aerial perspective), so distant terrain fades toward the sky instead of turning dark grey. The sun's own
// in-scatter stays in volumeLighting. Gated by the camera's sky access like water, so caves get no sky haze.
float3 overworldHaze(float3 rd) {
    if(worldPush.skyLutAddr==0uL)return float3(0,0,0);
    float cameraSky=saturate(worldPush.environment.w);
    // Average the horizon all around instead of the sky behind the hit: toward a low sun that sky holds the sun
    // glow and individual clouds, which the haze smeared over the whole view as a cloudy veil at sunset.
    float3 haze=float3(0,0,0);
    [unroll] for(uint i=0u;i<8u;i++) {
        float a=float(i)*0.78539816;
        haze+=sampleSkyLut(worldPush.skyLutAddr,worldPush.skyLutWidth,worldPush.skyLutHeight,normalize(float3(cos(a),.12,sin(a))));
    }
    return max(haze*0.125,float3(0,0,0))*(cameraSky*cameraSky*cameraSky*worldPush.fogControl.z);
}

// Patchy fog layer ("sea of clouds"), the look of ITRP's noise-type volumetric fog: small wisps of mist
// thresholded hard out of 3D noise, in a band centred on the "top" height that thins symmetrically above
// and below it (faster the smaller the falloff). Close up it is drifting wisps; from high ground the band
// averages into a sea of cloud. Lit by the sky (ambient gain) and the sun (forward-scattering lobe, its own
// self-shadow from the absorption setting, cloud shadow). Camera line of sight only, also behind glass;
// gated by the camera's sky access so caves stay clear. "Bottom" only cuts the band off below.
// Average sky light for fog/water in-scatter: horizon ring plus zenith. The ITRP look draws its sky from the
// reference atmosphere (world.rmiss), not the sky LUT; reading the LUT there lit the fog by a different, much
// dimmer and warmer sky, so distant fog turned brown-black instead of melting into the sky behind it.
float3 fogAmbientSky(float rain) {
    float3 sky=float3(0,0,0);
    bool reference=(worldPush.flags & 512u)!=0u;
    if(!reference && worldPush.skyLutAddr==0uL)return sky;
    [unroll] for(uint i=0u;i<4u;i++) {
        float a=float(i)*1.5707963+.39;
        float3 d=normalize(float3(cos(a),.2,sin(a)));
        sky+=(reference ? itrpReferenceSky(d,worldPush.sunDir.xyz,rain)*ITRP_SCENE_SKY_SCALE
                : sampleSkyLut(worldPush.skyLutAddr,worldPush.skyLutWidth,worldPush.skyLutHeight,d))*.125;
    }
    sky+=(reference ? itrpReferenceSky(float3(0,1,0),worldPush.sunDir.xyz,rain)*ITRP_SCENE_SKY_SCALE
            : sampleSkyLut(worldPush.skyLutAddr,worldPush.skyLutWidth,worldPush.skyLutHeight,float3(0,1,0)))*.5;
    return max(sky,float3(0,0,0));
}

// Non-repeating value noise on a 1-unit lattice (ITRP's fog noise cell: 5 blocks across, 20 tall once scaled).
// The old texture lookup tiled every 40 blocks and drew visibly regular rows of fog.
float fogLatticeHash(float3 c) {
    c = frac(c * float3(.1031, .1030, .0973));
    c += dot(c, c.yxz + 33.33);
    return frac((c.x + c.y) * c.z);
}
float fogValueNoise(float3 p) {
    float3 i = floor(p), f = p - i;
    f = f * f * (3.0 - 2.0 * f);
    float a = lerp(fogLatticeHash(i), fogLatticeHash(i + float3(1, 0, 0)), f.x);
    float b = lerp(fogLatticeHash(i + float3(0, 1, 0)), fogLatticeHash(i + float3(1, 1, 0)), f.x);
    float c = lerp(fogLatticeHash(i + float3(0, 0, 1)), fogLatticeHash(i + float3(1, 0, 1)), f.x);
    float d = lerp(fogLatticeHash(i + float3(0, 1, 1)), fogLatticeHash(i + float3(1, 1, 1)), f.x);
    return lerp(lerp(a, b, f.y), lerp(c, d, f.y), f.z);
}

void fogLayerTransport(float3 ro,float3 rd,float distance,inout float3 throughput,inout float3 radiance,inout uint seed) {
    float strength=worldPush.fogLayer0.w;
    if(strength<=0.0 || distance<=0.0 || worldPush.environment.x!=0.0 || worldPush.mediumParams.w>0.5)return;
    float cameraSky=saturate(worldPush.environment.w);
    float gate=cameraSky*cameraSky*cameraSky;
    if(gate<=0.001)return;
    float bottom=worldPush.fogLayer0.x,centre=worldPush.fogLayer0.y;
    float falloff=max(worldPush.fogLayer0.z,1.0);
    float rate=2.5/falloff;                 // log2 units per block away from the centre height
    float reach=6.6/rate;                   // exp2(-6.6) ~ 1 %: beyond this the band is empty
    float lo=max(centre-reach,bottom-8.0),hi=centre+reach;
    if(hi<=lo)return;
    float3 o=ro-worldPush.camOffset+worldPush.cloudWorld.xyz; // absolute world position
    float t0=0.0,t1=min(distance,6000.0);
    if(abs(rd.y)>1e-5) {
        float ta=(lo-o.y)/rd.y,tb=(hi-o.y)/rd.y;
        t0=max(t0,min(ta,tb));t1=min(t1,max(ta,tb));
    } else if(o.y<lo || o.y>hi) return;
    // The profile below is zero closer than 24 blocks along the ray (clear air around the player), so a
    // segment ending there adds nothing: skip its 12 noise steps and the cloud-shadow lookup.
    if(t1<=t0 || t1<=24.0)return;

    float rain=saturate(worldPush.cloudWorld.w*worldPush.cloudDetail.z);
    float sigmaPeak=.01*strength*gate*lerp(1.0,1.0+max(worldPush.fogControl.y,0.0),rain);
    float coverage=clamp(worldPush.fogLayer1.x,.05,1.0);
    float absorb=max(worldPush.fogLayer1.w,0.0);
    float time=worldPush.waterParams.w*worldPush.cloudLight.w;
    float3 wind=float3(.6,-.05,-1.0)*(.1*time);

    // Sky light: horizon ring plus zenith.
    float3 sky=fogAmbientSky(rain);
    float3 ambient=max(sky,float3(0,0,0))*(.3*max(worldPush.fogLayer1.y,0.0))
            +activeLightRadiance*(.03*.3*max(worldPush.fogLayer1.y,0.0)*(1.0-.5*rain));
    float cosT=dot(rd,worldPush.lightDir.xyz);
    float phase=hgPhase(cosT,.65)*.7+.035*0.0795775;
    float3 sun=activeLightRadiance*(1.2*max(worldPush.fogLayer1.z,0.0)*phase);
    if((lookSwitches(worldPush.torchControl.w)&LOOK_SWITCH_NO_CLOUD_SHADOW)==0u)
        sun*=itrpCloudShadow(worldPush,ro+rd*(.5*(t0+t1)),worldPush.lightDir.xyz);

    // Steps grow with distance (near wisps resolved, far band averaged), jittered per pixel.
    const int STEPS=12;
    float jitter=rndf(seed);
    float span=t1-t0;
    float3 T=float3(1,1,1);
    float prevT=0.0;
    float invC=1.0/coverage;
    for(int i=0;i<STEPS;i++) {
        float u=(float(i)+jitter)/float(STEPS);
        float tt=span*(exp2(u*3.46)-1.0)*0.1; // 0..span along an exponential spacing (2^3.46 = 11)
        float dt=tt-prevT;prevT=tt;
        float3 p=o+rd*(t0+tt);
        float profile=exp2(-abs(p.y-centre)*rate)*saturate((p.y-bottom)*.125+1.0);
        profile*=smoothstep(24.0,112.0,t0+tt); // the air around the player stays clear; fog sits in the distance
        if(profile<1e-3)continue;
        // Matched to ITRP's noise.png .zw lookup (measured mean .654, std .109): uniform lattice noise has
        // mean .5 / std .185, which gave half ITRP's average fog (E[d^4] .132 vs .273) and lost the even far
        // haze. After this remap E[d^4] is .277.
        // Mostly broad banks (32-block cells) with a quarter of the 5-block wisps on top: the wisp noise alone
        // read as fine confetti across the whole view. Same average fog (x1.2 restores E[d^4] ~.27), less contrast.
        float broad=fogValueNoise(p*float3(.03125,.0833,.03125)+wind*.3);
        float n=.654+((.75*broad+.25*fogValueNoise(p*float3(.2,.05,.2)+wind))-.5)*.5;
        float d=saturate(n*1.2*invC-(invC-1.0));
        d*=d;d*=d*1.2;
        d+=max(worldPush.waterLook3.y,0.0); // thin even veil inside the band: blends the far background
        float sigma=sigmaPeak*profile*d;
        if(sigma<1e-7)continue;
        float stepT=exp(-sigma*dt);
        float3 source=ambient+sun*exp2(-sigma*absorb*40.0);
        radiance+=throughput*T*(1.0-stepT)*source;
        T*=stepT;
    }
    throughput*=T;
}

void transportMedium(float3 ro,float3 rd,float distance,bool water,bool scatter,
        float3 waterAbsorb,inout float3 throughput,inout float3 radiance,inout uint seed) {
    if(distance<=0)return;
    float dim=worldPush.environment.x;
    float rain=worldPush.mediumParams.y;
    // End fog is a directional finite-column source, not the old uniform purple HDR fill.
    if(!water && dim==2.0) {
        if(scatter)radiance+=throughput*endFogRadiance(distance,rd,worldPush.waterParams.w*15.0/max(worldPush.dimensionControl.x,1.0))*worldPush.visualLight.w*worldPush.environment.z;
        return;
    }
    if(!water && dim==1.0 && worldPush.mediumParams.w<0.5) {
        if(scatter) {
            float factor=1-exp2(-distance*worldPush.dimensionFog.w*worldPush.environment.z);
            factor=saturate(factor*factor);
            radiance+=throughput*worldPush.dimensionFog.xyz*worldPush.dimensionControl.y*factor;
            throughput*=1-factor;
        }
        return;
    }
    float sigma=0;
    if(water)sigma=.0075*worldPush.mediumParams.x;
    else {
        if(worldPush.environment.z<=0)return;
        float absoluteY=ro.y+rd.y*distance*.5+worldPush.cloudWorld.y-worldPush.camOffset.y;
        float height=exp(-max(absoluteY-worldPush.mediumParams.z,0.0)/max(worldPush.fogControl.x,1.0));
        sigma=worldPush.mediumParams.w>0.5 ? 4.0 : ((dim==1 || dim==2)?worldPush.dimensionFog.w:(.0006+.002*rain*worldPush.fogControl.y)*(.25+.75*height))*worldPush.environment.z;
        // Base overworld fog (ITRP VFOG_DENSITY_BASE). 0 leaves only the land haze below and the fog layer.
        if(dim==0.0 && worldPush.mediumParams.w<=0.5)sigma*=saturate(worldPush.waterLook2.w);
    }
    float3 extinction=water ? waterAbsorb+sigma : float3(sigma,sigma,sigma);
    float3 transmit=exp(-extinction*distance);
    // With ITRP fill disabled, no sky evaluation is needed. The simple
    // submerged model has constant incident radiance over this segment;
    // integrate it exactly instead of sampling a free-flight distance.
    if (water && (worldPush.flags & 512u)!=0u && worldPush.waterLook0.w<=0.0
            && ((worldPush.flags & 1u)==0u || (worldPush.flags & (1u<<22))!=0u)) {
        if (scatter && sigma>0.0 && (worldPush.flags & 1u)!=0u && worldPush.mediumParams.w<=0.5) {
            float3 source = activeLightRadiance * hgPhase(dot(rd,worldPush.lightDir.xyz),.65)
                    * pow(saturate(worldPush.environment.w),3.0) * saturate(worldPush.sunDir.w*4.0);
            radiance += throughput * source * (sigma / max(extinction,float3(1e-8))) * (1.0-transmit);
        }
        throughput *= transmit;
        return;
    }
    if(scatter && sigma>0) {
        // Truncated exponential distance sampling cancels homogeneous transmittance variance.
        // Thin segments use a uniform proposal with its own exact PDF, avoiding cancellation near zero.
        float rate=max(min(extinction.x,min(extinction.y,extinction.z)),1e-6);
        float u=rndf(seed),t=u*distance,pdf=1.0/distance;
        if(rate*distance>=0.001) {
            float norm=1.0-exp(-rate*distance);
            t=-log(max(1.0-u*norm,1e-20))/rate;
            pdf=rate*exp(-rate*t)/norm;
        }
        // Absorbed light does not scatter: 1-transmit alone is largest for red, which water absorbs most, and turned dim water red.
        float3 waterAlbedo=sigma/max(extinction,float3(1e-5));
        // ITRP look fills water with its fixed WATER_SCATTERING colour (.1,.6,1), the teal that gives it its look.
        float3 scatterTint=water?waterAlbedo/max(max(waterAlbedo.x,max(waterAlbedo.y,waterAlbedo.z)),1e-5)*.8:float3(1.0);
        float phaseG=(worldPush.flags & 512u)!=0u?(water?.65:.8):(water?.45:.65);
        // Simple underwater fog (flag bit 22): no shadow ray toward the light. The sun is gated by the camera's
        // skylight instead, so caves stay dark, but there are no traced light shafts.
        bool simpleWater=water && (worldPush.flags & (1u<<22))!=0u;
        float3 source=worldPush.mediumParams.w>0.5?float3(0,0,0)
                :simpleWater?activeLightRadiance*hgPhase(dot(rd,worldPush.lightDir.xyz),phaseG)
                        *pow(saturate(worldPush.environment.w),3.0)*saturate(worldPush.sunDir.w*4.0)
                :volumeLighting(ro+rd*t,rd,phaseG,extinction,water,seed);
        // Skylight access alone is not irradiance: it remains 15 at midnight.
        // Do not leave a day-strength constant water-scattering source after the sun sets.
        // The camera's skylight, sharpened: levels fall only 1 per block, far slower than real light from a small opening.
        // Not a level stored per water face: a face meshed before its light changed kept a stale 0, leaving hard dark blocks.
        float cameraSky=saturate(worldPush.environment.w);
        float waterSky=lerp(.002,1.0,saturate(worldPush.sunDir.w))*cameraSky*cameraSky*cameraSky;
        float3 incoming=water ? ((worldPush.flags & 512u)!=0u?float3(.4,.41,.5):worldPush.waterParams.xyz)*(.025*waterSky) :
                worldPush.mediumParams.w>0.5?float3(.8,.06,.003):(dim==1||dim==2)?worldPush.dimensionFog.xyz:overworldHaze(rd);
        // Direct term: exp(-sigma_t*t)*sigma_s*Li / p(t).
        // One random point on the view ray: indoors it rarely lands in a sunbeam, and when it does the pixel stands out
        // as a white dot, the more so in rain, which thickens the air fourfold. Bounded so that stays below visibility.
        float3 mediumLight=exp(-extinction*t)*source*(sigma/max(pdf,1e-20));
        if(!water) {
            // The sunlit-fog slider shapes sun shafts only: at night the same light is the moon, which
            // must keep its default scatter (a strong setting turned the moon into a glowing fog ball).
            float fogGain=lerp(1.0,max(worldPush.fogControl.w,0.0),saturate(worldPush.sunDir.w));
            mediumLight*=fogGain;
            float mediumAmount=luminance(mediumLight);
            float mediumLimit=luminance(activeLightRadiance)*0.015*fogGain;
            if(mediumAmount>mediumLimit)mediumLight*=mediumLimit/mediumAmount;
        }
        if(water && (worldPush.flags & 512u)!=0u) {
            // ITRP look: its WaterFog model. A fixed-colour fill that saturates with water depth, lit by the
            // average skylight and a forward-peaked sun term; seen from above water it fills fast (0.2/block),
            // from inside slowly (0.04/block). Sun shafts (the path-traced term) only exist underwater, as in ITRP.
            bool eyeIn=(worldPush.flags & 1u)!=0u;
            float3 sky=fogAmbientSky(rain);
            float skyAvg=dot(max(sky,float3(0,0,0)),float3(.33333,.33333,.33333));
            float3 lightTravel=refract(-worldPush.lightDir.xyz,float3(0,1,0),1.0/WATER_IOR);
            float vdotsr=dot(lightTravel,rd);
            float3 sunTint=activeLightRadiance/max(luminance(activeLightRadiance),1e-6);
            float scatterAmt=eyeIn ? 5.0/(vdotsr*5.0+5.5) : 8.0*.5/(vdotsr*5.0+5.2);
            float3 fill=(sunTint*(scatterAmt*5.0*saturate(worldPush.sunDir.w*4.0))+(eyeIn?rd.y*.4+.6:1.0))
                    *(skyAvg*(eyeIn?.005:.015)*cameraSky*cameraSky*cameraSky)*worldPush.waterLook1.xyz;
            float fillRate=(eyeIn?.04:.2)*max(worldPush.waterLook0.w,0.0);
            radiance+=throughput*((eyeIn?mediumLight:float3(0,0,0))+fill*(1.0-exp2(-distance*fillRate)));
        } else
        radiance+=throughput*(mediumLight
                +(1.0-transmit)*incoming*scatterTint);
    }
    throughput*=transmit;
    if(!water && dim==0.0 && scatter && (worldPush.flags & 512u)!=0u) {
        // Primary finite surface path only; sky already carries the complete atmosphere.
        // Reference land haze precedes VFOG, so its source uses the post-VFOG throughput.
        float landDistance=distance*pow(saturate(worldPush.environment.w),6.0)*worldPush.environment.z;
        float depth=landDistance*lerp(.005,.015,rain);
        float gate=1.0-exp2(-landDistance*.02);
        float3 haze=itrpReferenceAtmosphere(rd,worldPush.sunDir.xyz,rain,depth)
                *(ITRP_SCENE_SKY_SCALE*.2*gate*gate*worldPush.fogControl.z); // .2: matches ITRP land in-scatter (~4% of sky at 300 blocks); .02 left it ~10x too faint
        radiance+=throughput*haze;
        // ITRP LandAtmosphericScattering only adds in-scatter (color += ...); it never attenuates. The extra
        // transmission here ate blue first (brown-black distance, worse in rain) and its depth>10 cutoff
        // zeroed downward rays past ~2000 blocks, drawing a hard line across distant terrain.
    }
}

// Never feed NaN/Inf or a point behind the previous camera to RR/FG history.
// RG16F overflow is also invalid: off-screen finite vectors remain valid up to its actual limit.
bool validMotionClip(float4 clip) {
    return all(isfinite(clip)) && clip.w > 1.0e-5;
}
float2 checkedMotion(float4 previousClip, float2 currentNdc, float2 size, float2 fallback) {
    if (!validMotionClip(previousClip)) return fallback;
    float2 motion = (previousClip.xy / previousClip.w - currentNdc) * 0.5 * size;
    return all(isfinite(motion)) && all(abs(motion) <= 65504.0) ? motion : fallback;
}

// Previous-frame screen position of a planar reflection. The reflected image of a world point P seen
// in a planar reflector is the MIRROR image V = mirror(P) across the surface plane: the eye sees V
// along a straight line, so the reflection appears at proj(V). Project the mirror image directly.
// Gotcha: intersecting a reflection ray with the surface plane divides by dot(mirrorDir, n), which
// explodes at grazing angles and produces non-zero MV in a static scene. Mirroring is division-free, so
// static MV is bit-exact zero at any incidence. The reflector is assumed static (terrain / water);
// reflectedMotionPrev carries the reflected content's own displacement.
float4 previousReflectionClip(float3 surfacePos, float3 surfaceNormal, float3 reflectedWorldPos, float3 reflectedMotionPrev) {
    float3 n = normalize(surfaceNormal); // mirror(P) is orientation-independent, so no viewer flip needed
    float3 prevHit = reflectedWorldPos - reflectedMotionPrev;
    float3 mirroredHit = prevHit - 2.0 * n * dot(prevHit - surfacePos, n);
    return mul(worldPush.prevViewProj, float4(mirroredHit - worldPush.camOffset + worldPush.camDelta, 1.0));
}

// Reflection (specular) motion vector for DLSS-RR. Covers smooth specular blocks (metals / LabPBR _s)
// and water reflections including underwater total-internal-reflection 鈥?any primary surface with a
// sharp specular lobe (specular albedo > 0, roughness <= 0.5). A sky miss is treated as a reflected
// hit at infinity along the reflected direction, so the same mirror-image reprojection handles surface
// and sky reflections uniformly (continuous as the reflected distance -> infinity).
float2 specularReflectionMotion(float3 surfacePos, float3 primaryDir, float2 currentNdc, float2 size, float primaryConeSpread, float2 surfaceMotion) {
    if (length(gv_normal) < 0.5 || max(gv_specAlb.r, max(gv_specAlb.g, gv_specAlb.b)) <= 0.001 || gv_rough > 0.5) {
        // Dense field: rough surfaces still move with the primary surface/camera.
        return surfaceMotion;
    }

    float3 n = normalize(gv_normal);
    float3 specDir = reflect(primaryDir, n);
    // The bias is ONLY for the trace origin (so the reflection ray doesn't self-intersect the surface it
    // leaves). The hit is then reconstructed from the TRUE surface point `surfacePos`, NOT the biased
    // origin: reconstructing from `surfacePos + n*SURF_BIAS` bakes a constant `-n*SURF_BIAS` world offset
    // into the mirrored virtual point, and that offset's screen projection blows up at grazing angles (n
    // lies in the screen plane there) -> a non-zero MV in a static scene. Reconstructing from surfacePos
    // cancels the term so the mirror lands exactly on the view ray (static MV = bit-exact zero) WITHOUT
    // zeroing the trace bias the main path tracer needs to avoid surface acne.
    if (gv_waterReflection != 0.0) {
        payload.hitT = gv_waterReflection;
        payload.motionPrev = float3(0);
        payload.flags = MATERIAL_OPAQUE;
    } else {
        payload.hitT = -1.0;
        payloadSetTraceState(false,
                max(length(surfacePos - worldPush.camOffset) * primaryConeSpread, RAY_CONE_MIN_WIDTH),
                max(primaryConeSpread, RAY_CONE_MIN_SPREAD));
        // Same intersection/any-hit/opacity work, but only distance + displacement are consumed below.
        // Miss rays only need hitT < 0: skip SER reorder and miss-shader invocation completely.
        if ((worldPush.flags & 16384u) != 0u) payload.flags |= PAYLOAD_REFLECTION_GUIDE;
        uint reflFlags = payload.flags;
        uint reflCone = payload.rayCone;
        Payload reflPayload = makeRadiancePayload(reflFlags, reflCone);
        HitObject reflHit = HitObject::TraceRay(topLevelAS, RAY_FLAG_NONE,
                firstPersonReceiver ? CULL_HAND_WORLD : CULL_SECONDARY,
                SBT_RADIANCE, SBT_STRIDE_BUCKET, 0u,
                makeRay(surfacePos + n * SURF_BIAS, RAY_TMIN, specDir, 10000.0), reflPayload);
        if (reflHit.IsMiss()) {
            payload.hitT = -1.0;
        } else {
            payload = makeRadiancePayload(reflFlags, reflCone);
            HitObject::Invoke(topLevelAS, reflHit, payload);
        }

    }
#ifdef CAUSTICA_DH
    if(payload.hitT<0.0) {
        float distance,alpha;float3 color;
        if(dhSecondarySurface(surfacePos+n*SURF_BIAS,specDir,10000.0,distance,color,alpha) && alpha>=.5) {
            payload.hitT=distance;payload.motionPrev=float3(0);
        }
    }
#endif
    float3 reflectedHit;
    float3 reflectedMotionPrev;
    if (payload.hitT > 0.0) {
        reflectedHit = surfacePos + specDir * payload.hitT;
        // Reflected water/fluid is a static dielectric (its chit MV lane is repurposed); only opaque
        // geometry carries a real per-vertex displacement. Particles are off secondary rays (cull mask).
        reflectedMotionPrev = payloadMaterial() == MATERIAL_OPAQUE ? payload.motionPrev : float3(0.0, 0.0, 0.0);
    } else {
        reflectedHit = surfacePos + specDir * 1.0e6; // sky reflection: virtual image at infinity along specDir
        reflectedMotionPrev = float3(0.0, 0.0, 0.0);
    }
    float4 previousClip = previousReflectionClip(surfacePos, n, reflectedHit, reflectedMotionPrev);
    return checkedMotion(previousClip, currentNdc, size, surfaceMotion);
}

// One-interface transmission probe for guides when the color path reflects instead. Return the
// complete hit; the caller can unfold its position, normal, roughness and motion consistently.
// Ordinary transmission reuses its continuation and does not need this independent probe.
// `refracted` is false on total internal reflection (no refracted hit exists); a sky miss returns a far
// point along the refracted direction, which the self-delta MV handles uniformly.
void refractedGuideHit(float3 surfacePos, float3 incidentDir, float3 surfaceNormal, float3 boundaryNormal, bool inWaterAtSurface,
                       float materialIor, bool cameraView, bool showWaterBody,
                       float rayConeWidth, float rayConeSpread,
                       out float3 hitCamRel, out float3 motionPrev, out bool refracted, out float3 diffuseAlbedo,
                       out float3 specAlbedo, out float3 guideNormal, out float guideRoughness) {
    hitCamRel = surfacePos - worldPush.camOffset;
    motionPrev = float3(0.0, 0.0, 0.0);
    refracted = false;
    diffuseAlbedo = float3(0.0, 0.0, 0.0);
    specAlbedo = float3(0.0, 0.0, 0.0);
    guideNormal = surfaceNormal;
    guideRoughness = 0.12;

    bool noRefraction = (worldPush.flags & FRAME_FLAG_NO_REFRACTION) != 0u;
    float etaI = inWaterAtSurface ? materialIor : 1.0;
    float etaT = inWaterAtSurface ? 1.0 : materialIor;
    float3 refractedDir = noRefraction ? incidentDir : refract(incidentDir, surfaceNormal, etaI / etaT);
    if (dot(refractedDir, refractedDir) <= 0.0) {
        return; // total internal reflection: no refracted guide hit exists
    }
    refractedDir = normalize(refractedDir);
    refracted = true;

    float3 ro = surfacePos - boundaryNormal * WATER_BOUNDARY_BIAS;
    // A thin water body (falling column, flowing sheet) is entered and left again within a block: the first
    // hit is its own far face. That gave RR a black albedo over the whole column, so it smeared everything
    // seen through it. Walk through up to three water faces to the surface actually visible behind them.
    [loop] for (int waterFace = 0; waterFace < 3; waterFace++) {
        payload.hitT = -1.0;
        payloadSetTraceState(false, rayConeWidth, rayConeSpread);
        // RR must describe the same visible scene as the camera transmission path, not the hidden body.
        traceRadianceReordered(cameraView ? CULL_HAND_WORLD | (showWaterBody ? CULL_WATER_BODY : CULL_CAMERA_BODY)
                        : (firstPersonReceiver ? CULL_HAND_WORLD : CULL_SECONDARY),
                ro, WATER_BOUNDARY_TMIN, refractedDir, 10000.0, true);
        if (payload.hitT < 0.0 || payloadMaterial() != MATERIAL_WATER) break;
        ro += refractedDir * payload.hitT;
    }
    if (payload.hitT < 0.0) {
        hitCamRel = (ro + refractedDir * 1.0e6) - worldPush.camOffset; // sky through the surface, at infinity
        motionPrev = float3(0.0, 0.0, 0.0);
        diffuseAlbedo = SKY_DIFF_ALBEDO; // sky guide: keep radiance out of the demodulation albedo
        specAlbedo = SKY_SPEC_ALBEDO;
        guideNormal = float3(0.0);
        guideRoughness = 1.0;
        return;
    }

    float3 hitPos = ro + refractedDir * payload.hitT;
    hitCamRel = hitPos - worldPush.camOffset;
    uint material = payloadMaterial();
    motionPrev = material != MATERIAL_WATER ? payload.motionPrev : float3(0.0, 0.0, 0.0);
    if (material == MATERIAL_OPAQUE) {
        bool pbr = (worldPush.flags & 2u) != 0u;
        guideNormal = payload.normal;
        guideRoughness = pbr ? clamp(payloadRoughness(), MIN_ROUGH, 1.0) : 1.0;
        diffuseAlbedo = pbr ? payload.albedo * (1.0 - clamp(payloadMetalness(), 0.0, 1.0)) : payload.albedo;
        if (pbr) {
            float3 f0 = payload.f0;
            float NoV = clamp(dot(payload.normal, -refractedDir), 0.0, 1.0);
            specAlbedo = rrSpecularAlbedo(f0, guideRoughness * guideRoughness, NoV);
        }
    }
}

#ifdef CAUSTICA_DH
// Native DH raster depth is reconstructed with DH's OWN near/far projection, then compared in
// camera-relative world space with the primary RT hit. No LOD geometry enters the TLAS.
float3 dhUnproject(float2 uv,float depth) {
    float clipDepth=worldPush.dhTextures.z!=0?depth*2.0-1.0:depth;
    float4 h=mul(worldPush.dhInverseViewProjection,float4(uv*2.0-1.0,clipDepth,1.0));
    return h.xyz/h.w;
}
#include "dh_secondary.slang"

// The screen-space DH color is Distant Horizons' own raster shading, lit by Minecraft's lightmap. The
// overworld/Nether lightmap follows day and block light closely enough to stand in for scene radiance, but
// the End lightmap is a flat full-bright: under the End's dim light and the exposure it drives, far islands
// turned into white bands. There, take the raster color as albedo and light it with the End's own
// directional light plus a small sky ambient, the same light the hardware LOD path shades with.
float3 dhScreenRadiance(float3 color,float3 normal) {
    if(worldPush.environment.x!=2.0)return color;
    float ndl=saturate(dot(normal,worldPush.lightDir.xyz));
    return color*activeLightRadiance*(ndl+.15)*INV_PI;
}

bool dhPrimarySurface(float3 ro,float3 rd,out float3 position,out float3 color,out float3 normal,out float alpha) {
    position=float3(0);color=float3(0);normal=-rd;alpha=0.0;
    if(worldPush.dhTextures.x==0 || worldPush.dhTextures.y==0)return false;
    float3 cameraOrigin=ro-worldPush.camOffset;
    float4 clip=mul(worldPush.dhViewProjection,float4(cameraOrigin+rd*1024.0,1.0));
    if(clip.w<=0.0)return false;
    float2 uv=clip.xy/clip.w*.5+.5;
    if(any(uv<0.0)||any(uv>=1.0))return false;
    uint width,height;dhInputTextures[worldPush.dhTextures.y].GetDimensions(width,height);
    float2 size=float2(width,height);
    uv=(floor(uv*size)+.5)/size;
    float depth=dhInputTextures[worldPush.dhTextures.y].SampleLevel(uv,0).r;
    float clearDepth=worldPush.dhTextures.w!=0?0.0:1.0;
    if(abs(depth-clearDepth)<1e-7)return false;
    float4 texel=dhInputTextures[worldPush.dhTextures.x].SampleLevel(uv,0);
    if(texel.a<1e-4)return false;
    position=dhUnproject(uv,depth);
    if(!all(isfinite(position)) || dot(position-cameraOrigin,rd)<=0.0)return false;
    // Native Blaze color is RGBA8_UNORM carrying Minecraft's gamma-space shading.
    alpha=saturate(texel.a);
    // Native alpha blending stores gamma-space premultiplied RGB. Decode only AFTER
    // unpremultiplication; a stochastic alpha-over chooses the actual RT background otherwise.
    color=pow(max(texel.rgb/max(alpha,1e-4),0.0),float3(2.2));
    float2 ux=min(uv+float2(1.0/size.x,0),1.0-.5/size);
    float2 uy=min(uv+float2(0,1.0/size.y),1.0-.5/size);
    float dx=dhInputTextures[worldPush.dhTextures.y].SampleLevel(ux,0).r;
    float dy=dhInputTextures[worldPush.dhTextures.y].SampleLevel(uy,0).r;
    if(abs(dx-clearDepth)>1e-7 && abs(dy-clearDepth)>1e-7) {
        float3 n=cross(dhUnproject(ux,dx)-position,dhUnproject(uy,dy)-position);
        if(all(isfinite(n)) && dot(n,n)>1e-10)normal=normalize(n)* (dot(n,rd)>0.0?-1.0:1.0);
    }
    // Snap the reconstructed depth onto the actual jittered camera ray. Guides then project
    // to that SAME primary sample, instead of inventing static motion at the raster texel centre.
    float distance=dot(position-cameraOrigin,rd);
    float denom=dot(normal,rd);
    if(abs(denom)>1e-5) {
        float planeDistance=dot(normal,position-cameraOrigin)/denom;
        if(planeDistance>0.0 && abs(planeDistance-distance)<max(1.0,.02*distance))distance=planeDistance;
    }
    position=cameraOrigin+rd*distance;
    return true;
}

#endif

// ---- World radiance cache (see radiance_cache.slang) ----
static const uint SKY_LUT_MARKER = 0x5C7A1000u;   // pc.debugView value selecting the sky LUT build dispatch
static const uint RC_RECORDED = 3u;               // first opaque vertices of an Update path that receive samples
// The SBT has separate raygen records so visible rays never carry the cache writer's per-bounce arrays.

static uint ser_hint;
// Primary surface replacement (PSR) for near-perfect metallic mirrors: DLSS-RR receives the guides of the
// surface seen IN the mirror (virtual position, mirrored normal, tinted albedo), so it reconstructs the
// reflection like ordinary primary geometry instead of blurring it as a specular signal.
static const uint FRAME_FLAG_MIRROR_PSR = 32768u;
static bool gv_psr;
// First visible surface (the glass pane itself, not the PSR-unfolded content behind it) for raster overlays.
static float3 gv_primaryCamRel;
static bool gv_primaryValid;
// Overlay depth (Litematica projection test): the first OPAQUE surface on the camera's straight line. Clear
// glass is skipped, or a projection behind a window was discarded everywhere except where sky showed through.
static float3 gv_overlayCamRel;
static bool gv_overlayValid;
static bool gv_overlayPending;
static int gv_overlayBounce; // path vertex that currently supplies the overlay depth
// The camera ray passed an ITRP rain veil: the surface behind it is still the camera's visible surface.
static bool cameraThroughRain;
// Cloud transmittance of the camera's own sky pixel (world.rmiss), for display.comp's night sky.
static float gv_skyTransmittance;
// The camera reached the sky through clear static glass only: display.comp draws the night sky there
// too (weighted by the glass transmission), so glass shows the same full-resolution sky as open air.
static bool gv_glassSky;
static uint glassSampleOrdinal;
static float rc_launchRough; // roughness of the lobe that launched the current ray (1 = diffuse, 0 = mirror)
static uint rc_count;
static uint rc_slot[RC_RECORDED];
static float3 rc_before[RC_RECORDED];
static float3 rc_throughput[RC_RECORDED];

RcGrid rcGrid() {
    RcGrid g;
    g.camera = worldPush.cloudWorld.xyz;
    g.sceneScale = worldPush.cacheParams.x;
    return g;
}

// Rebased (terrain) coordinates -> absolute world coordinates, so cache keys survive the per-move rebase.
float3 rcAbsolute(float3 rebased) {
    return rebased - worldPush.camOffset + worldPush.cloudWorld.xyz;
}

// ---- Mirror-quality glass reflections (optional). The reflected scene is shaded on its own and ADDED to the view
// through the pane, so no pixel ever chooses between the two: that choice was the grain on grazing panes.

// Nearest opaque hit along rd, passing straight through glass (tinted) and water. False: it escaped (sky added to
// radiance) or met something it does not shade. True: the global payload holds the surface and ro its position.
bool mirrorTrace(inout float3 ro, float3 rd, bool celestial, inout float cone, float spread,
        inout float3 weight, inout float3 radiance) {
    float tmin = RAY_TMIN;
    for (int i = 0; i < 6; i++) {
        payload.hitT = -1.0;
        payloadSetTraceState(celestial, cone, spread);
        HitObject hObj = HitObject::TraceRay(topLevelAS, RAY_FLAG_NONE, secondaryReceiverMask, SBT_RADIANCE,
                SBT_STRIDE_BUCKET, 0u, makeRay(ro, tmin, rd, 10000.0), payload);
        HitObject::Invoke(topLevelAS, hObj, payload);
        if (payload.hitT < 0.0) {
            radiance += weight * max(payload.albedo, float3(0.0, 0.0, 0.0));
            return false;
        }
        ro += rd * payload.hitT;
        cone = max(cone + spread * payload.hitT, RAY_CONE_MIN_WIDTH);
        uint material = payloadMaterial();
        if (material == MATERIAL_OPAQUE) return true;
        if (material == MATERIAL_GLASS) {
            weight *= glassBoundaryTransmission(payload.albedo, payloadTransmission()) * 0.96;
            float3 face = dot(payload.f0, payload.f0) > 0.25 ? normalize(payload.f0) : payload.normal;
            ro -= face * GLASS_TRANSMIT_BIAS;
            tmin = 0.0;
        } else if (material == MATERIAL_WATER) {
            weight *= 0.95;
            ro += rd * SURF_BIAS;
            tmin = RAY_TMIN;
        } else return false;
    }
    return false;
}

// Glow and sunlight of the opaque surface held in the global payload.
float3 mirrorDirect(float3 pos, float3 n, float3 albedo, float3 diffAlb, inout uint seed) {
    float3 radiance = float3(0.0, 0.0, 0.0);
    float emission = payloadEmission();
    if (emission > 0.0) {
        uint source = payloadEmissionSource();
        if (source == EMISSION_SOURCE_PORTAL) return albedo * emission;
        float3 emitterColor = albedo;
        if ((worldPush.flags & 1024u) != 0u) {
            if (source == 6u) emitterColor = luminance(albedo) * worldPush.warmLightTint.rgb * 1.52;
            else if (source == 7u) emitterColor = luminance(albedo) * pow(float3(1, .2, .17), float3(2.2)) * 4.0;
        }
        radiance += emitterColor * emission * EMISSIVE_STRENGTH * worldPush.visualLight.x;
    }
    float3 lightDir = worldPush.lightDir.xyz;
    if (worldPush.lightDir.w > 0.0) lightDir = sampleSquare(lightDir, worldPush.lightDir.w, seed);
    float ndl = dot(n, lightDir);
    if (ndl > 0.0 && any(diffAlb > 0.0))
        radiance += diffAlb * INV_PI * activeLightRadiance * ndl * visibility(pos + n * SURF_BIAS, lightDir, 10000.0);
    return radiance;
}

// Everything a pane mirrors along rd: the surface with its own texture, glow, sun and held light, plus one
// continuation ray for its bounce light (a mirror continuation on metals). That ray ends in the radiance cache
// where it has data. The cache is never read at the mirrored surface itself: its voxels would blur the texture.
float3 glassMirrorRadiance(float3 ro, float3 rd, float cone, float spread, inout uint seed) {
    Payload saved = payload;
    float3 radiance = float3(0.0, 0.0, 0.0);
    float3 weight = float3(1.0, 1.0, 1.0);
    if (mirrorTrace(ro, rd, true, cone, spread, weight, radiance)) {
        float3 n = payload.normal;
        float3 albedo = max(payload.albedo, float3(0.0, 0.0, 0.0));
        bool metal = payloadMetalness() >= 0.5;
        float3 diffAlb = albedo * (1.0 - payloadMetalness());
        bool portal = payloadEmission() > 0.0 && payloadEmissionSource() == EMISSION_SOURCE_PORTAL;
        float3 f0 = clamp(payload.f0, float3(0.0, 0.0, 0.0), float3(1.0, 1.0, 1.0));
        radiance += weight * mirrorDirect(ro, n, albedo, diffAlb, seed);
        if (!portal) {
            radiance += weight * heldLighting(ro, n, -rd, diffAlb, float3(0.0, 0.0, 0.0), 1.0, false,
                    float2(1.0, 1.0), false, float3(0.0, 0.0, 0.0), NO_CAUSTIC_WATER, seed);
            float3 next = metal ? reflect(rd, n) : cosineDir(n, seed);
            weight *= metal ? f0 : diffAlb;
            float3 bounceRo = ro + n * SURF_BIAS;
            if (any(weight > 0.0) && mirrorTrace(bounceRo, next, metal, cone, spread, weight, radiance)) {
                float3 hitN = payload.normal;
                float3 cached = float3(0.0, 0.0, 0.0);
                bool hit = false;
                if (!metal && worldPush.cacheCapacity != 0u && (worldPush.cacheFlags & 1u) != 0u)
                    hit = rcQuery(RcPtr<uint>(worldPush.cacheEntriesAddr), RcPtr<float4>(worldPush.cacheResolvedAddr),
                            rcHash(rcGrid(), rcAbsolute(bounceRo), hitN), worldPush.cacheCapacity,
                            worldPush.cacheParams.y, cached);
                if (!hit) {
                    float3 hitAlbedo = max(payload.albedo, float3(0.0, 0.0, 0.0));
                    cached = mirrorDirect(bounceRo, hitN, hitAlbedo, hitAlbedo * (1.0 - payloadMetalness()), seed);
                }
                radiance += weight * cached;
            }
        }
    }
    payload = saved;
    return all(isfinite(radiance)) ? radiance : float3(0.0, 0.0, 0.0);
}

// One Monte Carlo path from (ro, rd). Returns accumulated radiance along the path.
// ---- RIS emitter NEE over a spatial light grid (ported from upstream Caustica #23/#27). One reservoir of M
// power-proposed candidates per shaded vertex, one shadow ray on the survivor. Direct hits on in-buffer
// emitters are gated off diffuse continuation rays (PAYLOAD_EMITTER_IN_LIST), so nothing is counted twice;
// emitters outside the buffer (sparse/weak footprints, entities, DH LODs) keep gathering on hits.

struct Reservoir {
    float3 pos;  // light sample point (rebased world space)
    float3 contribution; // unshadowed RGB at the current receiver
    float3 waterReflection;
    float3 mirrorPos;
    float3 mirrorNormal;
    float3 mirrorFlux;
    float M;
    float W;
    float wSum;
    float phat;
};

Reservoir resEmpty() {
    Reservoir r;
    r.pos = float3(0.0, 0.0, 0.0);
    r.contribution = float3(0.0);
    r.waterReflection = float3(0.0);
    r.mirrorPos=r.mirrorNormal=r.mirrorFlux=float3(0);
    r.M = 0.0;
    r.W = 0.0;
    r.wSum = 0.0;
    r.phat = 0.0;
    return r;
}

// Unshadowed contribution of a fixed light sample point at surface (hitPos,n,v); out p-hat = its luminance.
// Front hemisphere: the sun NEE's Lambert(+GGX) split. Back hemisphere with sss > 0: HG transmission.
float3 evalSampleContrib(float3 sp, float3 lnrm, float3 le, float area, float3 hitPos, float3 n,
                         float3 v, float3 rd, float3 diffAlb, float3 F0, float rough, bool pbr,
                         float sss, out float phat, bool isotropic = false) {
    phat = 0.0;
    float3 toL = sp - hitPos;
    float dist2 = dot(toL, toL);
    if (dist2 < 1.0e-6) return float3(0.0, 0.0, 0.0);
    float dist = sqrt(dist2);
    float3 wi = toL / dist;
    float cosL = max(0.0, dot(lnrm, -wi));
    if (cosL <= 0.0) { if (gv_risProbe) gv_candFace++; return float3(0.0, 0.0, 0.0); } // receiver behind the emitter face
    float ndl = dot(n, wi);
    if (gv_risProbe && !isotropic && ndl <= 0.0 && sss <= 0.0) gv_candBack++;
    float3 contrib = float3(0.0, 0.0, 0.0);
    if (isotropic) {
        // Isotropic volumetric scattering: phase 1 / (4 * PI) without camera-normal dot(n, wi) cutoff.
        float G = cosL / dist2;
        contrib = diffAlb * (0.25 * INV_PI) * le * (G * area);
    } else if (ndl > 0.0) {
        float G = ndl * cosL / dist2;
        float3 brdf = diffAlb * INV_PI;
        if (pbr) {
            float3 h = normalize(wi + v);
            float ndh = max(0.0, dot(n, h));
            float ndv = max(1.0e-4, dot(n, v));
            float vdh = max(0.0, dot(v, h));
            brdf += (ggxD(ndh, rough) * ggxG1(ndv, rough) * ggxG1(ndl, rough)) * fresnelSchlick(vdh, F0)
                    / (4.0 * ndv * ndl);
        }
        contrib = brdf * le * (G * area);
    } else if (sss > 0.0) {
        float G = -ndl * cosL / dist2;
        contrib = diffAlb * sss * SSS_STRENGTH * hg(dot(wi, rd), SSS_G) * le * (G * area);
    }
    phat = luminance(contrib);
    return contrib;
}

void selectGlobalLight(inout uint proposalSeed, out uint lightIndex) {
    float aliasSample = rndf(proposalSeed) * float(worldPush.lightCount);
    uint column = min(uint(aliasSample), worldPush.lightCount - 1u);
    if (pc.lightAliasAddr != 0) {
        LightAlias a = ConstPtr<LightAlias>(pc.lightAliasAddr)[column];
        lightIndex = aliasSample - float(column) < a.accept ? column : a.aliasIndex;
    } else {
        lightIndex = column;
    }
}

bool findLightGridCell(float3 p, out LightGridCell cell, out int3 cellCoord) {
    cell.spanOffset = 0u;
    cell.spanCount = 0u;
    cell.invWeightSum = 0.0;
    cellCoord = int3(0, 0, 0);
    if (pc.lightGridCellAddr == 0 || pc.lightGridSpanAddr == 0) return false;
    int3 coord = int3(floor((p - worldPush.lightGridOrigin.xyz) / worldPush.lightGridOrigin.w));
    if (any(coord < 0) || any(coord >= worldPush.lightGridDims.xyz)) return false;
    uint linear = (uint(coord.z) * uint(worldPush.lightGridDims.y) + uint(coord.y))
            * uint(worldPush.lightGridDims.x) + uint(coord.x);
    cell = ConstPtr<LightGridCell>(pc.lightGridCellAddr)[linear];
    cellCoord = coord;
    return cell.spanCount > 0u;
}

void selectSectionLight(uint firstLight, uint lightCount, inout uint proposalSeed, out uint lightIndex) {
    float aliasSample = rndf(proposalSeed) * float(lightCount);
    uint column = min(uint(aliasSample), lightCount - 1u);
    LightAlias alias = ConstPtr<LightAlias>(pc.lightLocalAliasAddr)[firstLight + column];
    lightIndex = firstLight + (aliasSample - float(column) < alias.accept ? column : alias.aliasIndex);
}

// Collector radiance (the alias tables' power basis): albedo * mask * state light.
float3 lightRawRadiance(Light light) {
    uint packed = light.le;
    // The finite unsigned R11/G11/B10 channels have the half-float exponent bias.
    return float3(f16tof32((packed & 0x7ffu) << 4u),
            f16tof32(((packed >> 11u) & 0x7ffu) << 4u), f16tof32((packed >> 22u) << 5u));
}

// The radiance a direct hit on this emitter shades (see the emission term in tracePath): the same
// EMISSIVE_STRENGTH and visual gain, torch brightness, and ITRP light colors, so RIS-lit and hit-lit
// light agree whatever the settings.
float3 lightShadedRadiance(Light light, float3 raw) {
    uint kind = (light.section >> 27u) & 7u;
    float3 le = raw;
    if ((worldPush.flags & 1024u) != 0u) {
        if ((kind & 2u) != 0u) le = luminance(raw) * worldPush.warmLightTint.rgb * 1.52;
        else if ((kind & 4u) != 0u) le = luminance(raw) * pow(float3(1, .2, .17), float3(2.2)) * 4.0;
    }
    if ((kind & 1u) != 0u) le *= worldPush.torchControl.x;
    return le * (EMISSIVE_STRENGTH * worldPush.visualLight.x);
}

int3 lightSectionCoord(Light light) {
    uint packed = light.section;
    return int3(int(packed & 0x1ffu), int((packed >> 9u) & 0x1ffu), int((packed >> 18u) & 0x1ffu));
}

float3 lightHalfU(Light light) { return float3(unpackHalf2(light.halfUxy), unpackHalf2(light.halfUzVx).x); }
float3 lightHalfV(Light light) { return float3(unpackHalf2(light.halfUzVx).y, unpackHalf2(light.halfVyz)); }

float proposalPdf(Light light, float area, float3 rawLe, LightGridCell cell, int3 cellCoord,
                  float localProbability) {
    float power = max(0.0, area * luminance(rawLe));
    float globalPdf = pc.lightAliasAddr != 0 ? power * worldPush.lightRebase.w : 1.0 / float(worldPush.lightCount);
    float localPdf = 0.0;
    if (localProbability > 0.0 && power > 0.0) {
        int3 delta = lightSectionCoord(light) - cellCoord;
        if (all(abs(delta) <= int3(2, 2, 2))) {
            float3 deltaF = float3(delta);
            localPdf = power * cell.invWeightSum / max(1.0, dot(deltaF, deltaF));
        }
    }
    return localProbability * localPdf + (1.0 - localProbability) * globalPdf;
}

void selectLightGridSpanLight(LightGridCell cell, inout uint proposalSeed, out uint lightIndex) {
    ConstPtr<LightGridSpan> spans = ConstPtr<LightGridSpan>(pc.lightGridSpanAddr);
    float aliasSample = rndf(proposalSeed) * float(cell.spanCount);
    uint column = min(uint(aliasSample), cell.spanCount - 1u);
    LightGridSpan span = spans[cell.spanOffset + column];
    bool self = aliasSample - float(column) < span.accept;
    uint firstLight = self ? span.firstLight : span.aliasFirstLight;
    uint lightCount = self ? (span.packedLightCounts & 0xffffu) : (span.packedLightCounts >> 16u);
    selectSectionLight(firstLight, lightCount, proposalSeed, lightIndex);
}

// Secondary vertices run M/4 candidates (upstream measured 18.0 -> 16.1 ms, indistinguishable by eye);
// RIS stops past the second shaded surface, where the gate lifts and emitters gather on hits again.
static const uint SECONDARY_RIS_DIVISOR = 4u;
static const uint RIS_MAX_DIFFUSE_DEPTH = 2u;

Reservoir risInitial(float3 hitPos, float3 n, float3 v, float3 rd, float3 diffAlb, float3 F0,
                     float rough, bool pbr, float sss, uint shadedDepth, float waterPlane,
                     inout uint seed, inout uint proposalSeed, bool isotropic = false, bool connectMirrors = false) {
    Reservoir r = resEmpty();
    LightGridCell gridCell;
    int3 gridCellCoord;
    float3 gridLookup = hitPos;
    if (pc.lightGridCellAddr != 0) {
        // Stochastically blend across section boundaries; every cell keeps full global support.
        gridLookup += (float3(rndf(proposalSeed), rndf(proposalSeed), rndf(proposalSeed)) - 0.5)
                * worldPush.lightGridOrigin.w;
    }
    bool hasGridCell = findLightGridCell(gridLookup, gridCell, gridCellCoord);
    // No light section within the cell's reach (open daylight, far from any lamp): skip the candidate walk
    // and its shadow ray. M stays 0, so the next vertex keeps gathering emitters it hits directly (the
    // gate keys on whether RIS actually ran) 鈥?nothing is lost, only the far lights' variance stays.
    if (!hasGridCell) return r;
    uint fullCount = worldPush.risCandidates & 0xffffu;
    uint candidateCount = shadedDepth == 0u ? fullCount : max(1u, fullCount / SECONDARY_RIS_DIVISOR);
    // Deterministic proposal stratification: at M=8, six local + two global candidates.
    uint globalCandidateCount = max(1u, (candidateCount + 2u) / 4u);
    float localProbability = float(candidateCount - globalCandidateCount) / float(candidateCount);
    uint globalPhase = 0u;
    float mirrorWeight=0.0;
    uint mirrorSeed=seed^0x9e3779b9u;
    for (uint c = 0u; c < candidateCount; c++) {
        r.M += 1.0;
        uint li;
        globalPhase += globalCandidateCount;
        if (globalPhase < candidateCount) {
            selectLightGridSpanLight(gridCell, proposalSeed, li);
        } else {
            globalPhase -= candidateCount;
            selectGlobalLight(proposalSeed, li);
        }
        Light lg = ConstPtr<Light>(pc.lightBufAddr)[li];
        float3 halfU = lightHalfU(lg), halfV = lightHalfV(lg);
        float3 cuv = cross(halfU, halfV);
        float area = 4.0 * length(cuv);
        float3 lightNormal = normalize(cuv) * ((lg.section & 0x40000000u) != 0u ? -1.0 : 1.0);
        // Soft shadows: uniform point on the emitter rectangle ((s,t) in [-1,1]^2, pdf 1/area).
        float s = rndf(seed) * 2.0 - 1.0;
        float t = rndf(seed) * 2.0 - 1.0;
        float3 sp = lg.pos + worldPush.lightRebase.xyz + s * halfU + t * halfV;
        float3 rawLe = lightRawRadiance(lg);
        float3 le = lightShadedRadiance(lg, rawLe);
        float phat;
        float3 contribution = evalSampleContrib(sp, lightNormal, le, area, hitPos, n, v, rd, diffAlb, F0, rough, pbr, sss, phat, isotropic);
        float3 waterReflection = float3(0.0);
        if (waterPlane != NO_CAUSTIC_WATER && sp.y > waterPlane + 0.12) {
            float3 mirrored = waterMirrorPoint(sp, waterPlane);
            if (length(mirrored - hitPos) < REFLECT_CAUSTIC_RANGE) {
                float reflectionWeight;
                waterReflection = evalSampleContrib(mirrored, lightNormal * float3(1,-1,1),
                    le, area, hitPos, n, v, rd, diffAlb, F0, rough, false, 0.0, reflectionWeight);
                phat += reflectionWeight * 0.18;
            }
        }
        // A face pointing away from this receiver may still illuminate it
        // via a reflector. Sample before rejecting zero direct contribution.
        float pdf=max(proposalPdf(lg, area, rawLe, gridCell, gridCellCoord, localProbability),1.0e-20);
        if(connectMirrors) {
            float3 offset=sp-hitPos;
            float d2=dot(offset,offset);
            if(d2<64.0 && d2>.0004 && area>0.0 && (opticalCell((hitPos+sp)*.5)&8u)!=0u) {
                float target=luminance(le)*area/(d2+1.0);
                float weight=target/pdf;
                mirrorWeight+=weight;
                if(target>0.0 && rndf(mirrorSeed)*mirrorWeight<weight) {
                    r.mirrorPos=sp;
                    r.mirrorNormal=lightNormal;
                    r.mirrorFlux=le*(area/target);
                }
            }
        }
        if (phat <= 0.0) continue;
        float w = phat / pdf;
        r.wSum += w;
        if (rndf(seed) * r.wSum < w) {
            r.pos = sp;
            r.contribution = contribution;
            r.waterReflection = waterReflection;
            r.phat = phat;
        }
    }
    r.mirrorFlux*=mirrorWeight/max(1.0,r.M);
    r.W = r.phat > 0.0 ? (r.wSum / (r.M * r.phat)) : 0.0;
    return r;
}

// Recompute the survivor's contribution, cast ONE shadow ray from the sample's side of the surface, and
// return throughput-free radiance contrib*vis*W. No cloud shadow: block lights sit under the deck.
float3 shadeReservoir(Reservoir s, float3 hitPos, float3 n, float3 v, float3 rd, float3 diffAlb,
                      float3 F0, float rough, bool pbr, float sss, float waterPlane, bool isotropic = false) {
    gv_risStage = 1u;
    if (s.W <= 0.0 || s.phat <= 0.0) return float3(0.0, 0.0, 0.0);
    gv_risStage = 2u;
    float3 contrib = s.contribution;
    // Bias the origin to the sample's side first, then measure the ray from it, so the stop-short margin
    // can never let the ray reach the emitter's own face. Volumetric particles are excluded from
    // secondaryReceiverMask, so start directly at hitPos to avoid pushing into an adjacent ceiling/wall.
    float side = dot(n, s.pos - hitPos) >= 0.0 ? 1.0 : -1.0;
    float3 origin = isotropic ? hitPos : (hitPos + side * n * SURF_BIAS);
    float3 toL = s.pos - origin;
    float dist = length(toL);
    if (dist <= RAY_TMIN) return float3(0.0, 0.0, 0.0);
    float3 vis = visibilityMasked(origin, toL / dist, dist * 0.999, secondaryReceiverMask);
    if (!isotropic && dist < 8.0 && dist > .04 && !rc_update && (uint(worldPush.reflectorOrigin.w)&2u)!=0u
            && (worldPush.flags & FRAME_FLAG_GLASS_CAUSTICS)!=0u && (shadowGlassDepth.x>0.0 || !any(vis>0.0))) {
        float3 focused = glassLampVisibility(origin,toL/dist,dist,vis,secondaryReceiverMask);
        vis = lerp(focused,vis,smoothstep(5.5,8.0,dist));
    }
    gv_risStage = max(vis.x, max(vis.y, vis.z)) > 0.0 ? (max(contrib.x, max(contrib.y, contrib.z)) > 0.0 ? 5u : 4u) : 3u;
    if (pc.debugView == 26u && gv_risProbe && gv_risStage == 3u) {
        // What stopped it: a closest-hit query along the same ray (debug view only).
        Payload saved = payload;
        payload.hitT = -1.0;
        payloadSetTraceState(false, RAY_CONE_MIN_WIDTH, RAY_CONE_MIN_SPREAD);
        HitObject h = HitObject::TraceRay(topLevelAS, RAY_FLAG_NONE, secondaryReceiverMask, SBT_RADIANCE, SBT_STRIDE_BUCKET, 0u,
                makeRay(origin, RAY_TMIN, toL / dist, dist * 0.999), payload);
        HitObject::Invoke(topLevelAS, h, payload);
        float t = payload.hitT;
        bool emissive = t >= 0.0 && payloadEmission() > 0.0;
        payload = saved;
        gv_risBlock = t < 0.0 ? float3(0.7, 0.7, 1.0)               // lavender: only the shadow (any-hit) query saw a blocker
                : t < 0.05 ? float3(0.0, 0.2, 1.0)                  // deep blue: hit its own surface right at the start
                : (emissive || t > dist - 0.6) ? float3(0.1, 0.9, 0.2) // green: stopped on the lamp's own model/block
                : dist > 4.0 ? float3(0.0, 0.4, 0.45)                // dark teal: a lamp more than 4 blocks away, behind something
                : float3(0.0, 0.8, 0.8);                            // cyan: a nearby lamp (within 4 blocks) behind something
    }
    gv_risNan = (any(isnan(contrib)) || any(isinf(contrib)) ? 1u : 0u) | (any(isnan(vis)) || any(isinf(vis)) ? 2u : 0u)
            | (isnan(s.W) || isinf(s.W) ? 4u : 0u);
    float3 lit = contrib * vis;
    if(any(s.waterReflection > 0.0)) lit += s.waterReflection * reflectedWaterCaustic(hitPos,n,s.pos,waterPlane,secondaryReceiverMask);
    return lit * s.W;
}

#ifdef CAUSTICA_RESTIR_PT
static bool restirActive;
static bool restirReused;
static PathReservoir restirOutput;

bool restirSurface(Payload hit) {
    float2 material = unpackHalf2(hit.roughMetal);
    return (hit.emissiveColor & PAYLOAD_STATIC_TERRAIN) != 0u &&
           (hit.flags & PAYLOAD_MATERIAL_MASK) == MATERIAL_OPAQUE &&
           material.x >= 0.70 && material.y < 0.02 &&
           unpackHalf2(hit.emissionSss).y == 0.0;
}

bool restirFootprint(float3 receiver, float3 normal, float3 target, float3 targetNormal, float3 view) {
    float3 edge = target - receiver;
    float distance2 = dot(edge, edge);
    if (distance2 < 0.04) return false;
    float3 direction = edge * rsqrt(distance2);
    float pdf = max(dot(normal, direction), 0.0) * INV_PI;
    float geometry = pathGeometry(receiver, target, targetNormal);
    if (pdf <= 0.01 || geometry <= 0.0) return false;
    // Compare the projected first ray's footprint with the area sampled by the reconnection ray.
    float cameraDistance2 = dot(receiver, receiver);
    float primaryFootprint = cameraDistance2 * (4.0 * PI) / max(abs(dot(normal, view)), 0.1);
    return 1.0 >= 0.0125 * primaryFootprint * pdf * geometry;
}

uint restirTerrainMaterial(uint instance, uint geometry, uint primitive) {
    Section section = ConstPtr<Section>(pc.tableAddr)[instance];
    return terrainPrimitive(section.primAddr, primitive + section.triBase[geometry]).materialId;
}

bool restirVisible(float3 first, PathReservoir path) {
    float3 edge = path.endpoint.xyz - first;
    float distance = length(edge);
    const float tolerance = 0.004;
    // Treat cutouts and dielectric geometry as occluders and fall back to the ordinary path.
    RayQuery<RAY_FLAG_FORCE_OPAQUE> query;
    query.TraceRayInline(topLevelAS, RAY_FLAG_NONE, CULL_SECONDARY,
            makeRay(first + worldPush.camOffset, RAY_TMIN, edge / distance, distance + tolerance));
    while (query.Proceed()) {}
    if (query.CommittedStatus() != COMMITTED_TRIANGLE_HIT || abs(query.CommittedRayT() - distance) > tolerance) return false;
    uint instance = query.CommittedInstanceID();
    if ((instance & (ENTITY_BIT | PARTICLE_BIT)) != 0u) return false;
    return restirTerrainMaterial(instance, query.CommittedGeometryIndex(), query.CommittedPrimitiveIndex()) ==
            (path.sample.w >> 9u);
}

bool restirReconnect(float3 first, float3 normal, float3 view, bool sampledLights, inout uint random, out float3 radiance) {
    radiance = float3(0.0);
    if (worldPush.restirReadAddr == 0uL) return false;
    uint2 resolution = DispatchRaysDimensions().xy;
    uint2 pixel = DispatchRaysIndex().xy;
    // Trace a fresh suffix every other frame per pixel, even with valid history.
    if (((pixel.x + pixel.y + pc.frameIndex) & 1u) == 0u) return false;
    float3 prevFirst = first + worldPush.camDelta;
    float4 clip = mul(worldPush.prevViewProj, float4(prevFirst, 1.0));
    if (clip.w <= 0.0) return false;
    float2 projected = (clip.xy / clip.w * 0.5 + 0.5) * float2(resolution);
    if (any(projected < 0.0) || any(projected >= float2(resolution))) return false;

    int2 previous = int2(projected);
    // Use one angularly uniform spatial test alongside the temporal reprojection.
    float angle = 2.0 * PI * rndf(random);
    int2 offset = int2(round(float2(cos(angle), sin(angle)) * 3.0));
    ConstPtr<PathReservoir> history = ConstPtr<PathReservoir>(worldPush.restirReadAddr);
    PathSelection selection = (PathSelection)0;
    uint acceptedId = 0u;
    for (int i = 0; i < 2; ++i) {
        int2 tap = previous + i * offset;
        if (any(tap < 0) || any(tap >= int2(resolution))) continue;
        PathReservoir candidate = history[uint(tap.y) * resolution.x + uint(tap.x)];
        if (candidate.sample.z == 0u || candidate.sample.z == acceptedId ||
                ((pc.frameIndex - candidate.sample.w) & 255u) > 7u ||
                ((candidate.sample.w >> 8u) & 1u) != uint(sampledLights)) continue;
        float radius = clamp(length(first) * 0.012 + 0.07, 0.07, 0.45);
        if (length(prevFirst - candidate.receiver.xyz) > radius ||
                dot(normal, unpackPathNormal(candidate.sample.x)) < 0.96) continue;
        float3 endpoint = candidate.endpoint.xyz - worldPush.camDelta;
        float3 endpointNormal = unpackPathNormal(candidate.sample.y);
        if (!restirFootprint(first, normal, endpoint, endpointNormal, view)) continue;
        float3 oldDirection = normalize(candidate.endpoint.xyz - candidate.receiver.xyz);
        float3 direction = normalize(endpoint - first);
        if (dot(oldDirection, direction) < 0.97) continue;
        float geometry = pathGeometry(first, endpoint, endpointNormal);
        float jacobian = geometry / max(candidate.receiver.w, 1e-8);
        if (jacobian < 0.5 || jacobian > 2.0) continue;
        acceptedId = candidate.sample.z;
        candidate.receiver = float4(first, geometry);
        candidate.endpoint.xyz = endpoint;
        candidate.sample.x = packPathNormal(normal);
        float target = max(luminance(candidate.radiance.xyz), 1e-5) * max(dot(normal, direction), 0.0) * INV_PI;
        selectPath(selection, candidate, target, jacobian, rndf(random));
    }
    if (selection.count <= 0.0 || selection.target <= 0.0) return false;
    PathReservoir chosen = selection.path;
    float3 direction = normalize(chosen.endpoint.xyz - first);

    float invPdf = selection.weightSum / (selection.count * selection.target);
    float contribution = invPdf * max(dot(normal, direction), 0.0) * INV_PI;
    if (!isfinite(contribution) || contribution > 3.0 || !restirVisible(first, chosen)) return false;
    chosen.endpoint.w = invPdf;
    chosen.radiance.w = min(selection.count, 4.0);
    restirOutput = chosen;
    restirReused = true;
    radiance = chosen.radiance.xyz * contribution;
    return true;
}
#endif

float3 tracePath(float3 ro, float3 rd, float primaryConeSpread, inout uint seed) {
    secondaryReceiverMask=CULL_SECONDARY;
    firstPersonReceiver=false;
    gv_waterReflection = 0.0;
    pathCloudShadow=-1.0;
    float3 L = float3(0.0, 0.0, 0.0);
    float3 throughput = float3(1.0, 1.0, 1.0);
    float rayConeWidth = 0.0;
    float rayConeSpread = max(primaryConeSpread, RAY_CONE_MIN_SPREAD);
    int maxBounces = int(worldPush.maxBounces);
    int rrStart = 1;
    bool pbr = (worldPush.flags & 2u) != 0u; // GGX BRDF + material guides, else Lambertian fallback
    // Start submerged if the camera is in water so the first segment gets the right medium orientation
    // and absorption when the eye is underwater.
    bool inWater = (worldPush.flags & 1u) != 0u;
    // Current medium extinction. Defaults to the camera-biome tint (correct when the eye starts
    // submerged, before any water surface is hit); refreshed to the hit water body's tint on each crossing.
    float3 waterExt = waterExtinction(worldPush.waterParams.xyz);
    bool waterWaves = (worldPush.flags & 16u) != 0u; // animated wave-normal perturbation
    bool noRefraction = (worldPush.flags & FRAME_FLAG_NO_REFRACTION) != 0u;
    bool waterCaustics = waterWaves && (worldPush.flags & FRAME_FLAG_WATER_CAUSTICS) != 0u;
    // Sky-disc gate (see world.rmiss): the sun/moon disc is shown to the primary ray and to rays spawned
    // by a specular/dielectric bounce (mirror reflections + refractions of the sun/moon), but hidden from
    // diffuse-sampled continuation rays 鈥?those are already covered by the sun NEE, so the tiny disc
    // would be a double-counted firefly. Reset true on every specular/water bounce, false on a diffuse one.
    bool showCelestial = true;
    bool waterScatterDone=false;
    gv_farLod=false;
    gv_dbgLight=float3(0.0, 0.0, 0.0);
    gv_dbgGlass=float3(0.0, 0.0, 0.0); gv_dbgGlassSet=false; gv_dbgShadow=float3(0.0,0.0,0.0); gv_dbgShadowSet=false; gv_dbgRelief=float3(0.0,0.0,0.0); gv_dbgReliefSet=false; gv_contKind=0u; gv_contL=float3(0.0,0.0,0.0); gv_srcUnguided=0.0; gv_srcGuided=0.0; gv_srcUngListed=0.0; gv_srcUngNear=0.0; gv_srcSpec=0.0; gv_srcNoHint=0.0; gv_guideHints=0u; gv_risSeen=false; gv_risProbe=false; gv_risBlock=float3(0.0,0.8,0.8); gv_dbgSnow=float3(0.0,0.0,0.0); gv_dbgSnowSet=false;
    rc_count = 0u;
    rc_launchRough = 0.0;
    bool cacheOn = worldPush.cacheCapacity != 0u;
    gv_psr = false;
    gv_primaryValid = false;
    gv_overlayValid = false;
    gv_overlayPending = false;
    cameraThroughRain = false;
    gv_skyTransmittance = 0.0;
    gv_glassSky = false;
    bool cameraThroughGlass = false;
    // Air behind glass seen straight from the camera still gets its fog; only bounce 0 had it before,
    // so a window or stained glass showed the far side with no haze at all.
    bool fogLine = false;
    // Refraction continues the camera view, even when RR cannot unfold its guides. Do not reveal
    // the hidden camera owner's hollow body until this path actually reflects or scatters.
    bool cameraVisibilityPath = true;
    uint waterContinuationMask = 0u;
    bool waterBoundaryContinuation = false;
    bool pendingWaterAlbedo = false;
    float3 reflectedPathBase = float3(0.0, 0.0, 0.0);
    float reflectedPathCap = -1.0; // >=0: this path took a stochastic reflection of this weight
    throughTransmission = false;
    MirrorGuideTransform psrTransform=mirrorGuideIdentity();
    float3 psrTint=float3(1.0);
    int gvBounce = 0; // path vertex whose attributes feed the RR guides (1 behind a PSR mirror)
    bool glassSkyDone = false;
    // RIS emitter NEE: active when lights are published and the candidate count is non-zero.
    bool risOn = (worldPush.risCandidates & 0xffffu) > 0u && worldPush.lightCount > 0u && pc.lightBufAddr != 0;
    // Light mode (bit 16): only the first shaded surface resamples emitters; deeper ones gather on hits.
    int risMaxDepth = (worldPush.risCandidates >> 16u) != 0u ? 0 : int(RIS_MAX_DIFFUSE_DEPTH);
    // Independent light-proposal RNG (screen-coherent sharing made tile-shaped noise visible upstream).
    uint2 risPix = DispatchRaysIndex().xy;
    uint proposalSeed = risPix.x * 1973u + risPix.y * 9277u + 26699u ^ pc.frameIndex * 2654435761u ^ seed;
    proposalSeed = pcg(proposalSeed);
    // Surfaces SHADED so far, unlike `bounce`, which also counts glass/water interfaces: a wall behind a
    // pane is bounce 1 but shaded depth 0 鈥?visually primary, so it keeps full RIS.
    int diffuseDepth = 0;
    bool skipSunOnce = false; // the next surface's sun was already added without a random choice (reflectedDirect)
    float psrPrimarySpec = 0.0; // Fresnel of the dielectric the guides were unfolded through
    int internalGlassBounces = 0;
    // Unlisted emitters (including dynamic geometry) are discovered by BSDF
    // continuation. Carry focus only after a diffuse receiver, never to the
    // camera, and discard it at the next ordinary surface.
    float unlistedFocus=1.0;
    float opticalTravel=0.0;
    int clearInterfaces = 0; // unfolded glass/water faces so far: they spend bounces without shading anything
    // Rain veil sheets passed on this path. They are not vertices, so they never spend a bounce (see the
    // rain branch); this only bounds a pathological stack of them.
    int veilCrossings = 0;
    static const int MAX_RAIN_VEIL_CROSSINGS = 8;
    bool pathDiffuse = false; // left a diffuse lobe; diffuseDepth also counts mirrors, whose reflections must stay exact
    bool risRanPrev = false; // the previous shaded vertex resampled emitters, so direct hits on them are gated
#ifdef CAUSTICA_RESTIR_PT
    bool trackRestir = false;
    float3 restirDirect = float3(0.0);
    float3 restirThroughput = float3(0.0);
    uint restirSeed = seed ^ 0xd1b54a35u;
#endif
    for (int bounce = 0; bounce <= maxBounces; bounce++) {
        // A character's indirect ray must alpha-test its own hat/clothing shell. Force-opaque
        // made transparent head-layer texels absorb all skylight although albedo/normals were correct.
        preserveCharacterCutouts = bounce > 0
                && payloadMaterial() == MATERIAL_OPAQUE && (payload.flags & (8u | PAYLOAD_PRESERVE_CUTOUTS)) != 0u;
        afterDiffuse=pathDiffuse;
        heldSelfVertex = bounce == 0;
        primaryCamRay = bounce == 0 || cameraThroughRain || cameraThroughGlass;
        payload.hitT = -1.0;
        payloadSetTraceState(showCelestial, rayConeWidth, rayConeSpread);
        uint incomingCone=payload.rayCone;
        if(bounce==0 || cameraThroughRain || cameraThroughGlass) payload.flags |= PAYLOAD_CAMERA_MISS;
        if(inWater) payload.flags |= PAYLOAD_SUBMERGED_TRACE;
        bool recordWaterHit = bounce==1 && waterBoundaryContinuation && !throughTransmission && !gv_psr
                && (worldPush.flags & (2048u | 16384u)) == (2048u | 16384u) && !rc_update;
        if((bounce > gvBounce && !recordWaterHit) || rc_update) payload.flags |= PAYLOAD_SKIP_MOTION;
        bool viaGlass = cameraThroughGlass;
        bool fogSegment = bounce==0 || fogLine || cameraThroughRain;
        fogLine = false;
        cameraThroughRain = false;
        cameraThroughGlass = false;
        ser_hint = (bounce == 0 ? 0u : 2u) | (showCelestial ? 0u : 1u);
        // Visibility respects cutout and translucent coverage at every bounce. Geometry is double-sided.
        // Primary (bounce 0) is the camera ray (CULL_PRIMARY): sees particles but not the first-person
        // player. Bounce rays are secondary (CULL_SECONDARY): exclude particles, include the player.
        uint receiverMask = bounce == 0 ? CULL_PRIMARY
                : (cameraVisibilityPath ? CULL_HAND_WORLD | CULL_CAMERA_BODY | CULL_SPECULAR_PARTICLES
                    : (throughTransmission ? secondaryReceiverMask | CULL_SPECULAR_PARTICLES : secondaryReceiverMask));
        if (waterContinuationMask != 0u) receiverMask = waterContinuationMask;
        waterContinuationMask = 0u;
        throughTransmission = false;
        float receiverTmin = waterBoundaryContinuation ? WATER_BOUNDARY_TMIN : 0.0;
        HitObject receiverHit=traceRadianceReordered(receiverMask, ro, receiverTmin, rd, 10000.0);
        if (recordWaterHit) {
            gv_waterReflection = payload.hitT>0 && payloadMaterial()==MATERIAL_OPAQUE
                    && any(payload.motionPrev!=0.0) ? 0.0 : payload.hitT;
        }
        // Interface mode uses the surface for depth, normal and motion. The
        // actual transmitted ray already found the albedo beyond the water.
        if (pendingWaterAlbedo) {
            bool skyHit = payload.hitT < 0.0;
            uint kind = payloadMaterial();
            if (skyHit || kind != MATERIAL_WATER || bounce >= 3) {
                pendingWaterAlbedo = false;
                float3 transmittedSpec = float3(0.0);
                if (skyHit) {
                    gv_albedo = SKY_DIFF_ALBEDO;
                    transmittedSpec = SKY_SPEC_ALBEDO;
                } else if (kind == MATERIAL_OPAQUE) {
                    gv_albedo = pbr ? payload.albedo * (1.0 - saturate(payloadMetalness())) : payload.albedo;
                    if (pbr) {
                        float r = clamp(payloadRoughness(), MIN_ROUGH, 1.0);
                        transmittedSpec = rrSpecularAlbedo(payload.f0,r*r,saturate(dot(payload.normal,-rd)));
                    }
                }
                gv_specAlb = saturate(gv_specAlb + (1.0 - gv_specAlb) * transmittedSpec);
            }
        }
        // Rain veil on the camera's own line of sight, integrated in one any-hit pass up to the visible
        // surface instead of stopping at every streak and restarting behind it. Each streak adds
        // T*a*C and scales T by (1-a) with one C per frame, so the sum is C*(1-prod(1-a)) in any order.
        if (primaryCamRay && (worldPush.flags & RAIN_VEIL_FLAG) != 0u
                && (receiverMask & (CULL_PRIMARY | CULL_SPECULAR_PARTICLES)) != 0u) {
            float veilEnd = min(payload.hitT >= 0.0 ? payload.hitT : 10000.0, RAIN_VEIL_MAX_DISTANCE);
            float transmit = rainVeilTransmittance(ro, receiverTmin, rd, veilEnd, incomingCone,
                    0.15 * saturate(worldPush.mediumParams.y));
            if (transmit < 1.0) {
                L += throughput * (1.0 - transmit) * (activeLightRadiance * 0.001 + 0.002);
                throughput *= transmit;
            }
        }
        waterBoundaryContinuation = false;
        // Only the hand receiver excludes its camera-owner body. Once the path lands on
        // the world again, ordinary body shadows/GI are restored for that receiver.
        bool handHit = bounce==0 && payload.hitT>=0.0 && (payload.iorTransmission&FIRST_PERSON_RECEIVER)!=0u;
        if(bounce==0) firstPersonReceiver=handHit;
        if(bounce==0) {
            gv_primaryValid = payload.hitT >= 0.0;
            if (gv_primaryValid) gv_primaryCamRel = ro + rd * payload.hitT - worldPush.camOffset;
        }
        if(bounce==0 || gv_overlayPending) {
            gv_overlayPending = false;
            gv_overlayValid = payload.hitT >= 0.0;
            if (gv_overlayValid) gv_overlayCamRel = ro + rd * payload.hitT - worldPush.camOffset;
            gv_overlayBounce = bounce;
        }
        secondaryReceiverMask=handHit ? CULL_HAND_WORLD : CULL_SECONDARY;

#ifdef CAUSTICA_DH
        bool dhHit=false;
        float3 dhRadiance=bounce==0&&dhCandidate?dhScreenRadiance(dhCandidateColor,dhCandidateNormal):float3(0);
        if(bounce==0 && dhCandidate) {
            float dhDistance=dot(dhCandidatePosition-(ro-worldPush.camOffset),rd);
            dhHit=payload.hitT<0.0 || dhDistance<payload.hitT;
            // Partial DH coverage (silhouette edges against the sky, translucent LODs) picks LOD or background
            // with a threshold fixed per pixel. A fresh random draw every frame flipped far outlines between
            // building and sky each frame, which RR showed as edges flickering around distant skylines.
            if(dhHit && dhCandidateAlpha<1.0) {
                float2 px=float2(DispatchRaysIndex().xy);
                dhHit=frac(52.9829189*frac(dot(px,float2(.06711056,.00583715))))<dhCandidateAlpha;
            }
            if(dhHit)payload.hitT=dhDistance;
        }
        // First continuation only: cached far radiance terminates the path instead of spawning
        // another lighting/NEE tree over simplified LODs. Exact near-scene hits always win.
        if(bounce==1 && payload.hitT<0.0) {
            float distance,alpha;float3 color;
            if(dhSecondarySurface(ro,rd,10000.0,distance,color,alpha) && rndf(seed)<alpha) {
                dhHit=true;payload.hitT=distance;dhRadiance=dhScreenRadiance(color,-rd);
            }
        }
#endif
        // ITRP DiffuseTracer (Nether): a diffuse ray that travels through the open cavern gathers the
        // biome ambient, NetherLighting() * saturate(rayLength * 0.1 - 0.1).
        if (worldPush.environment.x == 1.0 && (worldPush.flags & 512u) != 0u && bounce > 0 && !showCelestial && !inWater) {
            float rayLength = payload.hitT >= 0.0 ? payload.hitT : 1024.0;
            L += throughput * worldPush.netherLighting.rgb * worldPush.dimensionControl.y * saturate(rayLength * 0.1 - 0.1);
        }
        float mediumDistance=payload.hitT>=0 ? payload.hitT : inWater?96.0:0.0;
        // An unfolded front face followed by a back face traverses solid
        // glass or ice. Air resumes after the back face. Never skip water.
        bool solidSegment = viaGlass && payload.hitT>=0.0 && payloadMaterial()==MATERIAL_GLASS
                && (payload.flags & PAYLOAD_STATIC_GLASS)!=0u && !payloadWaterEntering()
                && payloadIor()>1.001;
        if(inWater || (fogSegment && !solidSegment)) {
            bool scatter=inWater?!waterScatterDone:fogSegment;
            transportMedium(ro,rd,mediumDistance,inWater,scatter,waterExt,throughput,L,seed);
            if(!inWater && scatter)fogLayerTransport(ro,rd,payload.hitT>=0 ? payload.hitT : max(worldPush.waterLook3.x,64.0),throughput,L,seed);
            if(inWater)waterScatterDone=true;
        }
#ifdef CAUSTICA_DH
        if(dhHit) {
            if(bounce>0 && bounce==gvBounce) {
                // Far LOD seen in a PSR mirror: smooth unlit guide at the reflected point.
                gv_normal=-rd;gv_rough=1.0;gv_albedo=float3(.5);gv_specAlb=float3(0);
                gv_hitCamRel=ro+rd*payload.hitT-worldPush.camOffset;gv_motionHitCamRel=gv_hitCamRel;
                gv_motionUseRefracted=false;gv_motionObjDisp=float3(0);
            }
            if(bounce==0) {
                gv_farLod=true;
                gv_normal=dhCandidateNormal;gv_rough=1.0;
                gv_albedo=float3(.5);gv_specAlb=float3(0);
                gv_emission=0.0;gv_emissionSource=EMISSION_SOURCE_NONE;
                gv_hitCamRel=dhCandidatePosition;gv_motionHitCamRel=dhCandidatePosition;
                gv_motionUseRefracted=false;gv_motionObjDisp=float3(0);
            }
            // Cached scene-linear far radiance, with the existing path throughput/medium.
            // Never treat this already-lit color as diffuse albedo or add a second direct-light term.
            L+=throughput*dhRadiance;
            break;
        }
#endif
        // Debug view 10: what the first bounce ray hit, denoised like the image (sky / within 1 block / terrain).
        if (pc.debugView == 10u && bounce == 1) {
            L = payload.hitT < 0.0 ? float3(1.0, 1.0, 1.0) : payload.hitT < 1.0 ? float3(1.0, 0.1, 0.1) : float3(0.1, 0.8, 0.1);
            break;
        }
        if (payload.hitT < 0.0) {
            // world.rmiss writes sky radiance (gradient + sun/moon disc + stars) into payload.albedo. The
            // packed show-celestial flag decides whether this path segment may see the bright disc.
            float3 sky = payload.albedo;
            if (bounce == 0) gv_skyTransmittance = payload.f0.x;
            else if (viaGlass) {
                gv_skyTransmittance = payload.f0.x * saturate(dot(throughput, float3(0.2126, 0.7152, 0.0722)));
                gv_glassSky = true;
            }
            if (bounce == gvBounce) { // primary ray hit sky: guides describe "no surface"
                gv_normal = float3(0.0, 0.0, 0.0);
                // Flat mid-grey albedo guide for sky (NOT the bright sky radiance): demodulating DLSS-RR
                // by the huge sun-disc radiance rings/artifacts around the sun. A constant albedo keeps
                // the brightness in the lighting channel where RR resolves it cleanly.
                gv_albedo = SKY_DIFF_ALBEDO;
                gv_specAlb = SKY_SPEC_ALBEDO;
                gv_rough = 1.0;
                gv_emission = 0.0;
                gv_emissionSource = EMISSION_SOURCE_NONE;
                gv_hitCamRel = rd * 1.0e6; // sky at infinity: only rotation parallax (-> large far depth)
                gv_motionHitCamRel = gv_hitCamRel;
                gv_motionUseRefracted = false;
                gv_motionObjDisp = float3(0.0, 0.0, 0.0); // sky is static
            }
            L += throughput * sky; // escaped to sky
            break;
        }

        float launchRough = rc_launchRough; // set by the GGX lobe below; every other continuation is mirror-like
        rc_launchRough = 0.0;
        float3 n = payload.normal; // oriented toward the incoming ray by the closest-hit
        float3 hitPos = ro + rd * payload.hitT;
        float onEmitter = 1.0;
        if(unlistedFocus!=1.0) {
            opticalTravel+=payload.hitT;
            if(!risOn || (payload.flags&PAYLOAD_EMITTER_IN_LIST)==0u)
                onEmitter=lerp(unlistedFocus,1.0,smoothstep(5.5,8.0,opticalTravel));
            if(payloadMaterial()!=MATERIAL_GLASS || opticalTravel>=8.0) unlistedFocus=1.0;
        }
        float segT = payload.hitT; // view 32: length of the segment that reached this vertex
        rayConeWidth = max(rayConeWidth + rayConeSpread * max(payload.hitT, 0.0), RAY_CONE_MIN_WIDTH);
        uint material = payloadMaterial();
        if (bounce == 0) {
            gv_emission = payloadEmission();
            gv_emissionSource = payloadEmissionSource();
        }

        // Real dielectric entry/exit; the geometric boundary normal is independent of normal mapping.
        if (material == MATERIAL_GLASS) {
            if ((payload.emissiveColor & PAYLOAD_EMISSION_COLOR_VALID) != 0u && !(risRanPrev && !showCelestial
                    && (payload.flags & PAYLOAD_EMITTER_IN_LIST) != 0u)) {
                L += throughput * onEmitter * payloadEmissionColor() * payloadEmission() * EMISSIVE_STRENGTH * worldPush.visualLight.x;
            }
            float3 tint=glassBoundaryTransmission(payload.albedo,payloadTransmission());
            float materialIor=max(payloadIor(),1.0e-3);
            bool entering=payloadWaterEntering();
            float etaI=entering?1.0:materialIor,etaT=entering?materialIor:1.0;
            float eta=etaI/etaT;
            float cosI=clamp(dot(-rd,n),0.0,1.0);
            float F=noRefraction ? ((!entering || (afterDiffuse && bounce > 0)) ? 0.0 : fresnelDielectric(cosI,1.0,materialIor)) : fresnelDielectric(cosI,etaI,etaT);
            // First-person held glass moves with the camera: bending the view through it changed what
            // its edges showed every frame, which RR could not track and flickered. Its surface keeps
            // the real Fresnel reflection; the view passes straight through (see unfold below).
            bool heldGlass=(payload.iorTransmission&FIRST_PERSON_RECEIVER)!=0u;
            bool staticGlass=(payload.flags & PAYLOAD_STATIC_GLASS)!=0u;
            // Block glass refracts at its flat geometric face: a slab's entry and exit bend cancel, so the
            // world behind stays sharp. Bending at the normal-mapped normal turned resource-pack glass bumps
            // into a smeared, blotchy view through every pane; the surface reflection keeps the normal map.
            float3 refractNormal=staticGlass && dot(payload.f0,payload.f0)>0.25?normalize(payload.f0):n;
            float3 transmitted=(heldGlass || noRefraction)?rd:refract(rd,refractNormal,eta);
            // A side wall at supercritical incidence is a perfect internal
            // mirror. Let the ray find the far end of the actual voxel or pane.
            // Retain a bounded escape for malformed, unclosed or trapped volumes.
            bool totalInternal=dot(transmitted,transmitted)<1.0e-12;
            bool glassTir=totalInternal && staticGlass && !entering && !heldGlass && !noRefraction;
            if (glassTir) {
                if (internalGlassBounces < 4 && bounce==gvBounce && !rc_update) {
                    ++internalGlassBounces;
                    ++maxBounces;
                    ++rrStart;
                } else {
                    transmitted=rd; F=0.0; eta=1.0; totalInternal=false;
                }
            }
            bool reflected=totalInternal;
            // A per-pixel reflect/refract coin flip at 1 spp flips the RR guides between two
            // unrelated surfaces, which DLSS-RR shows as crawling noise on glass. Outside cache
            // updates, follow transmission weighted by (1-F) and add the reflected sky once per path.
            bool deterministic=!totalInternal && !rc_update;
            // Reflections off: no reflection ray, and the pane passes the light it would have reflected.
            uint glassReflection=(worldPush.flags >> FRAME_GLASS_REFLECTION_SHIFT) & 3u;
            if(glassReflection==0u && deterministic)F=0.0;
            float3 glassSky=float3(0.0);
            bool glassHitSurface=false; // the reflection hit geometry: a path is chosen instead of adding sky
            // A block's normal map would scatter a mirror reflection into per-texel shards; keep a trace of it for the sheen.
            float3 glassMirror=reflect(rd,staticGlass?normalize(lerp(refractNormal,n,0.15)):n);
            if(pc.debugView==18u)glassSkyDone=true; // A/B: glass reflects nothing
            if(deterministic && !glassSkyDone && F>1.0e-4) { // eta=1 mob veils reflect nothing
                glassSkyDone=true;
                float3 glassDirect=float3(0.0);
                bool glassShaded=false;
                if(glassReflection==2u && staticGlass && !afterDiffuse && !heldGlass) {
                    glassSky=glassMirrorRadiance(hitPos+n*SURF_BIAS,glassMirror,rayConeWidth,rayConeSpread,seed);
                    // Both faces of the slab reflect: 2F/(1+F). Only the entry face traces, so it carries the second
                    // one; the exit face already loses its own F from the view through.
                    if(entering)glassSky*=2.0/(1.0+F);
                } else if(F>=0.06 && !afterDiffuse && !heldGlass) {
                    glassHitSurface=!reflectedDirect(hitPos+n*SURF_BIAS,glassMirror,seed,glassDirect,glassShaded);
                    if(!glassHitSurface)glassSky=glassDirect;
                    else if(glassShaded)L+=throughput*F*glassDirect;
                } else glassHitSurface=!reflectedSky(hitPos+n*SURF_BIAS,glassMirror,secondaryReceiverMask,RAY_TMIN,glassSky);
                if(glassHitSurface) {
                    // Reflected geometry at a steep view is too faint to see but its samples read as grain, so it fades
                    // out. Above that a low floor on the chance: each reflected pixel loses the view through the pane.
                    // Held glass reflects nothing anyone can make out, so it never takes a reflected path.
                    float reflectWeight=heldGlass?0.0:F*smoothstep(0.10,0.25,F);
                    // A per-pixel reflect/transmit choice here is the grain on grazing panes against a dark background.
                    // Transmit only: the reflected surface's sun and glow were added above; its bounce light is
                    // approximated by keeping half the reflected energy on the view through (same room, similar light).
                    // Debug view 17 restores the old stochastic choice for A/B.
                    float reflectChance=pc.debugView==17u && reflectWeight>0.0?max(reflectWeight,0.06):0.0;
                    reflected=reflectChance>0.0 && glassFresnelSample(DispatchRaysIndex().xy+uint2(0x9E3779B9u,0u),glassSampleOrdinal)<reflectChance;
                    if(reflectChance>0.0) throughput*=reflected?reflectWeight/reflectChance:(1.0-F)/(1.0-reflectChance);
                    else throughput*=1.0-0.5*F;
                    if(reflected) { reflectedPathBase=L; reflectedPathCap=reflectWeight/reflectChance; skipSunOnce=glassShaded; }
                }
            }
            if(primaryCamRay && !gv_dbgGlassSet) {
                gv_dbgGlassSet=true;
                gv_dbgGlass=!staticGlass && !heldGlass ? float3(1.0,0.0,1.0)
                    : float3(reflected?1.0:0.0, saturate(F), glassSkyDone ? (glassHitSurface?0.35:1.0) : 0.0);
            }
            if(!totalInternal && !deterministic) {
                float choice=rndf(seed); // keep the downstream path's RNG sequence unchanged
                // Use a separate low-discrepancy Fresnel stream at every glass
                // boundary, including held glass. A wall of panes otherwise
                // falls back to white-noise choices after its first interface.
                // Keep the regular RNG draw above so the rest of the path keeps
                // its existing sequence and its unbiased branch probabilities.
                if(!rc_update) {
                    uint b=uint(bounce);
                    uint2 streamPixel=DispatchRaysIndex().xy
                            +uint2(b*0x9E3779B9u,b*0x85EBCA6Bu);
                    choice=glassFresnelSample(streamPixel,glassSampleOrdinal);
                }
                reflected=choice<F;
            }
            float3 boundaryNormal=dot(payload.f0,payload.f0)>0.25?normalize(payload.f0):n;
            bool guidePrefix=bounce==gvBounce;
            // Block glass always transmits along its flat face (see refractNormal), so the world behind it is a
            // sharp image whatever roughness a resource pack assigns. Any roughness test here only decided whether
            // RR denoised the pane as an opaque surface, which smeared everything behind clear and stained glass.
            bool clearGlass=staticGlass || payloadRoughness()<=0.15
                    || min(payload.albedo.x,min(payload.albedo.y,payload.albedo.z))>=0.995;
            // Flat block-derived glass supplies the visible continuation's guides, including entity
            // motion behind it. Use the existing bounded slab continuation; no extra guide ray is needed.
            // A mob veil (eta=1, see world.rchit.slang) does not bend the ray, so the surface behind it
            // keeps its own position and motion: hand RR those guides, as for static glass, instead of
            // the flat veil, which made the slime core a blurred texture.
            bool mobVeil=abs(materialIor-1.0)<1.0e-3;
            bool unfold=guidePrefix && bounce<maxBounces
                    && !(glassHitSurface && reflected) // a one-off reflected sample must not take over the guides
                    && (heldGlass || (!firstPersonReceiver && (mobVeil || (clearGlass && staticGlass))));
            if(guidePrefix) {
                // RR guide only: a perfect mirror tells RR to keep every high-frequency sample, grain included.
                gv_normal=n;gv_rough=clamp(payloadRoughness(),0.12,1.0);
                gv_specAlb=float3(F);gv_albedo=tint;
                gv_hitCamRel=hitPos-worldPush.camOffset;gv_motionHitCamRel=gv_hitCamRel;
                gv_motionUseRefracted=false;gv_motionObjDisp=payload.motionPrev;
            }
            if(reflected) {
                cameraVisibilityPath=false;
                if(unfold)mirrorGuideAppend(psrTransform,hitPos-worldPush.camOffset,n);
                rd=glassHitSurface ? glassMirror : reflect(rd,glassTir ? boundaryNormal : n);
                ro=hitPos + boundaryNormal*(glassTir ? GLASS_TRANSMIT_BIAS : SURF_BIAS);
                if (glassTir) throughTransmission=true;
            } else {
                float3 nextDir=normalize(transmitted);
                // The RR guide must follow the ray actually traced: block glass bends at its flat face, so the
                // virtual image is built from that same normal. Building it from the bumped normal made the
                // guide disagree with the image, and RR smeared history into noise crawling across the pane.
                if(unfold && !noRefraction)unfold=mirrorGuideAppendTransmission(psrTransform,hitPos-worldPush.camOffset,
                        refractNormal,heldGlass?1.0:eta,abs(dot(-rd,refractNormal)),abs(dot(nextDir,refractNormal)));
                if(deterministic && !glassHitSurface) { L+=throughput*F*glassSky;throughput*=1.0-F; }
                // Paired boundaries reproduce one slab tint instead of squaring it. Radiance eta^2
                // factors cancel across a parallel entry/exit pair.
                throughput*=tint*((heldGlass || noRefraction)?1.0:eta*eta);
                if(afterDiffuse && !rc_update && !heldGlass && entering && staticGlass && materialIor>1.001
                        && (worldPush.flags&FRAME_FLAG_GLASS_CAUSTICS)!=0u && payload.hitT<8.0) {
                    opticalTravel=payload.hitT;
                    // Reuse the same apparent solid angle as a one-block slab.
                    float thickness=min(1.7,1.0/max(.01,abs(dot(nextDir,refractNormal))));
                    unlistedFocus=glassEmitterFocus(rd,payload.hitT+thickness+1.0,
                            float3(payload.hitT,payload.hitT+thickness,materialIor),refractNormal);
                }
                throughTransmission=true;
                fogLine=fogSegment && !heldGlass && !reflected;
                // Straight through clear glass from the camera: the overlay depth moves on to what lies behind.
                if(fogLine && gv_overlayValid && bounce==gv_overlayBounce) gv_overlayPending=true;
                // Still on the camera's straight line of sight (clear static glass, unfolded guides).
                cameraThroughGlass=unfold && clearGlass && !heldGlass && !mobVeil && (bounce==0 || viaGlass);
                if(unfold) {
                    psrTint*=tint; psrPrimarySpec=max(psrPrimarySpec,F);
                    // A pane is two faces: without this the floor behind it was at bounce 2, where roulette cuts hard and
                    // indirect light ends early, which read as grain and a darker room than the same view without glass.
                    if(clearInterfaces<4) { clearInterfaces++; maxBounces+=1; rrStart+=1; }
                }
                rd=nextDir;ro=hitPos-boundaryNormal*GLASS_TRANSMIT_BIAS;
            }
            if(unfold) { gv_psr=true;gvBounce=bounce+1; }
            // Behind a diffuse vertex the sun already came through its shadow ray, which is tinted by glass.
            // Showing the disc again counts it twice, as lone white pixels in any room with a window.
            showCelestial=!pathDiffuse;
            if(bounce>=rrStart && !unfold) {
                float q=clamp(max(throughput.r,max(throughput.g,throughput.b)),0.02,1.0);
                if(rndf(seed)>q)break;
                throughput/=q;
            }
            continue;
        }

        // Particles (material == 2): camera-facing receiver billboard. The instance mask keeps particles
        // off secondary rays, so this only fires at bounce 0; they receive direct light and one diffuse
        // path continuation into the scene, but never appear in shadows/reflections/GI or emit radiance.
        if (material == MATERIAL_PARTICLE && payload.f0.x < -0.5) {
            // ITRP-style rain veil: color = mix(color, rainColor,
            // saturate(mask * 0.15 * wetness * RAIN_VISIBILITY)), rainColor ~ (skylight + 0.1 sunlight)
            // * 0.01 - a faint dark veil, not a lit sprite. The ray continues to the surface behind,
            // which keeps the camera's guides and primary-surface quality.
            if (!primaryCamRay) {
                // Reflections, glass and water paths see straight through rain. Shading the veil there put
                // bright rain streaks onto every smooth surface it was reflected in, and each one also
                // spent a path vertex. Skip it: no light, no bounce, no guide, no depth.
                ro = hitPos + rd * SURF_BIAS;
                if (++veilCrossings > MAX_RAIN_VEIL_CROSSINGS) break;
                continue;
            }
            float a = saturate(payload.f0.y * 0.15 * saturate(worldPush.mediumParams.y));
            L += throughput * a * (activeLightRadiance * 0.001 + 0.002);
            throughput *= 1.0 - a;
            ro = hitPos + rd * SURF_BIAS;
            cameraThroughRain = bounce == 0;
            // The veil is NOT a path vertex: step over it without advancing the bounce index, so the surface
            // behind is shaded at exactly the depth it would have with no rain. Advancing (the old
            // maxBounces += 1) made every bounce==0 rule fire on a bounce==1 surface - roulette floor 0.75
            // dropping to 0.02, the radiance cache taking over, relief/depth/held-light/volume/DH branches
            // skipped, receiver mask and RR guides taken from the wrong path - which read as rain-streak
            // shaped bright speckle on every surface facing the camera. Bounded, because a ray can cross
            // several veil layers; past the cap the veil falls back to occupying a bounce (old behaviour),
            // which cannot loop.
            if (veilCrossings < MAX_RAIN_VEIL_CROSSINGS) {
                veilCrossings++;
                bounce--; // the for-loop increment restores the same depth for the next hit
            } else if (bounce >= maxBounces) {
                break;
            }
            gvBounce = bounce + 1; // the vertex feeding the guides is the one the next iteration runs at
            continue;
        }
        if (material == MATERIAL_PARTICLE) {
            float3 albedo = payload.albedo;
            float particleEmission=payloadEmission();
            if(particleEmission>0.0)L+=throughput*albedo*particleEmission*EMISSIVE_STRENGTH*worldPush.visualLight.x;
            if (bounce == gvBounce) { // a particle seen in a mirror must not replace the mirror's guides
            gv_normal = n;
            gv_albedo = albedo; // RR demodulation target = the particle texel (keeps it sharp)
            gv_specAlb = float3(0.0, 0.0, 0.0);
            gv_rough = 1.0;
            gv_hitCamRel = hitPos - worldPush.camOffset;
            gv_motionHitCamRel = gv_hitCamRel;
            gv_motionUseRefracted = false;
            gv_motionObjDisp = payload.motionPrev; // per-particle MV: de-ghost moving particles
            if (pc.debugView == 21u && !gv_dbgSnowSet) {
                gv_dbgSnowSet = true;
                float moving = dot(payload.motionPrev, payload.motionPrev) > 1.0e-10 ? 1.0 : 0.35;
                gv_dbgSnow = (payload.f0.z > 0.5 ? float3(1.0, 0.15, 0.1) : payload.f0.x < -0.5 ? float3(0.1, 0.3, 1.0)
                        : float3(0.15, 1.0, 0.2)) * moving;
            }
            }

            float3 lightDir = worldPush.lightDir.xyz;
            float lightHalfAngle = worldPush.lightDir.w;
            if (lightHalfAngle > 0.0) {
                lightDir = sampleSquare(lightDir, lightHalfAngle, seed);
            }
            // Billboards are effectively two-sided receivers. Bias from the side facing the light; shadow
            // rays exclude particles anyway, but this keeps the origin sane when the light is behind the
            // camera side.
            float signedNdl = dot(n, lightDir);
            // Weather snow columns are vertical sheets turned toward the camera, so |N.L| swung with the
            // view direction: blown-out white facing the sun, dark grey side-on. A snowfall is a volume of
            // tumbling flakes; light it with the mean |cos| of random orientations instead.
            const bool weatherSnow = payload.f0.z > 0.5;
            const bool volumetricParticle = payload.f0.y > 0.5;
            float ndl = weatherSnow ? 0.5 : (volumetricParticle ? 0.25 : abs(signedNdl));
            if (ndl > 0.0) {
                float3 shadowOrigin = volumetricParticle ? hitPos : (hitPos + (signedNdl >= 0.0 ? n : -n) * SURF_BIAS);
                float3 vis = visibility(shadowOrigin, lightDir, 10000.0);
                if (max(vis.r, max(vis.g, vis.b)) > 0.0) {
                    L += throughput * albedo * INV_PI * activeLightRadiance * ndl * vis;
                }
            }

            // Block lights (light sampling on): the surfaces around a particle take their torch/lamp light from RIS,
            // so a particle without it stayed black among them and flashed whenever its one diffuse ray happened onto
            // a lamp. Sample the same lights here, from the camera side of the billboard, and gate the hits after it.
            bool particleRis = false;
            if (risOn && diffuseDepth <= risMaxDepth && !weatherSnow) {
                float3 pn = dot(n, rd) <= 0.0 ? n : -n;
                Reservoir pr = risInitial(hitPos, pn, -rd, rd, albedo, float3(0.0, 0.0, 0.0), 1.0, false, 0.0,
                        uint(diffuseDepth), NO_CAUSTIC_WATER, seed, proposalSeed, volumetricParticle);
                if (pr.M > 0.0) {
                    float3 pc0 = throughput * shadeReservoir(pr, hitPos, pn, -rd, rd, albedo, float3(0.0, 0.0, 0.0), 1.0, false, 0.0, NO_CAUSTIC_WATER, volumetricParticle);
                    if (!any(isnan(pc0)) && !any(isinf(pc0))) L += pc0;
                    particleRis = true;
                }
                diffuseDepth++;
            }
            risRanPrev = particleRis;
            if (bounce >= maxBounces) {
                break;
            }
            L+=throughput*heldLighting(hitPos,n,-rd,albedo,float3(0,0,0),1.0,false,float2(1,1),inWater,waterExt,NO_CAUSTIC_WATER,seed,volumetricParticle);
            throughput *= albedo;
            // Volumetric smoke/cloud particles scatter isotropically over the full sphere and start from hitPos
            // (particles are excluded from secondaryReceiverMask), avoiding ceiling/wall self-occlusion.
            if (volumetricParticle) {
                ro = hitPos;
                rd = uniformSphereDir(seed);
            } else {
                // Snow gathers sky light from above. Following the camera-facing sheet sent its rays back
                // toward the viewer, onto ice and water, which flickered beside frozen rivers.
                float3 continueN = weatherSnow ? float3(0.0, 1.0, 0.0) : n;
                ro = hitPos + continueN * SURF_BIAS;
                rd = cosineDir(continueN, seed);
            }
            rayConeSpread = max(rayConeSpread, RAY_CONE_DIFFUSE_SPREAD);
            showCelestial = false; pathDiffuse = true; // diffuse receiver: direct sun/moon was handled by NEE above
            continue;
        }

        // Water: smooth dielectric interface. Choose reflection or refraction stochastically by the
        // Fresnel reflectance F 鈥?sampling by F leaves the throughput unchanged (lossless interface), so
        // there is no diffuse albedo multiply and no sun NEE here (the surface is specular). On
        // transmission, the new medium is read from this hit's face orientation (payloadWaterEntering),
        // not toggled 鈥?see PAYLOAD_WATER_ENTERING. The bounce cap bounds stacked refractions.
        if (material == MATERIAL_WATER) {
            float materialIor = max(payloadIor(), 1.0e-3);
            float transmission = clamp(payloadTransmission(), 0.0, 1.0);
            // The primary-water guide traces another radiance ray through the global payload. Preserve
            // this interface's orientation before that nested trace overwrites payload.flags.
            bool materialEntering = payloadWaterEntering();
            // Ripple the (near-flat) surface normal before any Fresnel/guide use 鈫?glints, broken
            // reflections, wobbling refraction. This water body's biome tint (carried in payload.albedo
            // for water hits) sets the absorption applied to the next submerged segment.
            float3 waterPlaneNormal = n;
            if (waterWaves) {
                // World-stable wave domain: rebased hit XZ + the pushed anchor (terrain origin mod 4096)
                // reconstructs a world-pinned coordinate that survives the per-move terrain rebase.
                n = applyWaterWaves(n, hitPos.xz + worldPush.waterAnchor.xy, worldPush.waterParams.w,(payload.flags&PAYLOAD_RAIN_EXPOSED)!=0u?worldPush.mediumParams.y:0.0);
                // A far, grazing pixel covers many waves, so its average normal is nearly flat. Full per-sample slopes
                // there tipped grazing reflections below the horizon and the far water under the fog went black.
                float footprint=rayConeWidth/max(abs(rd.y),.02);
                n=normalize(lerp(waterPlaneNormal,n,1.0/(1.0+footprint/1.5)));
            }
            waterExt = waterExtinction(payload.albedo);
            L+=throughput*heldLighting(hitPos,n,-rd,float3(0,0,0),float3(.02,.02,.02),
                    max(payloadRoughness(),MIN_ROUGH),true,float2(1,1),inWater,waterExt,NO_CAUSTIC_WATER,seed);
            float cosI = clamp(dot(-rd, n), 0.0, 1.0);
            // Seen steeply, water shows mainly what lies under it, and that moves differently from the surface when the
            // camera moves. Surface guides made RR reproject the floor with the surface and smear it. As for clear glass,
            // the floor's virtual image supplies the guides. Decided on the flat plane so ripples cannot make it flicker.
            float etaI = inWater ? materialIor : 1.0;
            float etaT = inWater ? 1.0 : materialIor;
            float waterEtaRatio = noRefraction ? 1.0 : etaI / etaT;
            float waterPlaneCos = abs(dot(-rd, waterPlaneNormal));
            float waterPlaneSin2 = noRefraction ? 0.0 : waterEtaRatio * waterEtaRatio * (1.0 - waterPlaneCos * waterPlaneCos);
            bool waterGuidePrefix = bounce == gvBounce && !rc_update && !firstPersonReceiver
                    && (worldPush.flags & FRAME_FLAG_MIRROR_PSR) != 0u && waterPlaneSin2 < 1.0;
            float fresnelEtaI = (noRefraction && inWater) ? 1.0 : etaI;
            float fresnelEtaT = (noRefraction && inWater) ? materialIor : etaT;
            float waterPlaneF = waterGuidePrefix ? fresnelDielectric(waterPlaneCos, fresnelEtaI, fresnelEtaT) : 1.0;
            bool extendWaterTransport = bounce < maxBounces && waterPlaneF < 0.08;
            float F = fresnelDielectric(cosI, fresnelEtaI, fresnelEtaT);
            // In transmission-dominant views, add escaping sky exactly and sample geometry
            // reflections with compensated Fresnel weights. Reflection-dominant views keep
            // the ordinary dielectric path. Guide selection is independent of that random choice.
            bool waterSplit = bounce == gvBounce && !rc_update && F < 0.5;
            bool hideWaterSelf = cameraVisibilityPath && (lookSwitches(worldPush.torchControl.w) & 8u) != 0u;
            bool showWaterBody = cameraVisibilityPath && !hideWaterSelf && !firstPersonReceiver;
            uint reflectionMask = showWaterBody ? CULL_HAND_WORLD | CULL_WATER_BODY
                    : (hideWaterSelf ? CULL_HAND_WORLD : secondaryReceiverMask);
            bool reflectNow;
            if (waterSplit) {
                // Escaping reflections add the sky exactly; ones that hit geometry follow a real path.
                float3 waterSky;
                // Sky is analytic; geometry uses its complete sampled path. An angular cutoff
                // on direct light and fading geometry below F=0.25 drew rings across cave pools.
                // The visibility-only probe also avoids shading a hit that would be traced again.
                // Inside water, reflection stays submerged. Follow the actual sampled
                // path with its absorption instead of first probing for unattenuated sky.
                waterSky = float3(0.0);
                bool waterMiss = !inWater && reflectedSky(hitPos + waterPlaneNormal * WATER_BOUNDARY_BIAS, reflect(rd, n),
                        reflectionMask, WATER_BOUNDARY_TMIN, waterSky,
                        bounce==0 && (worldPush.flags & (2048u | 16384u | FRAME_FLAG_MIRROR_PSR)) == (2048u | 16384u)
                        && payloadRoughness() <= 0.5);
                if (waterMiss) {
                    L += throughput * F * waterSky;
                    throughput *= 1.0 - F;
                    reflectNow = false;
                } else {
                    // A low sampling floor bounds variance without dropping faint reflections.
                    // Both branches retain their Fresnel/probability compensation.
                    float reflectWeight = F;
                    float reflectChance = reflectWeight > 0.0 ? max(reflectWeight, 0.10) : 0.0;
                    reflectNow = reflectChance > 0.0 && glassFresnelSample(DispatchRaysIndex().xy + uint2(0u, 0x85EBCA6Bu), glassSampleOrdinal) < reflectChance;
                    throughput *= reflectNow ? reflectWeight / reflectChance : (1.0 - F) / (1.0 - reflectChance);
                    if (reflectNow) { reflectedPathBase = L; reflectedPathCap = reflectWeight / reflectChance; skipSunOnce = false; }
                }
            } else {
                // Nearly all reflection (far grazing water, close to total reflection): always follow it, so the pixel
                // keeps one set of guides instead of alternating with the little light that refracts.
                bool waterMirror = F >= 0.9 && bounce == gvBounce && !rc_update;
                reflectNow = waterMirror || rndf(seed) < F;
                if (waterMirror) throughput *= F;
            }
            // The camera's water reflection crosses the same air: give it the camera's fog/haze too. Without it
            // the fog band hid the far shore but its mirror image in the water stayed sharp and clear.
            if (reflectNow && bounce == gvBounce) fogLine = fogSegment;
            // RR guides follow a deterministic ray, independent of the sampled Fresnel branch.
            if (bounce == gvBounce && !rc_update) {
                gv_normal = n;
                // RR guide only: a perfect mirror tells RR to keep every high-frequency sample, grain included.
                // Water is a smooth dielectric, but its block-material roughness leaked into this guide whenever
                // the wet film was not at full strength (world.rchit: max(surface.roughness, wet*0.12)). Above
                // 0.5 specularReflectionMotion() returns the primary surface motion instead of the reflection's,
                // so RR reprojected the mirror image like diffuse light and the reflection smeared. The wave
                // field already tilts the normal per pixel, so the lobe itself is the 0.12 floor.
                gv_rough = clamp(payloadRoughness(), 0.12, 1.0);
                gv_hitCamRel = hitPos - worldPush.camOffset; // depth + reflection start at the water surface
                if (noRefraction) {
                    gv_motionHitCamRel = gv_hitCamRel;
                    gv_motionUseRefracted = false;
                    gv_motionObjDisp = float3(0.0, 0.0, 0.0);
                    float waterF0 = (materialIor - 1.0) / (materialIor + 1.0);
                    waterF0 *= waterF0;
                    float3 waterSpec = rrSpecularAlbedo(float3(waterF0, waterF0, waterF0), gv_rough * gv_rough, cosI);
                    gv_albedo = float3(0.0, 0.0, 0.0);
                    gv_specAlb = waterSpec;
                    // 引导必须与随机的菲涅尔分支无关：反射/透射像素统一用同一条补查路径，
                    // 否则相邻像素的 depth/normal/rough/MV 来源不同，RR 会糊屏并出现硬块。
                    if (waterGuidePrefix && waterPlaneF < 0.5) {
                        float3 refractedAlbedo, refractedSpecAlbedo, refractedNormal;
                        float refractedRoughness;
                        refractedGuideHit(hitPos, rd, waterPlaneNormal, waterPlaneNormal, inWater, materialIor, cameraVisibilityPath, showWaterBody && materialEntering, rayConeWidth, rayConeSpread,
                                gv_motionHitCamRel, gv_motionObjDisp,
                                gv_motionUseRefracted, refractedAlbedo, refractedSpecAlbedo, refractedNormal, refractedRoughness);
                        gv_albedo = refractedAlbedo;
                        gv_specAlb = saturate(waterSpec + (1.0 - waterSpec) * refractedSpecAlbedo);
                        if (gv_motionUseRefracted) {
                            gv_hitCamRel = gv_motionHitCamRel;
                            gv_normal = refractedNormal;
                            gv_rough = refractedRoughness;
                            gv_specAlb = refractedSpecAlbedo;
                            gv_motionUseRefracted = false;
                            psrPrimarySpec = max(psrPrimarySpec, waterPlaneF);
                            gv_psr = true;
                        }
                    }
                } else if (bounce == 0 && !reflectNow && !waterGuidePrefix && bounce < maxBounces) {
                    // Without virtual plane replacement both rays have identical refraction.
                    // Keep the separate deterministic guide for reflected samples and PSR.
                    float f0 = (materialIor - 1.0) / (materialIor + 1.0);
                    gv_specAlb = rrSpecularAlbedo(float3(f0*f0),gv_rough*gv_rough,cosI);
                    gv_albedo = float3(0.0);
                    gv_motionHitCamRel = gv_hitCamRel;
                    gv_motionObjDisp = float3(0.0);
                    gv_motionUseRefracted = true;
                    pendingWaterAlbedo = true;
                } else {
                    // Diffuse AND specular albedo + MV track the refracted hit (floor/shore seen through the
                    // surface) so refracted content stops ghosting; depth stays on the water surface. Water's
                    // own Fresnel reflectance is ignored here 鈥?a clear interface, not a demodulation target.
                    float3 refractedAlbedo;
                    float3 refractedSpecAlbedo;
                    float3 refractedNormal;
                    float refractedRoughness;
                    refractedGuideHit(hitPos, rd, waterGuidePrefix ? waterPlaneNormal : n, waterPlaneNormal, inWater, materialIor, cameraVisibilityPath, showWaterBody && materialEntering, rayConeWidth, rayConeSpread,
                            gv_motionHitCamRel, gv_motionObjDisp,
                            gv_motionUseRefracted, refractedAlbedo, refractedSpecAlbedo, refractedNormal, refractedRoughness);
                    gv_albedo = refractedAlbedo;
                    // RR guide only (no radiance change): the interface's own Fresnel reflection is real
                    // specular signal. With a zero/seabed specular albedo RR denoised mirror reflections on
                    // water as diffuse light, blurring and dimming them. Total internal reflection is a
                    // perfect mirror. The refracted surface's specular stays in the transmitted remainder.
                    float waterF0 = (materialIor - 1.0) / (materialIor + 1.0);
                    waterF0 *= waterF0;
                    float3 waterSpec = gv_motionUseRefracted
                            ? rrSpecularAlbedo(float3(waterF0, waterF0, waterF0), gv_rough * gv_rough, cosI)
                            : float3(1.0, 1.0, 1.0);
                    gv_specAlb = saturate(waterSpec + (1.0 - waterSpec) * refractedSpecAlbedo);
                    // The far-water probe already found the transmitted surface. Give RR its complete
                    // virtual image, just as the reused continuation does for near water. Mixing floor
                    // albedo with interface depth/normal/roughness created a circular denoising boundary.
                    // This reuses the existing probe; it adds no ray, sample, or transport bounce.
                    //
                    // Taken only when the interface guides are off: this branch also sets gv_psr, and a
                    // gv_psr pixel gets no reflection motion vector at all (see the gSpecMotion write below),
                    // so a water mirror was reprojected with the primary surface motion and dragged with the
                    // camera. Keeping the interface guides lets specularReflectionMotion() describe the
                    // mirror image; the refracted content still reaches RR through gv_albedo/gv_specAlb.
                    if (gv_motionUseRefracted && waterPlaneF < 0.5
                            && mirrorGuideAppendTransmission(psrTransform, hitPos - worldPush.camOffset,
                                    waterPlaneNormal, waterEtaRatio, waterPlaneCos, sqrt(1.0 - waterPlaneSin2))) {
                        gv_hitCamRel = gv_motionHitCamRel;
                        gv_normal = refractedNormal;
                        gv_rough = refractedRoughness;
                        gv_specAlb = refractedSpecAlbedo;
                        gv_motionUseRefracted = false;
                        psrPrimarySpec = max(psrPrimarySpec, waterPlaneF);
                        gv_psr = true;
                    }
                }
            }
            if (reflectNow) {
                cameraVisibilityPath=false;
                waterContinuationMask = reflectionMask;
                // Total internal reflection seen from below, and grazing water, are mirrors. Like a metal mirror the reflected
                // vertex supplies the guides, so RR keeps that surface's texture instead of denoising it away where
                // only soft indirect light reaches it. The flat plane keeps the guide motion steady under ripples.
                if (F >= 0.9 && waterPlaneF >= 0.9 && bounce == gvBounce && !rc_update
                        && (worldPush.flags & FRAME_FLAG_MIRROR_PSR) != 0u) {
                    mirrorGuideAppend(psrTransform, hitPos - worldPush.camOffset, waterPlaneNormal);
                    gvBounce = bounce + 1;
                    if (!gv_psr) { maxBounces += 1; rrStart += 1; }
                    gv_psr = true;
                }
                rd = reflect(rd, n);
                ro = hitPos + waterPlaneNormal * WATER_BOUNDARY_BIAS;
            } else {
                rd = noRefraction ? rd : refract(rd, n, etaI / etaT); // F < 1 here, so this is never total internal reflection
                if (extendWaterTransport && clearInterfaces < 4) {
                    clearInterfaces++;
                    maxBounces++;
                    rrStart++;
                }
                throughput *= transmission;
                throughTransmission = true;
                if (showWaterBody && materialEntering) {
                    // Looking through the surface can reveal the submerged part of the local model.
                    waterContinuationMask = CULL_HAND_WORLD | CULL_WATER_BODY | CULL_SPECULAR_PARTICLES;
                }
                ro = hitPos - waterPlaneNormal * WATER_BOUNDARY_BIAS;
                // Derived from this hit's face orientation, not toggled 鈥?self-corrects instead of a
                // stray/missing face corrupting the medium for the rest of the path (see PAYLOAD_WATER_ENTERING).
                inWater = materialEntering;
            }
            waterBoundaryContinuation = true;
            // Specular interface (mirror reflect / clear refract): the continuation ray should see the
            // sun/moon disc directly 鈥?no NEE happened here to double-count it. Behind a diffuse vertex one did.
            showCelestial = !pathDiffuse;
            if (bounce >= rrStart) {
                float q = clamp(max(throughput.r, max(throughput.g, throughput.b)), 0.02, 1.0);
                if (rndf(seed) > q) {
                    break;
                }
                throughput /= q;
            }
            continue;
        }

        // An opaque receiver ends the camera-only transmission chain. Its reflection/GI must see
        // the complete scene, including the camera owner's body and its normal shadows.
        cameraVisibilityPath=false;

        // A far LOD reached by an indirect ray takes its emission and sun/moon light here and ends the path:
        // further bounces off simplified distant terrain cost full rays for detail nobody can see.
        if(bounce>=1 && (payload.flags&PAYLOAD_HAS_RELIEF)==0u && payload.rayCone==DH_HIT_MARK) maxBounces=bounce;
        float3 albedo = payload.albedo;
        float localHeightVisibility=1.0-float((payload.flags >> 8u)&255u)/255.0;
        float2 heldHeightVisibility=float2(1.0-float((payload.flags >> 16u)&255u)/255.0,1.0-float((payload.flags >> 24u)&15u)/15.0);
        bool hasRelief=(payload.flags & PAYLOAD_HAS_RELIEF)!=0u;
        uint reliefCone=incomingCone;
        float reliefDepth=asfloat(payload.rayCone);
        uint reliefCameraFlag=bounce==0?PAYLOAD_CAMERA_MISS:0u;
        float sss = payloadSss(); // LabPBR SSS strength (0 when absent)
        float3 p = hitPos + n * SURF_BIAS;
        float3 v = -rd; // view direction (toward the camera / incoming ray)

        // Material split. Metals tint F0 by albedo and have no diffuse lobe; dielectrics use a fixed
        // 0.04 F0. With PBR disabled this collapses to the Lambertian fallback.
        float rough = pbr ? clamp(payloadRoughness(), MIN_ROUGH, 1.0) : 1.0;
        float metal = pbr ? clamp(payloadMetalness(), 0.0, 1.0) : 0.0;
        float3 diffAlb = albedo * (1.0 - metal);
        // F0 comes from the chit: dielectric 0.04, a LabPBR custom/metal F0, or albedo for metals.
        float3 F0 = pbr ? payload.f0 : lerp(float3(0.04, 0.04, 0.04), albedo, metal);

#ifdef CAUSTICA_RESTIR_PT
        if (bounce == 1 && trackRestir && restirSurface(payload)) {
            float3 first = restirOutput.receiver.xyz;
            float3 endpoint = ro + rd * payload.hitT - worldPush.camOffset;
            uint material = restirTerrainMaterial(receiverHit.GetInstanceID(),
                    receiverHit.GetGeometryIndex(), receiverHit.GetPrimitiveIndex());
            if (material < (1u << 23u)) {
                restirOutput.endpoint.xyz = endpoint;
                restirOutput.receiver.w = pathGeometry(first, endpoint, n);
                restirOutput.sample.y = packPathNormal(n);
                restirOutput.sample.w |= material << 9u;
            }
        }
#endif

        if (bounce == gvBounce) { // primary-visibility surface: capture the denoiser guide buffers
            gv_normal = n;
            gv_albedo = pbr ? diffAlb : albedo;  // RR diffuse-albedo demodulation target
            gv_rough = rough;
            gv_specAlb = pbr ? rrSpecularAlbedo(F0, rough * rough, dot(n, v)) : float3(0.0, 0.0, 0.0);
            gv_hitCamRel = ro + rd * payload.hitT - worldPush.camOffset; // camera-relative hit position
            gv_motionHitCamRel = gv_hitCamRel;
            gv_motionUseRefracted = false;
            gv_motionObjDisp = payload.motionPrev; // per-vertex world motion (0 for static terrain/sky)
        }

        // Radiance cache. Only indirect vertices reached by a diffuse continuation whose segment and ray
        // footprint both exceed the voxel may use it, so contact shadows/corners keep exact paths.
        if (cacheOn) {
            RcGrid grid = rcGrid();
            float3 absPos = rcAbsolute(hitPos);
            // Voxel size steps by octaves of camera distance; a lookup at one level drew a hard line across
            // floors where the level changed. Over the upper half of each octave the visible pass blends the
            // entry of this level with the next one (no randomness, so no added noise). The update pass picks
            // one of the two levels with the same weight, so both entries exist where the blend reads them.
            float rcLf = rcLevelF(grid, absPos);
            int rcL0 = int(floor(rcLf));
            float rcW = rcL0 >= 11 ? 0.0 : smoothstep(0.5, 1.0, rcLf - float(rcL0));
            float voxel = exp2(float(rcL0) + rcW);
            int rcPick = rc_update && rndf(seed) < rcW ? rcL0 + 1 : rcL0;
            uint hash = rcHashLevel(grid, absPos, n, rcPick);
            RcPtr<uint> entries = RcPtr<uint>(worldPush.cacheEntriesAddr);
            // bit 1: rough glossy continuations (lobe roughness >= 0.5) may also use the cache.
            bool lobeOk = !showCelestial || ((worldPush.cacheFlags & 2u) != 0u && launchRough >= 0.5);
            if (bounce >= 1 && lobeOk) {
                // How far this vertex is past the cache's footprint test (1 = exactly at the old threshold).
                float rcFit = min(payload.hitT / (voxel * 1.7320508), rayConeWidth / (voxel * worldPush.cacheParams.z));
                RcPtr<float4> resolved = RcPtr<float4>(worldPush.cacheResolvedAddr);
                // Debug view 11: share of the first indirect vertex handed to the cache (blue traced .. yellow cached).
                if (!rc_update && pc.debugView == 11u) {
                    float3 probe;
                    bool cachedHere = (worldPush.cacheFlags & 1u) != 0u && rcQuery(entries, resolved, hash,
                            worldPush.cacheCapacity, worldPush.cacheParams.y, probe);
                    L = lerp(float3(0.05, 0.1, 1.0), float3(1.0, 0.9, 0.05), cachedHere ? smoothstep(0.75, 1.35, rcFit) : 0.0);
                    break;
                }
                // Update paths never read the cache. Feeding cached radiance back into its own update added
                // bounces without limit: a closed room of bright walls came out several times brighter than
                // the traced path with the cache off, which read as light leaking in.
                if (rc_update) {
                } else if ((worldPush.cacheFlags & 1u) != 0u && (rcFit > 0.75 || bounce-clearInterfaces>=2)) {
                    // The visible pass used to switch from the traced path to the cache in one step, which drew
                    // a line at a fixed distance from the camera. Across fit 0.75..1.35 the cached radiance
                    // takes over a growing share of the path's remaining throughput while the rest keeps
                    // tracing: continuous, no random choice, and only a narrow band traces further than before.
                    // From the second bounce on the cache ends the path wherever it has data, whatever the footprint.
                    float rcTake = bounce-clearInterfaces>=2 ? 1.0 : smoothstep(0.75, 1.35, rcFit);
                    float3 cached, cachedNext;
                    bool hit = rcQuery(entries, resolved, hash, worldPush.cacheCapacity, worldPush.cacheParams.y, cached);
                    if (rcW > 0.0) {
                        bool hitNext = rcQuery(entries, resolved, rcHashLevel(grid, absPos, n, rcL0 + 1),
                                worldPush.cacheCapacity, worldPush.cacheParams.y, cachedNext);
                        if (hit && hitNext) cached = lerp(cached, cachedNext, rcW);
                        else if (hitNext) { cached = cachedNext; hit = true; }
                    }
                    if (hit) {
                        L += throughput * cached * rcTake;
                        if (rcTake >= 1.0) break;
                        throughput *= 1.0 - rcTake;
                    }
                }
            }
            if (rc_update && rc_count < RC_RECORDED) {
                uint slot = rcInsert(entries, hash, worldPush.cacheCapacity);
                if (slot != RC_INVALID) {
                    rc_slot[rc_count] = slot;
                    rc_before[rc_count] = L;
                    rc_throughput[rc_count] = throughput;
                    rc_count++;
                }
            }
        }

        // Emissive surfaces (lava, glowstone, torches, ...) add radiance directly, colored by albedo.
        // Block lights have no extra NEE ray: the guided continuation gathers emission by actual hits (counted
        // at every vertex, no double counting). Small emitters are noisy, but temporal accumulation
        // converges static views.
        float emission = payloadEmission();
        if(payloadEmissionSource()==EMISSION_SOURCE_PORTAL) {
            L+=throughput*albedo*emission;
            break; // An unlit star window must not add a blue diffuse/NEE slab.
        }
        // An in-buffer emitter reached by a diffuse continuation ray was already counted by the previous
        // vertex's RIS, if that vertex actually ran it. Primary and specular/dielectric rays (showCelestial),
        // and paths whose last vertex skipped RIS (too deep, or no lights nearby), still gather it.
        bool risActive = risOn && diffuseDepth <= risMaxDepth;
        bool gateEmitter = risRanPrev && (payload.flags & PAYLOAD_EMITTER_IN_LIST) != 0u && !showCelestial;
        if (emission > 0.0 && !gateEmitter) {
            bool hasEmissionColor = (payload.emissiveColor & PAYLOAD_EMISSION_COLOR_VALID) != 0u;
            float3 emitterColor=hasEmissionColor?payloadEmissionColor():albedo;
            if(!hasEmissionColor && (worldPush.flags&1024u)!=0u) {
                uint source=payloadEmissionSource();
                if(source==6u)emitterColor=luminance(albedo)*worldPush.warmLightTint.rgb*1.52;
                else if(source==7u)emitterColor=luminance(albedo)*pow(float3(1,.2,.17),float3(2.2))*4.0;
            }
            float3 emitAdd = throughput * onEmitter * emitterColor * emission * EMISSIVE_STRENGTH * worldPush.visualLight.x;
            // Firefly cap: a diffuse ray that was NOT aimed at a light but hit one anyway is rare and carries weight up
            // to 2, so one pixel flashes white. Cap its luminance (view 33 = uncapped, for A/B).
            if (bounce > 0 && !showCelestial && !guideCutouts && pc.debugView != 33u) {
                float capLum = 0.25 * EMISSIVE_STRENGTH * worldPush.visualLight.x;
                float emLum = luminance(emitAdd);
                if (emLum > capLum) emitAdd *= capLum / emLum;
            }
            L += emitAdd;
            if (bounce > 0 && gv_contKind != 0u && showCelestial) gv_srcSpec += luminance(emitAdd);
            else if (bounce > 0 && gv_contKind != 0u) {
                if (guideCutouts) gv_srcGuided += luminance(emitAdd); else gv_srcUnguided += luminance(emitAdd);
                if (!guideCutouts && (payload.flags & PAYLOAD_EMITTER_IN_LIST) != 0u) {
                    gv_srcUngListed += luminance(emitAdd);
                    if (segT < 32.0) gv_srcUngNear += luminance(emitAdd);
                    if (segT < 32.0 && gv_guideHints == 0u) gv_srcNoHint += luminance(emitAdd);
                }
            }
        }
        // Night vision: vanilla lifts every surface to its own colour regardless of light. Add that as an
        // ambient term on the camera-visible surface only (about 1% of sunlit diffuse, invisible by day);
        // auto exposure raises it to a readable image in the dark. Light sources keep their own brightness.
        if (worldPush.effectControl.x > 0.0 && bounce == gvBounce)
            L += throughput * albedo * (NIGHT_VISION_AMBIENT * worldPush.effectControl.x);

        // NEE: direct light from the dominant celestial body (sun by day, moon by night) 鈥?Lambert
        // diffuse + GGX specular, one shadow ray. Jitter the light direction within its square angular
        // extent (worldPush.lightDir.w half-angle) so the shadow ray samples the light's quad 鈥?soft penumbrae
        // over accumulation. The same sampled direction drives ndl, the shadow ray, and the specular
        // half-vector.
        float3 lightDir = worldPush.lightDir.xyz;
        float lightHalfAngle = worldPush.lightDir.w;
        if (lightHalfAngle > 0.0) {
            lightDir = sampleSquare(lightDir, lightHalfAngle, seed);
        }
        float ndl = max(0.0, dot(n, lightDir));
        bool skipSun = skipSunOnce;
        skipSunOnce = false;
        if (bounce == gvBounce) gv_dbgLight = float3(0.0, 0.0, ndl);
        if (ndl > 0.0 && !skipSun && any(activeLightRadiance > 0.0) && localHeightVisibility > 0.0) {
            // Armour sits 1-2 texels off the body, so a body vertex's own armour is the first thing its sun
            // ray meets (wearing only boots blacked out the whole upper body). With ARMOR_SKIN_LIT on, the
            // ray starts just outside that shell. Armour keeps its PBR shading, reflections and its own
            // shadows on the world; only this thin band is stepped over.
            const bool armorSkinLit = (payload.flags & 8u) != 0u && (lookSwitches(worldPush.torchControl.w) & LOOK_SWITCH_ARMOR_SKIN_LIT) != 0u;
            float3 vis = visibility(armorSkinLit ? p + n * 0.12 : p, lightDir, 10000.0);
            if (bounce == gvBounce) gv_dbgLight.x = max(vis.r, max(vis.g, vis.b));
            // Underwater receiver whose shadow ray crossed a water surface: scale the direct light by
            // the wave-refraction caustic at the exit point. Focusing scales the incident irradiance,
            // so it applies to the whole NEE term (diffuse + specular).
            if (inWater && waterCaustics && !noRefraction && shadowVis.a > 0.0) {
                vis *= waterCaustic(p + lightDir * shadowVis.a, lightDir, shadowVis.a);
            }
            if (!rc_update && bounce==gvBounce && !inWater && !firstPersonReceiver
                    && (worldPush.flags & FRAME_FLAG_GLASS_CAUSTICS)!=0u
                    && shadowGlassDepth.x>0.0 && shadowGlassDepth.x<8.0
                    && !armorSkinLit && any(vis>0.0)) {
                float3 rel = p-worldPush.camOffset;
                float fade = (1.0-smoothstep(16.0*16.0,24.0*24.0,dot(rel,rel))) *
                             (1.0-smoothstep(5.5,8.0,shadowGlassDepth.x));
                if (fade>0.0 && dot(shadowGlass,lightDir)<-0.035) {
                    float3 entry = p+lightDir*shadowGlassDepth.x;
                    float3 straight = shadowVis.rgb;
                    float3 bent = glassSunPath(entry,lightDir,shadowGlass,shadowGlassDepth.z,shadowGlassFilter,
                                               lightDir,false,straight);
                    // Blend the new path in place of straight glass visibility.
                    float cloud = pathCloudShadow<0.0 ? 1.0 : pathCloudShadow;
                    vis = lerp(vis,bent*cloud,fade);
                }
            }
            if (max(vis.r, max(vis.g, vis.b)) > 0.0) {
                float3 brdf = diffAlb * INV_PI; // Lambertian diffuse (f = albedo/PI)
                if (pbr) {
                    float3 h = normalize(lightDir + v);
                    float ndh = max(0.0, dot(n, h));
                    float ndv = max(1.0e-4, dot(n, v));
                    float vdh = max(0.0, dot(v, h));
                    float D = ggxD(ndh, rough);
                    float G = ggxG1(ndv, rough) * ggxG1(ndl, rough); // separable Smith masking
                    float3 F = fresnelSchlick(vdh, F0);
                    brdf += (D * G) * F / (4.0 * ndv * ndl); // Cook鈥揟orrance specular
                }
                // Debug view 12: indirect only, the first visible surface gets no direct sun/moon.
                if (pc.debugView != 12u || bounce != gvBounce)
                    L += throughput * brdf * activeLightRadiance * ndl * vis * localHeightVisibility;
            }
        }

        if (!rc_update && bounce == gvBounce && worldPush.reflectorOrigin.w > 0.0
                && !inWater && !firstPersonReceiver && metal < 0.95 && !skipSun
                && pc.debugView != 12u && any(activeLightRadiance > 0.0)) {
            float3 relative = hitPos - worldPush.camOffset;
            float radius2 = dot(relative, relative);
            if (radius2 < 24.0*24.0) {
                uint axes = opticalCell(p) & 7u;
                if (axes != 0u) {
                    float3 causticLight = reflectedSun(p, n, lightDir, axes);
                    float fade = 1.0 - smoothstep(16.0*16.0, 24.0*24.0, radius2);
                    L += throughput * diffAlb * INV_PI * activeLightRadiance * causticLight * fade;
                }
            }
        }

        // ITRP sunlight rims (torchControl.y = strength, 0 off; ITRP overworld only). A visible surface that
        // faces away from the sun gets a thin band of sunlight where it ends in a convex edge whose far side
        // is lit: probe a short way along the sun direction projected onto the surface (ITRP: 0.05 block,
        // capped at one pixel), require that the face has ended there and nothing blocks the way,
        // then light the band from the edge point with the reference's 1.5x plant rim weight.
        // An overcast sky is an extended source, not a backlight that traces each voxel's outline.
        // Keep the optional rim restricted to actual directional backlighting, including cloud visibility.
        float rimClear = 1.0 - saturate(worldPush.mediumParams.y);
        float rimBacklight = smoothstep(0.5, 0.95, dot(rd, worldPush.lightDir.xyz));
        float rimStrength = worldPush.torchControl.y * rimBacklight * rimClear * rimClear;
        float rimNdl = dot(n, worldPush.lightDir.xyz);
        // Plants only (the reference's 0.1x terrain rim is not visible) and within 40 blocks, where a rim is
        // wider than a pixel; this keeps the probe rays to a small share of the backlit pixels.
        float rimFade = 1.0 - smoothstep(32.0, 40.0, payload.hitT);
        if (rimStrength > 0.0 && sss > 0.0 && rimFade > 0.0 && bounce == gvBounce && !firstPersonReceiver && rimNdl < 0.0
                && max(activeLightRadiance.x, max(activeLightRadiance.y, activeLightRadiance.z)) > 0.0) {
            float3 along = worldPush.lightDir.xyz - n * rimNdl;
            float alongLen = length(along);
            if (alongLen > 1.0e-3) {
                along /= alongLen;
                float pixel = max(rayConeWidth, 1.0e-4);
                // Do not enlarge a subpixel physical band to a guaranteed full pixel at a distance.
                float width = min(0.05, pixel);
                float stepFrac = lerp(1.0 / 3.0, 1.0, rndf(seed)); // stochastic step: soft band edge over frames
                float stepDist = width * stepFrac;
                // Faces are block aligned in rest space, but waving leaves sway up to ~0.06 blocks across integer
                // planes (including at sway peaks where instantaneous motionPrev is 0). Pad the integer-grid prefilter
                // on both the upcoming and just-crossed planes, leaving exact edge detection to probeHit on live BLAS.
                const float rimSwayMargin = 0.06;
                bool nearBoundary = false;
                [unroll] for (int axis = 0; axis < 3; axis++) {
                    float dirA = along[axis];
                    float absDirA = abs(dirA);
                    if (absDirA > 1.0e-4) {
                        float cellAxis = floor(p[axis]);
                        float nextPlane = dirA > 0.0 ? cellAxis + 1.0 : cellAxis;
                        float prevPlane = dirA > 0.0 ? cellAxis : cellAxis + 1.0;
                        float toNext = (nextPlane - p[axis]) / dirA;
                        float fromPrev = (p[axis] - prevPlane) / dirA;
                        float axisMargin = rimSwayMargin / absDirA;
                        if (toNext < stepDist + axisMargin || fromPrev < axisMargin) {
                            nearBoundary = true;
                        }
                    }
                }
                float3 above = p + n * 0.02;
                float3 probe = above + along * stepDist;
                bool faceEnded = nearBoundary && !probeHit(probe, -n, 0.04);
                bool pathOpen = faceEnded && !probeHit(above, along, stepDist);
                if (pathOpen) {
                    float back = -rimNdl;
                    float rimX = saturate(3.0 - stepFrac * 3.0);
                    float wgt = 3.0 / (stepFrac * stepFrac + 0.01);
                    float t = saturate(back * 5.0) * saturate(wgt - back * wgt) - 1.0;
                    float rimY = rimX * (1.0 - t * t);
                    float gain = rimY * 1.5 * rimStrength * rimFade * saturate(sss);
                    if (gain > 0.0) {
                        float3 rimVis = visibility(probe, lightDir, 10000.0);
                        L += throughput * diffAlb * INV_PI * activeLightRadiance * gain * rimVis;
                    }
                }
            }
        }

        if(pc.debugView==20u && bounce==gvBounce && !gv_dbgShadowSet) {
            gv_dbgShadowSet=true;
            float3 o=hitPos+n*SURF_BIAS,lpos=worldPush.mainLightPosition.xyz;
            float len=length(lpos-o);
            if(luminance(worldPush.mainLightColor.xyz)<=0 || len<=0.05) gv_dbgShadow=float3(.15,.15,.15); // no held light
            else {
                float3 dl=(lpos-o)/len;
                float lit4=luminance(visibilityMasked(o,dl,max(len-.002,RAY_TMIN),4u));
                Payload saved=payload;
                payload.hitT=-1.0;
                payloadSetTraceState(false,RAY_CONE_MIN_WIDTH,RAY_CONE_MIN_SPREAD);
                HitObject h=HitObject::TraceRay(topLevelAS,RAY_FLAG_NONE,0xFFu,SBT_RADIANCE,SBT_STRIDE_BUCKET,0u,
                        makeRay(o,RAY_TMIN,dl,max(len-.002,RAY_TMIN)),payload);
                HitObject::Invoke(topLevelAS,h,payload);
                bool blocked=payload.hitT>=0.0;
                bool owner=blocked && (payload.flags&PAYLOAD_HELD_OWNER)!=0u;
                payload=saved;
                gv_dbgShadow=float3(owner?1.0:0.0,lit4,blocked && !owner?1.0:0.0);
            }
        }
        float waterPlane = NO_CAUSTIC_WATER;
        bool localEmitters = (risActive && worldPush.lightCount > 0u)
            || any(worldPush.mainLightColor.xyz > 0.0) || any(worldPush.offLightColor.xyz > 0.0);
        if (waterCaustics && !inWater && diffuseDepth == 0 && !rc_update && n.y < 0.35
                && !firstPersonReceiver && localEmitters && any(diffAlb > 0.0)) {
            waterPlane = causticWaterPlane(hitPos, n);
        }
        if(bounce-clearInterfaces<2 || (!afterDiffuse && !rc_update && (uint(worldPush.reflectorOrigin.w)&2u)!=0u && viaGlass))
            L+=throughput*heldLighting(hitPos,n,v,diffAlb,F0,rough,pbr,heldHeightVisibility,inWater,waterExt,waterPlane,seed);

        // RIS direct lighting from block emitters: front lobe + SSS backlighting share ONE shadow ray (a light
        // is either in front of n or behind it). SSS only on the surfaces the sun SSS term also serves.
        bool risRan = false;
        float3 pendingRis = float3(0.0), pendingRisDir = float3(0.0); // see below: block light awaiting relief visibility
        if (risActive) {
            float activeSss = bounce <= MAX_SSS_BOUNCE ? sss : 0.0;
            gv_risProbe = pc.debugView == 26u && hasRelief && bounce == 0 && !gv_dbgReliefSet;
            gv_candFace = 0u; gv_candBack = 0u;
            Reservoir r = risInitial(hitPos, n, v, rd, diffAlb, F0, rough, pbr, activeSss,
                    uint(diffuseDepth), waterPlane, seed, proposalSeed, false,
                    bounce==gvBounce && !inWater && metal<.95 && nearOptics(hitPos));
            if(any(r.mirrorFlux>0.0)) {
                float3 reflectance=mirrorConnection(p,n,r.mirrorPos,r.mirrorNormal,false,0.0);
                float3 incoming=r.mirrorFlux*reflectance;
                // Bound rare high power proposals before the temporal accumulator.
                incoming*=min(1.0,12.0/max(.001,luminance(incoming)));
                L+=throughput*diffAlb*INV_PI*incoming;
            }
            risRan = r.M > 0.0;
            gv_risStage = 0u; gv_risNan = 0u;
            if (hasRelief && bounce == 0) gv_risSeen = true;
            float3 risContribution = throughput * shadeReservoir(r, hitPos, n, v, rd, diffAlb, F0, rough, pbr, activeSss, waterPlane);
            // View 26, camera relief pixel with no block light: show the stage that zeroed it.
            // red = no candidate light, yellow = reservoir weight 0, orange = BRDF/side 0, cyan = shadow ray blocked,
            // purple = contrib 0 after visibility.
            bool risBad = any(isnan(risContribution)) || any(isinf(risContribution));
            if (pc.debugView == 26u && hasRelief && bounce == 0 && !gv_dbgReliefSet
                    && (risBad || !(max(risContribution.x, max(risContribution.y, risContribution.z)) > 0.0))) {
                gv_dbgReliefSet = true;
                // NaN/inf: pink = BRDF term, light blue = shadow ray, green = reservoir weight, grey-pink = path weight
                gv_dbgRelief = risBad ? ((gv_risNan & 1u) != 0u ? float3(1.0, 0.4, 0.7) : (gv_risNan & 2u) != 0u ? float3(0.5, 0.7, 1.0)
                        : (gv_risNan & 4u) != 0u ? float3(0.0, 1.0, 0.0) : float3(0.6, 0.4, 0.5))
                        : !risRan ? float3(0.8, 0.0, 0.0)
                        // weight 0: yellow = the (height) normal faces away from every lamp tried, light pink = every
                        // lamp face points away from the surface, yellow-green = both, dark yellow = out of reach
                        : gv_risStage == 1u ? (gv_candBack > 0u && gv_candFace == 0u ? float3(0.8, 0.8, 0.0)
                            : gv_candFace > 0u && gv_candBack == 0u ? float3(1.0, 0.75, 0.8)
                            : gv_candFace > 0u ? float3(0.6, 0.9, 0.2) : float3(0.4, 0.4, 0.0))
                        : gv_risStage == 2u ? float3(1.0, 0.45, 0.0) : gv_risStage == 3u ? gv_risBlock
                        : float3(0.6, 0.0, 0.8);
            }
            // Torches and lamps cast relief shadows too: on the camera's relief surface, hold this light back until
            // the outgoing relief query below can answer its direction in the same closest-hit run.
            if (hasRelief && bounce == 0 && max(risContribution.x, max(risContribution.y, risContribution.z)) > 0.0) {
                pendingRis = risContribution;
                pendingRisDir = normalize(r.pos - hitPos);
            } else {
                L += risContribution;
            }
        }
        risRanPrev = risRan;
        diffuseDepth++;

        // Thin-surface SSS transmission. Light entering from the back face scatters through toward the
        // viewer via a forward-biased HG phase (leaves/grass backlit by the sun glow when you look
        // through them toward the light source). Shadow ray fires from the back face to avoid
        // self-occlusion. cosT = dot(lightDir, rd): rd tracks the ray toward the sun when the sun is
        // behind the slab, giving cosT 鈮?1 鈫?forward-scatter peak.
        if (sss > 0.0 && bounce == gvBounce) { // the visible surface only: a deeper vertex's glow averages away
            float backNdl = max(0.0, dot(-n, lightDir));
            if (backNdl > 0.0) {
                // Start past the hit's own block. A cross plant's second card runs through the same block, so
                // the back-light ray always crossed it and printed that card's blades onto this one 鈥?the
                // "second layer of grass". Neighbouring blocks still shadow; only the block's own cards don't.
                float3 inside = hitPos - n * SURF_BIAS;
                // Push deeper along -n when locating the owning voxel so waving leaves crossing an integer
                // face (~0.015..0.06 blocks) do not flip into the adjacent air cell, and pad the exit box
                // by the sway margin so the backlit ray reliably clears the swaying leaf block itself.
                const float sssCellOffset = 0.12;
                const float sssSwayMargin = 0.06;
                float3 cell = floor(hitPos - n * sssCellOffset);
                float exitT = 1.0e9;
                [unroll] for (int ax = 0; ax < 3; ax++) {
                    float d = lightDir[ax];
                    if (abs(d) > 1.0e-5) {
                        float bound = d > 0.0 ? cell[ax] + 1.0 + sssSwayMargin : cell[ax] - sssSwayMargin;
                        exitT = min(exitT, (bound - inside[ax]) / d);
                    }
                }
                float3 visB = visibilitySss(inside + lightDir * (min(max(exitT, 0.0), 1.8) + 1.0e-3), lightDir, 10000.0);
                gv_dbgLight.y = 0.25 + 0.75 * max(visB.r, max(visB.g, visB.b)); // 0.25 = ray fired but blocked
                // Same caustic as the front-face NEE 鈥?underwater kelp/seagrass transmission should
                // flicker with the same light bands as the floor around it.
                if (inWater && waterCaustics && !noRefraction && shadowVis.a > 0.0) {
                    visB *= waterCaustic(hitPos + lightDir * shadowVis.a, lightDir, shadowVis.a);
                }
                if (max(visB.r, max(visB.g, visB.b)) > 0.0) {
                    float cosT = dot(lightDir, rd);
                    L += throughput * diffAlb * sss * SSS_STRENGTH * hg(cosT, SSS_G) * backNdl * activeLightRadiance * visB;
                }
            }
        }

        // Indirect continuation: importance-sample the diffuse OR the GGX specular lobe, chosen by their
        // relative reflectance. Only the diffuse direction proposal changes; GGX and light energy are unchanged.
        guideCutouts = false;
        bool psrMirror = bounce == gvBounce && (bounce==0 || bounce<maxBounces) && pbr && (worldPush.flags & FRAME_FLAG_MIRROR_PSR) != 0u
                && metal >= 0.99 && rough <= max(MIN_ROUGH, 0.12) && !firstPersonReceiver;
        if (psrMirror) {
            // Perfect reflection (no diffuse lobe on a full metal); the reflected vertex supplies the guides.
            float3 F = fresnelSchlick(max(0.0, dot(n, v)), F0);
            mirrorGuideAppend(psrTransform,hitPos-worldPush.camOffset,n);
            psrTint*=F;
            gvBounce=bounce+1;
            // Preserve the existing first-mirror allowance exactly. Later mirrors consume
            // the already configured path budget; never extend it per mirror.
            if(!gv_psr) { maxBounces+=1; rrStart+=1; }
            gv_psr=true;
            throughput *= F;
            ro = p;
            rd = reflect(rd, n);
            showCelestial = true;
        } else if (pbr) {
            float ps = max(F0.r,max(F0.g,F0.b))<=0.0 ? 0.0 : clamp(luminance(F0) / (luminance(F0) + luminance(diffAlb) + 1.0e-4), 0.1, 0.9);
            if (rndf(seed) < ps) {
                float3 h = sampleGGXVNDF(n, v, rough, seed);
                float3 l = reflect(rd, h); // rd = -v: reflect the incoming ray about the microfacet normal
                float ndl2 = dot(n, l);
                if (ndl2 <= 0.0) {
                    if(dot(pendingRisDir,pendingRisDir)>0.0) L+=pendingRis*outgoingReliefVisibility(receiverHit,float3(0.0),reliefCone,reliefCameraFlag,reliefDepth,pendingRisDir).y;
                    break; // microfacet reflects below the surface: terminate this path
                }
                // VNDF + separable Smith: weight = F * G2/G1(v) = F * G1(l); divide by the lobe pdf ps.
                float3 F = fresnelSchlick(max(0.0, dot(v, h)), F0);
                throughput *= F * ggxG1(ndl2, rough) / ps;
                if(afterDiffuse && !rc_update && (uint(worldPush.reflectorOrigin.w)&1u)!=0u
                    && payload.hitT<8.0 && rough<.52 && (metal>.12 || (rough<.22 && max(F0.x,max(F0.y,F0.z))>.055))) {
                    float3 anchor=hitPos+float3(worldPush.waterAnchor.x,
                            round(worldPush.cloudWorld.y-worldPush.camOffset.y),worldPush.waterAnchor.y);
                    float3 an=abs(n);
                    float2 uv=an.x>max(an.y,an.z)?anchor.yz:(an.y>an.z?anchor.zx:anchor.xy);
                    float2 sl=an.x>max(an.y,an.z)?l.yz:(an.y>an.z?l.zx:l.xy);
                    opticalTravel=payload.hitT;
                    unlistedFocus=clamp(conductorFocus(uv,sl,max(.10,ndl2),payload.hitT,rough),.35,2.50);
                }
                if (bounce == 0) { gv_contKind = 3u; gv_contL = L; }
                ro = p;
                rd = l;
                rc_launchRough = rough;
                rayConeSpread = max(rayConeSpread, rough * rough * RAY_CONE_GLOSSY_SPREAD_SCALE);
                showCelestial = true; // specular lobe: this ray is a (glossy) mirror - show the disc
            } else {
                float guideWeight;
                // Direct lighting and guides are already complete. Compensate the surviving diffuse
                // continuations for their selection probability before shading any indirect vertex.
                // Treat the first receiver viewed through water/ice as visible,
                // even though refraction has already spent one or more bounces.
                // Keep all direct light, reflection, refraction and cache updates.
                bool opticalReceiver = diffuseDepth==1 && (inWater || clearInterfaces>0 || (worldPush.flags & 1u)!=0u)
                        && (worldPush.flags & 2048u)!=0u && !hasRelief;
                if (!rc_update && (bounce == 0 || opticalReceiver) && pc.debugView == 0u && (rough >= 0.7 || opticalReceiver) &&
                        (worldPush.flags & FRAME_FLAG_ADAPTIVE_DIFFUSE) != 0u &&
                        (payload.emissiveColor & PAYLOAD_STATIC_TERRAIN) != 0u) {
                    float survival = clamp(max(diffAlb.x, max(diffAlb.y, diffAlb.z)) / (1.0 - ps), 0.35, 1.0);
                    if (opticalReceiver) {
                        float energy = saturate(dot(throughput, float3(.2126,.7152,.0722)));
                        // Reduce repeated diffuse paths behind a full slab; weight survivors
                        // before the next bounce so the expected irradiance stays fixed.
                        survival = clearInterfaces >= 2 && energy < 0.6
                                ? clamp(survival * energy, 0.22, 0.32)
                                : clamp(survival * sqrt(energy), 0.25, 0.40);
                    }
                    // On brightly sunlit matte terrain RR already has a strong
                    // direct signal. Only limit diffuse continuations there; keep
                    // the full adaptive probability in shadows, caves and at night.
                    else if ((worldPush.flags & 2048u)!=0u && !hasRelief &&
                            worldPush.sunDir.w>0.2 && ndl>0.2 && luminance(L)>0.06*luminance(activeLightRadiance)) {
                        survival = min(survival, 0.52);
                    }
                    if (rndf(seed) >= survival) break;
                    throughput /= survival;
                }
#ifdef CAUSTICA_RESTIR_PT
                if (restirActive && bounce == 0 && !firstPersonReceiver && !inWater && !viaGlass &&
                        veilCrossings == 0 && !hasRelief && maxBounces > 0 && restirSurface(payload)) {
                    trackRestir = true;
                    float3 first = p - worldPush.camOffset;
                    float3 reused;
                    if (restirReconnect(first, n, v, risRanPrev, restirSeed, reused)) {
                        L += throughput * diffAlb * (reused / (1.0 - ps));
                        trackRestir = false;
                        break;
                    }
                    restirDirect = L;
                    restirOutput.receiver.xyz = first;
                    restirOutput.sample.x = packPathNormal(n);
                    restirOutput.sample.w = (pc.frameIndex & 255u) | (uint(risRanPrev) << 8u);
                }
#endif
                rd = torchGuidedDiffuse(p, n, seed, guideWeight);
                throughput *= diffAlb * guideWeight / (1.0 - ps);
                if (bounce == 0) { gv_contKind = guideCutouts ? 1u : 2u; gv_contL = L; }
                if (guideWeight <= 0.0) { if(dot(pendingRisDir,pendingRisDir)>0.0) L+=pendingRis*outgoingReliefVisibility(receiverHit,float3(0.0),reliefCone,reliefCameraFlag,reliefDepth,pendingRisDir).y;  break; }
#ifdef CAUSTICA_RESTIR_PT
                if (bounce == 0 && trackRestir) {
                    restirThroughput = throughput;
                    restirOutput.endpoint.w = guideWeight / max(dot(n, rd) * INV_PI, 1e-7);
                }
#endif
                ro = p;
                rayConeSpread = max(rayConeSpread, RAY_CONE_DIFFUSE_SPREAD);
                showCelestial = false; pathDiffuse = true; // diffuse lobe: disc covered by NEE, hide it (anti-firefly)
            }
        } else {
            float guideWeight;
            rd = torchGuidedDiffuse(p, n, seed, guideWeight);
            throughput *= albedo * guideWeight;
            if (bounce == 0) { gv_contKind = guideCutouts ? 1u : 2u; gv_contL = L; }
            if (guideWeight <= 0.0) { if(dot(pendingRisDir,pendingRisDir)>0.0) L+=pendingRis*outgoingReliefVisibility(receiverHit,float3(0.0),reliefCone,reliefCameraFlag,reliefDepth,pendingRisDir).y;  break; }
            showCelestial = false; pathDiffuse = true; // diffuse bounce: hide the disc (covered by NEE)
            ro = p;
            rayConeSpread = max(rayConeSpread, RAY_CONE_DIFFUSE_SPREAD);
        }

        // Outgoing relief self-occlusion re-invokes the whole closest-hit shader. Only the camera surface keeps it:
        // at deeper vertices the micro-shadowing of one bounced direction averages out of the image, while the
        // extra hit-shader run per relief vertex per bounce was the largest cost parallax added.
        if(hasRelief && bounce==0 && bounce<maxBounces) {
            bool hasPendingRis=dot(pendingRisDir,pendingRisDir)>0.0;
            if(pathDiffuse || hasPendingRis) {
                float2 reliefVis=outgoingReliefVisibility(receiverHit,pathDiffuse ? rd : float3(0.0),
                        reliefCone,reliefCameraFlag,reliefDepth,pendingRisDir);
                if(pathDiffuse) throughput*=reliefVis.x;
                if(hasPendingRis) L+=pendingRis*reliefVis.y;
                if((pc.debugView==31u || pc.debugView==26u) && !gv_dbgReliefSet) {
                    gv_dbgReliefSet=true;
                    gv_dbgRelief=float3(hasPendingRis ? reliefVis.y : reliefVis.x);
                }
            }
            if(max(throughput.x,max(throughput.y,throughput.z))<=0.0) break;
        } else if(dot(pendingRisDir,pendingRisDir)>0.0) {
            L+=pendingRis*outgoingReliefVisibility(receiverHit,float3(0.0),reliefCone,reliefCameraFlag,reliefDepth,pendingRisDir).y;
        }

        // A/B views for where block light reaches the camera surface (otherwise the normal picture):
        // 29 drops this vertex's continuation when it was aimed into an emitter's guide cone,
        // 30 drops every continuation of the camera surface (all indirect light, torches included).
        if(bounce==0 && ((pc.debugView==29u && guideCutouts) || pc.debugView==30u)) break;

        // Russian roulette on deeper bounces: survive with prob = max channel, rescale survivors.
        if (bounce >= rrStart && !psrMirror) {
            // A floor on the first bounce: cutting it hard left too little signal for the denoiser while moving.
            float q = clamp(max(throughput.r, max(throughput.g, throughput.b)), bounce - clearInterfaces == 1 ? 0.75 : 0.02, 1.0);
            if (rndf(seed) > q) {
                break;
            }
            throughput /= q;
        }
    }
    // One reflected sample is a lone pixel among its neighbours: a bright one is a sparkle the denoiser keeps while moving.
    if (reflectedPathCap >= 0.0) {
        float3 reflectedPart = max(L - reflectedPathBase, float3(0.0, 0.0, 0.0));
        float limit = reflectedPathCap * luminance(activeLightRadiance) * 0.2;
        float amount = luminance(reflectedPart);
        if (amount > limit) L = reflectedPathBase + reflectedPart * (limit / amount);
    }
    if (gv_psr) {
        // Compose all prefix mirror planes in order; do not fold about only the last plane.
        gv_hitCamRel=mirrorGuidePoint(psrTransform,gv_hitCamRel);
        gv_motionHitCamRel=mirrorGuidePoint(psrTransform,gv_motionHitCamRel);
        gv_motionObjDisp=mirrorGuideVector(psrTransform,gv_motionObjDisp);
        if(dot(gv_normal,gv_normal)>0.25) gv_normal=mirrorGuideNormal(psrTransform,gv_normal);
        gv_albedo*=psrTint;
        gv_specAlb*=psrTint;
        // The dielectric in front still reflects: RR's reflection quality depends on seeing both surfaces' specular.
        gv_specAlb=saturate(psrPrimarySpec+(1.0-psrPrimarySpec)*gv_specAlb);
    }
    // Update pass: each recorded vertex receives the radiance that left it along this path
    // (its own emission/direct light plus everything gathered after it), divided by its throughput.
    if (rc_update) {
        RcPtr<uint> accum = RcPtr<uint>(worldPush.cacheAccumAddr);
        for (uint i = 0u; i < rc_count; i++) {
            float3 tp = rc_throughput[i];
            if (min(tp.x, min(tp.y, tp.z)) <= 1.0e-6) continue;
            rcAccumulate(accum, rc_slot[i], (L - rc_before[i]) / tp);
        }
    }
#ifdef CAUSTICA_RESTIR_PT
    if (trackRestir && restirOutput.receiver.w > 0.0 &&
            min(restirThroughput.r, min(restirThroughput.g, restirThroughput.b)) > 1e-5) {
        float3 incident = max(L - restirDirect, float3(0.0)) / restirThroughput;
        if (all(isfinite(incident))) {
            restirOutput.radiance = float4(incident, 1.0);
            restirOutput.sample.z = pcg(restirSeed) | 1u;
        }
    }
#endif
    return L;
}


// Very short conservative query before initializing the full path state.
// A cutout, particle or entity in front forces the original camera trace.
// No previous-frame visibility is reused.
uint opticalSurfaceTag(float3 origin, float3 direction) {
    RayQuery<RAY_FLAG_FORCE_OPAQUE> q;
    q.TraceRayInline(topLevelAS, RAY_FLAG_NONE, CULL_PRIMARY, makeRay(origin,0.0,direction,64.0));
    while(q.Proceed()) {}
    if(q.CommittedStatus()!=COMMITTED_TRIANGLE_HIT) return 0u;
    uint inst=q.CommittedInstanceID();
    if((inst&(ENTITY_BIT|PARTICLE_BIT))!=0u || q.CommittedRayT()<.08) return 0u;
    uint bucket=q.CommittedGeometryIndex();
    bool solid=bucket==0u && (worldPush.flags&1u)!=0u;
    if(!solid && bucket!=BUCKET_WATER && bucket!=BUCKET_TRANSLUCENT) return 0u;
    Section sec=ConstPtr<Section>(pc.tableAddr)[inst];
    TerrainPrim prim=terrainPrimitive(sec.primAddr,q.CommittedPrimitiveIndex()+sec.triBase[bucket]);
    uint kind=1u;
    if(bucket!=BUCKET_WATER) {
        MaterialHeader h=ConstPtr<MaterialHeader>(pc.materialTableAddr)[prim.materialId];
        if((h.features & (MATERIAL_FEATURE_EMISSIVE_TEXTURE|MATERIAL_FEATURE_OVERRIDE_EMISSION))!=0u) return 0u;
        if(solid && h.model==MATERIAL_OPAQUE && h.params.y<.08 && prim.normal.w<.001) kind=3u;
        else if(h.model==MATERIAL_GLASS && abs(prim.normal.y)>.95 && h.average.b>h.average.r+.025) kind=2u;
        else return 0u;
    }
    float3 n=prim.normal.xyz, a=abs(n);
    uint axis=a.x>a.y && a.x>a.z?0u:(a.y>a.z?1u:2u);
    return (asuint(q.CommittedRayT())&~31u) | kind | (axis<<2u) | (n[axis]<0?16u:0u);
}

[shader("raygeneration")]
void main() {
    framePtr = ConstPtr<WorldPush>(pc.worldPushAddr);
    activeLightRadiance = framePtr[0].lightRadiance.xyz;
    if(worldPush.environment.x==2.0) {
        float visible=endPlanetVisibility(worldPush.waterParams.w*15.0/max(worldPush.dimensionControl.x,1.0));
        activeLightRadiance*=visible*visible;
    }
    // load the per-frame push data from the BDA buffer
    int2 pix = int2(DispatchRaysIndex().xy);
    float2 size = float2(DispatchRaysDimensions().xy);
    if (pc.debugView == SKY_LUT_MARKER) {
        // Sky LUT build: one exact miss evaluation (diffuse, no sun/moon disc) per texel.
        float3 lutDir = skyLutDir((float2(pix) + 0.5) / size);
        payload.hitT = -1.0;
        payloadSetTraceState(false, RAY_CONE_MIN_WIDTH, RAY_CONE_DIFFUSE_SPREAD);
        payload.flags |= PAYLOAD_SKY_LUT_BUILD;
        // Empty mask always misses; direct TraceRay avoids HitObject/SER reorder overhead.
        TraceRay(topLevelAS, RAY_FLAG_SKIP_CLOSEST_HIT_SHADER, 0u, SBT_RADIANCE, SBT_STRIDE_BUCKET, 0u,
                makeRay(worldPush.camOffset, 0.0, lutDir, 1.0), payload);
        Ptr<float4>(worldPush.skyLutAddr)[pix.y * int(size.x) + pix.x] = float4(payload.albedo, 1.0);
        return;
    }
    if (rc_update) {
        // One random pixel per tile x tile block of the full render target.
        uint tile = max(uint(worldPush.cacheParams.w), 1u);
        uint tileSeed = (uint(pix.x) * 7919u + uint(pix.y) * 104729u) ^ (worldPush.frameIndex * 2654435761u);
        uint r = pcg(tileSeed);
        pix = pix * int(tile) + int2(int(r % tile), int((r / tile) % tile));
        size *= float(tile);
    }
    float2 uv = (float2(pix) + 0.5) / size;
    float2 ndc = uv * 2.0 - 1.0; // unjittered pixel centre 鈥?the motion vector reprojects this

    // Offset the primary ray within the pixel by the sub-pixel jitter reported to DLSS-RR, so
    // successive frames sample different positions and RR can resolve detail above render resolution.
    // The guide buffers below come from this jittered first hit (they must match the jittered colour);
    // only the motion vector stays on the unjittered centre, which DLSS expects.
    float2 jndc = (uv + worldPush.jitter / size) * 2.0 - 1.0;

    float4 nearH = mul(worldPush.invViewProj, float4(jndc.x, jndc.y, 1.0, 1.0));
    float4 farH = mul(worldPush.invViewProj, float4(jndc.x, jndc.y, 0.0, 1.0));
    float3 nearP = nearH.xyz / nearH.w;
    float3 farP = farH.xyz / farH.w;

    float3 origin = nearP + worldPush.camOffset;
    float3 dir = normalize(farP - nearP);
    if(pc.debugView==0u && worldPush.restirReadAddr!=0uL && worldPush.restirWriteAddr==0uL) {
        uint tag=opticalSurfaceTag(origin,dir);
        Ptr<uint>(worldPush.restirReadAddr)[pix.y*int(size.x)+pix.x]=tag;
        if(tag!=0u && ((uint(pix.x+pix.y)^pc.frameIndex)&1u)!=0u &&
                all(pix>0) && all(pix<int2(size)-1)) return;
    }
    float rayConeSpread = primaryRayConeSpread(jndc, size, dir);

    uint seed = (uint(pix.x) * 1973u + uint(pix.y) * 9277u + 26699u) ^ (worldPush.frameIndex * 2654435761u);

#ifdef CAUSTICA_DH
    dhCandidatePosition=float3(0);dhCandidateColor=float3(0);dhCandidateNormal=-dir;dhCandidateAlpha=0.0;
    dhCandidate=dhPrimarySurface(origin,dir,dhCandidatePosition,dhCandidateColor,dhCandidateNormal,dhCandidateAlpha);
#endif
    uint spp = max(worldPush.spp, 1u);
#ifdef CAUSTICA_RESTIR_PT
    restirActive = !rc_update && worldPush.restirWriteAddr != 0uL;
    restirOutput = (PathReservoir)0;
    restirReused = false;
#endif
    float3 frameRadiance = float3(0.0, 0.0, 0.0);
    for (uint s = 0u; s < spp; s++) {
        seed = pcg(seed); // decorrelate per-sample paths (shared camera ray, no AA jitter yet)
        glassSampleOrdinal=worldPush.frameIndex*spp+s;
        frameRadiance += tracePath(origin, dir, rayConeSpread, seed);
    }
    frameRadiance /= float(spp);
    if (rc_update) return; // cache population only: no color, guides or debug output

#ifdef CAUSTICA_RESTIR_PT
    if (restirActive) {
        Ptr<PathReservoir, Access.ReadWrite, AddressSpace.Device, Std430DataLayout> outputHistory =
                Ptr<PathReservoir, Access.ReadWrite, AddressSpace.Device, Std430DataLayout>(worldPush.restirWriteAddr);
        outputHistory[uint(pix.y) * DispatchRaysDimensions().x + uint(pix.x)] = restirOutput;
        if (pc.debugView == 13u) {
            frameRadiance = restirReused ? float3(0, 1, 0) :
                            restirOutput.sample.z != 0u ? float3(1, 0.5, 0) : float3(0.05);
        }
    }
#endif
    // Vanilla view-limiting fog (blindness, darkness, head inside powder snow): a deterministic veil over the
    // finished pixel by primary distance. effectControl: y end distance (0 = off), z start, w 0 black / 1 snow white.
    if (worldPush.effectControl.y > 0.0) {
        float veilDistance = gv_primaryValid ? length(gv_primaryCamRel) : 1.0e6;
        float veil = saturate((veilDistance - worldPush.effectControl.z)
                / max(worldPush.effectControl.y - worldPush.effectControl.z, 1.0e-3));
        float3 veilColor = worldPush.effectControl.w * float3(0.62, 0.73, 0.79)
                * (dot(activeLightRadiance, float3(1.0 / 3.0)) * 0.02 + 0.01);
        frameRadiance = lerp(frameRadiance, veilColor, veil);
        gv_skyTransmittance *= 1.0 - veil; // the display pass must not draw stars over the veil
    }

    // Hardware (non-linear, reversed-Z) depth for DLSS-RR + Frame Generation: project the camera-relative
    // primary hit through the forward view-projection and take ndc z/w 鈥?exactly the value a rasterizer
    // would write. Reversed-Z (near=1, far=0), so DLSS gets the DepthInverted flag; sky's far hit -> ~0.
    // Depth follows the primary surface (water included); only the MV tracks the refracted hit.
    float4 curClip = mul(worldPush.curViewProj, float4(gv_hitCamRel, 1.0));
    gv_depth = curClip.w > 0.0 ? curClip.z / curClip.w : 0.0;

    // Guide buffers: first-hit attributes for the denoiser / DLSS-RR (written every frame).
    // Material roughness is already linear data (not an sRGB color channel).
    // Do not substitute GGX alpha: the SDK BRDF-albedo example squares material roughness separately.
    gNormal[pix] = float4(gv_normal, gv_rough);
    // Alpha: depth of the first visible surface, read by the raster overlay layer (LitematicaMaterials).
    float4 primaryClip = mul(worldPush.curViewProj, float4(gv_overlayCamRel, 1.0));
    float primaryDepth = gv_overlayValid && primaryClip.w > 0.0 ? primaryClip.z / primaryClip.w : 0.0;
    // A camera ray that reached the sky stores -(cloud transmittance): display.comp draws the night sky
    // there at full output resolution. Overlay depth readers clamp negatives to the far plane.
    if (!gv_primaryValid || gv_glassSky || !gv_overlayValid) primaryDepth = -max(gv_skyTransmittance, 1.0e-4);
    gAlbedo[pix] = float4(gv_albedo, primaryDepth);
    gDepth[pix] = gv_depth;
    gSpecAlbedo[pix] = float4(gv_specAlb, 1.0); // specular albedo for RR demodulation

    // Motion vector: reproject this guide point through the previous frame's view-projection.
    // The primary ray was cast through the JITTERED ndc (jndc), so this hit's current screen position is
    // jndc, NOT the pixel centre. Subtract jndc so the MV is jitter-free (= 0 when static), which is
    // what DLSS expects with MVJittered unset. Scaled from NDC into render-pixel space.
    // For a dynamic surface, previous-frame position is the current point minus its world-space
    // displacement; subtracting gv_motionObjDisp de-cameras the MV.
    float4 prevClip = mul(worldPush.prevViewProj, float4(gv_motionHitCamRel + worldPush.camDelta - gv_motionObjDisp, 1.0));
    float2 curNdc = jndc; // primary hit's current screen position is exactly the jittered ray ndc
    // RR (and FG) require primary depth and primary motion from the SAME surface.
    // Water's depth/normal are on the interface, not the refracted floor. Using floor motion
    // with interface depth invents a different parallax/depth history under camera translation.
    // Static fluid geometry has no vertex displacement; refraction only drives albedo guides.
    if (gv_motionUseRefracted) {
        float4 prevWaterClip = mul(worldPush.prevViewProj,
                float4(gv_hitCamRel + worldPush.camDelta, 1.0));
        prevClip = prevWaterClip;
        curNdc = jndc;
    }
    // An unprojectable previous surface has no history: use a finite off-screen reprojection,
    // rather than zero motion (which would falsely reuse the current pixel's stale history).
    float2 motion = checkedMotion(prevClip, curNdc, size, size * 2.0);
    gMotion[pix] = motion;
    // This extra trace only constructs an RR guide; it contributes no color/light.
    float2 specMotion = motion;
    if ((worldPush.flags & 2048u) != 0u && !gv_psr) {
        if(!gv_farLod)specMotion = specularReflectionMotion(gv_hitCamRel + worldPush.camOffset, dir, jndc, size, rayConeSpread, motion);
    }
    gSpecMotion[pix] = specMotion;

    // Debug guide-buffer visualization: bypass accumulation and show a guide directly.
    if (pc.debugView != 0u && (pc.debugView < 10u || (pc.debugView >= 13u && pc.debugView <= 16u) || pc.debugView == 20u || pc.debugView == 21u || pc.debugView == 25u || pc.debugView == 26u || pc.debugView == 31u || pc.debugView == 32u)) {
        float3 dbg;
        if (pc.debugView == 32u) {
            // Red = guided toward the emitter, green = plain cosine diffuse, blue = specular. Brightness is the
            // log of what that one ray added, so a firefly shows as a lone bright dot in the colour of its kind.
            // Linear (auto exposure applies): what came back after the camera surface, by source. Red = emitters hit by
            // an unguided ray, green = emitters hit by a ray aimed at them, blue = everything else (sun/moon/sky on
            // the next surface, cache). A lone bright dot's colour names the source of a firefly.
            float added = max(0.0, luminance(frameRadiance - gv_contL)); // spp 1: the last (only) path
            float rest = max(0.0, added - gv_srcUnguided - gv_srcGuided);
            // Unguided split: red = emitter not in the light list (only reachable by chance), yellow = listed but the
            // previous vertex ran no RIS (too deep / no lights in range). Rest dimmed so the dots stand out.
            float unlisted = max(0.0, gv_srcUnguided - gv_srcUngListed);
            // Listed: yellow = more than 32 blocks away (past the guide reach), cyan = within it (should be guided).
            float listedFar = max(0.0, gv_srcUngListed - gv_srcUngNear);
            // Cyan = near and the cell DID offer guide hints; white = near and no usable hint there at all;
            // magenta = hit through a specular/mirror bounce (guide and cap never apply to those).
            float nearHinted = max(0.0, gv_srcUngNear - gv_srcNoHint);
            dbg = float3(unlisted + listedFar + gv_srcNoHint + gv_srcSpec,
                         gv_srcGuided + listedFar + nearHinted + gv_srcNoHint,
                         rest * 0.3 + nearHinted + gv_srcNoHint + gv_srcSpec);
        } else if (pc.debugView == 21u) {
            // Snow diagnostics: a pixel that blinks here is geometry coming and going (capture side);
            // a stable mask with flicker in the normal image points at shading or DLSS-RR.
            dbg = gv_dbgSnowSet ? gv_dbgSnow : gv_albedo * 0.2;
        } else if (pc.debugView == 26u || pc.debugView == 31u) {
            dbg = gv_dbgReliefSet ? gv_dbgRelief : gv_albedo * 0.2;
        } else if (pc.debugView == 25u) {
            dbg = gv_albedo; // wet-relief mask written by the closest hit
        } else if (pc.debugView == 20u) {
            dbg = gv_dbgShadow;
        } else if (pc.debugView == 16u) {
            dbg = gv_dbgGlass;
        } else if (pc.debugView == 15u) {
            dbg = gv_dbgLight;
        } else if (pc.debugView >= 13u) {
            dbg = gv_farLod ? float3(1.0, 1.0, 1.0) : gv_albedo; // ID colours from the closest hit; DH LOD white
        } else if (pc.debugView == 1u) {
            dbg = gv_normal * 0.5 + 0.5;            // world normal -> [0,1]
        } else if (pc.debugView == 2u) {
            dbg = gv_albedo;                        // diffuse albedo
        } else if (pc.debugView == 3u) {
            dbg = float3(gv_depth, gv_depth, gv_depth); // HW reversed-Z depth (near=white, far/sky=black)
        } else if (pc.debugView == 4u) {
            dbg = float3(gv_rough, gv_rough, gv_rough); // roughness
        } else if (pc.debugView == 6u) {
            dbg = gv_specAlb;                       // specular albedo
        } else if (pc.debugView == 7u) {
            dbg = float3(clamp(0.5 + specMotion * 0.05, 0.0, 1.0), 0.5); // reflection motion
        } else if (pc.debugView == 8u) {
            dbg = float3(gv_emission, gv_emission, gv_emission); // resolved emission mask/strength
        } else if (pc.debugView == 9u) {
            float3 sourceColor = gv_emissionSource == EMISSION_SOURCE_OVERRIDE ? float3(1.0, 0.2, 1.0)
                    : gv_emissionSource == EMISSION_SOURCE_LAB_PBR ? float3(0.15, 0.8, 1.0)
                    : gv_emissionSource == EMISSION_SOURCE_HEURISTIC ? float3(1.0, 0.45, 0.05)
                    : gv_emissionSource == EMISSION_SOURCE_UNIFORM ? float3(1.0, 1.0, 1.0)
                    : float3(0.0, 0.0, 0.0);
            dbg = sourceColor * (gv_emissionSource == EMISSION_SOURCE_NONE
                    ? 0.0 : max(0.2, clamp(gv_emission, 0.0, 1.0)));
        } else {
            dbg = float3(clamp(0.5 + motion * 0.05, 0.0, 1.0), 0.5); // motion: red=+x, green=+y
        }
        outImage[pix] = float4(dbg, 1.0);
        return;
    }

    // Single noisy estimate; the denoiser (DLSS-RR) handles temporal convergence.
    // The storage image is RGBA16F. Preserve representable HDR values and saturate only overflow
    // peaks from near-field microfacet highlights instead of feeding infinities into DLSS RR.
    // View 34: paint pixels whose estimate is not a finite number (clamp turns them black) bright magenta.
    if (pc.debugView == 34u && !all(isfinite(frameRadiance))) frameRadiance = float3(50.0, 0.0, 50.0);
    outImage[pix] = float4(clamp(frameRadiance,float3(0,0,0),float3(65504,65504,65504)), 1.0);
}
