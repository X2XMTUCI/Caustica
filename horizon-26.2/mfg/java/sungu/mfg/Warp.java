package sungu.mfg;
import sungu.mfg.mixin.MouseAccess;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vulkan.VulkanGpuTexture;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.host.RtHost;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssFg;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.lwjgl.glfw.GLFWNativeWin32;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import java.nio.file.*;
import static org.lwjgl.vulkan.VK12.*;
import static org.lwjgl.vulkan.KHRExternalMemoryWin32.*;
import static org.lwjgl.vulkan.KHRExternalSemaphoreWin32.*;

public final class Warp {
    private static native int config();
    private static native boolean turn(float[] matrices,double yaw,double pitch,float[] transforms);
    private static TurnPass fast;
    private static boolean useNgx;
    private static native boolean dispatch(long hwnd);
    private static native long[] open(long luid,int w,int h,int dw,int dh);
    private static native int evaluate(long ready,float[] matrices,double yaw,double pitch);
    private static native void close();
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger("MFG-VK");
    private static boolean loaded,disabled,handled,warned,first=true;
    private static long nextCheck,lastFrame,start,warps,frames,mouseFrames;
    private static boolean wasDebug,notice;
    static void status(Minecraft mc,String value) {
        mc.gui.hud.setOverlayMessage(net.minecraft.network.chat.Component.literal("MFG Vulkan  |  Frame Warp  " +value),false);
    }
    private static int lead=-1;
    private static final float[] matrix=new float[32];
    private static Shared shared;

    private static void load() throws Exception {
        if(!System.getProperty("os.name").startsWith("Windows")) {disabled=true;return;}
        try(var in=Warp.class.getResourceAsStream("/native/CausticaMfgVk.dll")){
            byte[] binary=in.readAllBytes();
            String version=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(binary));
            Path cache=net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir().resolve(".fabric/caustica-mfg-vk");
            Files.createDirectories(cache);
            Path dll=cache.resolve("CausticaMfgVk-"+version+".dll");
            if(!Files.exists(dll))Files.write(dll,binary,StandardOpenOption.CREATE_NEW);
            if(!java.util.Arrays.equals(binary,Files.readAllBytes(dll)))throw new SecurityException("Invalid MFG adapter in cache");
            System.load(dll.toAbsolutePath().toString());
        }
        loaded=true;
    }
    public static void begin(){FrameHistory.begin();handled=false;start=System.nanoTime();}
    static void check(int result,String label) {
        if(result!=VK_SUCCESS) throw new IllegalStateException(label+" VkResult="+result);
    }
    static class Texture {
        long image,memory;
        final int w,h;
        Texture(int w,int h){this.w=w;this.h=h;}
        void init(VkDevice dev,long handle,int format,MemoryStack s) {
            var ext=VkExternalMemoryImageCreateInfo.calloc(s).sType$Default().handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_D3D12_RESOURCE_BIT);
            var info=VkImageCreateInfo.calloc(s).sType$Default().pNext(ext.address()).imageType(VK_IMAGE_TYPE_2D)
                .format(format).mipLevels(1).arrayLayers(1).samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(VK_IMAGE_USAGE_TRANSFER_SRC_BIT|VK_IMAGE_USAGE_TRANSFER_DST_BIT|VK_IMAGE_USAGE_SAMPLED_BIT)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE).initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            info.extent().set(w,h,1);
            var out=s.mallocLong(1);
            check(vkCreateImage(dev,info,null,out),"external image");image=out.get(0);
            var req=VkMemoryRequirements.calloc(s);vkGetImageMemoryRequirements(dev,image,req);
            var props=VkMemoryWin32HandlePropertiesKHR.calloc(s).sType$Default();
            // ReShade enables these extensions during device creation, after LWJGL collects Minecraft's requested list.
            long properties=vkGetDeviceProcAddr(dev,"vkGetMemoryWin32HandlePropertiesKHR");
            if(properties==0) throw new IllegalStateException("External memory Win32 unavailable");
            check(org.lwjgl.system.JNI.callPPPI(dev.address(),VK_EXTERNAL_MEMORY_HANDLE_TYPE_D3D12_RESOURCE_BIT,handle,props.address(),properties),"external properties");
            int bits=props.memoryTypeBits()&req.memoryTypeBits();
            if(bits==0) throw new IllegalStateException("No matching Win32 memory type");
            var dedicated=VkMemoryDedicatedAllocateInfo.calloc(s).sType$Default().image(image);
            var imp=VkImportMemoryWin32HandleInfoKHR.calloc(s).sType$Default().handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_D3D12_RESOURCE_BIT)
                    .handle(handle).pNext(dedicated.address());
            var alloc=VkMemoryAllocateInfo.calloc(s).sType$Default().allocationSize(req.size()).memoryTypeIndex(Integer.numberOfTrailingZeros(bits)).pNext(imp.address());
            check(vkAllocateMemory(dev,alloc,null,out),"import shared texture");memory=out.get(0);
            check(vkBindImageMemory(dev,image,memory,0),"bind shared texture");
        }
        void blit(VkCommandBuffer cmd,MemoryStack s,long game,boolean into) {
            // Caustica stores both guides and the scene bottom-up before Minecraft's final blit.
            VkImageBlit.Buffer b=VkImageBlit.calloc(1,s);
            b.get(0).srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            b.get(0).dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            b.get(0).srcOffsets(1).set(w,h,1);
            b.get(0).dstOffsets(0).set(0,h,0);b.get(0).dstOffsets(1).set(w,0,1);
            vkCmdBlitImage(cmd,into?game:image,VK_IMAGE_LAYOUT_GENERAL,into?image:game,VK_IMAGE_LAYOUT_GENERAL,b,VK_FILTER_NEAREST);
        }
        void release(VkDevice dev){
            if(image!=0)vkDestroyImage(dev,image,null);
            if(memory!=0)vkFreeMemory(dev,memory,null);
        }
    }
    static final class Shared {
        final VkDevice dev;
        final int family;
        final Texture scene,z;
        long semaphore,value;
        Shared(RtContext ctx,int w,int h,int rw,int rh){
            dev=ctx.vk();family=ctx.graphicsQueueFamily();scene=new Texture(w,h);z=new Texture(rw,rh);
        }
        void init() {
            try(var s=MemoryStack.stackPush()) {
                var physical=dev.getPhysicalDevice();
                var id=VkPhysicalDeviceIDProperties.calloc(s).sType$Default();
                var p=VkPhysicalDeviceProperties2.calloc(s).sType$Default().pNext(id.address());
                vkGetPhysicalDeviceProperties2(physical,p);
                if(!id.deviceLUIDValid()||p.properties().vendorID()!=0x10de)throw new IllegalStateException("Missing NVIDIA LUID");
                long[] handles=open(id.deviceLUID().order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong(0),scene.w,scene.h,z.w,z.h);
                if(handles==null)throw new IllegalStateException("MFG runtime unavailable");
                scene.init(dev,handles[0],VK_FORMAT_R8G8B8A8_UNORM,s);
                z.init(dev,handles[1],VK_FORMAT_R32_SFLOAT,s);
                var timeline=VkSemaphoreTypeCreateInfo.calloc(s).sType$Default().semaphoreType(VK_SEMAPHORE_TYPE_TIMELINE);
                var out=s.mallocLong(1);
                check(vkCreateSemaphore(dev,VkSemaphoreCreateInfo.calloc(s).sType$Default().pNext(timeline.address()),null,out),"timeline");
                semaphore=out.get(0);
                var imp=VkImportSemaphoreWin32HandleInfoKHR.calloc(s).sType$Default().semaphore(semaphore)
                    .handleType(VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_D3D12_FENCE_BIT).handle(handles[2]);
                long importFence=vkGetDeviceProcAddr(dev,"vkImportSemaphoreWin32HandleKHR");
                if(importFence==0) throw new IllegalStateException("External semaphore Win32 unavailable");
                check(org.lwjgl.system.JNI.callPPI(dev.address(),imp.address(),importFence),"D3D12 fence");
                LOG.info("MFG-VK shared GPU resources ready on {} ({}x{}, depth {}x{})",p.properties().deviceNameString(),scene.w,scene.h,z.w,z.h);
            }
        }
        void transfer(RtHost.Commands stream,boolean into,long main,long depth) {
            try(var s=MemoryStack.stackPush()) {
                VkCommandBuffer cmd=stream.allocateAndBeginTransientCommandBuffer();
                VkImageMemoryBarrier.Buffer b=VkImageMemoryBarrier.calloc(2,s);
                int local=into?VK_ACCESS_TRANSFER_WRITE_BIT:VK_ACCESS_TRANSFER_READ_BIT;
                for(int i=0;i<2;i++) {
                    var r=b.get(i).sType$Default().image(i==0?scene.image:z.image)
                        .srcQueueFamilyIndex(into?VK_QUEUE_FAMILY_IGNORED:VK_QUEUE_FAMILY_EXTERNAL)
                        .dstQueueFamilyIndex(into?VK_QUEUE_FAMILY_IGNORED:family)
                        .oldLayout(into&&value==0?VK_IMAGE_LAYOUT_UNDEFINED:VK_IMAGE_LAYOUT_GENERAL)
                        .newLayout(VK_IMAGE_LAYOUT_GENERAL).srcAccessMask(into&&value!=0?VK_ACCESS_TRANSFER_READ_BIT:0).dstAccessMask(local);
                    r.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
                }
                VkMemoryBarrier.Buffer mem=VkMemoryBarrier.calloc(1,s);
                mem.get(0).sType$Default().srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT|VK_ACCESS_MEMORY_READ_BIT)
                    .dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT|VK_ACCESS_TRANSFER_WRITE_BIT);
                vkCmdPipelineBarrier(cmd,VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,VK_PIPELINE_STAGE_TRANSFER_BIT,0,mem,null,b);
                scene.blit(cmd,s,main,into);
                if(into) z.blit(cmd,s,depth,true);
                for(int i=0;i<2;i++) b.get(i).srcQueueFamilyIndex(family).dstQueueFamilyIndex(VK_QUEUE_FAMILY_EXTERNAL)
                    .oldLayout(VK_IMAGE_LAYOUT_GENERAL).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(0);
                mem.get(0).srcAccessMask(VK_ACCESS_TRANSFER_READ_BIT|VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_MEMORY_READ_BIT|VK_ACCESS_MEMORY_WRITE_BIT);
                vkCmdPipelineBarrier(cmd,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,0,mem,null,into?b:null);
                check(vkEndCommandBuffer(cmd),"end transfer");stream.execute(cmd);
            }
        }
        void release() {
            if(semaphore!=0)vkDestroySemaphore(dev,semaphore,null);
            scene.release(dev);z.release(dev);close();
        }
    }
    public static void tag(org.spongepowered.asm.mixin.injection.invoke.arg.Args args){FrameHistory.tag(args);}
    public static void submitted(boolean ok){FrameHistory.submitted(ok);}
    public static void release() {
        if(shared!=null||fast!=null){
            Shared old=shared;shared=null;
            TurnPass pass=fast;fast=null;
            RenderSystem.getDevice().createCommandEncoder().submit();
            vkDeviceWaitIdle(old!=null?old.dev:pass.vk);
            FrameHistory.release();
            if(old!=null)old.release();
            if(pass!=null)pass.destroy();
            LOG.info("MFG-VK closed. Processed {} warped frames out of {} world frames, motion={}",warps,frames,mouseFrames);
        }
    }
    public static void beforeUi(RenderTarget main,RtImage depth,Matrix4f proj,Matrix4f view,boolean hdr) {
        if(disabled||handled||main==null||depth==null)return;
        handled=true;
        try {
            Minecraft mc=Minecraft.getInstance();
            RtContext ctx=RtContext.currentOrNull();
            if(ctx==null||ctx.host().external()||mc.player==null||mc.level==null)return;
            if(!loaded)load();
            if(!loaded)return;
            long now=System.nanoTime();
            boolean debug=mc.getDebugOverlay().showDebugScreen();
            if(debug&&!wasDebug) notice=true;
            wasDebug=debug;
            if(now>=nextCheck){
                int state=config();
                boolean ngx=state>0&&(state&256)!=0;
                int current=state>0?state&255:state;
                if(current>0 && useNgx!=ngx){release();notice=true;lastFrame=0;first=true;}
                if(current>0)useNgx=ngx;
                if(current!=lead||nextCheck==0)LOG.info("MFG-VK Frame Warp {}",current<0?"MFG Unlock missing or XPAR active":current==0?"OFF":"ON "+(useNgx?"NGX 15":"Vulkan Fast")+" (lead <= "+current+" ms)");
                if(current!=lead && nextCheck!=0){notice=true;lastFrame=0;}
                lead=current;nextCheck=now+350000000L;
            }
            if(lead<=0){
                if(notice)status(mc,lead==0?"OFF":"MFG Unlock ?");
                notice=false;return;
            }
            if(hdr){
                if(!warned) LOG.warn("MFG-VK paused for HDR");
                if(!warned||notice)status(mc,"PAUSED (HDR)");
                warned=true;notice=false;return;
            }
            if(warned){notice=true;lastFrame=0;}
            warned=false;
            if(!(main.getColorTexture() instanceof VulkanGpuTexture image)||depth.format!=VK_FORMAT_R32_SFLOAT||main.width<=0||main.height<=0)return;
            if(shared!=null&&(shared.scene.w!=main.width||shared.scene.h!=main.height||shared.z.w!=depth.width||shared.z.h!=depth.height))release();
            if(!useNgx){
                if(fast!=null&&(fast.width!=main.width||fast.height!=main.height))release();
                if(fast==null){
                    fast=new TurnPass(ctx,main.width,main.height);
                    fast.create(ctx);
                    first=false;lastFrame=0;notice=true;
                    LOG.info("MFG-VK Fast ready {}x{}, Vulkan only",main.width,main.height);
                }
            }else if(shared==null){
                shared=new Shared(ctx,main.width,main.height,depth.width,depth.height);
                shared.init();
                LOG.info("MFG-VK edge correction 1.2.1, projection m00={} m11={} m22={} m23={} m32={}",proj.m00(),proj.m11(),proj.m22(),proj.m23(),proj.m32());
                first=true;lastFrame=0;
            }
            boolean generating=RtDlssFg.enabled();
            if(generating)FrameHistory.prepare(ctx,depth);
            long dt=now-lastFrame;lastFrame=now;frames++;
            boolean focus=mc.getWindow().isFocused()&&mc.mouseHandler.isMouseGrabbed()&&!mc.isPaused();
            boolean eligible=focus&&mc.options.getCameraType().isFirstPerson()&&mc.options.rawMouseInput().get()&&!mc.options.smoothCamera&&!mc.player.isScoping();
            double dx=0,dy=0;
            boolean received=eligible&&dt>0&&dt<120000000L&&dispatch(GLFWNativeWin32.glfwGetWin32Window(mc.getWindow().handle()));
            if(notice&&focus){
                status(mc,!mc.options.getCameraType().isFirstPerson()?"PAUSED (F5)":!mc.options.rawMouseInput().get()?"RAW INPUT ?":!eligible?"PAUSED":("ON  |  "+(generating?"DLSS-G "+dev.comfyfluffy.caustica.rt.pipeline.RtStreamlineFg.INSTANCE.framesActuallyPresented()+"x  |  ":"")+(useNgx?"NGX 15":"Fast")+"  |  "+mouseFrames));
                notice=false;
            }
            if(received) {
                MouseAccess ma=(MouseAccess)(Object)mc.mouseHandler;
                double f=mc.options.sensitivity().get()*0.6f+0.2f;
                double k=f*f*f*8.0*0.15*Math.min(1.0,lead*1000000.0/Math.max(1,System.nanoTime()-start));
                dx=ma.mfgDX()*k*(mc.options.invertMouseX().get()?-1:1);
                dy=ma.mfgDY()*k*(mc.options.invertMouseY().get()?-1:1);
                double pitch=mc.player.getXRot();
                dy=Math.clamp(pitch+dy,-90.0,90.0)-pitch;
            }
            // Test builds substitute an explicit controlled camera delta here.
            if(frames==240) LOG.info("MFG-VK input focus={} firstPerson={} raw={} eligible={} dispatch={}", focus,mc.options.getCameraType().isFirstPerson(),mc.options.rawMouseInput().get(),eligible,received);
            if(!first&&(dx==0&&dy==0))return;
            proj.get(matrix,0);view.get(matrix,16);
            if(!Float.isFinite(proj.m00()+proj.m11())||proj.m00()<=0||proj.m11()<=0||proj.m23()>-0.9f)return;
            if(!useNgx){
                if(!turn(matrix,dx,dy,generating?FrameHistory.transform:null))return;
                fast.execute(ctx,image.vkImage(),matrix);
                if(generating)FrameHistory.applied();
                if(mouseFrames==0||mouseFrames%1000==0)LOG.info("MFG-VK Fast turn {}. Yaw={} pitch={} focused={} eligible={}",mouseFrames+1,dx,dy,focus,eligible);
                mouseFrames++;warps++;
                return;
            }
            Shared sh=shared;
            long colour=image.vkImage();
            RtHost.Commands stream=ctx.host().commands();
            sh.transfer(stream,true,colour,depth.image);
            stream.signalSemaphore(sh.semaphore,sh.value+1,VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
            RenderSystem.getDevice().createCommandEncoder().submit();
            int result=evaluate(sh.value+1,matrix,dx,dy);
            if(result==-2)throw new IllegalStateException("Frame Warp queue unavailable");
            sh.value+=2;
            stream=ctx.host().commands();
            stream.waitSemaphore(sh.semaphore,sh.value,VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
            sh.transfer(stream,false,colour,depth.image);
            if(result<0)throw new IllegalStateException("MFG runtime could not evaluate");
            if(result==1){
                if(generating&&(dx!=0||dy!=0)&&turn(matrix,dx,dy,FrameHistory.transform))FrameHistory.applied();
                if(first||warps==1||warps%1000==0)LOG.info("MFG-VK NGX 15 evaluated {}. Yaw={} pitch={} focused={} eligible={}",warps+1,dx,dy,focus,eligible);
                if(first)notice=true;
                if(dx!=0||dy!=0)mouseFrames++;
                warps++;first=false;
            }
        } catch(Throwable ex){
            disabled=true; status(Minecraft.getInstance(),"ERROR"); LOG.error("MFG-VK stopped for this session. Keeping vanilla presentation",ex);
        }
    }
}
