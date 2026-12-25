package dev.comfyfluffy.caustica.mixin;

import dev.comfyfluffy.caustica.rt.entity.RtPhysicsOcean;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "net.diebuddies.render.fft.FftOceanCpuSampler", remap = false)
public abstract class PhysicsFftSnapshotMixin {
   @Inject(method = "publishGpuSnapshot", at = @At("RETURN"), require = 0)
   private static void caustica$fftSnapshotReady(CallbackInfo var0) {
      RtPhysicsOcean.nextFftSnapshot();
   }

   @Inject(method = "clearGpuSnapshot", at = @At("RETURN"), require = 0)
   private static void caustica$fftSnapshotCleared(CallbackInfo var0) {
      RtPhysicsOcean.clearFftSnapshot();
   }
}
