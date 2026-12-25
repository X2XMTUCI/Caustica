package dev.causticavoxy.mixin;

import com.llamalad7.mixinextras.injector.ModifyReceiver;
import dev.causticavoxy.VoxyBridge;
import java.util.stream.Stream;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(PlayerChunkSender.class)
abstract class LocalChunkSenderMixin {
   @Shadow
   @Final
   private boolean memoryConnection;
   @Shadow
   private float batchQuota;

   @ModifyReceiver(method = "collectChunksToSend", at = @At(value = "INVOKE", target = "Ljava/util/stream/Stream;toList()Ljava/util/List;", ordinal = 0))
   private Stream<LevelChunk> causticaVoxy$limitReadyBatch(Stream<LevelChunk> ready) {
      int limit = VoxyBridge.localChunkLimit();
      return this.memoryConnection && limit != 0 ? ready.limit(Math.clamp((long)((int)this.batchQuota), 1, limit)) : ready;
   }
}
