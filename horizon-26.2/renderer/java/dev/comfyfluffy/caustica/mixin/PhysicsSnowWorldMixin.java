package dev.comfyfluffy.caustica.mixin;

import dev.comfyfluffy.caustica.rt.entity.RtPhysicsMesh;
import dev.comfyfluffy.caustica.rt.entity.RtPhysicsSnow;
import java.nio.ByteBuffer;
import net.diebuddies.physics.snow.ChunkEntity;
import net.diebuddies.physics.snow.IChunk;
import org.joml.Vector3i;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "net.diebuddies.physics.snow.SnowWorld", remap = false)
public abstract class PhysicsSnowWorldMixin {
   @Inject(method = "stageRenderBuffers", at = @At("RETURN"), require = 0)
   private void caustica$captureSnow(ChunkEntity var1, ByteBuffer var2, ByteBuffer var3, int var4, int var5, CallbackInfoReturnable<Boolean> var6) {
      if (var6.getReturnValueZ() && var1.position != null && var1.batchPosition != null && IChunk.CHUNK_MULTIPLE > 0) {
         float var7 = 1.0F / IChunk.CHUNK_MULTIPLE;
         RtPhysicsMesh var8 = RtPhysicsMesh.readSnow(var2, var3, var4, var5, var7);
         if (var8 != null) {
            double var9 = IChunk.CHUNK_SIZE;
            Vector3i var11 = var1.batchPosition;
            RtPhysicsSnow.put(this, var1, var1.position, (var11.x * var9 + 0.5) * var7, (var11.y * var9 + 0.5) * var7, (var11.z * var9 + 0.5) * var7, var8);
         }
      }
   }

   @Inject(method = "removeRenderBuffers", at = @At("HEAD"), require = 0)
   private void caustica$removeSnow(ChunkEntity var1, CallbackInfo var2) {
      RtPhysicsSnow.remove(var1);
   }

   @Inject(method = "destroy", at = @At("HEAD"), require = 0)
   private void caustica$clearSnow(CallbackInfo var1) {
      RtPhysicsSnow.clear(this);
   }
}
