package sungu.mfg;

import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK10.*;
import static sungu.mfg.Warp.check;

// Reproject the DLSS-G depth and motion copies using the current and previous rotations.
// Scratch images stay on the graphics queue so descriptors are immutable for their lifetime.
final class GuidePass {
    final int width,height;
    final VkDevice vk;
    final RtImage[] buffers=new RtImage[4];
    long layout,pool,set,pipelineLayout,pipeline;
    GuidePass(RtContext ctx,int w,int h) {
        this.width=w; this.height=h; this.vk=ctx.vk();
    }
    void create(RtContext ctx) throws Exception {
        try(var s=MemoryStack.stackPush();var stream=GuidePass.class.getResourceAsStream("/native/guides.spv")){
            byte[] binary=stream.readAllBytes();
            var out=s.mallocLong(1);
            var shader=VkShaderModuleCreateInfo.calloc(s).sType$Default().pCode(s.malloc(binary.length).put(binary).flip());
            var bindings=VkDescriptorSetLayoutBinding.calloc(4,s);
            var sizes=VkDescriptorPoolSize.calloc(1,s);
            sizes.get(0).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(4);
            for(int i=0;i<4;++i){
                bindings.get(i).binding(i).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);

            }
            check(vkCreateDescriptorSetLayout(vk,VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(bindings),null,out),"turn descriptors");layout=out.get(0);
            check(vkCreateDescriptorPool(vk,VkDescriptorPoolCreateInfo.calloc(s).sType$Default().maxSets(1).pPoolSizes(sizes),null,out),"turn pool");pool=out.get(0);
            check(vkAllocateDescriptorSets(vk,VkDescriptorSetAllocateInfo.calloc(s).sType$Default().descriptorPool(pool).pSetLayouts(s.longs(layout)),out),"turn set");set=out.get(0);
            var pc=VkPushConstantRange.calloc(1,s).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).size(128);
            check(vkCreatePipelineLayout(vk,VkPipelineLayoutCreateInfo.calloc(s).sType$Default().pSetLayouts(s.longs(layout)).pPushConstantRanges(pc),null,out),"turn layout");pipelineLayout=out.get(0);
            check(vkCreateShaderModule(vk,shader,null,out),"turn shader");
            long module=out.get(0);
            try {
                var stage=VkPipelineShaderStageCreateInfo.calloc(s).sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(s.UTF8("main"));
                var ci=VkComputePipelineCreateInfo.calloc(1,s).sType$Default().stage(stage).layout(pipelineLayout);
                check(vkCreateComputePipelines(vk,0,ci,null,out),"turn pipeline");pipeline=out.get(0);
            }finally{vkDestroyShaderModule(vk,module,null);}
            var writes=VkWriteDescriptorSet.calloc(4,s);
            for(int i=0;i<4;i++){
                buffers[i]=ctx.createStorageImage(width,height,(i&1)==0?VK_FORMAT_R32_SFLOAT:VK_FORMAT_R16G16_SFLOAT,"MFG warp guide "+i);
                var info=VkDescriptorImageInfo.calloc(1,s).imageLayout(VK_IMAGE_LAYOUT_GENERAL).imageView(buffers[i].view);
                writes.get(i).sType$Default().dstSet(set).dstBinding(i).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1).pImageInfo(info);
            }
            vkUpdateDescriptorSets(vk,writes,null);
        }
    }
    private static void barrier(VkCommandBuffer cmd,VkMemoryBarrier.Buffer b,int from,int to,int read,int write){
        b.get(0).srcAccessMask(read).dstAccessMask(write);
        vkCmdPipelineBarrier(cmd,from,to,0,b,null,null);
    }
    void record(VkCommandBuffer cmd,RtImage depth,RtImage motion,float[] matrix){
        try(var s=MemoryStack.stackPush()) {

            var copy=VkImageCopy.calloc(1,s);
            copy.get(0).srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            copy.get(0).dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            copy.get(0).extent().set(width,height,1);
            var b=VkMemoryBarrier.calloc(1,s).sType$Default();
            final int all=VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, transfer=VK_PIPELINE_STAGE_TRANSFER_BIT,compute=VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
            final int rw=VK_ACCESS_MEMORY_READ_BIT|VK_ACCESS_MEMORY_WRITE_BIT;
            barrier(cmd,b,all,transfer,rw,VK_ACCESS_TRANSFER_READ_BIT|VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdCopyImage(cmd,depth.image,VK_IMAGE_LAYOUT_GENERAL,buffers[0].image,VK_IMAGE_LAYOUT_GENERAL,copy);
            vkCmdCopyImage(cmd,motion.image,VK_IMAGE_LAYOUT_GENERAL,buffers[1].image,VK_IMAGE_LAYOUT_GENERAL,copy);
            barrier(cmd,b,transfer,compute,VK_ACCESS_TRANSFER_WRITE_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT);
            vkCmdBindPipeline(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,pipeline);
            vkCmdBindDescriptorSets(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,pipelineLayout,0,s.longs(set),null);
            var pc=s.mallocFloat(32).put(matrix).flip();
            vkCmdPushConstants(cmd,pipelineLayout,VK_SHADER_STAGE_COMPUTE_BIT,0,pc);
            vkCmdDispatch(cmd,(width+15)/16,(height+15)/16,1);
            barrier(cmd,b,compute,transfer,VK_ACCESS_SHADER_WRITE_BIT,VK_ACCESS_TRANSFER_READ_BIT|VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdCopyImage(cmd,buffers[2].image,VK_IMAGE_LAYOUT_GENERAL,depth.image,VK_IMAGE_LAYOUT_GENERAL,copy);
            vkCmdCopyImage(cmd,buffers[3].image,VK_IMAGE_LAYOUT_GENERAL,motion.image,VK_IMAGE_LAYOUT_GENERAL,copy);
            barrier(cmd,b,transfer,all,VK_ACCESS_TRANSFER_WRITE_BIT,rw);

        }
    }
    void destroy(){
        if(pipeline!=0)vkDestroyPipeline(vk,pipeline,null);
        if(pipelineLayout!=0)vkDestroyPipelineLayout(vk,pipelineLayout,null);
        if(pool!=0)vkDestroyDescriptorPool(vk,pool,null);
        if(layout!=0)vkDestroyDescriptorSetLayout(vk,layout,null);

        for(RtImage img:buffers) if(img!=null)img.destroy();
    }
}
