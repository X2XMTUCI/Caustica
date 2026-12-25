package dev.causticavoxy.mixin;

import dev.causticavoxy.VoxyBridge;
import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.client.VoxyClientInstance;
import me.cortex.voxy.commonImpl.VoxyCommon;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = VoxyClient.class, remap = false)
abstract class VoxyClientMixin {
   @Inject(method = "initVoxyClient", at = @At("HEAD"), cancellable = true)
   private static void causticaVoxy$initializeStorage(CallbackInfo info) {
      if (VoxyBridge.vulkan()) {
         VoxyCommon.setInstanceFactory(VoxyClientInstance::new);
         info.cancel();
      }
   }
}
