package dev.comfyfluffy.caustica.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.comfyfluffy.caustica.client.SpatialGuiCompat;
import dev.comfyfluffy.caustica.rt.RtUiOverlay;
import net.minecraft.client.gui.render.GuiRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(GuiRenderer.class)
public abstract class GuiRendererMixin {
   @ModifyExpressionValue(
      method = "draw",
      at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GameRenderer;mainRenderTarget()Lcom/mojang/blaze3d/pipeline/RenderTarget;")
   )
   private RenderTarget caustica$redirectGuiToOverlay(RenderTarget var1) {
      return var1 != null && RtUiOverlay.redirectGui() && !SpatialGuiCompat.isolatedRenderer(this) ? RtUiOverlay.beginAndRedirect(var1) : var1;
   }
}
