package dev.causticavoxy.mixin;

import dev.comfyfluffy.caustica.rt.entity.DynamicBlockMeshes;
import net.diebuddies.physics.Model;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "net.diebuddies.physics.Model", remap = false)
abstract class PhysicsModelMixin {
   @Inject(method = "createModelMemorySegment", at = @At("HEAD"))
   private void causticaVoxy$beforeUpload(CallbackInfo ci) {
      DynamicBlockMeshes.beforeUpload((Model)(Object)this);
   }
}
