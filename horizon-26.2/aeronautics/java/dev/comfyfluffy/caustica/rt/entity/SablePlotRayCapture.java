package dev.comfyfluffy.caustica.rt.entity;

import dev.comfyfluffy.caustica.rt.entity.RtPhysicsDebris.Body;
import dev.comfyfluffy.caustica.rt.entity.RtPhysicsDebris.Transform;
import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry;
import dev.comfyfluffy.caustica.rt.material.RtMaterials;
import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry.Snapshot;
import dev.ryanhcode.sable.api.sublevel.ClientSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.sublevel.ClientSubLevel;
import dev.ryanhcode.sable.sublevel.render.vanilla.PlotSectionMesh;
import dev.ryanhcode.sable.sublevel.render.vanilla.VanillaChunkedSubLevelRenderData;
import dev.ryanhcode.sable.sublevel.render.vanilla.PlotSectionMesh.Vertex;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Map.Entry;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents.ClientStopping;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents.Disconnect;
import net.fabricmc.fabric.api.client.renderer.v1.sprite.FabricTextureAtlas;
import net.fabricmc.fabric.api.client.renderer.v1.sprite.SpriteFinder;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.PrioritizeChunkUpdates;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.RenderRegionCache;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.core.BlockPos;
import net.minecraft.core.BlockPos.MutableBlockPos;
import net.minecraft.util.ARGB;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.slf4j.LoggerFactory;

public final class SablePlotRayCapture {
   private static final Map<PlotSectionMesh, List<SablePlotRayCapture.SectionLayer>> SECTIONS = new IdentityHashMap<>();
   private static final Map<RtPhysicsMesh, SablePlotRayCapture.SectionLayer> GEOMETRY = new IdentityHashMap<>();
   private static final List<Body> FRAME = new ArrayList<>();
   private static int nextId = -1900000000;
   private static ClientLevel lastLevel;
   private static long lastEpoch = Long.MIN_VALUE;

   public static void register() {
      ClientPlayConnectionEvents.DISCONNECT.register((Disconnect)(var0, var1) -> clearWorld());
      ClientLifecycleEvents.CLIENT_STOPPING.register((ClientStopping)var0 -> clearWorld());
   }

   private static void clearWorld() {
      FRAME.clear();
      SECTIONS.clear();
      GEOMETRY.clear();
      lastLevel = null;
      lastEpoch = Long.MIN_VALUE;
   }

   public static boolean prepare() {
      FRAME.clear();
      Minecraft var0 = Minecraft.getInstance();
      ClientLevel var1 = var0.level;
      ClientSubLevelContainer var2 = var1 == null ? null : SubLevelContainer.getContainer(var1);
      if (var2 != null && !var2.getAllSubLevels().isEmpty()) {
         Snapshot var3 = RtMaterialRegistry.INSTANCE.requireSnapshot();
         if (var1 != lastLevel || var3.epoch() != lastEpoch) {
            SECTIONS.clear();
            GEOMETRY.clear();
            lastLevel = var1;
            lastEpoch = var3.epoch();
         }

         Camera var4 = var0.gameRenderer.mainCamera();
         Vec3 var5 = var4.position();
         float var6 = var0.getDeltaTracker().getGameTimeDeltaPartialTick(false);
         FabricTextureAtlas var7 = (FabricTextureAtlas)var0.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
         SpriteFinder var8 = var7.spriteFinder();
         RenderRegionCache var9 = new RenderRegionCache();
         Set var10 = Collections.newSetFromMap(new IdentityHashMap());
         boolean var11 = SECTIONS.isEmpty();

         for (ClientSubLevel var13 : var2.getAllSubLevels()) {
            if (var13 instanceof ClientSubLevel
               && !var13.isRemoved()
               && var13.isFinalized()
               && var13.getRenderData() instanceof VanillaChunkedSubLevelRenderData var15) {
               var15.compileSections((PrioritizeChunkUpdates)var0.options.prioritizeChunkUpdates().get(), var9, var4);

               for (dev.ryanhcode.sable.sublevel.render.vanilla.PlotSectionMesh.Snapshot var17 : var15.extract(var5, var6)) {
                  PlotSectionMesh var18 = var17.mesh();
                  var10.add(var18);
                  List<SectionLayer> var19 = SECTIONS.computeIfAbsent(var18, var3x -> build(var3x, var1, var8, var3));
                  Vec3 var20 = var17.cameraRelativeOrigin().add(var5);
                  Matrix4f var21 = new Matrix4f().rotate(var17.orientation()).scale(var17.scale());
                  Transform var22 = new Transform(var21, var20.x, var20.y, var20.z);

                  for (SablePlotRayCapture.SectionLayer var24 : var19) {
                     Transform var25 = var22.equals(var24.lastTransform) ? null : var24.lastTransform;
                     FRAME.add(new Body(var24, var24.id, var24.mesh, TextureAtlas.LOCATION_BLOCKS, -1, var22, var25));
                     var24.lastTransform = var22;
                  }
               }
            }
         }

         SECTIONS.entrySet().removeIf(var1x -> {
            if (var10.contains(var1x.getKey())) {
               return false;
            } else {
               var1x.getValue().forEach(var0xx -> GEOMETRY.remove(var0xx.mesh));
               return true;
            }
         });
         if (var11 && !FRAME.isEmpty()) {
            LoggerFactory.getLogger("Aeronautics/Caustica").info("Sable plot geometry queued for {} ray-traced instances", FRAME.size());
         }

         return !FRAME.isEmpty();
      } else {
         clearWorld();
         return false;
      }
   }

   public static List<?> withPlots(List<?> var0) {
      if (FRAME.isEmpty()) {
         return var0;
      } else if (var0.isEmpty()) {
         return FRAME;
      } else {
         ArrayList var1 = new ArrayList(var0.size() + FRAME.size());
         var1.addAll(FRAME);
         var1.addAll(var0);
         return var1;
      }
   }

   private static List<SablePlotRayCapture.SectionLayer> build(PlotSectionMesh var0, ClientLevel var1, SpriteFinder var2, Snapshot var3) {
      ArrayList var4 = new ArrayList();
      BlockPos var5 = var0.section().origin();
      MutableBlockPos var6 = new MutableBlockPos();

      for (Entry var8 : var0.layers().entrySet()) {
         List var9 = (List)var8.getValue();
         if (!var9.isEmpty()) {
            ChunkSectionLayer var10 = (ChunkSectionLayer)var8.getKey();
            int var11 = var10 == ChunkSectionLayer.TRANSLUCENT ? 2 : (var10 == ChunkSectionLayer.SOLID ? 0 : 1);
            float[] var12 = new float[var9.size() * 3];
            float[] var13 = new float[var9.size() * 2];
            float[] var14 = new float[var12.length];
            int[] var15 = new int[var9.size()];
            int[] var16 = new int[var9.size() / 4 * 6];
            int[] var17 = new int[var9.size() / 4];

            for (byte var18 = 0; var18 < var9.size(); var18 += 4) {
               float var19 = 0.0F;
               float var20 = 0.0F;
               float var21 = 0.0F;
               float var22 = 0.0F;
               float var23 = 0.0F;

               for (int var24 = var18; var24 < var18 + 4; var24++) {
                  Vertex var25 = (Vertex)var9.get(var24);
                  var12[3 * var24] = var25.x();
                  var12[3 * var24 + 1] = var25.y();
                  var12[3 * var24 + 2] = var25.z();
                  var13[2 * var24] = var25.u();
                  var13[2 * var24 + 1] = var25.v();
                  var14[3 * var24] = var25.nx();
                  var14[3 * var24 + 1] = var25.ny();
                  var14[3 * var24 + 2] = var25.nz();
                  var15[var24] = var25.color();
                  var19 += var25.x();
                  var20 += var25.y();
                  var21 += var25.z();
                  var22 += var25.u();
                  var23 += var25.v();
               }

               Vertex var30 = (Vertex)var9.get(var18);
               var6.set(
                  var5.getX() + var19 / 4.0F - 0.002 * var30.nx(),
                  var5.getY() + var20 / 4.0F - 0.002 * var30.ny(),
                  var5.getZ() + var21 / 4.0F - 0.002 * var30.nz()
               );
               BlockState var31 = var1.getBlockState(var6);
               boolean var26 = RtMaterials.clearGlass(var31) || RtMaterials.refractive(var31, var11 == 2);
               var17[var18 / 4] = var3.resolve(var2.find(var22 / 4.0F, var23 / 4.0F), var31, var26);
               int var27 = var18 / 4 * 6;
               var16[var27] = var18;
               var16[var27 + 1] = var18 + 1;
               var16[var27 + 2] = var18 + 2;
               var16[var27 + 3] = var18 + 2;
               var16[var27 + 4] = var18 + 3;
               var16[var27 + 5] = var18;
            }

            RtPhysicsMesh var28 = new RtPhysicsMesh(var12, var13, var14, var16);
            SablePlotRayCapture.SectionLayer var29 = new SablePlotRayCapture.SectionLayer(var28, var11, var17, var15);
            var4.add(var29);
            GEOMETRY.put(var28, var29);
         }
      }

      return List.copyOf(var4);
   }

   public static boolean append(RtPhysicsMesh var0, RtEntityCapture var1, int var2) {
      SablePlotRayCapture.SectionLayer var3 = GEOMETRY.get(var0);
      if (var3 == null) {
         return false;
      } else {
         int var4 = var1.idx.size();
         int var5 = var1.verts.size() / 3;
         var0.appendTo(var1, var2, 0, var3.bucket, -1);

         for (int var6 = var4; var6 < var1.idx.size(); var6 += 3) {
            int var7 = var6 / 3 * 12;
            int var8 = var3.colors[var1.idx.getInt(var6) - var5];
            int var9 = var3.colors[var1.idx.getInt(var6 + 1) - var5];
            int var10 = var3.colors[var1.idx.getInt(var6 + 2) - var5];
            var1.prim.set(var7 + 4, ARGB.red(var8) / 255.0F);
            var1.prim.set(var7 + 5, ARGB.green(var8) / 255.0F);
            var1.prim.set(var7 + 6, ARGB.blue(var8) / 255.0F);
            var1.prim.set(var7 + 8, Float.intBitsToFloat(var3.materials[(var6 - var4) / 6]));
            int var11 = Float.floatToRawIntBits(var1.prim.getFloat(var7 + 9));
            if (((var8 ^ var9 | var8 ^ var10) & 16777215) != 0) {
               var1.prim.set(var7 + 3, Float.intBitsToFloat(var9 & 16777215));
               var1.prim.set(var7 + 11, Float.intBitsToFloat(var10 & 16777215));
               var11 |= 1024;
            }

            int var12 = ARGB.alpha(var8) | ARGB.alpha(var9) << 8 | ARGB.alpha(var10) << 16;
            if (var12 != 16777215) {
               var1.prim.set(var7 + 10, Float.intBitsToFloat(var12));
               var11 |= 512;
            }

            var1.prim.set(var7 + 9, Float.intBitsToFloat(var11));
         }

         return true;
      }
   }

   private SablePlotRayCapture() {
   }

   private static final class SectionLayer {
      final int id = SablePlotRayCapture.nextId++;
      final RtPhysicsMesh mesh;
      final int bucket;
      final int[] materials;
      final int[] colors;
      Transform lastTransform;

      SectionLayer(RtPhysicsMesh var1, int var2, int[] var3, int[] var4) {
         this.mesh = var1;
         this.bucket = var2;
         this.materials = var3;
         this.colors = var4;
      }
   }
}
