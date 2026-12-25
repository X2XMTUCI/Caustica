package sungu.mfg.mixin;
import sungu.mfg.Warp;
import dev.comfyfluffy.caustica.rt.RtContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
@Mixin(value=RtContext.class,remap=false)
abstract class ContextMixin {
    @Inject(method="destroy",at=@At("HEAD"))
    private void mfg$destroy(CallbackInfo ci){Warp.release();}
}
