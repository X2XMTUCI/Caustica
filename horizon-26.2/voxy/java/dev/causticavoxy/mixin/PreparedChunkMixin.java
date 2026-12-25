package dev.causticavoxy.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.causticavoxy.ChunkStreaming;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LevelChunk.class)
abstract class PreparedChunkMixin {
   @Unique
   private static final LevelChunkSection[] chunkStreaming$empty = new LevelChunkSection[0];

   @ModifyExpressionValue(
      method = "replaceWithPacketData",
      at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/chunk/LevelChunk;sections:[Lnet/minecraft/world/level/chunk/LevelChunkSection;")
   )
   private LevelChunkSection[] chunkStreaming$sections(LevelChunkSection[] destination, @Local(argsOnly = true) FriendlyByteBuf input) {
      if (input instanceof ChunkStreaming.PreparedBuffer prepared && destination.length == prepared.chunk.sections().length) {
         input.skipBytes(prepared.chunk.bytes());
         System.arraycopy(prepared.chunk.sections(), 0, destination, 0, destination.length);
         prepared.applied = true;
         return chunkStreaming$empty;
      } else {
         return destination;
      }
   }

   @WrapOperation(
      method = "replaceWithPacketData",
      at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/LevelChunk;initializeLightSources()V")
   )
   private void chunkStreaming$sky(LevelChunk chunk, Operation<Void> original, @Local(argsOnly = true) FriendlyByteBuf input) {
      if (input instanceof ChunkStreaming.PreparedBuffer prepared && prepared.applied) {
         ((ChunkSkyAccess)chunk).chunkStreaming$sky(prepared.chunk.sky());
      } else {
         original.call(new Object[]{chunk});
      }
   }
}
