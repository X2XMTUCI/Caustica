package dev.causticavoxy.mixin;

import dev.causticavoxy.VoxyBridge;
import dev.causticavoxy.VoxyTerrain;
import dev.comfyfluffy.caustica.client.DhLodCapture;
import dev.comfyfluffy.caustica.client.DhLodCapture.SectionSnapshot;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = DhLodCapture.class, remap = false)
abstract class HorizonLodCaptureMixin {
   @Inject(method = "activeSections", at = @At("HEAD"), cancellable = true)
   private static void causticaVoxy$useVoxyTerrain(Object currentLevel, CallbackInfoReturnable<List<SectionSnapshot>> result) {
      if (currentLevel instanceof ClientLevel level && VoxyBridge.active(level)) {
         result.setReturnValue(new ArrayList<>(VoxyTerrain.INSTANCE.sections(level)));
      }
   }
}
