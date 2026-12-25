package dev.causticavoxy.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.causticavoxy.VoxyBridge;
import dev.causticavoxy.VoxyTerrain;
import dev.causticavoxy.VoxyTextures;
import dev.causticavoxy.VoxyUploadQueue;
import dev.comfyfluffy.caustica.client.DhLodCapture.SectionSnapshot;
import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.entity.RtDhLods;
import java.nio.ByteBuffer;
import java.util.Map;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = RtDhLods.class, remap = false)
abstract class HorizonLodRenderMixin {
   @Inject(method = "prepare0", at = @At("HEAD"))
   private void causticaVoxy$prepareTextures(RtContext ctx, double x, double z, CallbackInfoReturnable<?> ci) {
      VoxyTextures.bind();
      VoxyUploadQueue.INSTANCE.begin(Minecraft.getInstance().level, RtComposite.frameCounter());
   }

   @WrapOperation(
      method = "prepare0",
      at = @At(value = "INVOKE", target = "Ljava/util/Map;getOrDefault(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;")
   )
   private Object causticaVoxy$waitForPackedData(Map<?, ?> retries, Object key, Object fallback, Operation<Object> original, @Local SectionSnapshot section) {
      Long retry = (Long)original.call(new Object[]{retries, key, fallback});
      return VoxyTerrain.owns(section.pos()) && retry <= RtComposite.frameCounter() && !VoxyUploadQueue.INSTANCE.ready(section) ? Long.MAX_VALUE : retry;
   }

   @WrapOperation(
      method = "prepare0",
      at = @At(
         value = "INVOKE",
         target = "Ldev/comfyfluffy/caustica/rt/entity/DhPackedQuads;write(Ljava/nio/ByteBuffer;Ldev/comfyfluffy/caustica/client/DhLodCapture$SectionSnapshot;)V"
      )
   )
   private void causticaVoxy$upload(ByteBuffer target, SectionSnapshot section, Operation<Void> original) {
      if (VoxyTerrain.owns(section.pos())) {
         VoxyUploadQueue.INSTANCE.upload(target, section);
      } else {
         original.call(new Object[]{target, section});
      }
   }

   @ModifyExpressionValue(
      method = "prepare0",
      at = @At(value = "INVOKE", ordinal = 0, target = "Ldev/comfyfluffy/caustica/CausticaConfig$BooleanSetting;value()Z")
   )
   private boolean causticaVoxy$enableDistantTerrain(boolean alreadyEnabled) {
      return alreadyEnabled || VoxyBridge.active(Minecraft.getInstance().level);
   }

   @ModifyArg(
      method = "prepare0",
      at = @At(
         value = "INVOKE",
         target = "Ldev/comfyfluffy/caustica/rt/entity/DhLodSelection;handoff(Ljava/util/List;Ljava/util/Map;Ldev/comfyfluffy/caustica/rt/entity/DhLodSelection$FineCoverage;)Ljava/util/List;"
      ),
      index = 1
   )
   private Map<Long, ?> causticaVoxy$filterPreviousProvider(Map<Long, ?> candidates) {
      boolean usingVoxy = VoxyBridge.active(Minecraft.getInstance().level);
      candidates.keySet().removeIf(key -> VoxyTerrain.owns(key) != usingVoxy);
      return candidates;
   }
}
