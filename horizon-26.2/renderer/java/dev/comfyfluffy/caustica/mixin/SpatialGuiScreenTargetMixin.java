package dev.comfyfluffy.caustica.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.comfyfluffy.caustica.client.SpatialGuiCompat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "org.tastytrash.spatialGUI.render.WorldScreenRenderer", remap = false)
public abstract class SpatialGuiScreenTargetMixin {
   @ModifyExpressionValue(
      method = {"drawScreenMesh", "drawOverlay"},
      at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GameRenderer;mainRenderTarget()Lcom/mojang/blaze3d/pipeline/RenderTarget;"),
      require = 0
   )
   private RenderTarget caustica$screenTarget(RenderTarget var1) {
      return SpatialGuiCompat.screenTarget(var1);
   }
}
