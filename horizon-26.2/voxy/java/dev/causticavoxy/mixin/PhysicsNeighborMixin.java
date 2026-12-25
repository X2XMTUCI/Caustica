package dev.causticavoxy.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.causticavoxy.PhysicsBlocks;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(targets = "dev.comfyfluffy.caustica.rt.terrain.RtTerrainMesher$QuadCapture", remap = false)
abstract class PhysicsNeighborMixin {
   @WrapOperation(
      method = "isCulled",
      at = @At(
         value = "INVOKE",
         target = "Lnet/minecraft/client/renderer/block/BlockAndTintGetter;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"
      )
   )
   private BlockState causticaVoxy$neighbor(BlockAndTintGetter region, BlockPos pos, Operation<BlockState> original) {
      BlockState state = (BlockState)original.call(new Object[]{region, pos});
      return PhysicsBlocks.replaced(state, pos) ? Blocks.AIR.defaultBlockState() : state;
   }
}
