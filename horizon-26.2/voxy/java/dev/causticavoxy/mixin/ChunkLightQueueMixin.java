package dev.causticavoxy.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.causticavoxy.ChunkStreaming;
import java.util.Deque;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
abstract class ChunkLightQueueMixin {
   @Unique
   private long chunkStreaming$lightDeadline;

   @Inject(method = "pollLightUpdates", at = @At("HEAD"))
   private void chunkStreaming$start(CallbackInfo ci) {
      this.chunkStreaming$lightDeadline = ChunkStreaming.INSTANCE.active((ClientLevel)(Object)this) ? 0L : -1L;
   }

   @WrapOperation(method = "pollLightUpdates", at = @At(value = "INVOKE", target = "Ljava/util/Deque;poll()Ljava/lang/Object;"))
   private Object chunkStreaming$next(Deque<?> updates, Operation<Object> original) {
      if (this.chunkStreaming$lightDeadline >= 0L) {
         long now = System.nanoTime();
         if (this.chunkStreaming$lightDeadline == 0L) {
            this.chunkStreaming$lightDeadline = now + 1000000L;
         } else if (now >= this.chunkStreaming$lightDeadline) {
            return null;
         }
      }

      return original.call(new Object[]{updates});
   }
}
