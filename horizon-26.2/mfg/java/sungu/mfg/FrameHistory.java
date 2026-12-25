package sungu.mfg;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.pipeline.RtStreamlineFg;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;

// The real image is turned before the GUI. Only the dedicated DLSS-G slot copies
// of the ray-tracing guides are adjusted; RR and the game's own history stay unchanged.
final class FrameHistory {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger("MFG-VK");
    private static final Matrix4f forward=new Matrix4f(), previous=new Matrix4f();
    private static final Matrix4f backward=new Matrix4f(),curVP=new Matrix4f(),oldVP=new Matrix4f(),lateView=new Matrix4f();
    private static final Matrix4f scratch=new Matrix4f();
    private static final float[] push=new float[32];
    static final float[] transform=new float[32];
    private static GuidePass pass;
    private static long tick,lastSubmit=-1,matched,lastNotice;
    private static boolean moved,prevMoved,recorded;
    private static int lastPresented;

    static void begin(){
        if(recorded&&moved) {
            var fg=RtStreamlineFg.INSTANCE;
            int n=fg.framesActuallyPresented();
            if(n>=2 && fg.isActive()){
                ++matched;
                if(lastPresented!=n||matched-lastNotice>=500) {
                    LOG.info("MFG-VK simultaneous Frame Warp + DLSS-G {}x, matches={}, generated={}, UI pass separate",n,matched,fg.generatedFramesLastPresent());
                    lastNotice=matched;
                }
                lastPresented=n;
            }
        }
        ++tick;
        moved=false;recorded=false;
        forward.identity();backward.identity();
    }
    static void prepare(RtContext ctx,RtImage depth){
        if(pass!=null&&(pass.vk!=ctx.vk()||pass.width!=depth.width||pass.height!=depth.height)){
            com.mojang.blaze3d.systems.RenderSystem.getDevice().createCommandEncoder().submit();
            ctx.waitIdle();
            release();
        }
        if(pass==null) {
            var resources=new GuidePass(ctx,depth.width,depth.height);
            try {
                resources.create(ctx);
                pass=resources;
            }catch(Exception ex){
                resources.destroy();
                throw new IllegalStateException("Frame Warp guide initialization",ex);
            }
            LOG.info("MFG-VK reprojection ready for DLSS-G guides {}x{}",depth.width,depth.height);
        }
    }
    static void applied(){
        if(pass==null)return;
        // The native function writes two row-vector matrices. JOML reads the same
        // bytes as the transposed column-vector transforms.
        backward.set(transform,0);
        forward.set(transform,16);
        moved=true;
    }
    static void tag(Args args) {
        if(pass==null||recorded)return;
        boolean reset=args.get(23);
        boolean consecutive=lastSubmit+1==tick && !reset;
        if(!consecutive){previous.identity();prevMoved=false;}
        if(!moved&&!prevMoved)return;
        RtImage depth=args.get(6), motion=args.get(7);
        if(depth.width!=pass.width||depth.height!=pass.height||motion.width!=pass.width||motion.height!=pass.height){
            args.set(23,true);
            previous.identity();prevMoved=false;lastSubmit=-1;
            return;
        }
        Matrix4fc projection=args.get(11), cur=args.get(12), prev=args.get(13);
        curVP.set(forward).mul(cur);
        oldVP.set(previous).mul(prev);
        lateView.set(projection).invert().mul(curVP);
        args.set(12,curVP);
        args.set(13,oldVP);
        args.set(14,lateView);
        if(!consecutive)args.set(23,true);
        backward.transpose(scratch).get(push,0);
        previous.transpose(scratch).get(push,16);
        long address=args.get(0);
        pass.record(new VkCommandBuffer(address,pass.vk),depth,motion,push);
        recorded=true;
    }
    static void submitted(boolean accepted){
        if(!accepted||lastSubmit==tick)return;
        previous.set(forward);prevMoved=moved;
        lastSubmit=tick;
    }
    static void release(){
        if(pass!=null){
            pass.destroy();pass=null;
            LOG.info("MFG-VK combined frames with reported interpolation={}",matched);
        }
        lastSubmit=-1;lastPresented=0;
        previous.identity();prevMoved=false;recorded=false;moved=false;
    }
}
