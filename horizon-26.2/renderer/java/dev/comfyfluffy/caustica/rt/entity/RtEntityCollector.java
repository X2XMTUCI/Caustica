package dev.comfyfluffy.caustica.rt.entity;

import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.mixin.ModelPartAccessor;
import dev.comfyfluffy.caustica.mixin.RenderSetupAccessor;
import dev.comfyfluffy.caustica.mixin.RenderTypeAccessor;
import dev.comfyfluffy.caustica.rt.RtFrameStats;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import net.fabricmc.fabric.api.client.renderer.v1.Renderer;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.Mesh;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.MeshView;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.MutableQuadView;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadEmitter;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadView;
import net.fabricmc.fabric.api.client.rendering.v1.SubmitRenderPhase;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.MovingBlockRenderState;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.feature.submit.SubmitNode;
import net.minecraft.client.renderer.gizmos.DrawableGizmoPrimitives;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.ARGB;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.util.RandomSource;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import dev.comfyfluffy.caustica.rt.material.RtMaterials;
import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry;

import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * A {@link SubmitNodeCollector} that intercepts supported entity submissions and renders them straight
 * into an {@link RtEntityCapture}, reusing vanilla's posing and animation. Models, items, blocks, text,
 * custom quads, and line primitives are captured; screen-space effects and debug geometry are ignored.
 *
 * <p>Driven once per entity per frame: {@link #begin} sets the capture, then {@code
 * EntityRenderDispatcher.submit} fans out into {@code submitModel} here. Reused across entities.
 */
public final class RtEntityCollector implements SubmitNodeCollector {
    /** Identifies our vertex sinks without confusing GUI previews with world RT capture. */
    public static boolean isGeometryCapture(VertexConsumer consumer) {
        return consumer instanceof RtEntityCapture || consumer instanceof RtCustomQuadVertexConsumer;
    }

    private static final Direction[] DIRECTIONS = Direction.values();
    private static final Predicate<Direction> NEVER_CULL = direction -> false;
    // Vanilla leash constants (LeashFeatureRenderer.LEASH_RENDER_STEPS / LEASH_WIDTH).
    private static final int LEASH_STEPS = 24;
    private static final float LEASH_WIDTH = 0.05f;
    // Shared all-zero UV quad for untextured geometry (leash/line ribbons on the white slot).
    private static final float[] ZERO_UV = new float[4];

    private RtEntityCapture capture;
    private boolean itemFoil;
    private boolean profileDynamicEntity;
    private final RtEntityCapture parityCapture = new RtEntityCapture();
    private final RtCuboidEmitter cuboidEmitter = new RtCuboidEmitter();
    // Lazy FRAPI emitter used for contained and moving block models. Its callback reads the synchronous
    // context fields below; the entity collector itself is render-thread confined.
    private QuadEmitter blockQuadEmitter;
    private Matrix4f emittedBlockPose;
    private BlockAndTintGetter emittedBlockView;
    private BlockState emittedBlockState;
    private BlockPos emittedBlockPos;
    private float emittedBlockOffsetX, emittedBlockOffsetY, emittedBlockOffsetZ;
    private final RandomSource emittedBlockRandom = RandomSource.create();
    private static final boolean CATHARSIS_LOADED = net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("catharsis");
    private boolean entityOnRealPath; // per entity capture; see submitModel
    // Set by order(int) for the very next submitModel call (banner/shield pattern-layer stacking), then
    // consumed. Baked-quad paths (addQuad) don't use ordering and always reset the capture's order to 0.
    private int pendingOrder;
    private final BakedQuadLayers bakedLayers = new BakedQuadLayers();
    private final RtTextVertexConsumer textVertexConsumer = new RtTextVertexConsumer();
    private final TextGlyphVisitor textGlyphVisitor = new TextGlyphVisitor();
    private final RtCustomQuadVertexConsumer customQuadVertexConsumer = new RtCustomQuadVertexConsumer();
    private final RtLineVertexConsumer lineVertexConsumer = new RtLineVertexConsumer();
    // Staging for Fabric Renderer API mesh quads (addMeshQuad); reused across quads, single-threaded.
    private final float[] meshX = new float[4], meshY = new float[4], meshZ = new float[4];
    private final float[] meshU = new float[4], meshV = new float[4];
    private final Vector3f meshPos = new Vector3f();
    // Vanilla already computes the Glowing-effect outline colour (opaque team colour, or 0 when not
    // glowing) per submitModel call — see EntityRenderer.extractCommon's outlineColor. Every submitModel
    // call for one entity carries the same value, so the last non-zero one seen this entity is enough.
    private int outlineColor;
    // Opt-in first-person probe counters (see RtFirstPerson.probe()); written only with -Dcaustica.enhanced.punchyProbe=true.
    public static int probeModel, probeItem, probeCustomGeometry, probeBlockModel, probeShapeOutline, probeOrdered;
    /** Cubes and distinct model kinds seen through the hand collector this second. */
    public static long probeModelCubes;
    public static final java.util.LinkedHashSet<String> probeModelKinds = new java.util.LinkedHashSet<>();
    /** Only the first-person hand collector counts; the entity collector shares these statics. */
    private boolean probeHand;
    private record ModelSurface(int start, int end) {}
    private final java.util.IdentityHashMap<ModelPart, ModelSurface> modelSurfaces = new java.util.IdentityHashMap<>();
    private final java.util.IdentityHashMap<ModelPart, Integer> modelLayerOrders = new java.util.IdentityHashMap<>();
    private final java.util.IdentityHashMap<Class<?>, Integer> modelClassOrders = new java.util.IdentityHashMap<>();
    /** Glow item frames draw their item full-bright in vanilla; set around that entity's submit only. */
    float itemEmissionFloor;
    public void probeHand(boolean on) { probeHand = on; }
    /** Clears the aggregate probe counters; called once per emitted log line. */
    public static void resetProbeCounters() {
        probeModel = 0; probeItem = 0; probeCustomGeometry = 0; probeBlockModel = 0; probeShapeOutline = 0; probeOrdered = 0;
        probeModelCubes = 0; probeModelKinds.clear();
    }

    /**
     * Point the collector at the capture buffer for the next {@code dispatcher.submit}, resetting the
     * outline colour for the entity about to be captured. The end-of-entity {@code begin(null)} detach
     * call must NOT reset it — {@link RtEntities} reads {@link #outlineColor()} after that detach.
     */
    boolean suppressTextShadows;

    private final java.util.ArrayList<Runnable> deferredModelLayers = new java.util.ArrayList<>();
    private final PoseStack deferredModelPose = new PoseStack();

    void finishSubmissions() {
        try { for (var layer : deferredModelLayers) layer.run(); }
        finally { deferredModelLayers.clear(); }
    }

    public void begin(RtEntityCapture capture, boolean profileDynamicEntity) {
        deferredModelLayers.clear();
        entityOnRealPath = false;
        // Submissions that arrive before the RT material snapshot exists cannot be consumed later; their
        // sprites/atlases would also fail material resolution mid-frame. Modded first-person layers (Punchy
        // submits translucent arm overlays and the held item this early) hit exactly that window, so drop the
        // capture instead of failing the frame - the geometry is simply absent until the tables are ready.
        this.capture = capture != null && RtMaterialRegistry.INSTANCE.isReady() ? capture : null;
        this.profileDynamicEntity = this.capture != null && profileDynamicEntity;
        if (capture != null) {
            this.outlineColor = 0;
            this.pendingOrder = 0;
            modelSurfaces.clear();
            modelLayerOrders.clear();
            modelClassOrders.clear();
        }
    }

    /** This entity's Glowing-effect outline colour (opaque ARGB), or 0 if it isn't glowing. */
    public int outlineColor() {
        return outlineColor;
    }

    /** Release model/resource-pack-owned CPU caches after reload or RT shutdown. */
    public void clearCaches() {
        cuboidEmitter.clear();
        blockQuadEmitter = null;
    }

    //? if <26.3 {
    @Override
    public <S> void submitModel(Model<? super S> model, S state, PoseStack poseStack, RenderType renderType,
                                int lightCoords, int overlayCoords, int tintedColor, TextureAtlasSprite sprite,
                                int outlineColor, ModelFeatureRenderer.CrumblingOverlay crumblingOverlay) {
    //?} else {
    /*// 26.3 split block-breaking overlays into submitCrumblingOverlay and passes a UvMapping (sprites implement it).
    @Override
    public <S> void submitCrumblingOverlay(Model<? super S> model, S state, PoseStack poseStack, RenderType renderType,
                                int lightCoords, int overlayCoords, int outlineColor,
                                ModelFeatureRenderer.CrumblingOverlay crumblingOverlay) {
    }

    @Override
    public void submitTextBackground(PoseStack poseStack, float x0, float y0, float x1, float y1, int color,
                                Font.DisplayMode displayMode, int lightCoords) {
    }

    @Override
    public <S> void submitModel(Model<? super S> model, S state, PoseStack poseStack, RenderType renderType,
                                int lightCoords, int overlayCoords, int tintedColor,
                                net.minecraft.client.renderer.texture.UvMapping uvMapping, int outlineColor) {
        TextureAtlasSprite sprite = uvMapping instanceof TextureAtlasSprite atlasSprite ? atlasSprite : null;
    *///?}
        boolean customLayer = model.getClass().getName().equals("com.tom.cpm.client.CustomModelLayer");
        if (customLayer && capture != null) {
            var pose = poseStack.last().copy();
            int order = pendingOrder;
            pendingOrder = 0;
            deferredModelLayers.add(() -> {
                deferredModelPose.last().set(pose);
                pendingOrder = order;
                captureModelLayer(model,state,deferredModelPose,renderType,lightCoords,overlayCoords,tintedColor,sprite,outlineColor,true);
            });
        } else captureModelLayer(model,state,poseStack,renderType,lightCoords,overlayCoords,tintedColor,sprite,outlineColor,customLayer);
    }
    private <S> void captureModelLayer(Model<? super S> model, S state, PoseStack poseStack, RenderType renderType,
            int lightCoords, int overlayCoords, int tintedColor, TextureAtlasSprite sprite, int outlineColor, boolean customLayer) {
        if (probeHand && RtFirstPerson.probe()) {
            probeModel++;
            int cubes = countVisibleCuboids(model.root());
            probeModelCubes += cubes;
            if (probeModelKinds.size() < 6) probeModelKinds.add(model.getClass().getSimpleName() + ":" + cubes);
        }
        if (capture == null) {
            return;
        }
        if (outlineColor != 0) {
            this.outlineColor = outlineColor;
        }
        // Vanilla gives the base-colour banner pass order 0 even though it is drawn after an uncoloured,
        // exactly coplanar cloth pass. Move every banner-pattern pass out one rank: base colour becomes 1,
        // and the explicitly ordered emblem layers become 2+. Otherwise the BVH can select white cloth.
        capture.currentOrder = pendingOrder + (isBannerPattern(renderType) ? 1 : 0);
        String passName = "";
        if(renderType!=null){Object setup=((RenderTypeAccessor)renderType).caustica$state();RenderPipeline rp=pipelineOf(setup);String pass=rp!=null?rp.getLocation().toString():"";passName=pass;if(pass.contains("water_mask")){pendingOrder=0;return;}if(pass.contains("eyes")||pass.contains("emissive")||pass.contains("glint")||pass.contains("energy_swirl"))capture.currentOrder++;}
        // The enchantment glint is a SECOND draw of the same model with its own render type. The cuboid
        // shortcut caches one template per model class, so the glint pass reused the base pass's cuboids
        // (and for armour, the inflated outer-shell dimensions) and drew a box around the model instead of
        // hugging it. The glint path below decorates the original captured triangles.
        boolean glintPass = passName.contains("glint");
        if (glintPass) {
            // Reuse the exact base surface: an enchantment must never add an opaque body shell.
            ModelSurface base = modelSurfaces.get(model.root());
            if (base != null) {
                var source = net.minecraft.resources.Identifier.fromNamespaceAndPath("minecraft", "textures/misc/enchanted_glint_item.png");
                Matrix4f foilTransform = textureMatrix(renderType);
                if (foilTransform == null) foilTransform = RtGlintTransform.matrix(net.minecraft.util.Util.getMillis(),
                        Minecraft.getInstance().options.glintSpeed().get(), 8f);
                capture.applyModelFoil(base.start(), base.end(), RtEntityTextures.INSTANCE.slotForAtlas(source),
                        foilTransform, Minecraft.getInstance().options.glintStrength().get().floatValue());
            }
            pendingOrder = 0;
            return;
        }
        if (state instanceof net.minecraft.client.renderer.entity.state.VillagerRenderState) {
            // Biome/profession clothing resubmits identical geometry; preserve its draw order.
            int rank = modelLayerOrders.getOrDefault(model.root(), 0);
            capture.currentOrder += rank;
            modelLayerOrders.put(model.root(), rank + 1);
        } else if (state instanceof net.minecraft.client.renderer.entity.state.LivingEntityRenderState) {
            // Saddles, llama decor and horse armour are a second model of the SAME class drawn over the
            // body with identical cubes. Vanilla resolves that by draw order; in a BVH the coplanar
            // layers fought (saddle patches, black bodies). Push each repeat one rank outward.
            int rank = modelClassOrders.getOrDefault(model.getClass(), 0);
            capture.currentOrder += rank;
            modelClassOrders.put(model.getClass(), rank + 1);
        }
        pendingOrder = 0;
        if (profileDynamicEntity) {
            RtFrameStats.FRAME.count("entityModelSubmissions", 1);
        }
        long materialStart = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
        boolean stochasticAlpha = isTranslucent(renderType);
        capture.currentAlphaBucket = alphaBucket(renderType);
        // Resolve this submission's texture to a bindless slot; the capture stamps it on every prim.
        // Block-entity models (chests/signs/beds) texture from an atlas SPRITE: use that atlas + remap
        // the ModelPart 0..1 UVs into the sprite's region. Mobs use a full texture (sprite == null).
        try {
            capture.currentMaterialId = RtMaterialRegistry.INSTANCE.entityFallbackId(stochasticAlpha);
            if (sprite != null) {
                capture.setUvRemap(sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1());
                if (TextureAtlas.LOCATION_BLOCKS.equals(sprite.atlasLocation())) {
                    // A block entity drawing from the block atlas (rare) → reuse the terrain _s/_n atlases.
                    capture.currentTexSlot = RtEntityTextures.INSTANCE.slotForAtlas(sprite.atlasLocation());
                    setSpriteMaterial(sprite, stochasticAlpha);
                } else {
                    // Dedicated block-entity atlas: albedo remains atlas-bound, while the immutable
                    // canonical texels were pack-compiled. Appending the first-seen sprite header only
                    // records this atlas's UV rectangle; it never mutates an existing material ID.
                    capture.currentTexSlot = RtEntityTextures.INSTANCE.slotForAtlas(sprite.atlasLocation());
                    capture.currentMaterialId = RtEntityTextures.entityPbr()
                            ? RtMaterialRegistry.INSTANCE.resolveEntitySprite(sprite, stochasticAlpha)
                            : RtMaterialRegistry.INSTANCE.entityFallbackId(stochasticAlpha);
                }
            } else {
                // Mobs use full per-type textures. Their authored _s/_n maps were decoded into canonical
                // pages during resource-pack load, so capture stores only the stable material ID.
                capture.currentTexSlot = RtEntityTextures.INSTANCE.slotFor(renderType);
                capture.currentMaterialId = RtEntityTextures.INSTANCE.materialIdFor(renderType, stochasticAlpha);
                capture.clearUvRemap();
            }
        } finally {
            RtFrameStats.FRAME.endStage("entity.capture.submit.material", materialStart);
        }
        // The Wither has no emissive texture: its renderer only pins the light level to 15 (never darkened),
        // which is not a light source. Only its energy-swirl armour layer (below half health) glows, and that
        // arrives as its own additive submission.
        capture.textureTransform=textureMatrix(renderType);
        // Pose the model from its render state (idempotent re-pose; mirrors what the renderer does for
        // its feature layers), then render the posed parts into the capture. renderToBuffer applies the
        // PoseStack to every vertex/normal, so the capture receives world-/camera-relative geometry.
        // A player whose body a mod replaced (EMF/ETF variants) has its cape and armour attached to that body's pose by
        // the real render path. On the cuboid shortcut those layers separate from it; plain players keep the shortcut.
        boolean playerModel = state instanceof net.minecraft.client.renderer.entity.state.AvatarRenderState;
        // Catharsis applies per-equipment visibility during humanoid pose setup.
        boolean catharsisHumanoid = CATHARSIS_LOADED
                && state instanceof net.minecraft.client.renderer.entity.state.HumanoidRenderState;
        // The same holds for every mob: when EMF/Fresh Animations replaced the body, its armour, heads and other
        // layer models must take the real (replay) path too. EMF syncs a layer to the animated body only there;
        // on the cuboid shortcut the armour kept vanilla setupAnim (zombie arms raised, helmet off the head).
        boolean livingModel = state instanceof net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
        RtCuboidEmitter.ModelTemplate directTemplate = catharsisHumanoid || (livingModel && entityOnRealPath)
                || (playerModel && (FirstPersonModelCompat.rendering() || FirstPersonModelCompat.cameraCapture()))
                || glintPass || customLayer ? null : cuboidEmitter.prepare(model);
        if (playerModel && directTemplate == null) entityOnRealPath = true;
        else if (livingModel && directTemplate == null && !glintPass && !catharsisHumanoid) entityOnRealPath = true;
        boolean replayModel = directTemplate == null && !customLayer && RtModelCompat.enabled() && !FirstPersonModelCompat.cameraCapture();
        long setupStart = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
        try {
            if (!replayModel) model.setupAnim(state);
        } finally {
            RtFrameStats.FRAME.endStage("entity.capture.submit.setupAnim", setupStart);
        }
        if (profileDynamicEntity && RtFrameStats.enabled()) {
            long metricsStart = RtFrameStats.FRAME.startStage();
            try {
                RtFrameStats.FRAME.count("entityCuboids", countVisibleCuboids(model.root()));
            } finally {
                RtFrameStats.FRAME.endStage("entity.capture.submit.metrics", metricsStart);
            }
        }
        int color = tintedColor == 0 ? -1 : tintedColor; // vanilla uses 0 as the no-tint sentinel in some submit paths
        int vertStart = capture.verts.size();
        int idxStart = capture.idx.size();
        int uvStart = capture.uvList.size();
        int primStart = capture.prim.size();
        long directCubeCounts = 0L;
        java.util.List<HiddenCameraPart> hiddenCameraParts = FirstPersonModelCompat.cameraCapture()
                && state instanceof net.minecraft.client.renderer.entity.state.HumanoidRenderState
                ? hideCameraHeads(model.root(), FirstPersonModelCompat.hideArms()) : java.util.List.of();
        long drawStart = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
        try {
            if (directTemplate != null) {
                directCubeCounts = cuboidEmitter.emit(directTemplate, poseStack, capture, color);
            } else if (customLayer) {
                customQuadVertexConsumer.begin(PrimitiveTopology.QUADS);
                model.renderToBuffer(poseStack, customQuadVertexConsumer, lightCoords, overlayCoords, color);
                customQuadVertexConsumer.finish();
            } else if (replayModel) {
                RtModelCompat.render(model,state,poseStack,renderType,lightCoords,overlayCoords,color,sprite,capture);
            } else {
                model.renderToBuffer(poseStack, capture, lightCoords, overlayCoords, color);
            }
        } finally {
            for (var hidden : hiddenCameraParts) hidden.part().visible = hidden.visible();
            RtFrameStats.FRAME.endStage(directTemplate != null
                    ? "entity.capture.submit.modelDraw.direct"
                    : "entity.capture.submit.modelDraw.fallback", drawStart);
            RtFrameStats.FRAME.endStage("entity.capture.submit.modelDraw", drawStart);
        }
        // Character-only indirect rays must alpha-test their own clothing/hat layers.
        // Player/zombie heads placed as blocks carry the same transparent hat shell; without the flag their
        // indirect rays were force-opaque and the empty hat texels blacked the whole head out.
        if (state instanceof net.minecraft.client.renderer.entity.state.LivingEntityRenderState
                || hasHatShell(model.root(), 2)) {
            // Any mob can wear a coplanar shell (armour, saddle, decor): alpha-test it on indirect rays and
            // let the body's light rays start outside it (ARMOR_SKIN_LIT), or the shell blacks the body out.
            for (int p = primStart; p < capture.prim.size(); p += 12) {
                capture.prim.set(p + 9, Float.intBitsToFloat(Float.floatToRawIntBits(capture.prim.getFloat(p + 9)) | 4096));
            }
        }
        modelSurfaces.put(model.root(), new ModelSurface(primStart, capture.prim.size()));
        int addedVertices = (capture.verts.size() - vertStart) / 3;
        int addedQuads = (capture.idx.size() - idxStart) / 6;
        if (profileDynamicEntity) {
            RtFrameStats.FRAME.count("entityModelVertices", addedVertices);
            RtFrameStats.FRAME.count("entityModelQuads", addedQuads);
            RtFrameStats.FRAME.count(directTemplate != null ? "entityDirectSubmissions" : "entityDirectFallbacks", 1);
            if (directTemplate != null) {
                RtFrameStats.FRAME.count("entityDirectVertices", addedVertices);
                RtFrameStats.FRAME.count("entityDirectQuads", addedQuads);
                RtFrameStats.FRAME.count("entitySpecializedCuboids", directCubeCounts >>> 32);
                RtFrameStats.FRAME.count("entityGenericCuboids", directCubeCounts & 0xffffffffL);
            }
        }

        if (!customLayer && CausticaConfig.Rt.Entities.CAPTURE_PARITY.value()) {
            parityCapture.reset(addedVertices);
            capture.copySubmissionStateTo(parityCapture);
            long parityStart = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
            try {
                model.renderToBuffer(poseStack, parityCapture, lightCoords, overlayCoords, color);
                capture.assertSubmissionBitwiseIdentical(vertStart, idxStart, uvStart, primStart,
                        parityCapture, "model " + model.getClass().getName());
                if (profileDynamicEntity) {
                    RtFrameStats.FRAME.count("entityParityChecks", 1);
                }
            } finally {
                RtFrameStats.FRAME.endStage("entity.capture.submit.parity", parityStart);
            }
        }
    }

    private static int countVisibleCuboids(ModelPart part) {
        if (!part.visible) {
            return 0;
        }
        ModelPartAccessor access = (ModelPartAccessor) (Object) part;
        int count = part.skipDraw ? 0 : access.caustica$cubes().size();
        for (ModelPart child : access.caustica$children().values()) {
            count += countVisibleCuboids(child);
        }
        return count;
    }

    @Override
    public OrderedSubmitNodeCollector order(int order) {
        // Single un-ordered capture sink reused synchronously (no queuing): the caller always issues the
        // very next submission immediately after requesting an order, so stashing it for that one
        // submitModel call (see there) is enough to recover banner/shield pattern-layer stacking.
        if (probeHand && RtFirstPerson.probe()) probeOrdered++;
        pendingOrder = order;
        return this;
    }

    /** Capture a list of baked quads (items / block models), each textured from its sprite's atlas. */
    private void addQuads(Matrix4f pose, List<BakedQuad> quads, int[] tintLayers) {
        bakedLayers.begin();
        try {
            int idxStart = capture.idx.size();
            long started = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
            try {
                for (BakedQuad q : quads) {
                    addQuad(pose, q, tintLayers);
                }
            } finally {
                RtFrameStats.FRAME.endStage("entity.capture.submit.bakedQuads", started);
                countBakedOutput(idxStart);
            }
        } finally {
            bakedLayers.end(capture);
        }
    }

    private void countBakedOutput(int idxStart) {
        if (!profileDynamicEntity) {
            return;
        }
        int quads = (capture.idx.size() - idxStart) / 6;
        RtFrameStats.FRAME.count("entityBakedQuads", quads);
        RtFrameStats.FRAME.count("entityBakedVertices", (long) quads * 4L);
    }

    /** Capture one baked quad, resolving its atlas (block vs item) to a bindless slot stamped per-prim. */
    private void addQuad(Matrix4f pose, BakedQuad q, int[] tintLayers) {
        capture.clearUvRemap();
        TextureAtlasSprite sprite = q.materialInfo().sprite();
        capture.currentTexSlot = sprite != null
                ? RtEntityTextures.INSTANCE.slotForAtlas(sprite.atlasLocation())
                : 0;
        // Baked item quads retain the block model's material layer. Mirror terrain's classification so
        // dropped and held translucent block items (glass, ice, etc.) use the thin-dielectric variant
        // instead of the opaque DEFAULT variant. No BlockState reaches submitItem, so the layer is the
        // authoritative semantic available here; glass-model roughness/IOR are profile-independent.
        String spriteName = sprite==null?null:sprite.contents().name().toString();
        // Clear glass items bake in the cutout layer; like terrain, they are still a glass slab.
        boolean transmissive = RtMaterials.refractiveItemSprite(spriteName,
                q.materialInfo().layer() == ChunkSectionLayer.TRANSLUCENT);
        capture.currentAlphaBucket = transmissive || spriteHasHoles(sprite) ? RtAccel.ENTITY_BUCKET_ANY_HIT
                : alphaBucket(q.materialInfo().layer(), false);
        setSpriteMaterial(sprite, transmissive ? RtMaterials.Profile.GLASS : RtMaterials.Profile.DEFAULT,
                transmissive, false);
        capture.currentOrder = 0; // coplanar baked layers are resolved together after emission
        capture.addBakedQuad(pose, q, tintColor(q.materialInfo().tintIndex(), tintLayers));
        bakedLayers.record(capture, q.materialInfo().layer() != ChunkSectionLayer.SOLID
                || q.materialInfo().tintIndex() >= 0);
        if(itemFoil) {
            int baseSlot=capture.currentTexSlot,baseMaterial=capture.currentMaterialId;
            capture.clearUvRemap();capture.currentTexSlot=foilSlot();
            capture.currentMaterialId=baseMaterial;
            capture.currentAlphaBucket=RtAccel.ENTITY_BUCKET_ANY_HIT;capture.currentOrder=1;
            capture.textureTransform=foilMatrix();
            capture.addFoilQuad(pose,q,sprite,baseSlot,tintColor(q.materialInfo().tintIndex(),tintLayers));capture.clearUvRemap();
        }
    }

    /** Resolve block-atlas geometry through the same immutable material snapshot as terrain. */
    private void setSpriteMaterial(TextureAtlasSprite sprite, boolean stochasticAlpha) {
        setSpriteMaterial(sprite, RtMaterials.Profile.DEFAULT, false, stochasticAlpha);
    }

    private void setSpriteMaterial(TextureAtlasSprite sprite, RtMaterials.Profile profile,
                                   boolean transmissive, boolean stochasticAlpha) {
        if (sprite != null && TextureAtlas.LOCATION_BLOCKS.equals(sprite.atlasLocation())) {
            transmissive=RtMaterials.refractiveSprite(sprite.contents().name().toString(),transmissive);
            if(!transmissive && profile==RtMaterials.Profile.GLASS)profile=RtMaterials.Profile.DEFAULT;
            int materialId = RtMaterialRegistry.INSTANCE.requireSnapshot()
                    .resolve(sprite, profile, transmissive, false);
            capture.currentMaterialId = stochasticAlpha
                    ? RtMaterialRegistry.INSTANCE.withStochasticAlpha(materialId) : materialId;
        } else if (sprite != null && transmissive) {
            // 26.2 item sprites live in a separate atlas. Keep its actual UV rectangle and PBR
            // maps, but select the same dielectric model/parameters as placed glass.
            capture.currentMaterialId = RtMaterialRegistry.INSTANCE.resolveEntityGlassSprite(sprite);
        } else if (sprite != null && RtEntityTextures.entityPbr()) {
            capture.currentMaterialId = RtMaterialRegistry.INSTANCE.resolveEntitySprite(sprite, stochasticAlpha);
        } else {
            capture.currentMaterialId = RtMaterialRegistry.INSTANCE.entityFallbackId(stochasticAlpha);
        }
    }

    /** Vanilla beacon beam sheet; the beam's own render type resolves to the white fallback. */
    private static final net.minecraft.resources.Identifier BEACON_BEAM_TEXTURE =
            net.minecraft.resources.Identifier.fromNamespaceAndPath("minecraft", "textures/entity/beacon_beam.png");

    static RenderPipeline pipelineOf(Object setup) {
        //? if <26.4 {
        return ((RenderSetupAccessor) setup).caustica$pipeline();
        //?} else {
        /*var provider = ((RenderSetupAccessor) setup).caustica$pipelineProvider();
        if (provider == null) return null;
        RenderPipeline pipeline = provider.apply(null);
        if (pipeline != null) return pipeline;
        pipeline = provider.apply(net.minecraft.client.renderer.oit.OitStage.ACCUMULATE);
        if (pipeline != null) return pipeline;
        pipeline = provider.apply(net.minecraft.client.renderer.oit.OitStage.TRANSMITTANCE);
        if (pipeline != null) return pipeline;
        return provider.apply(net.minecraft.client.renderer.oit.OitStage.DEPTH_BOUNDS);
        *///?}
    }

    /** True when this submission is the beacon/end-beam custom-geometry pass. */
    private static boolean isBeaconBeam(RenderType renderType) {
        if (renderType == null) return false;
        try {
            Object setup = ((RenderTypeAccessor) renderType).caustica$state();
            RenderPipeline pipeline = pipelineOf(setup);
            return pipeline != null && pipeline.getLocation().toString().contains("beacon_beam");
        } catch (Throwable t) {
            return false;
        }
    }

    // Item enchantment glint layer. 26.3 folded glint into the base item render types (no standalone
    // glint() type), so the glint texture is resolved directly there.
    //? if <26.3 {
    private static int foilSlot() { return RtEntityTextures.INSTANCE.slotFor(RenderTypes.glint()); }
    private static Matrix4f foilMatrix() { return textureMatrix(RenderTypes.glint()); }
    //?} else {
    /*private static final net.minecraft.resources.Identifier GLINT_ITEM =
            net.minecraft.resources.Identifier.withDefaultNamespace("textures/misc/enchanted_glint_item.png");
    private static int foilSlot() { return RtEntityTextures.INSTANCE.slotForAtlas(GLINT_ITEM); }
    private static Matrix4f foilMatrix() {
        return RtGlintTransform.matrix(net.minecraft.util.Util.getMillis(),Minecraft.getInstance().options.glintSpeed().get(),8f);
    }
    *///?}

    private static Matrix4f textureMatrix(RenderType type) {
        if(type==null)return null;
        Object state=((RenderTypeAccessor)type).caustica$state();
        var transform=((RenderSetupAccessor)state).caustica$textureTransform();
        if(transform==net.minecraft.client.renderer.rendertype.TextureTransform.GLINT_TEXTURING
            ||transform==net.minecraft.client.renderer.rendertype.TextureTransform.ENTITY_GLINT_TEXTURING
            ||transform==net.minecraft.client.renderer.rendertype.TextureTransform.ARMOR_ENTITY_GLINT_TEXTURING) {
            float scale=transform==net.minecraft.client.renderer.rendertype.TextureTransform.GLINT_TEXTURING?8f:
                transform==net.minecraft.client.renderer.rendertype.TextureTransform.ENTITY_GLINT_TEXTURING?.5f:.16f;
            return RtGlintTransform.matrix(net.minecraft.util.Util.getMillis(),Minecraft.getInstance().options.glintSpeed().get(),scale);
        }
        return transform==net.minecraft.client.renderer.rendertype.TextureTransform.DEFAULT_TEXTURING?null:transform.createMatrix();
    }

    /** Whether a render type is alpha-blended (translucent) — its pipeline's color target has a blend
     *  function. Cutout/solid have none. Drives stochastic entity transparency in world.rahit. */
    private static boolean isTranslucent(RenderType renderType) {
        if (renderType == null) {
            return false;
        }
        // RenderSetup is final, so the accessor cast goes through Object (the interface is mixed in at
        // runtime), mirroring RtEntityTextures#textureLocation.
        Object setup = ((RenderTypeAccessor) renderType).caustica$state();
        RenderPipeline pipeline = pipelineOf(setup);
        return blends(pipeline);
    }

    private static boolean blends(RenderPipeline pipeline) {
        if (pipeline == null) {
            return false;
        }
        //? if <26.3 {
        ColorTargetState cts = pipeline.getColorTargetState();
        return cts != null && cts.blendFunction().isPresent();
        //?} else {
        /*for (ColorTargetState cts : pipeline.getColorTargetStates())
            if (cts != null && cts.blendFunction().isPresent()) return true;
        return false;
        *///?}
    }

    /** A "hat" part near the root: the inflated, mostly transparent humanoid head overlay. */
    private static boolean hasHatShell(ModelPart part, int depth) {
        for (var entry : ((dev.comfyfluffy.caustica.mixin.ModelPartAccessor)(Object)part).caustica$children().entrySet()) {
            if (entry.getKey().equals("hat")) return true;
            if (depth > 1 && hasHatShell(entry.getValue(), depth - 1)) return true;
        }
        return false;
    }

    private record HiddenCameraPart(ModelPart part, boolean visible) {}

    private static java.util.List<HiddenCameraPart> hideCameraHeads(ModelPart root, boolean arms) {
        var hidden = new java.util.ArrayList<HiddenCameraPart>(arms ? 6 : 2);
        hideCameraHeads(root, hidden, arms);
        return hidden;
    }

    private static boolean cameraArm(String name) {
        return name.equals("left_arm") || name.equals("right_arm") || name.equals("left_sleeve") || name.equals("right_sleeve");
    }

    /** First Person Model hides arms + held items when its vanilla first-person hands are shown. */
    private static boolean cameraHidesItem(ItemDisplayContext context) {
        return FirstPersonModelCompat.cameraCapture()
                && (context == ItemDisplayContext.THIRD_PERSON_LEFT_HAND || context == ItemDisplayContext.THIRD_PERSON_RIGHT_HAND)
                && FirstPersonModelCompat.hideArms();
    }

    private static void hideCameraHeads(ModelPart root, java.util.List<HiddenCameraPart> hidden, boolean arms) {
        for (var entry : ((dev.comfyfluffy.caustica.mixin.ModelPartAccessor)(Object)root).caustica$children().entrySet()) {
            if (entry.getKey().equals("head") || entry.getKey().equals("hat") || (arms && cameraArm(entry.getKey()))) {
                hidden.add(new HiddenCameraPart(entry.getValue(), entry.getValue().visible));
                entry.getValue().visible = false;
            } else hideCameraHeads(entry.getValue(), hidden, arms);
        }
    }

    /**
     * Flat items (a diamond in an item frame, dropped items) report the SOLID layer although their sprite is
     * mostly transparent; without the alpha test the transparent texels became an opaque square (black in a
     * frame, a glowing slab in a glow frame). The game precomputes sprite transparency, so this is free.
     */
    private static boolean spriteHasHoles(TextureAtlasSprite sprite) {
        return sprite != null && !sprite.contents().transparency().isOpaque();
    }

    /** Classify one vanilla submission for the entity BLAS geometry split. */
    private static int alphaBucket(RenderType renderType) {
        if (renderType == null) {
            return RtAccel.ENTITY_BUCKET_ANY_HIT;
        }
        Object setup = ((RenderTypeAccessor) renderType).caustica$state();
        RenderPipeline pipeline = pipelineOf(setup);
        if (pipeline == null || blends(pipeline)) {
            return RtAccel.ENTITY_BUCKET_ANY_HIT;
        }
        // Vanilla's cutout pipelines carry the exact ALPHA_CUTOUT shader define.
        if (pipeline.getShaderDefines().values().containsKey("ALPHA_CUTOUT")
                || pipeline.getShaderDefines().flags().contains("ALPHA_CUTOUT")) {
            return RtAccel.ENTITY_BUCKET_ANY_HIT;
        }
        // Mod pipelines (Better Player Model / YSM, ...) discard transparent texels in their own shaders
        // without that define. In the opaque bucket no alpha test runs, so a model's fully transparent
        // planes became solid walls for bounce and shadow rays: invisible on screen, yet cutting a hard
        // line through the light around the player. Only vanilla's own opaque pipelines skip the test.
        if (!"minecraft".equals(pipeline.getLocation().getNamespace())) {
            return RtAccel.ENTITY_BUCKET_ANY_HIT;
        }
        return RtAccel.ENTITY_BUCKET_OPAQUE;
    }

    private static int alphaBucket(ChunkSectionLayer layer, boolean stochasticAlpha) {
        if (stochasticAlpha || layer == ChunkSectionLayer.TRANSLUCENT) {
            return RtAccel.ENTITY_BUCKET_ANY_HIT;
        }
        return layer == ChunkSectionLayer.SOLID
                ? RtAccel.ENTITY_BUCKET_OPAQUE : RtAccel.ENTITY_BUCKET_ANY_HIT;
    }

    /** Read the draw topology so custom triangle effects are never mis-grouped as RT quads. */
    private static PrimitiveTopology primitiveTopology(RenderType renderType) {
        if (renderType == null) {
            return null;
        }
        Object setup = ((RenderTypeAccessor) renderType).caustica$state();
        RenderPipeline pipeline = pipelineOf(setup);
        return pipeline != null ? pipeline.getPrimitiveTopology() : null;
    }

    private static boolean isBannerPattern(RenderType renderType) {
        if (renderType == null) {
            return false;
        }
        Object setup = ((RenderTypeAccessor) renderType).caustica$state();
        RenderPipeline pipeline = pipelineOf(setup);
        return pipeline != null && "minecraft:pipeline/banner_pattern".equals(pipeline.getLocation().toString());
    }

    /** Resolve a quad's tint colour from its tint index + the submission's tint layers (white if untinted). */
    private static int tintColor(int tintIndex, int[] tintLayers) {
        if (tintIndex < 0 || tintLayers == null || tintIndex >= tintLayers.length) {
            return -1; // white
        }
        return tintLayers[tintIndex] | 0xFF000000; // force opaque; capture uses only the rgb
    }

    /** Re-mesh a contained block-model display through FRAPI so model wrappers remain effective. */
    public void captureBlockState(BlockState blockState, Matrix4fc transform, PoseStack poseStack) {
        if (capture == null || blockState.isAir()) {
            return;
        }
        BlockStateModel model = Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(blockState);
        if (model == null) {
            return;
        }
        poseStack.pushPose();
        if (transform != null) {
            poseStack.mulPose(transform);
        }
        try {
            // Display models are isolated from the world and do not apply random block offsets, matching
            // Fabric's BlockStateModelWrapper path.
            emitBlockModel(poseStack.last().pose(), model, BlockAndTintGetter.EMPTY, BlockPos.ZERO,
                    blockState, 42L, false);
        } finally {
            poseStack.popPose();
        }
    }

    @Override
    public void submitShadow(PoseStack poseStack, float radius, List<EntityRenderState.ShadowPiece> pieces) {
    }

    @Override
    public void submitNameTag(PoseStack poseStack, Vec3 nameTagAttachment, int offset, Component name,
                              boolean seeThrough, int lightCoords, CameraRenderState camera) {
    }


    // Sign text (AbstractSignRenderer) and any other in-world text (maps, …) land here. Mirrors
    // TextFeatureRenderer.buildGroup's own flush path exactly (same Font.prepareText/prepare8xTextOutline
    // + GlyphVisitor calls) but visits glyphs straight into the capture instead of a real vertex buffer,
    // so sign text gets real ray-traced geometry instead of being dropped.
    @Override
    public void submitText(PoseStack poseStack, float x, float y, FormattedCharSequence string, boolean dropShadow,
                           Font.DisplayMode displayMode, int lightCoords, int color, int backgroundColor, int outlineColor) {
        if (capture == null) {
            return;
        }
        Matrix4f pose = poseStack.last().pose();
        Font font = Minecraft.getInstance().font;
        textGlyphVisitor.pose = pose;
        textGlyphVisitor.lightCoords = lightCoords;
        if (outlineColor == 0) {
            textGlyphVisitor.displayMode = displayMode;
            font.prepareText(string, x, y, color, dropShadow, false, backgroundColor).visit(textGlyphVisitor);
        } else {
            // Same two-pass outline technique as vanilla: an 8-directional expanded copy first (flat,
            // NORMAL), then the real text on top with a polygon-offset display mode so it doesn't z-fight
            // the outline it's sitting on.
            Font.PreparedText outline = font.prepare8xTextOutline(string, x, y, outlineColor);
            Font.PreparedText text = font.prepareText(string, x, y, color, false, false, 0);
            textGlyphVisitor.displayMode = Font.DisplayMode.NORMAL;
            outline.visit(textGlyphVisitor);
            textGlyphVisitor.displayMode = Font.DisplayMode.POLYGON_OFFSET;
            text.visit(textGlyphVisitor);
        }
    }

    /** Resolves each glyph's render type to a bindless slot and renders it into {@link #textVertexConsumer}. */
    private final class TextGlyphVisitor implements Font.GlyphVisitor {
        Matrix4f pose;
        int lightCoords;
        Font.DisplayMode displayMode;

        @Override
        public void acceptRenderable(TextRenderable renderable) {
            RenderType renderType = renderable.renderType(displayMode);
            boolean stochasticAlpha = isTranslucent(renderType);
            capture.currentAlphaBucket = alphaBucket(renderType);
            capture.currentTexSlot = RtEntityTextures.INSTANCE.slotFor(renderType);
            capture.currentMaterialId = RtMaterialRegistry.INSTANCE.entityFallbackId(stochasticAlpha);
            capture.currentOrder = 0;
            capture.clearUvRemap(); // glyph U/V are already atlas-space
            int firstPrim = capture.prim.size();
            renderable.render(pose, textVertexConsumer, lightCoords, false);
            if (suppressTextShadows) {
                for (int p = firstPrim; p < capture.prim.size(); p += 12) {
                    int flags = Float.floatToRawIntBits(capture.prim.getFloat(p + 9));
                    capture.prim.set(p + 9, Float.intBitsToFloat(flags | 256));
                    capture.alphaBuckets.set(p / 12, RtAccel.ENTITY_BUCKET_ANY_HIT);
                }
            }
        }
    }

    /**
     * Adapts the builder-style {@link VertexConsumer} calls glyph rendering makes ({@code
     * addVertex(pose,x,y,z).setColor(c).setUv(u,v).setLight(light)}) into {@link RtEntityCapture}'s bulk
     * {@code addVertex}. {@code setUv2} (light, via the default {@code setLight}) is always the last call
     * per vertex in {@code BakedSheetGlyph}, so committing there is safe — no vertex is ever left pending.
     */
    private final class RtTextVertexConsumer implements VertexConsumer {
        //? if >=26.3 {
        /*// 26.3 added a third UV channel (item glint); ray-traced captures ignore it.
        @Override public VertexConsumer setUv3(float u, float v) { return this; }
        *///?}
        private float vx, vy, vz;
        private int vColor = -1;
        private float vu, vv;

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            vx = x;
            vy = y;
            vz = z;
            vColor = -1;
            vu = 0f;
            vv = 0f;
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            vColor = ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
            return this;
        }

        @Override
        public VertexConsumer setColor(int color) {
            vColor = color;
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            vu = u;
            vv = v;
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return this; // overlay unused by the capture
        }

        @Override
        public VertexConsumer setUv2(int lightU, int lightV) {
            // Inverts VertexConsumer#setLight's default packing; light itself is unused by the capture
            // (entities are fully path-traced), so any value round-trips fine.
            int light = (lightU & 0xFFFF) | (lightV << 16);
            capture.addVertex(vx, vy, vz, vColor, vu, vv, 0, light, 0f, 0f, 0f);
            return this;
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            return this; // planar glyph quad → emitQuad's geometric fallback is exact
        }

        @Override
        public VertexConsumer setLineWidth(float width) {
            return this;
        }
    }

    @Override
    public void submitFlame(PoseStack poseStack, EntityRenderState renderState, Quaternionf rotation) {
        if(capture==null)return;
        var atlas=Minecraft.getInstance().getAtlasManager().getAtlasOrThrow(net.minecraft.data.AtlasIds.BLOCKS);
        var fire0=atlas.getSprite(net.minecraft.resources.Identifier.fromNamespaceAndPath("minecraft","block/fire_0"));
        var fire1=atlas.getSprite(net.minecraft.resources.Identifier.fromNamespaceAndPath("minecraft","block/fire_1"));
        capture.clearUvRemap();capture.currentOrder=0;capture.currentAlphaBucket=RtAccel.ENTITY_BUCKET_ANY_HIT;
        float scale=Math.max(renderState.boundingBoxWidth*1.4f,.001f);
        float remaining=renderState.boundingBoxHeight/scale,half=.5f,yShift=0f,z=0f;
        var matrix=new Matrix4f(poseStack.last().pose()).scale(scale).rotate(rotation).translate(0f,0f,.3f-(int)remaining*.02f);
        var point=new Vector3f();float[] xs=new float[4],ys=new float[4],zs=new float[4];
        for(int layer=0;remaining>0f && layer<64;layer++) {
            var sprite=(layer&1)==0?fire0:fire1;
            capture.currentTexSlot=RtEntityTextures.INSTANCE.slotForAtlas(sprite.atlasLocation());
            capture.currentMaterialId=RtMaterialRegistry.INSTANCE.requireSnapshot().resolve(sprite,RtMaterials.Profile.DEFAULT,false,true);
            float u0=sprite.getU0(),u1=sprite.getU1();if((layer/2&1)==0){float swap=u0;u0=u1;u1=swap;}
            float[] us={u1,u0,u0,u1},vs={sprite.getV1(),sprite.getV1(),sprite.getV0(),sprite.getV0()};
            float[] xx={-half,half,half,-half},yy={-yShift,-yShift,1.4f-yShift,1.4f-yShift};
            for(int i=0;i<4;i++){matrix.transformPosition(xx[i],yy[i],z,point);xs[i]=point.x;ys[i]=point.y;zs[i]=point.z;}
            capture.addDirectQuad(xs,ys,zs,us,vs,0,0,0,-1,1f);
            remaining-=.45f;yShift-=.45f;half*=.9f;z-=.03f;
        }
    }

    // Leashes/leads: replicate LeashFeatureRenderer's geometry — a 24-segment curve with two crossed
    // diagonal ribbons across the 0.05-wide cross-section (the crossing keeps the leash visible from
    // every view direction), checkered per segment by darkening alternate ranks. Vanilla draws it as an
    // untextured triangle strip (POSITION_COLOR_LIGHTMAP); here each strip step becomes one RT quad on
    // the white bindless slot with the leash colour as per-prim tint. Light coords are path-traced away.
    @Override
    public void submitLeash(PoseStack poseStack, EntityRenderState.LeashState leashState) {
        if (capture == null) {
            return;
        }
        capture.clearUvRemap();
        capture.currentOrder = 0;
        capture.currentTexSlot = RtEntityTextures.INSTANCE.whiteSlot();
        capture.currentMaterialId = RtMaterialRegistry.INSTANCE.entityFallbackId(false);
        capture.currentAlphaBucket = RtAccel.ENTITY_BUCKET_OPAQUE;
        Matrix4f pose = poseStack.last().pose();
        // Same derivation as LeashFeatureRenderer.prepare: the ribbon's horizontal half-extent is the
        // curve's ground-plane perpendicular, and the attachment offset shifts the whole curve in the
        // pose's local space (translate-then-transform == transform(v + offset)).
        float dx = (float) (leashState.end.x - leashState.start.x);
        float dy = (float) (leashState.end.y - leashState.start.y);
        float dz = (float) (leashState.end.z - leashState.start.z);
        float offsetFactor = Mth.invSqrt(dx * dx + dz * dz) * LEASH_WIDTH / 2.0f;
        float dxOff = dz * offsetFactor;
        float dzOff = dx * offsetFactor;
        if (!Float.isFinite(dxOff) || !Float.isFinite(dzOff)) {
            // Perfectly vertical leash: the ground-plane perpendicular degenerates (vanilla emits NaN
            // vertices and draws nothing). Pick an arbitrary horizontal extent instead — NaN positions
            // must never reach the capture, where they'd poison the motion/hash passes.
            dxOff = LEASH_WIDTH / 2.0f;
            dzOff = 0f;
        }
        emitLeashRibbon(pose, leashState, dx, dy, dz, dxOff, dzOff, LEASH_WIDTH, false);
        emitLeashRibbon(pose, leashState, dx, dy, dz, dxOff, dzOff, 0f, true);
    }

    /** One diagonal leash ribbon: 25 vertex pairs along the curve, quadified pairwise. */
    private void emitLeashRibbon(Matrix4f pose, EntityRenderState.LeashState state,
                                 float dx, float dy, float dz, float dxOff, float dzOff,
                                 float fudge, boolean altParity) {
        float ox = (float) state.offset.x;
        float oy = (float) state.offset.y;
        float oz = (float) state.offset.z;
        float prevAx = 0f, prevAy = 0f, prevAz = 0f, prevBx = 0f, prevBy = 0f, prevBz = 0f;
        int prevColor = 0;
        for (int k = 0; k <= LEASH_STEPS; k++) {
            float progress = (float) k / LEASH_STEPS;
            float x = dx * progress;
            float y;
            if (state.slack) {
                y = dy > 0.0f ? dy * progress * progress : dy - dy * (1.0f - progress) * (1.0f - progress);
            } else {
                y = dy * progress;
            }
            float z = dz * progress;
            // Vanilla's per-pair checker: the two crossed ribbons darken opposite ranks (backwards pass).
            float m = k % 2 == (altParity ? 1 : 0) ? 0.7f : 1.0f;
            int color = 0xFF000000
                    | ((int) (0.5f * m * 255.0f) << 16)
                    | ((int) (0.4f * m * 255.0f) << 8)
                    | (int) (0.3f * m * 255.0f);
            pose.transformPosition(ox + x - dxOff, oy + y + fudge, oz + z + dzOff, meshPos);
            float ax = meshPos.x, ay = meshPos.y, az = meshPos.z;
            pose.transformPosition(ox + x + dxOff, oy + y + LEASH_WIDTH - fudge, oz + z - dzOff, meshPos);
            float bx = meshPos.x, by = meshPos.y, bz = meshPos.z;
            if (k > 0) {
                meshX[0] = prevAx; meshY[0] = prevAy; meshZ[0] = prevAz;
                meshX[1] = prevBx; meshY[1] = prevBy; meshZ[1] = prevBz;
                meshX[2] = bx; meshY[2] = by; meshZ[2] = bz;
                meshX[3] = ax; meshY[3] = ay; meshZ[3] = az;
                capture.addDirectQuad(meshX, meshY, meshZ, ZERO_UV, ZERO_UV, 0f, 0f, 0f, prevColor);
            }
            prevAx = ax; prevAy = ay; prevAz = az;
            prevBx = bx; prevBy = by; prevBz = bz;
            prevColor = color;
        }
    }

    // Falling blocks and moving piston blocks render here. Emit through FRAPI so connected textures,
    // emissive overlays, and custom model geometry survive outside the ordinary chunk renderer.
    @Override
    public void submitMovingBlock(PoseStack poseStack, MovingBlockRenderState state, int outlineColor) {
        if (capture == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        BlockState bs = state.blockState;
        BlockStateModel model = mc.getModelManager().getBlockStateModelSet().get(bs);
        if (model == null) {
            return;
        }
        // No local catch: failures propagate through the entity-capture handler like other entities.
        emitBlockModel(poseStack.last().pose(), model, state, state.blockPos, bs,
                bs.getSeed(state.randomSeedPos), true);
    }

    /** Synchronously emit one block model into the active entity capture through Fabric Renderer API. */
    private void emitBlockModel(Matrix4f pose, BlockStateModel model, BlockAndTintGetter view, BlockPos pos,
                                BlockState state, long seed, boolean applyBlockOffset) {
        if (blockQuadEmitter == null) {
            blockQuadEmitter = Renderer.get().quadEmitter(this::addEmittedBlockQuad);
        }
        bakedLayers.begin();
        try {
            Vec3 offset = applyBlockOffset ? state.getOffset(pos) : Vec3.ZERO;
            emittedBlockPose = pose;
            emittedBlockView = view;
            emittedBlockState = state;
            emittedBlockPos = pos;
            emittedBlockOffsetX = (float) offset.x;
            emittedBlockOffsetY = (float) offset.y;
            emittedBlockOffsetZ = (float) offset.z;
            int idxStart = capture.idx.size();
            long started = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
            try {
                capture.clearUvRemap();
                emittedBlockRandom.setSeed(seed);
                model.emitQuads(blockQuadEmitter, view, pos, state, emittedBlockRandom, NEVER_CULL);
            } finally {
                emittedBlockPose = null;
                emittedBlockView = null;
                emittedBlockState = null;
                emittedBlockPos = null;
                RtFrameStats.FRAME.endStage("entity.capture.submit.bakedQuads", started);
                countBakedOutput(idxStart);
            }
        } finally {
            bakedLayers.end(capture);
        }
    }

    /** Resolve a dynamic block quad with its state-dependent profile, overrides, and emission variant. */
    private void setBlockSpriteMaterial(TextureAtlasSprite sprite, BlockState state,
                                        boolean transmissive, boolean stochasticAlpha) {
        if (sprite != null && TextureAtlas.LOCATION_BLOCKS.equals(sprite.atlasLocation())) {
            int materialId = RtMaterialRegistry.INSTANCE.requireSnapshot().resolve(sprite, state, transmissive);
            capture.currentMaterialId = stochasticAlpha
                    ? RtMaterialRegistry.INSTANCE.withStochasticAlpha(materialId) : materialId;
        } else {
            setSpriteMaterial(sprite, RtMaterials.profile(state), transmissive, stochasticAlpha);
        }
    }

    private void addEmittedBlockQuad(MutableQuadView quad) {
        addMeshQuad(emittedBlockPose, quad, null, false, emittedBlockView, emittedBlockPos,
                emittedBlockState, emittedBlockOffsetX, emittedBlockOffsetY, emittedBlockOffsetZ);
    }

    // FallingBlockEntity renders its block model here. Capture every part's quads (direction-independent
    // + all six cullface lists), block-atlas textured (slot 0).
    @Override
    public void submitBlockModel(PoseStack poseStack, RenderType renderType, List<BlockStateModelPart> parts,
                                 int[] tintLayers, int lightCoords, int overlayCoords, int outlineColor) {
        if (probeHand && RtFirstPerson.probe()) probeBlockModel++;
        if (capture == null) {
            return;
        }
        bakedLayers.begin();
        try {
            Matrix4f pose = poseStack.last().pose();
            for (BlockStateModelPart part : parts) {
                addQuads(pose, part.getQuads(null), tintLayers);
                for (Direction d : DIRECTIONS) {
                    addQuads(pose, part.getQuads(d), tintLayers);
                }
            }
        } finally {
            bakedLayers.end(capture);
        }
    }

    /**
     * FRAPI (fabric-renderer-api) reroutes every block-display model — the item-frame frame model
     * included — through a Fabric mesh: {@code BlockStateModelWrapper.update} is overwritten to emit
     * into the render state's {@code MutableMesh}, vanilla {@code modelParts} stays empty, and submit
     * calls this interface-injected overload instead of the vanilla one. Fabric's default forwards
     * only the (empty) parts list and silently drops the mesh, so without this override such models
     * capture zero quads in RT.
     */
    @Override
    public void submitBlockModel(PoseStack poseStack, Function<ChunkSectionLayer, RenderType> renderTypeByLayer,
                                 boolean hasTranslucency, List<BlockStateModelPart> parts, Mesh mesh,
                                 int[] tintLayers, int lightCoords, int overlayCoords, int outlineColor) {
        if (probeHand && RtFirstPerson.probe()) probeBlockModel++;
        if (capture == null) {
            return;
        }
        bakedLayers.begin();
        try {
            if (!parts.isEmpty()) {
                submitBlockModel(poseStack, renderTypeByLayer.apply(ChunkSectionLayer.SOLID), parts, tintLayers,
                        lightCoords, overlayCoords, outlineColor);
            }
            addMeshQuads(poseStack, mesh, tintLayers, false);
        } finally {
            bakedLayers.end(capture);
        }
    }

    /** Fabric item models can carry a mesh besides (or instead of) vanilla baked quads; the injected
     *  default drops it the same way the block-model overload does. */
    @Override
    //? if <26.3 {
    public void submitItem(PoseStack poseStack, ItemDisplayContext displayContext, int lightCoords,
                           int overlayCoords, int outlineColor, int[] tintLayers, List<BakedQuad> quads,
                           MeshView mesh, ItemStackRenderState.FoilType foilType) {
    //?} else if =26.3 {
    /*public void submitItem(PoseStack poseStack, ItemDisplayContext displayContext, int lightCoords,
                           int overlayCoords, int outlineColor, int[] tintLayers,
                           net.minecraft.client.resources.model.geometry.ItemQuads itemQuads,
                           MeshView mesh, ItemStackRenderState.FoilType foilType) {
        List<BakedQuad> quads = itemQuads.all();
    *///?} else {
    /*public void submitItem(PoseStack poseStack, ItemDisplayContext displayContext, int lightCoords,
                           int overlayCoords, int outlineColor, int[] tintLayers,
                           net.minecraft.client.resources.model.geometry.ItemQuads itemQuads,
                           Mesh mesh, ItemStackRenderState.FoilType foilType) {
        List<BakedQuad> quads = itemQuads.all();
    *///?}
        if (probeHand && RtFirstPerson.probe()) probeItem++;
        if (capture == null || cameraHidesItem(displayContext)) {
            return;
        }
        bakedLayers.begin();
        itemFoil=foilType!=ItemStackRenderState.FoilType.NONE;
        capture.emissionFloor=displayContext==ItemDisplayContext.FIXED?itemEmissionFloor:0f;
        int heldFrom=capture.verts.size();
        try {
            addQuads(poseStack.last().pose(), quads, tintLayers);
            addMeshQuads(poseStack, mesh, tintLayers, true);
        } finally {
            itemFoil=false;capture.emissionFloor=0f;capture.clearUvRemap();bakedLayers.end(capture);
        }
        recordHeldLight(displayContext, heldFrom, poseStack.last().pose());
    }

    /** Capture a Fabric Renderer API mesh; each quad already carries final atlas UVs. */
    private void addMeshQuads(PoseStack poseStack, MeshView mesh, int[] tintLayers, boolean itemMesh) {
        if (mesh == null || mesh.size() == 0) {
            return;
        }
        bakedLayers.begin();
        try {
            Matrix4f pose = poseStack.last().pose();
            int idxStart = capture.idx.size();
            long started = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
            try {
                capture.clearUvRemap();
                mesh.forEach(quad -> addMeshQuad(pose, quad, tintLayers, itemMesh,
                        null, null, null, 0f, 0f, 0f));
            } finally {
                RtFrameStats.FRAME.endStage("entity.capture.submit.bakedQuads", started);
                countBakedOutput(idxStart);
            }
        } finally {
            bakedLayers.end(capture);
        }
    }

    private void addMeshQuad(Matrix4f pose, QuadView quad, int[] tintLayers, boolean itemMesh,
                             BlockAndTintGetter view, BlockPos pos, BlockState state,
                             float offsetX, float offsetY, float offsetZ) {
        capture.clearUvRemap();
        TextureAtlasSprite sprite = Minecraft.getInstance().getAtlasManager()
                .getAtlasOrThrow(quad.atlas().getId()).spriteFinder().find(quad);
        capture.currentTexSlot = RtEntityTextures.INSTANCE.slotForAtlas(quad.atlas().getTextureLocation());
        // Chunk-layer translucency denotes a block-derived dielectric; a blended item render type denotes
        // ordinary stochastic alpha when the quad did not come from such a layer.
        boolean translucent = quad.chunkLayer() == ChunkSectionLayer.TRANSLUCENT;
        boolean transmissive = state != null ? translucent : RtMaterials.refractiveItemSprite(
                sprite == null ? null : sprite.contents().name().toString(), translucent);
        boolean stochasticAlpha = itemMesh && !transmissive && quad.itemRenderType() != null
                && quad.itemRenderType().hasBlending();
        capture.currentAlphaBucket = transmissive || spriteHasHoles(sprite) ? RtAccel.ENTITY_BUCKET_ANY_HIT
                : alphaBucket(quad.chunkLayer(), stochasticAlpha);
        if (state != null) {
            setBlockSpriteMaterial(sprite, state, transmissive, stochasticAlpha);
        } else {
            setSpriteMaterial(sprite, transmissive ? RtMaterials.Profile.GLASS : RtMaterials.Profile.DEFAULT,
                    transmissive, stochasticAlpha);
        }
        capture.currentOrder = 0; // coplanar baked layers are resolved together after emission
        for (int i = 0; i < 4; i++) {
            pose.transformPosition(quad.x(i) + offsetX, quad.y(i) + offsetY, quad.z(i) + offsetZ, meshPos);
            meshX[i] = meshPos.x;
            meshY[i] = meshPos.y;
            meshZ[i] = meshPos.z;
            meshU[i] = quad.u(i);
            meshV[i] = quad.v(i);
        }
        int tint = tintColor(quad.tintIndex(), tintLayers);
        if (quad.tintIndex() >= 0 && tintLayers == null && state != null && view != null && pos != null) {
            BlockTintSource source = Minecraft.getInstance().getBlockColors()
                    .getTintSource(state, quad.tintIndex());
            if (source != null) {
                tint = source.colorInWorld(state, view, pos) | 0xFF000000;
            }
        }
        int color = ARGB.multiply(averageQuadColor(quad), tint);
        float emission = quad.emissive() ? 1f : state != null ? state.getLightEmission() / 15f : 0f;
        // Glow item frames are drawn full-bright in vanilla (frame and item), not as a lamp: cap their glow.
        if (itemEmissionFloor > 0f) emission = Math.min(emission, itemEmissionFloor);
        capture.addDirectQuad(meshX, meshY, meshZ, meshU, meshV, 0f, 0f, 0f, color, emission);
        bakedLayers.record(capture, quad.chunkLayer() != ChunkSectionLayer.SOLID || quad.tintIndex() >= 0);
        if(itemMesh && itemFoil) {
            int baseMaterial=capture.currentMaterialId,baseSlot=capture.currentTexSlot,primStart=capture.prim.size(),vertexStart=capture.verts.size()/3;
            capture.currentTexSlot=foilSlot();
            capture.currentMaterialId=baseMaterial;
            capture.currentAlphaBucket=RtAccel.ENTITY_BUCKET_ANY_HIT;capture.currentOrder=1;
            capture.textureTransform=foilMatrix();
            for(int i=0;i<4;i++) {
                meshU[i]=(meshU[i]-sprite.getU0())/(sprite.getU1()-sprite.getU0());
                meshV[i]=(meshV[i]-sprite.getV0())/(sprite.getV1()-sprite.getV0());
            }
            capture.addDirectQuad(meshX,meshY,meshZ,meshU,meshV,0,0,0,color);
            capture.markFoilCoverage(primStart,vertexStart,baseSlot,quad.u(0),quad.v(0),quad.u(1),quad.v(1),
                    quad.u(2),quad.v(2),quad.u(3),quad.v(3));capture.clearUvRemap();
        }
    }

    /** Collapse Fabric's per-vertex colour into the flat per-primitive tint stored by the RT layout. */
    private static int averageQuadColor(QuadView quad) {
        int a = 0, r = 0, g = 0, b = 0;
        for (int i = 0; i < 4; i++) {
            int color = quad.color(i);
            a += color >>> 24;
            r += (color >>> 16) & 0xFF;
            g += (color >>> 8) & 0xFF;
            b += color & 0xFF;
        }
        return ((a + 2) / 4 << 24) | ((r + 2) / 4 << 16) | ((g + 2) / 4 << 8) | (b + 2) / 4;
    }

    @Override
    //? if <26.3 {
    public void submitBreakingBlockModel(PoseStack poseStack, List<BlockStateModelPart> parts, int progress) {
    //?} else {
    /*public void submitBreakingBlockModel(PoseStack poseStack, List<BlockStateModelPart> parts, int progress,
                                         boolean flag) {
    *///?}
    }

    @Override
    public void submitShapeOutline(PoseStack poseStack, VoxelShape shape, RenderType renderType, int color,
                                   float width, boolean afterTerrain) {
        if (probeHand && RtFirstPerson.probe()) probeShapeOutline++;
    }

    // Held weapons/tools (via the in-hand layer) + dropped items (ItemEntity) render here as baked
    // quads on the block atlas. Capture them block-atlas textured (slot 0).
    @Override
    //? if <26.3 {
    public void submitItem(PoseStack poseStack, ItemDisplayContext displayContext, int lightCoords, int overlayCoords,
                           int outlineColor, int[] tintLayers, List<BakedQuad> quads, ItemStackRenderState.FoilType foilType) {
    //?} else {
    /*public void submitItem(PoseStack poseStack, ItemDisplayContext displayContext, int lightCoords, int overlayCoords,
                           int outlineColor, int[] tintLayers,
                           net.minecraft.client.resources.model.geometry.ItemQuads itemQuads,
                           ItemStackRenderState.FoilType foilType) {
        List<BakedQuad> quads = itemQuads.all();
    *///?}
        if (capture == null || cameraHidesItem(displayContext)) {
            return;
        }
        itemFoil=foilType!=ItemStackRenderState.FoilType.NONE;
        capture.emissionFloor=displayContext==ItemDisplayContext.FIXED?itemEmissionFloor:0f;
        int heldFrom=capture.verts.size();
        try {addQuads(poseStack.last().pose(), quads, tintLayers);}
        finally {itemFoil=false;capture.emissionFloor=0f;capture.clearUvRemap();}
        recordHeldLight(displayContext, heldFrom, poseStack.last().pose());
    }

    private void recordHeldLight(ItemDisplayContext context, int from, Matrix4fc itemPose) {
        if(context==ItemDisplayContext.THIRD_PERSON_RIGHT_HAND || context==ItemDisplayContext.THIRD_PERSON_LEFT_HAND)
            dev.comfyfluffy.caustica.rt.RtHeldLights.recordHeldItem(net.minecraft.client.Minecraft.getInstance(),
                    context==ItemDisplayContext.THIRD_PERSON_RIGHT_HAND, capture.verts.elements(), from, capture.verts.size(),itemPose);
    }

    /** World position the current block-animation replay is relative to (null outside that replay). */
    private net.minecraft.world.phys.Vec3 blockAnimationOrigin;

    public void setBlockAnimationOrigin(net.minecraft.world.phys.Vec3 origin) {
        blockAnimationOrigin = origin;
    }

    @Override
    public void submitCustomGeometry(PoseStack poseStack, RenderType renderType,
                                     SubmitNodeCollector.CustomGeometryRenderer customGeometryRenderer) {
        if (probeHand && RtFirstPerson.probe()) probeCustomGeometry++;
        if (capture == null) {
            return;
        }
        PrimitiveTopology topology = primitiveTopology(renderType);
        boolean lines = topology == PrimitiveTopology.LINES || topology == PrimitiveTopology.DEBUG_LINES
                || renderType == RenderTypes.lines() || renderType == RenderTypes.linesTranslucent();
        if (!lines && topology != PrimitiveTopology.QUADS && topology != PrimitiveTopology.TRIANGLES
                && topology != PrimitiveTopology.TRIANGLE_STRIP && topology != PrimitiveTopology.TRIANGLE_FAN) {
            return;
        }

        capture.currentOrder = pendingOrder;
        pendingOrder = 0;
        capture.clearUvRemap(); // custom callbacks already emit final texture/atlas UV coordinates
        boolean stochasticAlpha = isTranslucent(renderType);
        // Lines are untextured: bind the white slot so albedo is exactly the vertex colour (slot 0 is
        // the block atlas, whose (0,0) texel would tint the ribbon arbitrarily).
        // The beacon beam is a standalone texture bound under a per-frame render type; resolving it
        // through the render type lands on the white fallback (a flat, untextured white column with no
        // scroll animation), so bind beacon_beam.png directly.
        boolean beaconBeam = isBeaconBeam(renderType);
        net.minecraft.resources.Identifier beamTexture = beaconBeam
                ? RtEntityTextures.INSTANCE.textureLocation(renderType)
                : null;
        if (beaconBeam && beamTexture == null) beamTexture = BEACON_BEAM_TEXTURE;
        capture.currentTexSlot = beamTexture != null
                ? RtEntityTextures.INSTANCE.slotForAtlas(beamTexture)
                : (lines || RtEntityTextures.INSTANCE.resolveView(renderType)==0L ? RtEntityTextures.INSTANCE.whiteSlot()
                : RtEntityTextures.INSTANCE.slotFor(renderType));
        capture.currentMaterialId = lines
                ? RtMaterialRegistry.INSTANCE.entityFallbackId(false)
                : RtEntityTextures.INSTANCE.materialIdFor(renderType, stochasticAlpha);
        capture.currentAlphaBucket = lines ? RtAccel.ENTITY_BUCKET_OPAQUE : alphaBucket(renderType);
        capture.textureTransform=textureMatrix(renderType);

        if (lines) {
            lineVertexConsumer.begin();
            customGeometryRenderer.render(poseStack.last(), lineVertexConsumer);
            lineVertexConsumer.finish();
        } else {
            customQuadVertexConsumer.begin(topology);
            customGeometryRenderer.render(poseStack.last(), customQuadVertexConsumer);
            customQuadVertexConsumer.finish();
            capture.requireCompleteQuads("custom geometry " + renderType);
        }
    }

    /**
     * Converts builder-style custom quad vertices into the bulk vertex form consumed by
     * {@link RtEntityCapture}. A new vertex commits the previous one because vanilla does not expose an
     * explicit endVertex call; {@link #finish()} commits the final vertex after the callback returns.
     */
    private final class RtCustomQuadVertexConsumer implements VertexConsumer {
        //? if >=26.3 {
        /*// 26.3 added a third UV channel (item glint); ray-traced captures ignore it.
        @Override public VertexConsumer setUv3(float u, float v) { return this; }
        *///?}
        private float x, y, z, u, v, nx, ny, nz;
        private int color;
        private boolean pending;

        private PrimitiveTopology topology;
        private final Vector3f bakedCenter = new Vector3f();
        private final BlockPos.MutableBlockPos bakedPos = new BlockPos.MutableBlockPos();

        /**
         * Animated block models (Fancy World Animations) arrive as baked quads inside custom geometry. The
         * render type alone only gives the plain block-atlas colour; resolve each quad like terrain instead —
         * per-sprite PBR (normal/specular/emission) and the block state's profile, so a swinging lantern still
         * glows and a door keeps its material. The state is the world block under the quad's centre.
         */
        @Override
        public void putBakedQuad(PoseStack.Pose pose, BakedQuad q, com.mojang.blaze3d.vertex.QuadInstance instance) {
            if (blockAnimationOrigin == null) {
                VertexConsumer.super.putBakedQuad(pose, q, instance);
                return;
            }
            commit();
            pending = false;
            int slot = capture.currentTexSlot, material = capture.currentMaterialId, bucket = capture.currentAlphaBucket;
            TextureAtlasSprite sprite = q.materialInfo().sprite();
            bakedCenter.zero();
            for (int i = 0; i < 4; i++) bakedCenter.add(q.position(i));
            bakedCenter.mul(.25f);
            pose.pose().transformPosition(bakedCenter);
            bakedPos.set(Mth.floor(blockAnimationOrigin.x + bakedCenter.x), Mth.floor(blockAnimationOrigin.y + bakedCenter.y),
                    Mth.floor(blockAnimationOrigin.z + bakedCenter.z));
            var level = Minecraft.getInstance().level;
            BlockState state = level == null ? null : level.getBlockState(bakedPos);
            if (state != null && state.isAir()) state = null;
            boolean translucent = q.materialInfo().layer() == ChunkSectionLayer.TRANSLUCENT;
            if (sprite != null) capture.currentTexSlot = RtEntityTextures.INSTANCE.slotForAtlas(sprite.atlasLocation());
            if (state != null) setBlockSpriteMaterial(sprite, state, translucent, false);
            else setSpriteMaterial(sprite, RtMaterials.Profile.DEFAULT, translucent, false);
            capture.currentAlphaBucket = translucent || spriteHasHoles(sprite) ? RtAccel.ENTITY_BUCKET_ANY_HIT
                    : alphaBucket(q.materialInfo().layer(), false);
            VertexConsumer.super.putBakedQuad(pose, q, instance);
            commit(); // the quad's last vertex completes with this quad's material
            pending = false;
            capture.currentTexSlot = slot;
            capture.currentMaterialId = material;
            capture.currentAlphaBucket = bucket;
        }

        private final float[][] triangleData=new float[3][8];
        private final int[] triangleColors=new int[3];
        private int triangleVertices, triangleParity;
        void begin(PrimitiveTopology topology) {
            pending=false;this.topology=topology;triangleVertices=triangleParity=0;
        }
        private void emitCorner(int i) {
            float[] d=triangleData[i];
            capture.addTriangleVertex(d[0],d[1],d[2],triangleColors[i],d[3],d[4],d[5],d[6],d[7]);
        }
        private void commitConnectedTriangle() {
            float[] d=triangleData[triangleVertices];
            d[0]=x;d[1]=y;d[2]=z;d[3]=u;d[4]=v;d[5]=nx;d[6]=ny;d[7]=nz;
            triangleColors[triangleVertices++]=color;
            if(triangleVertices<3)return;
            boolean reverse=topology==PrimitiveTopology.TRIANGLE_STRIP && (triangleParity++&1)!=0;
            emitCorner(reverse?1:0);emitCorner(reverse?0:1);emitCorner(2);
            if(topology==PrimitiveTopology.TRIANGLE_STRIP) {
                System.arraycopy(triangleData[1],0,triangleData[0],0,8);triangleColors[0]=triangleColors[1];
            }
            System.arraycopy(triangleData[2],0,triangleData[1],0,8);triangleColors[1]=triangleColors[2];
            triangleVertices=2;
        }

        void finish() {
            commit();capture.requireCompleteQuads("custom triangle/quad submission");
        }

        private void commit() {
            if (!pending) {
                return;
            }
            if(topology==PrimitiveTopology.TRIANGLE_STRIP || topology==PrimitiveTopology.TRIANGLE_FAN)commitConnectedTriangle();
            else if(topology==PrimitiveTopology.TRIANGLES)capture.addTriangleVertex(x,y,z,color,u,v,nx,ny,nz);
            else capture.addVertex(x, y, z, color, u, v, 0, 0, nx, ny, nz);
            pending = false;
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            commit();
            this.x = x;
            this.y = y;
            this.z = z;
            this.u = 0f;
            this.v = 0f;
            this.nx = 0f;
            this.ny = 0f;
            this.nz = 0f;
            this.color = -1;
            this.pending = true;
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            color = ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
            return this;
        }

        @Override
        public VertexConsumer setColor(int color) {
            this.color = color;
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            this.u = u;
            this.v = v;
            return this;
        }

        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return this; }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            this.nx = x;
            this.ny = y;
            this.nz = z;
            return this;
        }

        @Override public VertexConsumer setLineWidth(float width) { return this; }
    }

    /** Expands each raster line segment into two crossed, camera-independent RT ribbons. */
    private final class RtLineVertexConsumer implements VertexConsumer {
        //? if >=26.3 {
        /*// 26.3 added a third UV channel (item glint); ray-traced captures ignore it.
        @Override public VertexConsumer setUv3(float u, float v) { return this; }
        *///?}
        private static final float WORLD_UNITS_PER_PIXEL = 0.0025f;
        private final float[] ax = new float[4], ay = new float[4], az = new float[4];
        private float x, y, z, width;
        private int color;
        private boolean pending;
        private boolean haveFirst;
        private float firstX, firstY, firstZ, firstWidth;
        private int firstColor;

        void begin() {
            pending = false;
            haveFirst = false;
        }

        void finish() {
            commit();
            if (haveFirst) {
                haveFirst = false;
                throw new IllegalStateException("custom line geometry left an unmatched vertex");
            }
        }

        private void commit() {
            if (!pending) {
                return;
            }
            if (!haveFirst) {
                firstX = x;
                firstY = y;
                firstZ = z;
                firstWidth = width;
                firstColor = color;
                haveFirst = true;
            } else {
                emitSegment(firstX, firstY, firstZ, x, y, z,
                        Math.max(firstWidth, width), firstColor);
                haveFirst = false;
            }
            pending = false;
        }

        private void emitSegment(float x0, float y0, float z0, float x1, float y1, float z1,
                                 float pixelWidth, int color) {
            float dx = x1 - x0, dy = y1 - y0, dz = z1 - z0;
            float length = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (length <= 1.0e-6f) {
                return;
            }
            dx /= length;
            dy /= length;
            dz /= length;
            float halfWidth = Math.max(0.0015f, pixelWidth * WORLD_UNITS_PER_PIXEL * 0.5f);

            // Cross the segment with the least-parallel cardinal axis for a stable perpendicular.
            float px, py, pz;
            float adx = Math.abs(dx), ady = Math.abs(dy), adz = Math.abs(dz);
            if (adx <= ady && adx <= adz) {
                px = 0f;
                py = dz;
                pz = -dy;
            } else if (ady <= adz) {
                px = -dz;
                py = 0f;
                pz = dx;
            } else {
                px = dy;
                py = -dx;
                pz = 0f;
            }
            float plen = (float) Math.sqrt(px * px + py * py + pz * pz);
            px = px / plen * halfWidth;
            py = py / plen * halfWidth;
            pz = pz / plen * halfWidth;
            emitRibbon(x0, y0, z0, x1, y1, z1, px, py, pz, color);

            float qx = (dy * pz - dz * py);
            float qy = (dz * px - dx * pz);
            float qz = (dx * py - dy * px);
            emitRibbon(x0, y0, z0, x1, y1, z1, qx, qy, qz, color);
        }

        private void emitRibbon(float x0, float y0, float z0, float x1, float y1, float z1,
                                float px, float py, float pz, int color) {
            ax[0] = x0 - px; ay[0] = y0 - py; az[0] = z0 - pz;
            ax[1] = x1 - px; ay[1] = y1 - py; az[1] = z1 - pz;
            ax[2] = x1 + px; ay[2] = y1 + py; az[2] = z1 + pz;
            ax[3] = x0 + px; ay[3] = y0 + py; az[3] = z0 + pz;
            capture.addDirectQuad(ax, ay, az, ZERO_UV, ZERO_UV, 0f, 0f, 0f, color);
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            commit();
            this.x = x;
            this.y = y;
            this.z = z;
            this.width = 1f;
            this.color = -1;
            this.pending = true;
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            color = ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
            return this;
        }

        @Override public VertexConsumer setColor(int color) { this.color = color; return this; }
        @Override public VertexConsumer setUv(float u, float v) { return this; }
        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
        @Override public VertexConsumer setLineWidth(float width) { this.width = width; return this; }
    }

    @Override
    public void submitQuadParticleGroup(QuadParticleRenderState particles) {
    }

    @Override
    public void submitGizmoPrimitives(DrawableGizmoPrimitives.Group group, CameraRenderState camera, boolean onTop) {
    }

    public <T extends SubmitNode> void submitCustom(SubmitRenderPhase<T> phase, T node) {
    }
}
