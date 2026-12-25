package dev.causticavoxy.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.causticavoxy.PhysicsBlocks;
import net.minecraft.core.BlockPos.MutableBlockPos;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(targets = "dev.comfyfluffy.caustica.rt.terrain.RtTerrainMesher", remap = false)
abstract class PhysicsBlocksTerrainMixin {
   @WrapOperation(
      method = "tessellate",
      at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/block/state/BlockState;getRenderShape()Lnet/minecraft/world/level/block/RenderShape;")
   )
   private static RenderShape causticaVoxy$blockShape(BlockState state, Operation<RenderShape> original, @Local(argsOnly = true) MutableBlockPos pos) {
      return PhysicsBlocks.replaced(state, pos) ? RenderShape.INVISIBLE : (RenderShape)original.call(new Object[]{state});
   }
}
