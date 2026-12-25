package dev.causticavoxy.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.causticavoxy.ChunkStreaming;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ClientPacketListener.class)
abstract class ChunkPacketBufferMixin {
   @WrapOperation(
      method = "updateLevelChunk",
      at = @At(
         value = "INVOKE",
         target = "Lnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;getReadBuffer()Lnet/minecraft/network/FriendlyByteBuf;"
      )
   )
   private FriendlyByteBuf chunkStreaming$buffer(ClientboundLevelChunkPacketData data, Operation<FriendlyByteBuf> original) {
      return ChunkStreaming.INSTANCE.buffer(data, (FriendlyByteBuf)original.call(new Object[]{data}));
   }
}
