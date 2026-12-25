package sungu.mfg.mixin;
import sungu.mfg.Warp;
import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import com.mojang.blaze3d.pipeline.RenderTarget;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;

@Mixin(value=RtComposite.class,remap=false)
abstract class CompositeMixin {
    @Shadow private boolean fgInputsReadyThisFrame;
    @Shadow private RtImage gDepth;
    @Shadow @Final private Matrix4f frameProjection;
    @Shadow @Final private Matrix4f frameViewRotation;
    @Shadow public abstract boolean isHdrPresentActive();
    @Inject(method="beginFrame",at=@At("HEAD"))
    private void mfg$begin(CallbackInfo ci){Warp.begin();}
    @Inject(method="captureStreamlineBeforeUi",at=@At("HEAD"))
    private void mfg$before(RenderTarget main,CallbackInfo ci){
        if(fgInputsReadyThisFrame)Warp.beforeUi(main,gDepth,frameProjection,frameViewRotation,isHdrPresentActive());
    }
    @ModifyArgs(method="submitStreamlineFrame",at=@At(value="INVOKE",target="Ldev/comfyfluffy/caustica/rt/pipeline/RtStreamlineFg;submitFrame(JIIIIILdev/comfyfluffy/caustica/rt/accel/RtImage;Ldev/comfyfluffy/caustica/rt/accel/RtImage;Ldev/comfyfluffy/caustica/rt/accel/RtImage;ILdev/comfyfluffy/caustica/rt/accel/RtImage;Lorg/joml/Matrix4fc;Lorg/joml/Matrix4fc;Lorg/joml/Matrix4fc;Lorg/joml/Matrix4fc;FFDDDFFFZ)Z"))
    private void mfg$guides(Args args){Warp.tag(args);}
    @Inject(method="submitStreamlineFrame",at=@At("RETURN"))
    private void mfg$submitted(CallbackInfoReturnable<Boolean> ci){Warp.submitted(ci.getReturnValueZ());}
}
