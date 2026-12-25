package dev.comfyfluffy.caustica.client;

import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.rt.RtUiOverlay;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import net.fabricmc.loader.api.FabricLoader;
import org.joml.Quaternionf;

public final class SpatialGuiCompat {
   private static final boolean LOADED = FabricLoader.getInstance().isModLoaded("spatial_gui");
   private static final PoseStack POSE = new PoseStack();
   private static SpatialGuiCompat.Hooks hooks;
   private static boolean failed;

   public static void captureSkippedWorld() {
      if (LOADED && !failed) {
         try {
            SpatialGuiCompat.Hooks var0 = hooks();
            var0.renderingLevel.setBoolean(null, false);
            Object var1 = var0.renderer.invoke(null);
            if (var1 == null || !(Boolean)var0.enabled.invoke(null)) {
               return;
            }

            var0.clearTarget.invoke(null);
            if (!(Boolean)var0.captures.invoke(var1) && !(Boolean)var0.closing.invoke(var1)) {
               return;
            }

            GpuBufferSlice var2 = RenderSystem.getProjectionMatrixBuffer();
            if (var2 == null) {
               return;
            }

            float var3 = ((Number)var0.pitch.invoke(null)).floatValue();
            float var4 = ((Number)var0.yaw.invoke(null)).floatValue();
            POSE.setIdentity();
            POSE.mulPose(new Quaternionf().rotateX((float)Math.toRadians(var3)).rotateY((float)Math.toRadians(var4 + 180.0F)));
            var0.capturePerspective.invoke(var1, var2, RenderSystem.getProjectionType(), POSE);
         } catch (LinkageError | RuntimeException | ReflectiveOperationException var5) {
            disable(var5);
         }
      }
   }

   public static boolean isolatedRenderer(Object var0) {
      if (LOADED && !failed) {
         try {
            SpatialGuiCompat.Hooks var1 = hooks();
            Object var2 = var1.renderer.invoke(null);
            return var2 != null && var0 == var1.isolatedRenderer.invoke(var2);
         } catch (LinkageError | RuntimeException | ReflectiveOperationException var3) {
            disable(var3);
            return false;
         }
      } else {
         return false;
      }
   }

   public static RenderTarget screenTarget(RenderTarget var0) {
      return RtUiOverlay.redirectGui() ? RtUiOverlay.beginCompositeLayer(var0) : var0;
   }

   private static SpatialGuiCompat.Hooks hooks() throws ReflectiveOperationException {
      if (hooks == null) {
         hooks = SpatialGuiCompat.Hooks.resolve();
      }

      return hooks;
   }

   private static void disable(Throwable var0) {
      if (!failed) {
         CausticaMod.LOGGER.error("Spatial GUI perspective bridge is unavailable", var0);
      }

      failed = true;
   }

   private SpatialGuiCompat() {
   }

   private record Hooks(
      Method renderer,
      Method enabled,
      Method captures,
      Method closing,
      Method capturePerspective,
      Method isolatedRenderer,
      Method clearTarget,
      Method pitch,
      Method yaw,
      Field renderingLevel
   ) {
      static SpatialGuiCompat.Hooks resolve() throws ReflectiveOperationException {
         Class var0 = Class.forName("org.tastytrash.spatialGUI.client.SpatialGUIClient");
         Class var1 = Class.forName("org.tastytrash.spatialGUI.render.SpatialGUIRenderer");
         Class var2 = Class.forName("org.tastytrash.spatialGUI.util.CameraUtil");
         return new SpatialGuiCompat.Hooks(
            var0.getMethod("renderer"),
            var0.getMethod("isEnabled"),
            var1.getMethod("shouldCapture"),
            var1.getMethod("isClosing"),
            var1.getMethod("capturePerspectiveState", GpuBufferSlice.class, ProjectionType.class, PoseStack.class),
            var1.getMethod("getScreenGuiRenderer"),
            var0.getMethod("clearTarget"),
            var2.getMethod("pitch"),
            var2.getMethod("yaw"),
            var1.getField("renderingLevel")
         );
      }
   }
}
