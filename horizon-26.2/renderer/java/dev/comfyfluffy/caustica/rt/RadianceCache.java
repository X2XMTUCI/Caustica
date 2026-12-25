package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.rt.RtDebugLabels.Scope;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo.Buffer;

public final class RadianceCache {
   private static final String SHADER = "/caustica/rt/radiance_cache_resolve.comp.spv";
   private static final int PUSH_BYTES = 48;
   public static final int UPDATE_MARKER = -893067264;
   public final int capacity;
   public final RtBuffer entries;
   public final RtBuffer accum;
   public final RtBuffer resolved;
   public final RtBuffer meta;
   private final RtContext ctx;
   private final long pipelineLayout;
   private final long pipeline;
   private boolean clearPending = true;
   private Object lastLevel;
   private boolean destroyed;
   private static volatile int changeX;
   private static volatile int changeY;
   private static volatile int changeZ;
   private static volatile long changeNanos = -4611686018427387904L;
   private static final long FAST_ADAPT_NANOS = 1500000000L;
   private static final double FAST_ADAPT_RADIUS = 64.0;
   private static final int FAST_ADAPT_FRAMES = 6;

   private RadianceCache(RtContext ctx, int capacity, RtBuffer entries, RtBuffer accum, RtBuffer resolved, RtBuffer meta, long pipelineLayout, long pipeline) {
      this.ctx = ctx;
      this.capacity = capacity;
      this.entries = entries;
      this.accum = accum;
      this.resolved = resolved;
      this.meta = meta;
      this.pipelineLayout = pipelineLayout;
      this.pipeline = pipeline;
   }

   public void observeLevel(Object level) {
      if (level != this.lastLevel) {
         this.lastLevel = level;
         this.clearPending = true;
      }
   }

   public void requestClear() {
      this.clearPending = true;
   }

   public boolean recordClearIfPending(VkCommandBuffer cmd) {
      if (!this.clearPending) {
         return false;
      } else {
         this.clearPending = false;
         this.dispatch(cmd, true);
         return true;
      }
   }

   public static void noteBlockChange(int x, int y, int z) {
      changeX = x;
      changeY = y;
      changeZ = z;
      changeNanos = System.nanoTime();
   }

   public void recordResolve(VkCommandBuffer cmd, double camX, double camY, double camZ) {
      int frames = Integer.getInteger("caustica.rt.radianceCacheFrames", 32);
      double dx = changeX + 0.5 - camX;
      double dy = changeY + 0.5 - camY;
      double dz = changeZ + 0.5 - camZ;
      if (System.nanoTime() - changeNanos < 1500000000L && dx * dx + dy * dy + dz * dz < 4096.0) {
         frames = Math.min(frames, 6);
      }

      this.dispatch(cmd, false, frames);
   }

   private void dispatch(VkCommandBuffer cmd, boolean clear) {
      this.dispatch(cmd, clear, Integer.getInteger("caustica.rt.radianceCacheFrames", 32));
   }

   public void destroy() {
      if (!this.destroyed) {
         this.destroyed = true;
         VK10.vkDestroyPipeline(this.ctx.vk(), this.pipeline, null);
         VK10.vkDestroyPipelineLayout(this.ctx.vk(), this.pipelineLayout, null);
         this.entries.destroy();
         this.accum.destroy();
         this.resolved.destroy();
         this.meta.destroy();
      }
   }

   private static long loadModule(VkDevice vk, MemoryStack stack) {
      byte[] bytes;
      try (InputStream input = RadianceCache.class.getResourceAsStream("/caustica/rt/radiance_cache_resolve.comp.spv")) {
         if (input == null) {
            throw new IllegalStateException("missing SPIR-V resource: /caustica/rt/radiance_cache_resolve.comp.spv");
         }

         bytes = input.readAllBytes();
      } catch (IOException var16) {
         throw new IllegalStateException("failed to read SPIR-V resource: /caustica/rt/radiance_cache_resolve.comp.spv", var16);
      }

      ByteBuffer code = MemoryUtil.memAlloc(bytes.length).put(bytes);
      code.flip();

      long var6;
      try {
         VkShaderModuleCreateInfo info = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code);
         LongBuffer output = stack.mallocLong(1);
         RtContext.check(VK10.vkCreateShaderModule(vk, info, null, output), "vkCreateShaderModule(radiance cache)");
         var6 = output.get(0);
      } finally {
         MemoryUtil.memFree(code);
      }

      return var6;
   }

   public static RadianceCache create(RtContext var0) {
      int var1 = Math.max(16, Math.min(24, Integer.getInteger("caustica.rt.radianceCacheLog2", 20)));
      int var2 = 1 << var1;
      byte var3 = 32;
      RtBuffer var4 = var0.createBuffer((var2 + var2 / 32L) * 4L, var3, false, "radiance cache entries and occupancy");
      RtBuffer var5 = var0.createBuffer(var2 * 16L, var3, false, "radiance cache accumulation");
      RtBuffer var6 = var0.createBuffer(var2 * 16L, var3, false, "radiance cache resolved");
      RtBuffer var7 = var0.createBuffer(var2 * 4L, var3, false, "radiance cache age");
      VkDevice var8 = var0.vk();
      MemoryStack var9 = MemoryStack.stackPush();

      RadianceCache var20;
      try {
         LongBuffer var10 = var9.mallocLong(1);
         VkPipelineLayoutCreateInfo var11 = VkPipelineLayoutCreateInfo.calloc(var9)
            .sType$Default()
            .pPushConstantRanges(VkPushConstantRange.calloc(1, var9).stageFlags(32).offset(0).size(48));
         RtContext.check(VK10.vkCreatePipelineLayout(var8, var11, null, var10), "vkCreatePipelineLayout(radiance cache)");
         long var12 = var10.get(0);
         long var14 = loadModule(var8, var9);
         VkPipelineShaderStageCreateInfo var16 = VkPipelineShaderStageCreateInfo.calloc(var9).sType$Default().stage(32).module(var14).pName(var9.UTF8("main"));
         Buffer var17 = VkComputePipelineCreateInfo.calloc(1, var9);
         ((VkComputePipelineCreateInfo)var17.get(0)).sType$Default().stage(var16).layout(var12);
         RtContext.check(VK10.vkCreateComputePipelines(var8, 0L, var17, null, var10), "vkCreateComputePipelines(radiance cache)");
         long var18 = var10.get(0);
         VK10.vkDestroyShaderModule(var8, var14, null);
         RtDebugLabels.name(var0, 19, var18, "radiance cache resolve");
         CausticaMod.LOGGER.info("Radiance cache: {} entries, {} MiB", var2, var2 * 40L >> 20);
         var20 = new RadianceCache(var0, var2, var4, var5, var6, var7, var12, var18);
      } catch (Throwable var22) {
         if (var9 != null) {
            try {
               var9.close();
            } catch (Throwable var21) {
               var22.addSuppressed(var21);
            }
         }

         throw var22;
      }

      if (var9 != null) {
         var9.close();
      }

      return var20;
   }

   private void dispatch(VkCommandBuffer var1, boolean var2, int var3) {
      MemoryStack var4 = MemoryStack.stackPush();

      try {
         Scope var5 = RtDebugLabels.scope(this.ctx, var1, var2 ? "radiance cache clear" : "radiance cache resolve");

         try {
            ByteBuffer var6 = var4.malloc(48);
            var6.putLong(0, this.entries.deviceAddress)
               .putLong(8, this.accum.deviceAddress)
               .putLong(16, this.resolved.deviceAddress)
               .putLong(24, this.meta.deviceAddress)
               .putInt(32, this.capacity)
               .putInt(36, var3)
               .putInt(40, Integer.getInteger("caustica.rt.radianceCacheStaleFrames", 240))
               .putInt(44, var2 ? 1 : 0);
            VK10.vkCmdBindPipeline(var1, 1, this.pipeline);
            VK10.vkCmdPushConstants(var1, this.pipelineLayout, 32, 0, var6);
            int var7 = this.capacity / 32;
            VK10.vkCmdDispatch(var1, (var7 + 255) / 256, 1, 1);
         } catch (Throwable var10) {
            if (var5 != null) {
               try {
                  var5.close();
               } catch (Throwable var9) {
                  var10.addSuppressed(var9);
               }
            }

            throw var10;
         }

         if (var5 != null) {
            var5.close();
         }
      } catch (Throwable var11) {
         if (var4 != null) {
            try {
               var4.close();
            } catch (Throwable var8) {
               var11.addSuppressed(var8);
            }
         }

         throw var11;
      }

      if (var4 != null) {
         var4.close();
      }
   }
}
