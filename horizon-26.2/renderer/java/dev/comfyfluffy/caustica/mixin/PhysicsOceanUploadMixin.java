package dev.comfyfluffy.caustica.mixin;

import dev.comfyfluffy.caustica.rt.entity.RtPhysicsOcean;
import net.diebuddies.physics.ocean.OceanMesh;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "net.diebuddies.physics.ocean.OceanWorld", remap = false)
public abstract class PhysicsOceanUploadMixin {
   @Inject(method = "stageOceanMeshUpload", at = @At("RETURN"), require = 0)
   private void caustica$captureOcean(OceanMesh var1, CallbackInfoReturnable<Boolean> var2) {
      if (var2.getReturnValueZ()) {
         RtPhysicsOcean.stage(var1);
      }
   }
}
