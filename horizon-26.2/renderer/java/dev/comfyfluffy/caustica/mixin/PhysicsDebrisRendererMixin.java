package dev.comfyfluffy.caustica.mixin;

import dev.comfyfluffy.caustica.client.PhysicsModCompat;
import dev.comfyfluffy.caustica.rt.entity.RtPhysicsDebris;
import dev.comfyfluffy.caustica.rt.entity.RtPhysicsLiquid;
import dev.comfyfluffy.caustica.rt.entity.RtPhysicsOcean;
import net.diebuddies.physics.IRigidBody;
import net.diebuddies.physics.PhysicsMod;
import net.diebuddies.physics.PhysicsRenderable;
import net.diebuddies.physics.PhysicsWorld;
import net.diebuddies.render.MainRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.At.Shift;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "net.diebuddies.render.MainRenderer", remap = false)
public abstract class PhysicsDebrisRendererMixin {
   @Inject(
      method = "renderAll",
      at = @At(
         value = "INVOKE",
         shift = Shift.AFTER,
         target = "Lnet/diebuddies/render/PhysicsUpdater;updatePhysics(Lnet/diebuddies/physics/PhysicsMod;Lnet/minecraft/client/multiplayer/ClientLevel;Lnet/minecraft/world/phys/Vec3;Lnet/diebuddies/physics/PhysicsWorld;)V"
      ),
      cancellable = true,
      require = 0
   )
   private void caustica$gatherBeforeTracing(ClientLevel var1, ChunkSectionLayer var2, CallbackInfo var3) {
      if (PhysicsModCompat.preparingScene()) {
         var3.cancel();
         PhysicsModCompat.markPhysicsAdvanced();
         MainRenderer var4 = (MainRenderer)(Object)this;
         PhysicsWorld var5 = PhysicsMod.getInstance(var1).getPhysicsWorld();
         RtPhysicsDebris.capture(var4, var5, var1);
         if (var5.getOceanWorld().isFftOceanEnabled() && var4.fftOceanRenderer.prepare(var5)) {
            var4.fftOceanRenderer.finishMeshPass();
         }

         Vec3 var6 = Minecraft.getInstance().gameRenderer.mainCamera().position();
         RtPhysicsOcean.capture(var5, var6.x, var6.z);
         RtPhysicsLiquid.capture(var5);
      }
   }

   @Inject(method = "queueDrawCall", at = @At("HEAD"), cancellable = true, require = 0)
   private void caustica$skipTracedDebris(
      PhysicsWorld var1,
      ClientLevel var2,
      Matrix4fStack var3,
      Vec3 var4,
      double var5,
      double var7,
      double var9,
      IRigidBody var11,
      PhysicsRenderable var12,
      CallbackInfo var13
   ) {
      if (PhysicsModCompat.drawingOverlay() && RtPhysicsDebris.isTraced(var11)) {
         var13.cancel();
      }
   }

   @Inject(method = "destroy", at = @At("HEAD"), require = 0)
   private void caustica$releasePhysicsReadback(CallbackInfo var1) {
      RtPhysicsLiquid.clear();
   }
}
