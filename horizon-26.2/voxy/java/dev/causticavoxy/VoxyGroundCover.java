package dev.causticavoxy;

import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.world.level.block.VegetationBlock;
import net.minecraft.world.level.block.state.BlockState;

final class VoxyGroundCover {
   private VoxyGroundCover() {
   }

   static boolean skip(long var0, Mapper var2) {
      return Mapper.isAir(var0) ? true : isGroundCover(var2.getBlockStateFromBlockId(Mapper.getBlockId(var0)));
   }

   static boolean isGroundCover(BlockState var0) {
      return var0.getBlock() instanceof VegetationBlock && var0.getFluidState().isEmpty() && !var0.canOcclude() && !var0.blocksMotion();
   }
}
