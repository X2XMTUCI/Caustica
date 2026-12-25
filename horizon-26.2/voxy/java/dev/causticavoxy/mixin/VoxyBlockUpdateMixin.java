package dev.causticavoxy.mixin;

import dev.causticavoxy.VoxyBridge;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
abstract class VoxyBlockUpdateMixin {
   @Inject(method = "setBlocksDirty", at = @At("RETURN"))
   private void causticaVoxy$ingestBlockEdit(BlockPos pos, BlockState before, BlockState after, CallbackInfo ci) {
      if (before != after) {
         VoxyBridge.blockChanged((ClientLevel)(Object)this, pos);
      }
   }
}
