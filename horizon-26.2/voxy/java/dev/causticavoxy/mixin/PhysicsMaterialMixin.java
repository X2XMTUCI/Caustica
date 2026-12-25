package dev.causticavoxy.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.causticavoxy.PhysicsBlocks;
import dev.comfyfluffy.caustica.rt.entity.DynamicBlockMeshes;
import dev.comfyfluffy.caustica.rt.entity.RtEntities;
import dev.comfyfluffy.caustica.rt.entity.RtEntityCapture;
import dev.comfyfluffy.caustica.rt.entity.RtPhysicsMesh;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = RtEntities.class, remap = false)
abstract class PhysicsMaterialMixin {
   @Inject(method = "updateBlockEntity", at = @At("HEAD"), cancellable = true)
   private void causticaVoxy$skipStaticBlockEntity(CallbackInfo ci, @Local(argsOnly = true) BlockEntity block) {
      if (PhysicsBlocks.replaced(block.getBlockState(), block.getBlockPos())) {
         ci.cancel();
      }
   }

   @WrapOperation(
      method = "capturePhysicsDebris",
      at = @At(
         value = "INVOKE",
         target = "Ldev/comfyfluffy/caustica/rt/entity/RtPhysicsMesh;appendTo(Ldev/comfyfluffy/caustica/rt/entity/RtEntityCapture;IIII)V"
      )
   )
   private void causticaVoxy$materials(RtPhysicsMesh mesh, RtEntityCapture capture, int slot, int material, int bucket, int color, Operation<Void> original) {
      if (!DynamicBlockMeshes.append(mesh, capture, bucket, color)) {
         original.call(new Object[]{mesh, capture, slot, material, bucket, color});
      }
   }
}
