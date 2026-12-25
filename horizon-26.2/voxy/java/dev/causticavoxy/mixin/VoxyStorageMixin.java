package dev.causticavoxy.mixin;

import dev.causticavoxy.VoxyTerrain;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = WorldEngine.class, remap = false)
abstract class VoxyStorageMixin {
   @Inject(method = "markDirty(Lme/cortex/voxy/common/world/WorldSection;II)V", at = @At("RETURN"))
   private void causticaVoxy$terrainChanged(WorldSection section, int flags, int neighbors, CallbackInfo ci) {
      if ((flags & 1) != 0) {
         VoxyTerrain.INSTANCE.sectionChanged((WorldEngine)(Object)this, section);
      }
   }
}
