// Any-hit handles cutout and translucent coverage for radiance rays, plus water transmission for shadows.
//  * terrain (per-section): InstanceID() indexes the section table → uv buffers, interpolate the atlas
//    UV, discard below the cutoff (leaves/grass/glass see-through).
//  * entity (ENTITY_BIT): InstanceID() (low bits) indexes the entity geometry table → interpolate the
//    entity UV, sample the per-prim bindless entity texture, discard transparent texels (so entity
//    cutout — hat/jacket overlays, eyes, capes, … — is see-through). Accepted hits fall through to the
//    closest-hit. Opaque entity geometry bypasses this shader; every alpha/transmissive material shares
//    one non-opaque geometry and routes here through its SBT record.
//
// Radiance and shadow rays share the exact Payload ABI, as Vulkan requires for every stage reachable by
// a trace. Shadow traversal uses albedo as accumulated transmittance and hitT as the nearest-water
// crossing; radiance alpha tests do not touch either field.
import world_common;
import glass_optics;

[[vk::push_constant]] WorldPushConstants pc;

[[vk::binding(2, 0)]] Sampler2D blockAlbedoAtlas;
[[vk::binding(0, 1)]] Sampler2D entityAlbedoTex[];

static const float ALPHA_CUTOFF = 0.5;        // terrain (matches the cutout block models)
static const float ENTITY_ALPHA_CUTOFF = 0.1; // entities: only discard near-fully-transparent texels
static const float WATER_SHADOW_TINT = 0.5;
static const float SSS_FOLIAGE_OPEN = 0.33; // back-light share of one vanilla leaf face (its hole fraction)

// Progressive 8x8 blue-noise-style alpha threshold pattern, with a golden-ratio temporal rotation. This keeps
// translucent entity hits stochastic, but trades per-pixel white noise for a stable spatial distribution
// that temporal upscaling can integrate with less sparkle.
static const float ALPHA_DITHER_8X8[64] = {
    0.281250, 0.968750, 0.375000, 0.859375, 0.250000, 0.937500, 0.406250, 0.812500,
    0.593750, 0.187500, 0.734375, 0.046875, 0.578125, 0.218750, 0.703125, 0.015625,
    0.453125, 0.765625, 0.328125, 0.921875, 0.484375, 0.796875, 0.343750, 0.890625,
    0.640625, 0.093750, 0.546875, 0.156250, 0.671875, 0.078125, 0.515625, 0.125000,
    0.265625, 0.953125, 0.421875, 0.828125, 0.296875, 0.984375, 0.390625, 0.843750,
    0.562500, 0.234375, 0.687500, 0.000000, 0.609375, 0.203125, 0.718750, 0.031250,
    0.468750, 0.781250, 0.359375, 0.875000, 0.437500, 0.750000, 0.312500, 0.906250,
    0.656250, 0.062500, 0.500000, 0.140625, 0.625000, 0.109375, 0.531250, 0.171875
};

float alphaDitherThreshold(uint salt) {
    uint2 p = (DispatchRaysIndex().xy + uint2(salt * 3u, salt * 5u)) & uint2(7u, 7u);
    float base = ALPHA_DITHER_8X8[int(p.y * 8u + p.x)];
    return frac(base + float((pc.frameIndex + salt) & 255u) * 0.61803398875);
}

#include "dh_visibility.slang"

// world.rchit's rayConeTextureLod for the particle path, reproduced for the rain-veil query.
float rainVeilEdge(float3 p0, float3 p1, float2 uv0, float2 uv1, float2 size) {
    float worldLen = length(p1 - p0);
    return worldLen <= 1.0e-7 ? 0.0 : length((uv1 - uv0) * size) / worldLen;
}
float rainVeilLod(uint rayCone, Sampler2D tex, float3 p0, float3 p1, float3 p2, float2 uv0, float2 uv1, float2 uv2) {
    uint w, h; tex.GetDimensions(w, h); float2 size = float2(w, h);
    float texelsPerWorld = max(rainVeilEdge(p0, p1, uv0, uv1, size), max(rainVeilEdge(p1, p2, uv1, uv2, size), rainVeilEdge(p2, p0, uv2, uv0, size)));
    float2 cone = unpackHalf2(rayCone);
    float width = max(cone.x + cone.y * max(RayTCurrent(), 0.0), 1.0e-5);
    return clamp(log2(max(width * texelsPerWorld, 1.0e-4)), 0.0, 12.0);
}

[shader("anyhit")]
void main(inout Payload payload, in BuiltInTriangleIntersectionAttributes attr) {
    uint pid = PrimitiveIndex();
    float2 attribs = attr.barycentrics;
    float3 bary = float3(1.0 - attribs.x - attribs.y, attribs.x, attribs.y);

    uint instanceKind = InstanceID() & (ENTITY_BIT | PARTICLE_BIT);
    bool waterSurfaceQuery = (payload.flags & SHADOW_WATER_SURFACE_QUERY) != 0u
        && (RayFlags() & RAY_FLAG_SKIP_CLOSEST_HIT_SHADER) != 0u;
    if (instanceKind != 0u) {
        if (waterSurfaceQuery) {
            if (instanceKind == ENTITY_BIT) {
                EntityGeom geom = ConstPtr<EntityGeom>(pc.entityTableAddr)[InstanceID() & IDX_MASK];
                Prim prim = ConstPtr<Prim>(geom.primAddr)[pid + geom.triBase[GeometryIndex()]];
                MaterialHeader material = ConstPtr<MaterialHeader>(pc.materialTableAddr)[prim.materialId];
                float3 n = mul((float3x3)ObjectToWorld3x4(), prim.normal.xyz);
                if (material.model == MATERIAL_WATER && n.y > 0.6 * length(n)) {
                    payload.hitT = payload.hitT < 0.0 ? RayTCurrent() : min(payload.hitT, RayTCurrent());
                }
            }
            IgnoreHit();
            return;
        }
        EntityGeom g = ConstPtr<EntityGeom>(pc.entityTableAddr)[InstanceID() & IDX_MASK];
        pid += g.triBase[GeometryIndex()];
        ConstPtr<uint> indices = ConstPtr<uint>(g.idxAddr);
        ConstPtr<float2> uvs = ConstPtr<float2>(g.uvAddr);
        uint i0 = indices[3u * pid + 0u];
        uint i1 = indices[3u * pid + 1u];
        uint i2 = indices[3u * pid + 2u];
        float2 uv = bary.x * uvs[i0] + bary.y * uvs[i1] + bary.z * uvs[i2];
        Prim epr = ConstPtr<Prim>(g.primAddr)[pid];
        if (payload.hitT == RAIN_VEIL_QUERY) {
            // Every streak in front of the visible surface, in any order: the veil composite is order
            // independent. Same streak test (LOD 0, >= 0.1) and same opacity (ray-cone LOD alpha) as the
            // closest-hit/raygen veil it replaces.
            if (instanceKind == PARTICLE_BIT && (epr.flags & 32768u) != 0u) {
                int slot = int(epr.tint.w + 0.5);
                float a0 = entityAlbedoTex[NonUniformResourceIndex(slot)].SampleLevel(uv, 0.0).a;
                if((epr.flags&512u)!=0u)a0*=dot(bary,float3(epr.aux0&255u,(epr.aux0>>8u)&255u,(epr.aux0>>16u)&255u)/255.0);
                if (a0 >= 0.1) {
                    float3x3 o2w = (float3x3)ObjectToWorld3x4();
                    float lod = rainVeilLod(payload.rayCone, entityAlbedoTex[NonUniformResourceIndex(slot)],
                            mul(o2w, HitTriangleVertexPosition(0)), mul(o2w, HitTriangleVertexPosition(1)),
                            mul(o2w, HitTriangleVertexPosition(2)), uvs[i0], uvs[i1], uvs[i2]);
                    float mask = entityAlbedoTex[NonUniformResourceIndex(slot)].SampleLevel(uv, lod).a;
                    payload.albedo.x *= 1.0 - saturate(mask * payload.albedo.y);
                }
            }
            IgnoreHit();
            return;
        }
        if((epr.flags&2048u)!=0u) {
            dhVisibility(payload,g,epr);
            return;
        }

        // Floating text stays visible to radiance rays without occluding light.
        if (instanceKind == ENTITY_BIT && (epr.flags & 256u) != 0u
                && (RayFlags() & RAY_FLAG_SKIP_CLOSEST_HIT_SHADER) != 0u) {
            IgnoreHit();
            return;
        }

        int texSlot = int(epr.tint.w + 0.5);
        bool bakedFoil=instanceKind==ENTITY_BIT && (epr.flags&16384u)!=0u;
        if(bakedFoil && entityAlbedoTex[NonUniformResourceIndex(epr.flags>>16u)].SampleLevel(uv,0).a<ENTITY_ALPHA_CUTOFF) {
            IgnoreHit();return;
        }
        // Baked foil shades the base material plus a faint deterministic tint, never an opaque/noisy shell.
        if(bakedFoil) {
            if ((RayFlags() & RAY_FLAG_SKIP_CLOSEST_HIT_SHADER) != 0u && (epr.flags & 8192u) == 0u) IgnoreHit();
            return;
        }
        MaterialHeader materialHeader = (MaterialHeader)0;
        if (instanceKind == ENTITY_BIT) {
            materialHeader = ConstPtr<MaterialHeader>(pc.materialTableAddr)[epr.materialId];
            // Glass alpha controls the slab tint, not geometric coverage. Dropping
            // low-alpha texels makes a held clear-glass block disappear exactly where
            // its refraction should be visible. The closest-hit shader samples the
            // texture once and resolves that tint; skip the duplicate any-hit fetch.
            // Shadow rays still sample below to filter transmitted light by texel.
            if (materialHeader.model == MATERIAL_GLASS
                    && (RayFlags() & RAY_FLAG_SKIP_CLOSEST_HIT_SHADER) == 0u) return;
        }
        float2 effectUv=uv;
        float4 texel = entityAlbedoTex[NonUniformResourceIndex(texSlot)].SampleLevel(effectUv, 0.0);
        if((epr.flags&512u)!=0u)texel.a*=dot(bary,float3(epr.aux0&255u,(epr.aux0>>8u)&255u,(epr.aux0>>16u)&255u)/255.0);
        bool stochasticAlpha = instanceKind == PARTICLE_BIT;
        // ITRP-style rain: a rain texel is either part of the streak (alpha >= 0.1) or absent. The
        // streak's opacity is applied as a deterministic veil in world.rgen, never as random coverage.
        if (instanceKind == PARTICLE_BIT && (epr.flags & 32768u) != 0u) {
            if (texel.a < 0.1 || (RayFlags() & RAY_FLAG_SKIP_CLOSEST_HIT_SHADER) != 0u) IgnoreHit();
            return;
        }
        if (instanceKind == ENTITY_BIT) {
            stochasticAlpha = (materialHeader.features & MATERIAL_FEATURE_STOCHASTIC_ALPHA) != 0u;
            if((materialHeader.features & 524288u)!=0u) {
                // Additive layers carry RGB intensity, often with alpha=1 on a black background.
                // Black is transparent; using alpha alone turns foil/energy shells into solid masks.
                if((RayFlags() & RAY_FLAG_SKIP_CLOSEST_HIT_SHADER)!=0u) {IgnoreHit();return;}
                // Deterministic decal: a bright texel is the glowing layer (its closest hit shades the
                // layer colour and emission), a dark one is absent. The layer is coplanar with the body,
                // so it cannot pass light through like a veil; a random half-coverage crawled under RR.
                if(max(texel.r,max(texel.g,texel.b))<.3) {IgnoreHit();return;}
                return;
            }
            if((materialHeader.features & 32u)!=0u)return; // special portal plane, not sampled star alpha cutout
        }
        // Low alpha in a glass texture is weak colorant, not an opening in
        // the slab. Keep both radiance and shadow boundaries continuous.
        bool shadowQuery = (RayFlags() & RAY_FLAG_SKIP_CLOSEST_HIT_SHADER) != 0u;
        if (stochasticAlpha && instanceKind == ENTITY_BIT && (materialHeader.features & 524288u) == 0u
                && materialHeader.model != MATERIAL_GLASS) {
            // Translucent mob layers (slime shell, ...) are a tinted veil, never a random coverage
            // mask: the closest hit turns texels below 0.99 alpha into a clear eta=1 slab, and shadows
            // are filtered by the same tint. No random number at all, so nothing for DLSS-RR to crawl.
            float a = clamp(texel.a, 0.0, 1.0);
            if (a < 0.02) { IgnoreHit(); return; }
            if (shadowQuery && a < ENTITY_VEIL_MAX_ALPHA) {
                payload.albedo *= glassBoundaryTransmission(glassSlabTint(srgbToLinear(texel.rgb) * epr.tint.rgb, a), 1.0);
                IgnoreHit();
            }
            return;
        }
        if (materialHeader.model != MATERIAL_GLASS) {
            // EVERY entity texel test is a cutout test now, never a random coverage mask.
            //
            // The dither that used to live here rolled a per-frame threshold against the texel alpha, so
            // every partly transparent texel of a mob/player layer (resource-pack HD skins and ETF overlay
            // layers are full of them) flipped in and out per frame. DLSS-RR cannot integrate a mask that
            // changes with the frame index: the model came out covered in white sparkle, worst on the lit
            // side, and the same pixels leaked over everything behind it. Translucent mob layers are
            // already a tinted veil (see the branch above, and the eta=1 slab in the closest hit), so
            // coverage here only has to remove genuinely empty texels.
            if (texel.a < ENTITY_ALPHA_CUTOFF) {
                IgnoreHit();
            }
        }

        // Radiance rays accept the surface and continue to closest-hit. Shadow rays use the same material
        // model here so entity dielectrics transmit instead of becoming opaque shadow blockers.
        bool shadowRay = (RayFlags() & RAY_FLAG_SKIP_CLOSEST_HIT_SHADER) != 0u;
        if (instanceKind == ENTITY_BIT && shadowRay && materialHeader.model == MATERIAL_GLASS) {
            float3 tint=glassSlabTint(srgbToLinear(texel.rgb)*epr.tint.rgb,texel.a);
            payload.albedo*=glassShadowBoundary(tint,materialHeader.params.z,materialHeader.params.w);
            IgnoreHit();
        }
        if (instanceKind == ENTITY_BIT && shadowRay && materialHeader.model == MATERIAL_WATER) {
            float3 tint = srgbToLinear(texel.rgb) * epr.tint.rgb;
            payload.albedo *= lerp(float3(1.0, 1.0, 1.0), tint, WATER_SHADOW_TINT)
                    * clamp(materialHeader.params.w, 0.0, 1.0);
            payload.hitT = payload.hitT < 0.0 ? RayTCurrent() : min(payload.hitT, RayTCurrent());
            IgnoreHit();
        }
        return;
    }

    Section sec = ConstPtr<Section>(pc.tableAddr)[InstanceID()];
    uint bucket = GeometryIndex();
    uint tri = pid + sec.triBase[bucket];
    if (waterSurfaceQuery) {
        if (bucket == BUCKET_WATER && terrainPrimitive(sec.primAddr, tri).normal.y > 0.6) {
            payload.hitT = payload.hitT < 0.0 ? RayTCurrent() : min(payload.hitT, RayTCurrent());
        }
        IgnoreHit();
        return;
    }

    // Water radiance rays use a closest-hit-only SBT record. Shadow rays run this record: tint sunlight by
    // the biome water color, then keep walking so submerged terrain is lit by colored transmission.
    if (bucket == BUCKET_WATER) {
        TerrainPrim pr = terrainPrimitive(sec.primAddr,tri);
        payload.albedo *= lerp(float3(1.0, 1.0, 1.0), pr.tint.rgb, WATER_SHADOW_TINT);
        // Record the NEAREST water crossing (any-hit order is arbitrary) in the otherwise-unused alpha
        // lane. For an underwater shading point this is the exit point of its sun shadow ray, where
        // world.rgen evaluates the wave-refraction caustic. visibility() seeds the -1 sentinel.
        payload.hitT = payload.hitT < 0.0 ? RayTCurrent() : min(payload.hitT, RayTCurrent());
        IgnoreHit();
        return;
    }

    // Dielectric boundaries use alpha as tint. Other translucent faces use it as coverage.
    if (bucket == BUCKET_TRANSLUCENT) {
        TerrainPrim pr = terrainPrimitive(sec.primAddr,tri);
        MaterialHeader materialHeader = ConstPtr<MaterialHeader>(pc.materialTableAddr)[pr.materialId];
        bool shadow = (RayFlags() & RAY_FLAG_SKIP_CLOSEST_HIT_SHADER) != 0u;
        bool dielectric = materialHeader.model == MATERIAL_GLASS;
        if (dielectric && !shadow) return;
        if ((materialHeader.features & 96u) != 0u) return;
        ConstPtr<float2> coords = ConstPtr<float2>(terrainUvTriangleAddress(sec.uvAddr, tri));
        float2 coord = bary.x * coords[0] + bary.y * coords[1] + bary.z * coords[2];
        float4 texel = blockAlbedoAtlas.SampleLevel(coord, 0.0);
        float opacity = terrainOpacity(pr, bary, texel.a);
        if (shadow) {
            if (dielectric) {
                float3 tint = glassSlabTint(srgbToLinear(texel.rgb) * pr.tint.rgb, opacity);
                payload.albedo *= glassShadowBoundary(tint, materialHeader.params.z, materialHeader.params.w);
                // Shadow payload only. Any-hit order is unspecified: retain the closest
                // boundary and the far distance, independently of water in hitT.
                float t = RayTCurrent();
                if (payload.motionPrev.x <= 0.0 || t < payload.motionPrev.x) {
                    payload.motionPrev.x = t;
                    payload.motionPrev.z = materialHeader.params.z;
                    payload.normal = normalize(pr.normal.xyz);
                    payload.f0 = tint * saturate(materialHeader.params.w);
                }
                payload.motionPrev.y = max(t,payload.motionPrev.y);
            } else {
                if (opacity >= 1.0) return;
                payload.albedo *= 1.0 - opacity;
            }
            IgnoreHit();
        } else if (opacity <= 0.0 || (opacity < 1.0
                && opacity <= alphaDitherThreshold((tri >> 1u) + InstanceID() * 31u))) {
            IgnoreHit();
        }
        return;
    }

    // Cutout geometry: alpha from the atlas. PrimitiveIndex() restarts at 0 per geometry, so re-add this
    // bucket's triangle base to index the section's packed corner-UV array (3 UVs per triangle).
    // One-sided cutout face (a cross plant's front/back pair, RtTerrainMesher.markTwoSidedPair): like raster
    // back-face culling, only the face pointing at the ray counts, else the mirrored back face doubles the blades.
    TerrainPrim cpr = terrainPrimitive(sec.primAddr, tri);
    if ((cpr.flags & TERRAIN_PRIM_ONE_SIDED) != 0u && dot(cpr.normal.xyz, WorldRayDirection()) > 0.0
            && (ConstPtr<WorldPush>(pc.worldPushAddr)[0].flags & (1u << 21)) == 0u) {
        IgnoreHit();
        return;
    }
    ConstPtr<float2> uvs = ConstPtr<float2>(terrainUvTriangleAddress(sec.uvAddr,tri));
    float2 uv = bary.x * uvs[0] + bary.y * uvs[1] + bary.z * uvs[2];
    float4 cutTexel = blockAlbedoAtlas.SampleLevel(uv, 0.0);
    if (cutTexel.a < ALPHA_CUTOFF) {
        IgnoreHit();
        return;
    }
    // Back-light transmission ray (world.rgen visibilitySss). Vanilla-style leaves are about a third holes, which
    // is what lets backlit canopies glow. Denser leaf sprites (modded packs, ~10% holes) blocked nearly all of it
    // and read as dark solid cubes. Their solid texels pass the deficit so every leaf face transmits at least the
    // vanilla share; sprites already that open are unchanged.
    if (payload.roughMetal == SSS_QUERY_MARK && (RayFlags() & RAY_FLAG_SKIP_CLOSEST_HIT_SHADER) != 0u
            && (cpr.flags & TERRAIN_PRIM_FOLIAGE) != 0u) {
        float coverage = ConstPtr<MaterialHeader>(pc.materialTableAddr)[cpr.materialId].average.a;
        float pass = coverage > 1.0e-3 ? saturate((SSS_FOLIAGE_OPEN - (1.0 - coverage)) / coverage) : 0.0;
        if (pass > 0.0) {
            float3 leaf = srgbToLinear(cutTexel.rgb) * cpr.tint.rgb;
            leaf /= max(max(leaf.r, max(leaf.g, leaf.b)), 1.0e-3);
            payload.albedo *= pass * leaf;
            if (max(payload.albedo.r, max(payload.albedo.g, payload.albedo.b)) > 1.0e-3) IgnoreHit();
        }
    }
}
