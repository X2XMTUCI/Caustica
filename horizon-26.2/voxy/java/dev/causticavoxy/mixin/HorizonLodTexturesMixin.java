package dev.causticavoxy.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.causticavoxy.VoxyTextures;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.entity.DhLodMaterials;
import dev.comfyfluffy.caustica.rt.entity.RtEntities;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = RtEntities.class, remap = false)
abstract class HorizonLodTexturesMixin {
   @WrapOperation(method = "beginFrame", at = @At(value = "INVOKE", target = "Ldev/comfyfluffy/caustica/client/DhLodTextures;slot()I"))
   private int causticaVoxy$textureSlot(Operation<Integer> original) {
      int slot = VoxyTextures.frameSlot();
      return slot >= 0 ? slot : (Integer)original.call(new Object[0]);
   }

   @WrapOperation(
      method = "beginFrame",
      at = @At(value = "INVOKE", target = "Ldev/comfyfluffy/caustica/rt/entity/DhLodMaterials;address(Ldev/comfyfluffy/caustica/rt/RtContext;)J")
   )
   private long causticaVoxy$materialTable(DhLodMaterials table, RtContext ctx, Operation<Long> original) {
      return VoxyTextures.frameSlot() >= 0 ? 0L : (Long)original.call(new Object[]{table, ctx});
   }
}
