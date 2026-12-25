// Shared definitions for all ray-tracing stages. The generateShaderRecords task generates typed Java
// records and serializers from Slang reflection.
module world_common;

// Read-only device pointer with explicit std430 layout. The layout parameter is LOAD-BEARING: a bare
// Ptr<T> gets Slang's "natural" layout (no vec4 16-byte alignment → e.g. WorldPush.sunDir lands at 200
// instead of the Java writer's 208, silently reading garbage) and additionally requires the
// scalarBlockLayout device feature. Keep std430 unless RtDeviceBringup explicitly enables that feature;
// this alias is the single layout switch and generated Java serialization stays in lock-step.
public typealias ConstPtr<T> = Ptr<T, Access.Read, AddressSpace.Device, Std430DataLayout>;

// Push constant block. The hot inline lanes avoid dereferencing WorldPush for values that are read in
// hit shaders or used for raygen control flow.
public struct WorldPushConstants {
    public uint64_t worldPushAddr;
    public uint64_t tableAddr;
    public uint64_t entityTableAddr;
    public uint64_t materialTableAddr;
    // RIS emitter NEE (upstream Caustica #23/#27): read in world.rgen's candidate loop, so kept here rather
    // than behind worldPushAddr. 0 = nothing published.
    public uint64_t lightBufAddr;        // global light buffer (Light records)
    public uint64_t lightAliasAddr;      // power-weighted O(1) alias table (0 = uniform fallback)
    public uint64_t lightLocalAliasAddr; // power aliases relative to each section's range
    public uint64_t lightGridCellAddr;   // dense light grid cell headers (0 = global proposals only)
    public uint64_t lightGridSpanAddr;   // packed weighted section spans referenced by cell headers
    public uint frameIndex;
    public uint debugView;
};

// Block-breaking overlay entry: xyz = breaking block position (rebased, same space as gl_WorldRay*),
// w = bindless entityAlbedoTex slot of the destroy-stage texture.
public struct BreakEntry {
    public int4 posSlot;
};

// Per-frame world data, read through a 64-bit device address. WorldPushData.java is generated from this
// reflected type, including its serializer, byte size, vector/matrix types, and fixed-array capacities.
public struct WorldPush {
    public float4x4 invViewProj;
    public float3   camOffset;
    public uint64_t tableAddr;        // section table
    public uint     frameIndex;
    public float4x4 prevViewProj;
    public float3   camDelta;
    public uint     spp;
    public float2   jitter;
    public uint64_t entityTableAddr;  // entity geometry table
    public uint     flags;            // bit0 camera submerged, bit1 PBR BRDF, bit4 water waves
    public uint     maxBounces;
    public float4   sunDir;           // xyz true sun direction, w dayFactor 0..1
    public float4   lightDir;         // xyz active NEE light dir, w square half-angle (rad)
    public float4   lightRadiance;    // xyz HDR light radiance, w star brightness
    public float4   moonDir;          // xyz moon direction, w moonPhase (0 full .. 4 new)
    public float4   celestial;        // xyz celestial rotation axis, w star angle (rad)
    public float4   sunUv;            // vanilla sun sprite atlas rect (u0,v0,u1,v1)
    public float4   moonUv;           // moon tint (rgb) and blood-moon strength (w); was the vanilla moon sprite rect
    public float4   waterParams;      // xyz camera-biome water tint, w wave time (s)
    public float4   waterAnchor;      // xy world-stable wave anchor; z packed half2 ripple speed/frequency, w density
    public float4x4 curViewProj;      // forward camera-relative view-projection
    public uint     breakCount;
    public uint64_t cloudNoiseAddr;    // optional user-owned 64x64 RGBA8 data
    public float4 cloudWorld;         // absolute camera xyz, rain strength w
    public float4 cloudShape; // coverage bias, density, size, absolute height
    public float4 cloudLight; // brightness, underside, sunlight, wind
    public float4 cloudDetail; // erosion, cirrus, rain response, zero-F0 pack compatibility floor
    public float4 materialParams; // parallax strength and smooth steps
    public float4 mainLightPosition; // rebased xyz, finite radius
    public float4 mainLightColor; // linear intensity
    public float4 offLightPosition;
    public float4 offLightColor;
    public float4 environment; // dimension: 0 overworld, 1 nether, 2 end, 3 custom; wetness; fog scale; camera skylight
    public float4 mediumParams; // water scatter strength, rain strength, sea level, camera in lava
    public float4 dimensionFog; // biome-smoothed linear environment source RGB, extinction
    public float4 visualLight; // emission gain, End halo gain, stars, sky gain
    public float4 surfaceControl; // F0 scale, normal strength, portal brightness, relief shadow strength
    public float4 dimensionControl; // End cycle minutes, Nether gain, puddle coverage, ripple strength
    public float4 torchControl; // x independent torch emission gain, y ITRP sunlight rim strength; zw reserved
    public uint64_t torchGuideAddr; // optional 16^3 float4 continuation hints, not light energy
    public float4 torchGuideOrigin; // rebased lower corner xyz, cell size
    public BreakEntry breaking[8];    // Java capacity and breakCount serialization are generated from this
    public float4x4 dhViewProjection;
    public float4x4 dhInverseViewProjection;
    public int4 dhTextures; // color/depth slots; negative-one depth range; reverse-Z
    // World radiance cache (radiance_cache.slang). cacheCapacity 0 disables every cache path.
    public uint64_t cacheEntriesAddr;
    public uint64_t cacheAccumAddr;
    public uint64_t cacheResolvedAddr;
    public uint cacheCapacity;
    public uint cacheFlags;    // bit0: main pass may terminate eligible indirect paths with cached radiance
    public float4 cacheParams; // x voxels per block of camera distance, y minimum resolved frames, z footprint factor, w update tile
    // Per-frame sky radiance LUT (equirectangular float4) for diffuse continuation misses; 0 = disabled.
    public uint64_t skyLutAddr;
    public uint skyLutWidth;
    public uint skyLutHeight;
    // ITRP NetherColor.glsl NetherLighting(): biome-smoothed Nether ambient (rgb, already * 8e-5).
    public float4 netherLighting;
    public float4   lightRebase;      // xyz hierarchy-to-current rebase, w inverse total light power
    public float4   lightGridOrigin;  // xyz minimum cell origin in rebased blocks, w cell size
    public int4     lightGridDims;    // xyz dense grid dimensions, w snow reflectance (float bits)
    public uint     lightCount;       // packed Light records in pc.lightBufAddr
    public uint     risCandidates;    // RIS candidate count M per diffuse vertex (0 = emitter NEE off)
    public float4   fogControl;       // x height falloff (blocks), y rain fog gain, z far haze strength, w sun in-scatter gain
    public float4   effectControl;    // x night vision + lightning flash ambient (0..1); y view-veil end distance (0 off), z start, w 0 black / 1 snow white
    public float4   warmLightTint;    // ITRP light colours: linear warm (torch) emitter colour; w unused
    // Volumetric clouds (cloud mode 3, itrp_volumetric.slang).
    public float4   cloudVolume0;     // base altitude (abs Y), thickness, coverage clear, coverage rain
    public float4   cloudVolume1;     // density, scale, sunlight clear, sunlight rain
    public float4   cloudVolume2;     // skylight, base noise scale, detail noise scale, detail strength
    public float4   cloudVolume3;     // coverage noise offset, quality, rain density (0 = clear), rain scale (0 = clear)
    // Patchy fog layer ("sea of clouds"): 0 strength = off.
    public float4   fogLayer0;        // bottom abs Y, top abs Y (densest), falloff above top (blocks), strength
    public float4   fogLayer1;        // patch coverage, ambient light gain, sunlight gain, sunlight absorption
    public float4   waterLook0;       // ITRP-look water absorption RGB (log2 per block), in-scatter fill rate
    public float4   waterLook1;       // ITRP-look water in-scatter colour RGB, sun share of the in-scatter
    public float4   waterLook2;       // wave slope gain, wave size (>1 larger), wave speed, base-fog multiplier
    public float4   waterLook3;       // x fog-layer ray cap for sky pixels (blocks), y fog-layer even veil, zw unused
    public uint64_t restirReadAddr;
    public uint64_t restirWriteAddr;
    public float4 reflectorOrigin; // rebased lower corner of 16^3 cells, w = any active sources
    public uint reflectorMask[512]; // eight cells per uint, three axis flags per nibble
};

public static const uint FRAME_FLAG_DISABLE_ORE_EMISSION = 65536u;
public static const uint FRAME_FLAG_COLORED_BLOCK_LIGHTS = 1u << 23;
// Frame flag bits 24-25: glass reflections, 0 off / 1 standard / 2 mirror.
public static const uint FRAME_GLASS_REFLECTION_SHIFT = 24u;
// Frame flag bit 26: disable physical IOR refraction for glass and water (keep Fresnel reflections + straight transmission).
public static const uint FRAME_FLAG_NO_REFRACTION = 1u << 26;
// Two bits inside the authored emission strength field: only valid without OVERRIDE_EMISSION.
public static const uint MATERIAL_COLORED_LIGHT_SHIFT = 13u;
public static const uint FRAME_FLAG_GLASS_CAUSTICS = 1u << 31u;
public static const uint PAYLOAD_GLASS_QUERY = 0x08000000u;
public static const uint FRAME_FLAG_WATER_CAUSTICS = 1u << 29;
public static const uint MATERIAL_FEATURE_SNOW = 32768u;
public static const uint MATERIAL_FEATURE_ORE_EMISSION = 8388608u;

// 32-byte area-light record. Radiance is packed R11G11B10 (albedo * mask * state light, before this fork's
// EMISSIVE_STRENGTH/visual gains, which world.rgen applies exactly as for a direct hit). section packs a
// 9:9:9 grid-relative section coordinate, bits 27-29 the light kind (RtLightCollector.KIND_*) and bit 30
// the normal flip. The rect spans 2U x 2V, so its area is 4|U x V|.
public struct Light {
    public float3 pos;      // rebased world centre
    public uint   le;       // bitcast R11G11B10 radiance
    public uint   halfUxy;  // half2(U.x, U.y)
    public uint   halfUzVx; // half2(U.z, V.x)
    public uint   halfVyz;  // half2(V.y, V.z)
    public uint   section;
};

// Eight-byte Vose alias-table column. PDFs are reconstructed from the selected Light.
public struct LightAlias {
    public uint  aliasIndex;
    public float accept;
};

// Dense light grid cell entry. Empty coordinates have spanCount=0.
public struct LightGridCell {
    public uint spanOffset;
    public uint spanCount;
    public float invWeightSum;
};

// One 16-byte Vose alias column for a cell's section distribution. The two light counts are uint16s.
public struct LightGridSpan {
    public uint firstLight;
    public uint aliasFirstLight;
    public uint packedLightCounts; // low16 self, high16 alias
    public float accept;
};

// TerrainPrim.flags bit 1: this emissive quad is in the light buffer (bit 0 is the sky-access marker).
public static const uint TERRAIN_PRIM_IN_LIGHT_BUFFER = 2u;
// Cutout face with a coincident back face: any-hit accepts it only from the side it faces (RtTerrainMesher).
public static const uint TERRAIN_PRIM_ONE_SIDED = 4u;
public static const uint TERRAIN_PRIM_FOLIAGE = 8u;
public static const uint TERRAIN_PRIM_RELIEF = 16u; // cutout face of a solid object: parallax allowed
public static const uint TERRAIN_PRIM_VERTEX_ALPHA = 32u;

// Radiance-ray payload (location 0). Member order and types are a cross-stage ABI.
public struct Payload {
    public float3 albedo;      // hit: block albedo. miss: sky radiance.
    public float3 normal;      // hit: geometric normal, viewer-oriented.
    public float  hitT;        // >= 0 on hit, < 0 on miss.
    public float3 motionPrev;  // per-vertex world displacement since last frame.
    public float3 f0;          // opaque: specular F0; glass: viewer-oriented geometric boundary normal.
    public uint   flags;       // bits 0..1 material, bit 2 celestial, bit 3 water-entering, bits 4..6 emission source.
    public uint   roughMetal;  // packHalf2x16(roughness, metalness)
    public uint   emissionSss; // packHalf2x16(emission, sss)
    public uint   iorTransmission; // packHalf2x16(IOR, transmission factor)
    public uint   rayCone;     // trace input: packHalf2(width,spread); HAS_RELIEF hit output: float depth bits
    public uint   emissiveColor; // RGB8 emission chromaticity; high byte marks an independent color
};

// Hit-only flag: an opaque height-displaced receiver needs outgoing height-field visibility.
// Query-only alias: invoke its retained hit object without another traversal or a larger payload.
public static const uint PAYLOAD_HAS_RELIEF = 0x10000000u;
public static const uint PAYLOAD_RELIEF_QUERY = 0x20000000u;
public static const uint SHADOW_WATER_SURFACE_QUERY = 0x20000000u;
// Rain-veil transmittance query (world.rgen rainVeilTransmittance): payload.hitT carries this sentinel in,
// albedo.x accumulates the product of (1 - streak opacity), albedo.y carries the per-frame opacity scale.
public static const float RAIN_VEIL_QUERY = -7.0;
// Shadow payload roughMetal marker for the back-light (SSS) transmission ray: tagged foliage dims it instead of
// blocking it, so canopies of fully opaque leaf textures still pass light through their depth.
public static const uint SSS_QUERY_MARK = 0x55C0FFEEu;
// Flat block glass (including block-item geometry) supplies RR guides from the optical continuation.
// The legacy name describes the slab model, not whether its entity has a motion vector.
public static const uint PAYLOAD_STATIC_GLASS = 0x40000000u;
// Opaque-hit alias of the same bit: preserve cutout alpha-testing on indirect continuation rays
// (e.g. item frames holding 2D cutout items) without triggering armorSkinLit's sun-ray offset.
public static const uint PAYLOAD_PRESERVE_CUTOUTS = 0x40000000u;
// Trace-input alias of the same bit: the radiance ray travels inside water. Closest hit reads it on entry,
// before it replaces flags; a submerged floor must not take rain wetness through the water above it.
public static const uint PAYLOAD_SUBMERGED_TRACE = 0x40000000u;
// torchControl.w packs, low to high: sun glow (below 4), night brightness * 4 in hundredths (below 4000), switches * 4000.
public static const uint LOOK_SWITCH_NO_NEBULA = 1u;
public static const uint LOOK_SWITCH_NO_CLOUD_SHADOW = 2u;
public static const uint LOOK_SWITCH_NO_END_NEBULA = 16u;
// Armour self-shadowing: an armour piece sits a couple of texels off the body, so the body's own light ray
// hits it first and the skin goes black. This bit makes entity surfaces start their light rays outside it.
public static const uint LOOK_SWITCH_ARMOR_SKIN_LIT = 4u;

public uint lookSwitches(float packed) { return uint(floor(packed / 4000.0)); }
public float lookGlowNight(float packed) { return packed - 4000.0 * floor(packed / 4000.0); }
// Hit output in payload.rayCone for a Distant Horizons LOD surface (never a valid packed cone or relief depth).
public static const uint DH_HIT_MARK = 0xFFFFD4D4u;

// Trace-input-only alias. Closest hit consumes this before replacing flags with hit material data.
// Hit-only visibility lanes may reuse the bit; every new radiance ray resets flags first.
public static const uint PAYLOAD_REFLECTION_GUIDE = 256u;
// Trace-input-only alias: caller will not read payload.motionPrev, so closest-hit skips per-vertex
// displacement fetches on indirect bounces and radiance-cache updates.
public static const uint PAYLOAD_SKIP_MOTION = 512u;
public static const uint PAYLOAD_SHOW_CELESTIAL = 4u;
// Miss-input only: this ray is building the sky LUT, so the miss must evaluate the exact sky.
public static const uint PAYLOAD_SKY_LUT_BUILD = 0x80000000u;
// Same bit after a terrain HIT: the emitter is in the RIS light buffer, so raygen gates its direct-hit
// emission on diffuse continuation rays (the previous vertex's RIS already counted it).
public static const uint PAYLOAD_EMITTER_IN_LIST = 0x80000000u;

// Equirectangular sky LUT shared by the builder (raygen) and the consumer (miss).
public float2 skyLutUv(float3 dir) {
    return float2(atan2(dir.z, dir.x) * 0.15915494 + 0.5, acos(clamp(dir.y, -1.0, 1.0)) * 0.31830989);
}
public float3 skyLutDir(float2 uv) {
    float phi = (uv.x - 0.5) * 6.28318531, theta = uv.y * 3.14159265;
    return float3(cos(phi) * sin(theta), cos(theta), sin(phi) * sin(theta));
}
public float3 sampleSkyLut(uint64_t addr, uint w, uint h, float3 dir) {
    float2 p = skyLutUv(dir) * float2(w, h) - 0.5;
    int2 i0 = int2(floor(p));
    float2 f = p - float2(i0);
    ConstPtr<float4> lut = ConstPtr<float4>(addr);
    int x0 = (i0.x % int(w) + int(w)) % int(w), x1 = (x0 + 1) % int(w); // longitude wraps
    int y0 = clamp(i0.y, 0, int(h) - 1), y1 = clamp(i0.y + 1, 0, int(h) - 1);
    float3 a = lerp(lut[y0 * int(w) + x0].xyz, lut[y0 * int(w) + x1].xyz, f.x);
    float3 b = lerp(lut[y1 * int(w) + x0].xyz, lut[y1 * int(w) + x1].xyz, f.x);
    return lerp(a, b, f.y);
}
// Hit-only alias: suppress direct illumination from own analytic held emitters.
public static const uint PAYLOAD_HELD_OWNER = 4u;
// The low half of iorTransmission is a strictly positive IOR. Its unused sign bit tags the
// separately captured first-person receiver without expanding the cross-stage payload.
public static const uint FIRST_PERSON_RECEIVER = 0x8000u;
// Miss-only camera classification; does not change payload storage or hit material semantics.
public static const uint PAYLOAD_CAMERA_MISS = 128u;
// Same lane after a HIT: rain exposure; trace state is reset before every new ray.
public static const uint PAYLOAD_RAIN_EXPOSED = 128u;
// Set by world.rchit on a MATERIAL_WATER hit: true when the incoming ray travels against the prim's
// outward face normal (entering the water volume), false when it exits (water -> air). Bit 2
// (PAYLOAD_SHOW_CELESTIAL) is only meaningful on a miss and this bit only on a hit, so they never need
// to be read together, but they get distinct bits anyway to keep the two concerns unambiguous.
public static const uint PAYLOAD_WATER_ENTERING = 8u;
public static const uint PAYLOAD_EMISSION_SOURCE_SHIFT = 4u;
public static const uint PAYLOAD_EMISSION_SOURCE_MASK = 7u;
public static const uint EMISSION_SOURCE_NONE = 0u;
public static const uint EMISSION_SOURCE_UNIFORM = 1u;
public static const uint EMISSION_SOURCE_HEURISTIC = 2u;
public static const uint EMISSION_SOURCE_LAB_PBR = 3u;
public static const uint EMISSION_SOURCE_OVERRIDE = 4u;
public static const uint EMISSION_SOURCE_PORTAL = 5u;

public static const uint PAYLOAD_MATERIAL_MASK = 3u;
public static const uint MATERIAL_OPAQUE = 0u;
public static const uint MATERIAL_WATER = 1u;
public static const uint MATERIAL_PARTICLE = 2u;
public static const uint MATERIAL_GLASS = 3u;
// The upper byte of emissiveColor also carries geometry and validity tags.
public static const uint PAYLOAD_EMISSION_COLOR_VALID = 0x01000000u;
public static const uint PAYLOAD_STATIC_TERRAIN = 0x80000000u;
public static const uint FRAME_FLAG_ADAPTIVE_DIFFUSE = 1u << 30;

// Entity per-triangle record (48 B). The final lane mirrors TerrainPrim's integer material metadata.
public struct Prim {
    public float4 normal; // xyz = geometric normal, w = per-primitive emission strength
    public float4 tint;
    public uint materialId;
    public uint flags;
    public uint aux0;
    public uint aux1;
};

// Item glint: original float UVs for base alpha, half UVs only for the low-resolution effect texture.
public float2 foilEffectUv(Prim p,float3 bary) {
    uint a=asuint(p.normal.w),b=p.aux0,c=p.aux1;
    return bary.x*float2(f16tof32(a&65535u),f16tof32(a>>16u))
        +bary.y*float2(f16tof32(b&65535u),f16tof32(b>>16u))
        +bary.z*float2(f16tof32(c&65535u),f16tof32(c>>16u));
}

// Terrain per-triangle record (48 B). The final 16-byte lane contains integer geometry-local metadata;
// shared surface parameters live once in MaterialHeader instead of being copied into every triangle.
public struct TerrainPrim {
    public float4 normal;
    public float4 tint;
    public uint materialId;
    public uint flags;
    public uint aux0;
    public uint aux1;
};

public float terrainOpacity(TerrainPrim prim, float3 bary, float textureAlpha) {
    if ((prim.flags & TERRAIN_PRIM_VERTEX_ALPHA) == 0u) return textureAlpha;
    uint a = prim.aux1;
    return textureAlpha * dot(bary, float3(a & 255u, (a >> 8u) & 255u, (a >> 16u) & 255u)) / 255.0;
}

// Low address bit tags a lossless section-local primitive offset table; actual BDA stays aligned.
// Raw records remain supported for sections with no profitable sharing. No Section/Prim ABI change.
public TerrainPrim terrainPrimitive(uint64_t taggedAddress, uint triangle) {
    if ((taggedAddress & uint64_t(1)) == 0) return ConstPtr<TerrainPrim>(taggedAddress)[triangle];
    uint64_t base=taggedAddress & ~uint64_t(1);
    uint offset=ConstPtr<uint>(base)[triangle];
    return ConstPtr<TerrainPrim>(base+uint64_t(offset))[0];
}

public uint64_t terrainUvTriangleAddress(uint64_t taggedAddress, uint triangle) {
    if ((taggedAddress & uint64_t(1)) == 0) return taggedAddress + uint64_t(triangle)*24u;
    uint64_t base=taggedAddress & ~uint64_t(1);
    return base + uint64_t(ConstPtr<uint>(base)[triangle]);
}

// Compiled material record (80 B). Source-format data has already been decoded into canonical pages;
// texturePage indexes the dedicated canonical page arrays. materialUv maps sprite-local UV into the packed
// page, while albedoUv maps the vanilla atlas rectangle back to sprite-local UV.
public struct MaterialHeader {
    public uint model;
    public uint features;        // bits 24..26 = max page LOD, 27 = RGB emission, 28..31 = base LOD
    public uint texturePage;
    public uint extensionOffset; // zero when no optional extension record is present
    public float4 materialUv; // packed-page uvMin.xy + uvExtent.xy
    public float4 albedoUv;   // vanilla atlas uvMin.xy + inverse uvExtent.xy
    public float4 params;  // roughness, metalness, IOR, transmission
    public float4 average; // whole-sprite linear-input average RGBA for translucent shadow filtering
};

public static const uint MATERIAL_FEATURE_SPEC = 1u;
public static const uint MATERIAL_FEATURE_NORMAL = 2u;
public static const uint MATERIAL_FEATURE_HEURISTIC_EMISSION = 4u;
public static const uint MATERIAL_FEATURE_OVERRIDE_EMISSION = 8u;
public static const uint MATERIAL_FEATURE_STOCHASTIC_ALPHA = 16u;
public static const uint MATERIAL_FEATURE_EMISSIVE_TEXTURE = 1u << 27u;
public static const uint MATERIAL_EMISSION_STRENGTH_SHIFT = 8u;
public static const uint MATERIAL_EMISSION_STRENGTH_MASK = 255u;
public static const float MATERIAL_MAX_OVERRIDE_EMISSION_STRENGTH = 4.0;
public static const uint MATERIAL_MAX_LOD_SHIFT = 24u;
public static const uint MATERIAL_MAX_LOD_MASK = 7u;

// Per-section geometry record: packed buffer addresses + per-bucket triangle offsets
// (gl_PrimitiveID restarts at 0 per geometry, so hit shaders re-add triBase[geometryIndex]).
public struct Section {
    public uint64_t primAddr;
    public uint64_t uvAddr;
    public uint triBase[4]; // fixed bucket order: solid/cutout/translucent/water
    public uint64_t idxAddr;  // waving sections only: kept index buffer (0 = static section)
    public uint64_t dispAddr; // waving sections only: float4 per-vertex motion this frame
};

// Entity geometry record: packed buffer addresses, motion, and per-geometry triangle bases. Entity BLAS
// geometry order is opaque/any-hit; PrimitiveIndex restarts at zero for each geometry.
public struct EntityGeom {
    public uint64_t primAddr;
    public uint64_t idxAddr;
    public uint64_t uvAddr;
    public uint64_t dispAddr;
    public float4 rigidDisp;
    public uint triBase[2];
    public uint2 reserved; // x: local held-light owner (body / separately captured hands)
};

// TLAS instance-custom-index encoding + terrain geometry buckets (shared by rahit/rchit).
// Translucent mob texels at or above this alpha shade as a surface (vanilla alpha-blends them mostly over
// what is behind, e.g. the sulfur cube's 75-88% shell); below it they stay a tinted eta=1 veil (slime 63%).
public static const float ENTITY_VEIL_MAX_ALPHA = 0.7;
public static const uint ENTITY_BIT = 0x800000u;
public static const uint PARTICLE_BIT = 0x400000u; // particles share the entity cutout path
public static const uint IDX_MASK = 0x3FFFFFu;     // low 22 bits = geom-table index
public static const uint BUCKET_CUTOUT = 1u;
public static const uint BUCKET_TRANSLUCENT = 2u;
public static const uint BUCKET_WATER = 3u;

// packHalf2x16 equivalent (Slang core module has no GLSL pack builtin; f32tof16 returns the half
// bit-pattern in the low 16 bits).
public uint packHalf2(float2 v) {
    return (f32tof16(v.y) << 16) | (f32tof16(v.x) & 0xFFFFu);
}

public float2 unpackHalf2(uint p) {
    return float2(f16tof32(p & 0xFFFFu), f16tof32(p >> 16));
}

// Vanilla's block/entity atlases are ordinary sRGB-encoded PNGs sampled through a plain UNORM view (no
// hardware sRGB decode), so the raw texel is gamma-encoded. The path tracer's BRDF math (Lambertian/GGX,
// Beer-Lambert, NEE) is only correct on linear radiance/albedo, so every COLOR texture sample (not the
// LabPBR _s/_n data maps, which are already linear data channels) must go through this before it's used
// in any lighting calculation.
public float3 srgbToLinear(float3 c) {
    float3 lo = c / 12.92;
    float3 hi = pow((c + 0.055) / 1.055, float3(2.4, 2.4, 2.4));
    float3 isHi = step(float3(0.04045, 0.04045, 0.04045), c);
    return lerp(lo, hi, isHi);
}
