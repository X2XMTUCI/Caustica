package dev.comfyfluffy.caustica.mixin;

import dev.comfyfluffy.caustica.client.PhysicsModCompat;
import dev.comfyfluffy.caustica.rt.entity.RtPhysicsSnow;
import org.joml.Vector3i;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "net.diebuddies.physics.snow.ChunkEntity", remap = false)
public abstract class PhysicsSnowChunkMixin {
   @Shadow
   public Vector3i position;

   @Inject(method = "hasRenderBuffers", at = @At("RETURN"), cancellable = true, require = 0)
   private void caustica$skipTracedSnow(CallbackInfoReturnable<Boolean> var1) {
      if (var1.getReturnValueZ() && PhysicsModCompat.drawingOverlay() && RtPhysicsSnow.isTraced(this.position)) {
         var1.setReturnValue(false);
      }
   }
}
