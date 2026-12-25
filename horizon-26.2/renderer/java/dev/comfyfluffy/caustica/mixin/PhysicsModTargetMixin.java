package dev.comfyfluffy.caustica.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.comfyfluffy.caustica.client.PhysicsModCompat;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(GameRenderer.class)
public abstract class PhysicsModTargetMixin {
   @Inject(method = "mainRenderTarget", at = @At("RETURN"), cancellable = true)
   private void caustica$physicsOverlay(CallbackInfoReturnable<RenderTarget> var1) {
      RenderTarget var2 = (RenderTarget)var1.getReturnValue();
      RenderTarget var3 = PhysicsModCompat.target(var2);
      if (var3 != var2) {
         var1.setReturnValue(var3);
      }
   }
}
