package dev.simulated_team.simulated.caustica;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.comfyfluffy.caustica.rt.entity.RtEntities;
import dev.comfyfluffy.caustica.rt.entity.RtEntityCapture;
import dev.comfyfluffy.caustica.rt.entity.RtPhysicsMesh;
import dev.comfyfluffy.caustica.rt.entity.SablePlotRayCapture;
import java.util.List;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = RtEntities.class, remap = false)
abstract class PlotRayCaptureMixin {
   @ModifyExpressionValue(
      method = "beginFrame",
      at = @At(value = "INVOKE", target = "Ldev/comfyfluffy/caustica/client/PhysicsModCompat;physicsAdvanced()Z"),
      require = 1
   )
   private boolean simulated$submitPlots(boolean var1) {
      return SablePlotRayCapture.prepare() || var1;
   }

   @ModifyExpressionValue(
      method = "capturePhysicsDebris",
      at = @At(value = "INVOKE", target = "Ldev/comfyfluffy/caustica/rt/entity/RtPhysicsDebris;frame()Ljava/util/List;"),
      require = 1
   )
   private List<?> simulated$includePlots(List<?> var1) {
      return SablePlotRayCapture.withPlots(var1);
   }

   @WrapOperation(
      method = "capturePhysicsDebris",
      at = @At(
         value = "INVOKE",
         target = "Ldev/comfyfluffy/caustica/rt/entity/RtPhysicsMesh;appendTo(Ldev/comfyfluffy/caustica/rt/entity/RtEntityCapture;IIII)V"
      ),
      require = 1
   )
   private void simulated$emitPlotMesh(RtPhysicsMesh var1, RtEntityCapture var2, int var3, int var4, int var5, int var6, Operation<Void> var7) {
      if (!SablePlotRayCapture.append(var1, var2, var3)) {
         var7.call(new Object[]{var1, var2, var3, var4, var5, var6});
      }
   }
}
