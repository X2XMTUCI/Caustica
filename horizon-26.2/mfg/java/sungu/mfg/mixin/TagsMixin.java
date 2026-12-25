package sungu.mfg.mixin;

import dev.comfyfluffy.caustica.rt.pipeline.RtStreamlineFg;
import dev.comfyfluffy.caustica.streamline.StreamlineLibrary;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.Unique;

@Mixin(value=RtStreamlineFg.class,remap=false)
abstract class TagsMixin {
    @Unique private boolean mfg$reported;
    // Streamline permits null cmdBuffer for tags with eValidUntilPresent or no texture.
    // Avoid handing a Vulkan command buffer to the add-on's D3D12-only Frame Warp observer.
    @Redirect(method="submitFrame",at=@At(value="INVOKE",target="Ldev/comfyfluffy/caustica/streamline/StreamlineLibrary;tagResources(JILjava/lang/foreign/MemorySegment;IJ)I"))
    private int mfg$presentTags(StreamlineLibrary lib,long token,int viewport,MemorySegment tags,int count,long command) {
        final int stride=72;
        if(count<1||tags.byteSize()!=(long)stride*count)
            throw new IllegalStateException("Unsupported Streamline tag layout");
        for(int i=0;i<count;i++){
            long offset=(long)i*stride;
            if(tags.get(ValueLayout.JAVA_BYTE,offset+64)!=0 && tags.get(ValueLayout.JAVA_INT_UNALIGNED,offset+60)!=1)
                throw new IllegalStateException("DLSS-G texture not valid through present");
        }
        int result=lib.tagResources(token,viewport,tags,count,0L);
        if(!mfg$reported){
            mfg$reported=true;
            org.slf4j.LoggerFactory.getLogger("MFG-VK").info("MFG-VK Vulkan present tags={} commandBuffer=null result={}",count,result);
        }
        return result;
    }
}
