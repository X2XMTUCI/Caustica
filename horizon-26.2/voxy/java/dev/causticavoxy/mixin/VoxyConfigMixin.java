package dev.causticavoxy.mixin;

import dev.causticavoxy.VoxyBridge;
import me.cortex.voxy.client.config.VoxyConfig;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = VoxyConfig.class, remap = false)
abstract class VoxyConfigMixin {
   @Inject(method = "isRenderingEnabled", at = @At("HEAD"), cancellable = true)
   private void causticaVoxy$skipOpenGlRenderer(CallbackInfoReturnable<Boolean> result) {
      if (VoxyBridge.vulkan()) {
         result.setReturnValue(false);
      }
   }
}
