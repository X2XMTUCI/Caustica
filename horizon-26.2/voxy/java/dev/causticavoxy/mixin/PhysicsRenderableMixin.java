package dev.causticavoxy.mixin;

import dev.comfyfluffy.caustica.rt.entity.DynamicBlockMeshes;
import net.diebuddies.physics.PhysicsEntity;
import net.diebuddies.physics.PhysicsEntity.Type;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "net.diebuddies.physics.PhysicsRenderable", remap = false)
abstract class PhysicsRenderableMixin {
   @Inject(method = "<init>", at = @At("RETURN"))
   private void causticaVoxy$rememberDynamicModels(PhysicsEntity source, CallbackInfo ci) {
      if (source.type == Type.VINE && source.models != null) {
         DynamicBlockMeshes.track(source.models);
      }
   }
}
