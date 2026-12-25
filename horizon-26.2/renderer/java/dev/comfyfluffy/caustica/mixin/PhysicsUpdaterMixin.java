package dev.comfyfluffy.caustica.mixin;

import dev.comfyfluffy.caustica.client.PhysicsModCompat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "net.diebuddies.render.PhysicsUpdater", remap = false)
public abstract class PhysicsUpdaterMixin {
   @Inject(method = "updatePhysics", at = @At("HEAD"), cancellable = true, require = 0)
   private void caustica$skipSecondUpdate(CallbackInfo var1) {
      if (PhysicsModCompat.physicsAdvanced() && PhysicsModCompat.drawingOverlay()) {
         var1.cancel();
      }
   }
}
