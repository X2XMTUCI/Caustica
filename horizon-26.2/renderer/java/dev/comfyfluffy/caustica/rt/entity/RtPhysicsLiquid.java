package dev.comfyfluffy.caustica.rt.entity;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuFence;
import com.mojang.blaze3d.buffers.GpuBufferSlice.MappedView;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import com.mojang.blaze3d.vulkan.VulkanGpuBuffer;
import dev.comfyfluffy.caustica.mixin.CommandEncoderAccessor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import net.diebuddies.config.ConfigClient;
import net.diebuddies.physics.PhysicsMod;
import net.diebuddies.physics.PhysicsWorld;
import net.diebuddies.physics.liquid.compute.LiquidComputeSystem;
import org.joml.Vector3d;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkMemoryBarrier.Buffer;

public final class RtPhysicsLiquid {
   private static final int INSTANCE_BYTES = 32;
   private static final int HEADER_BYTES = 20;
   private static final int MAX_INSTANCES = 2048;
   private static final RtPhysicsLiquid.Slot[] SLOTS = new RtPhysicsLiquid.Slot[]{
      new RtPhysicsLiquid.Slot(), new RtPhysicsLiquid.Slot(), new RtPhysicsLiquid.Slot()
   };
   private static long sequence;
   private static RtPhysicsLiquid.Surface frame;
   private static RtPhysicsLiquid.Surface latest;
   private static Object latestWorld;
   private static RtPhysicsMesh sphere;

   public static void capture(PhysicsWorld var0) {
      if (!ConfigClient.liquidPhysics) {
         latest = null;
         latestWorld = null;
      } else {
         LiquidComputeSystem var1 = var0.getLiquidComputeSystem();
         if (!var1.hasParticles()) {
            latest = null;
            latestWorld = null;
         } else {
            if (sphere == null) {
               sphere = RtPhysicsMesh.readDebris(PhysicsMod.liquid);
            }

            if (sphere != null) {
               poll(var0);
               var1.prepareRender(sphere.indices().length);
               if (var1.hasRenderableParticles()) {
                  if (var1.renderInstanceBuffer() instanceof VulkanGpuBuffer var2 && var1.indirectDrawBuffer() instanceof VulkanGpuBuffer var3) {
                     if ((var2.usage() & 16) != 0 && (var3.usage() & 16) != 0) {
                        int var10 = (int)Math.min(2048L, var2.size() / 32L);
                        if (var10 != 0) {
                           for (RtPhysicsLiquid.Slot var8 : SLOTS) {
                              if (var8.fence == null) {
                                 submit(var8, var2, var3, var0, var10);
                                 break;
                              }
                           }
                        }
                     }
                  }
               }
            }
         }
      }
   }

   private static void submit(RtPhysicsLiquid.Slot var0, VulkanGpuBuffer var1, VulkanGpuBuffer var2, PhysicsWorld var3, int var4) {
      GpuDevice var5 = RenderSystem.getDevice();
      CommandEncoder var6 = var5.createCommandEncoder();
      if (((CommandEncoderAccessor)var6).caustica$getBackend() instanceof VulkanCommandEncoder var8) {
         if (var0.buffer == null) {
            var0.buffer = var5.createBuffer(() -> "Caustica physics liquid readback", 9, 65556L);
         }

         long var9 = ((VulkanGpuBuffer)var0.buffer).vkBuffer();
         VkCommandBuffer var11 = var8.allocateAndBeginTransientCommandBuffer();
         MemoryStack var12 = MemoryStack.stackPush();

         try {
            Buffer var13 = VkMemoryBarrier.calloc(1, var12).sType$Default().srcAccessMask(64).dstAccessMask(2048);
            VK10.vkCmdPipelineBarrier(var11, 2048, 4096, 0, var13, null, null);
            org.lwjgl.vulkan.VkBufferCopy.Buffer var14 = VkBufferCopy.calloc(1, var12).size(20L);
            VK10.vkCmdCopyBuffer(var11, var2.vkBuffer(), var9, var14);
            var14.dstOffset(20L).size(var4 * 32L);
            VK10.vkCmdCopyBuffer(var11, var1.vkBuffer(), var9, var14);
            var13.srcAccessMask(4096).dstAccessMask(8192);
            VK10.vkCmdPipelineBarrier(var11, 4096, 16384, 0, var13, null, null);
         } catch (Throwable var16) {
            if (var12 != null) {
               try {
                  var12.close();
               } catch (Throwable var15) {
                  var16.addSuppressed(var15);
               }
            }

            throw var16;
         }

         if (var12 != null) {
            var12.close();
         }

         var8.execute(var11);
         var0.fence = var6.createFence();
         var6.submit();
         Vector3d var17 = var3.getOffset();
         var0.world = var3;
         var0.x = var17.x;
         var0.y = var17.y;
         var0.z = var17.z;
         var0.interpolation = (float)Math.clamp(var3.getRenderPercent(), 0.0, 1.0);
         var0.limit = var4;
         var0.sequence = ++sequence;
      }
   }

   private static void poll(Object var0) {
      RtPhysicsLiquid.Slot var1 = null;

      for (RtPhysicsLiquid.Slot var5 : SLOTS) {
         if (var5.fence != null && var5.fence.awaitCompletion(0L)) {
            var5.fence.close();
            var5.fence = null;
            if (var5.world == var0 && (var1 == null || var5.sequence > var1.sequence)) {
               var1 = var5;
            }

            var5.world = null;
         }
      }

      if (latestWorld != var0) {
         latestWorld = var0;
         latest = null;
      }

      if (var1 != null) {
         latest = decode(var1);
      }

      frame = latest;
   }

   private static RtPhysicsLiquid.Surface decode(RtPhysicsLiquid.Slot var0) {
      MappedView var1 = var0.buffer.map(true, false);

      Object var20;
      label100: {
         RtPhysicsLiquid.Surface var22;
         label101: {
            try {
               ByteBuffer var2 = var1.data().order(ByteOrder.nativeOrder());
               int var3 = Math.clamp((long)var2.getInt(4), 0, var0.limit);
               if (var3 == 0) {
                  var20 = null;
                  break label100;
               }

               int var4 = sphere.positions().length / 3;
               float[] var5 = new float[var3 * sphere.positions().length];
               float[] var6 = new float[var5.length];
               int[] var7 = new int[var3 * sphere.indices().length];
               int var8 = 0;

               for (int var9 = 0; var9 < var3; var9++) {
                  int var10 = 20 + var9 * 32;
                  float var11 = var2.getFloat(var10 + 28);
                  float var12 = interpolate(var2, var10, 0, var0.interpolation);
                  float var13 = interpolate(var2, var10, 1, var0.interpolation);
                  float var14 = interpolate(var2, var10, 2, var0.interpolation);
                  if (Float.isFinite(var11) && !(var11 <= 0.0F) && Float.isFinite(var12) && Float.isFinite(var13) && Float.isFinite(var14)) {
                     int var15 = var8 * sphere.positions().length;

                     for (int var16 = 0; var16 < var4; var16++) {
                        int var17 = var16 * 3;
                        var5[var15 + var17] = sphere.positions()[var17] * var11 + var12;
                        var5[var15 + var17 + 1] = sphere.positions()[var17 + 1] * var11 + var13;
                        var5[var15 + var17 + 2] = sphere.positions()[var17 + 2] * var11 + var14;
                     }

                     System.arraycopy(sphere.normals(), 0, var6, var15, sphere.normals().length);
                     int var23 = var8 * sphere.indices().length;

                     for (int var24 = 0; var24 < sphere.indices().length; var24++) {
                        var7[var23 + var24] = var8 * var4 + sphere.indices()[var24];
                     }

                     var8++;
                  }
               }

               if (var8 == 0) {
                  var22 = null;
                  break label101;
               }

               if (var8 != var3) {
                  var5 = Arrays.copyOf(var5, var8 * sphere.positions().length);
                  var6 = Arrays.copyOf(var6, var5.length);
                  var7 = Arrays.copyOf(var7, var8 * sphere.indices().length);
               }

               var22 = new RtPhysicsLiquid.Surface(var0.x, var0.y, var0.z, new RtPhysicsMesh(var5, new float[var5.length / 3 * 2], var6, var7));
            } catch (Throwable var19) {
               if (var1 != null) {
                  try {
                     var1.close();
                  } catch (Throwable var18) {
                     var19.addSuppressed(var18);
                  }
               }

               throw var19;
            }

            if (var1 != null) {
               var1.close();
            }

            return var22;
         }

         if (var1 != null) {
            var1.close();
         }

         return var22;
      }

      if (var1 != null) {
         var1.close();
      }

      return (RtPhysicsLiquid.Surface)var20;
   }

   private static float interpolate(ByteBuffer var0, int var1, int var2, float var3) {
      float var4 = var0.getFloat(var1 + var2 * 4);
      float var5 = var0.getFloat(var1 + (4 + var2) * 4);
      return Math.fma(var5 - var4, var3, var4);
   }

   static RtPhysicsLiquid.Surface frame() {
      return frame;
   }

   public static void beginFrame() {
      frame = null;
   }

   public static void clear() {
      frame = null;
      latest = null;
      latestWorld = null;

      for (RtPhysicsLiquid.Slot var3 : SLOTS) {
         if (var3.fence != null) {
            var3.fence.close();
         }

         if (var3.buffer != null) {
            var3.buffer.close();
         }

         var3.fence = null;
         var3.buffer = null;
         var3.world = null;
      }
   }

   private RtPhysicsLiquid() {
   }

   private static final class Slot {
      GpuBuffer buffer;
      GpuFence fence;
      Object world;
      double x;
      double y;
      double z;
      float interpolation;
      int limit;
      long sequence;
   }

   record Surface(double x, double y, double z, RtPhysicsMesh mesh) {
   }
}
