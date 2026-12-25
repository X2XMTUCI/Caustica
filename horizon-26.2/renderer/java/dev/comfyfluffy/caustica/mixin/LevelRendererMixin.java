package dev.comfyfluffy.caustica.mixin;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.client.LitematicaCompat;
import dev.comfyfluffy.caustica.client.RasterChunkUpdates;
import dev.comfyfluffy.caustica.client.RtRasterFallback;
import dev.comfyfluffy.caustica.client.SpatialGuiCompat;
import dev.comfyfluffy.caustica.client.VanillaRenderController;
import dev.comfyfluffy.caustica.client.XaeroRenderCompat;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrain;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderBuffers;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin {
   @Unique
   private final RasterChunkUpdates caustica$deferredChunkUpdates = new RasterChunkUpdates();
   @Shadow
   @Final
   private LevelRenderState levelRenderState;
   @Shadow
   @Final
   private RenderBuffers renderBuffers;

   @Inject(method = "render", at = @At("HEAD"), cancellable = true)
   private void caustica$cancelVanillaWorld(
      GraphicsResourceAllocator var1,
      DeltaTracker var2,
      boolean var3,
      CameraRenderState var4,
      Matrix4fc var5,
      GpuBufferSlice var6,
      Vector4f var7,
      boolean var8,
      CallbackInfo var9
   ) {
      Runnable var10 = this.levelRenderState.playerCompiledSectionCallback;
      boolean var11 = false;
      if (VanillaRenderController.rtRuntimeWorkRequested() && var10 != null) {
         if (RtTerrain.isSectionReady(var4.blockPos)) {
            var10.run();
            VanillaRenderController.INSTANCE.markRtPlayerSectionReady();
         } else {
            var11 = true;
         }
      }

      if (!VanillaRenderController.INSTANCE.shouldCancelLevelRenderer(var11)) {
         if (this.caustica$deferredChunkUpdates.replay(Minecraft.getInstance().level, this.levelRenderState.chunkLoadingRenderState)) {
            CausticaMod.LOGGER.info("RT suspended: replayed deferred raster chunk visibility notifications");
         }
      } else {
         this.caustica$deferredChunkUpdates.defer(Minecraft.getInstance().level, this.levelRenderState.chunkLoadingRenderState);
         XaeroRenderCompat.beforeCancelWorld(var5);
         LitematicaCompat.prepare(var4, var5, var6, var2);
         RtRasterFallback.capture(var4, var5, var6, var7, this.renderBuffers);
         SpatialGuiCompat.captureSkippedWorld();
         VanillaRenderController.INSTANCE.markWorldSkipped();
         var9.cancel();
      }
   }
}
