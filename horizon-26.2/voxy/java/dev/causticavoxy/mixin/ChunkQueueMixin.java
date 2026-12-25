package dev.causticavoxy.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.causticavoxy.ChunkStreaming;
import java.util.Queue;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.PacketListener;
import net.minecraft.network.PacketProcessor;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PacketProcessor.class)
abstract class ChunkQueueMixin {
   @Unique
   private boolean chunkStreaming$client;

   @Inject(method = "scheduleIfPossible", at = @At("HEAD"))
   private void chunkStreaming$prefetch(PacketListener listener, Packet<?> packet, CallbackInfo ci) {
      if (listener instanceof ClientPacketListener client && packet instanceof ClientboundLevelChunkWithLightPacket chunk) {
         ChunkStreaming.INSTANCE.prefetch(client, chunk);
      }
   }

   @Inject(method = "processQueuedPackets", at = @At("HEAD"))
   private void chunkStreaming$begin(CallbackInfo ci) {
      Minecraft client = Minecraft.getInstance();
      this.chunkStreaming$client = client != null && client.packetProcessor() == (Object)this;
      if (this.chunkStreaming$client) {
         ChunkStreaming.INSTANCE.begin(client.level);
      }
   }

   @WrapOperation(method = "processQueuedPackets", at = @At(value = "INVOKE", target = "Ljava/util/Queue;isEmpty()Z"))
   private boolean chunkStreaming$yield(Queue<?> queue, Operation<Boolean> original) {
      if ((Boolean)original.call(new Object[]{queue})) {
         return true;
      } else if (!this.chunkStreaming$client) {
         return false;
      } else {
         ChunkStreaming.INSTANCE.selectWorld(Minecraft.getInstance().level);
         return ChunkStreaming.INSTANCE.yieldBeforeHead(queue);
      }
   }
}
