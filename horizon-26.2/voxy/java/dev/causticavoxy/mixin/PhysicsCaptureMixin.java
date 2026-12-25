package dev.causticavoxy.mixin;

import dev.comfyfluffy.caustica.rt.entity.DynamicBlockMeshes;
import dev.comfyfluffy.caustica.rt.entity.RtPhysicsDebris;
import net.diebuddies.physics.PhysicsWorld;
import net.diebuddies.render.MainRenderer;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = RtPhysicsDebris.class, remap = false)
abstract class PhysicsCaptureMixin {
   @Inject(method = "capture", at = @At("TAIL"))
   private static void causticaVoxy$capture(MainRenderer renderer, PhysicsWorld physics, ClientLevel level, CallbackInfo ci) {
      DynamicBlockMeshes.capture(renderer, physics, level);
   }
}
