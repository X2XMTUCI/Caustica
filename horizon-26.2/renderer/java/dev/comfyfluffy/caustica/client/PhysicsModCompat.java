package dev.comfyfluffy.caustica.client;

import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTextureView;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.rt.entity.RtPhysicsDebris;
import dev.comfyfluffy.caustica.rt.entity.RtPhysicsLiquid;
import dev.comfyfluffy.caustica.rt.entity.RtPhysicsOcean;
import java.lang.reflect.Method;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fStack;
import org.joml.Matrix4fc;

public final class PhysicsModCompat {
   private static final boolean LOADED = FabricLoader.getInstance().isModLoaded("physicsmod");
   private static RenderTarget target;
   private static PhysicsModCompat.Hooks hooks;
   private static boolean failed;
   private static boolean preparingScene;
   private static boolean physicsAdvanced;

   static boolean enabled() {
      return LOADED && !failed;
   }

   public static void prepareScene(ClientLevel var0, Vec3 var1, Matrix4fc var2, Matrix4fc var3) {
      physicsAdvanced = false;
      if (enabled()) {
         RtPhysicsDebris.beginFrame();
         RtPhysicsOcean.beginFrame();
         RtPhysicsLiquid.beginFrame();

         try {
            if (hooks == null) {
               hooks = PhysicsModCompat.Hooks.resolve();
            }

            Object var4 = hooks.renderer.invoke(Minecraft.getInstance().levelRenderer);
            hooks.cameraPosition.invoke(var4, var1);
            hooks.matrices.invoke(var4, var2, var3);
            preparingScene = true;
            hooks.solids.invoke(var4, var0, ChunkSectionLayer.CUTOUT);
         } catch (LinkageError | RuntimeException | ReflectiveOperationException var8) {
            failed = true;
            CausticaMod.LOGGER.error("Cannot prepare Physics Mod ray-traced geometry", var8);
         } finally {
            preparingScene = false;
         }
      }
   }

   public static boolean preparingScene() {
      return preparingScene;
   }

   public static boolean physicsAdvanced() {
      return physicsAdvanced;
   }

   public static void markPhysicsAdvanced() {
      physicsAdvanced = true;
   }

   static void draw(RenderTarget var0, CameraRenderState var1, Matrix4fc var2, Matrix4fc var3, GpuBufferSlice var4) {
      Minecraft var5 = Minecraft.getInstance();
      if (enabled() && var5.level != null && var3 != null) {
         GpuBuffer var6 = LitematicaMaterials.projection();
         if (var6 != null) {
            GpuBufferSlice var7 = RenderSystem.getProjectionMatrixBuffer();
            ProjectionType var8 = RenderSystem.getProjectionType();
            GpuBufferSlice var9 = RenderSystem.getShaderFog();
            Matrix4fStack var10 = RenderSystem.getModelViewStack();
            var10.pushMatrix();

            try {
               if (hooks == null) {
                  hooks = PhysicsModCompat.Hooks.resolve();
               }

               Object var11 = hooks.renderer.invoke(var5.levelRenderer);
               hooks.cameraPosition.invoke(var11, var1.pos);
               hooks.matrices.invoke(var11, var2, var3);
               target = var0;
               var10.set(var2);
               RenderSystem.setProjectionMatrix(var6.slice(), ProjectionType.PERSPECTIVE);
               RenderSystem.setShaderFog(var4);
               hooks.solids.invoke(var11, var5.level, ChunkSectionLayer.CUTOUT);
               hooks.staticCloth.invoke(var11, var5.level);
            } catch (LinkageError | RuntimeException | ReflectiveOperationException var15) {
               failed = true;
               CausticaMod.LOGGER.error("Physics Mod raster rendering disabled under RT", var15);
            } finally {
               target = null;
               var10.popMatrix();
               RenderSystem.setShaderFog(var9);
               RenderSystem.setProjectionMatrix(var7, var8);
            }
         }
      }
   }

   public static RenderTarget target(RenderTarget var0) {
      return target == null ? var0 : target;
   }

   public static RenderPipeline pipeline(GpuTextureView var0, RenderPipeline var1) {
      return target != null && var0 == target.getColorTextureView() ? LitematicaMaterials.overlayPipeline(var1) : var1;
   }

   public static boolean drawingOverlay() {
      return target != null;
   }

   private PhysicsModCompat() {
   }

   private record Hooks(Method renderer, Method cameraPosition, Method matrices, Method solids, Method staticCloth) {
      static PhysicsModCompat.Hooks resolve() throws ReflectiveOperationException {
         Class var0 = Class.forName("net.diebuddies.minecraft.LevelRendererAccessor");
         Method var1 = var0.getMethod("physicsmod$getMainRenderer");
         Class var2 = var1.getReturnType();
         return new PhysicsModCompat.Hooks(
            var1,
            var2.getMethod("setCameraPosition", Vec3.class),
            var2.getMethod("setViewAndProjectionMatrix", Matrix4fc.class, Matrix4fc.class),
            var2.getMethod("renderAll", ClientLevel.class, ChunkSectionLayer.class),
            var2.getMethod("renderStaticCloth", ClientLevel.class)
         );
      }
   }
}
