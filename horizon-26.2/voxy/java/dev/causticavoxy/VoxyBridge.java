package dev.causticavoxy;

import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents.Load;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents.EndTick;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;

public final class VoxyBridge implements ClientModInitializer {
   private static final LongLinkedOpenHashSet EDITED_CHUNKS = new LongLinkedOpenHashSet();
   private static ClientLevel editedWorld;
   private static int ingestionTick;
   private static volatile int localChunkLimit;

   public static int localChunkLimit() {
      return localChunkLimit;
   }

   public static boolean streamChunks(ClientLevel level) {
      return level != null && vulkan() && !EarthWorlds.isCubic(level);
   }

   public static boolean vulkan() {
      GpuDevice device = RenderSystem.tryGetDevice();
      return device != null && "Vulkan".equalsIgnoreCase(device.getDeviceInfo().backendName());
   }

   public static boolean active(ClientLevel level) {
      return level != null && vulkan() && VoxyConfig.CONFIG.enabled && VoxyConfig.CONFIG.enableRendering && !EarthWorlds.isCubic(level);
   }

   public static void blockChanged(ClientLevel level, BlockPos pos) {
      if (ingests(level)) {
         if (level != editedWorld) {
            EDITED_CHUNKS.clear();
            editedWorld = level;
         }

         if (EDITED_CHUNKS.size() < 1024) {
            EDITED_CHUNKS.add((long)(pos.getX() >> 4) << 32 | Integer.toUnsignedLong(pos.getZ() >> 4));
         }
      }
   }

   private static boolean ingests(ClientLevel level) {
      return level != null && vulkan() && VoxyConfig.CONFIG.enabled && VoxyConfig.CONFIG.ingestEnabled && !EarthWorlds.isCubic(level);
   }

   private static void ingestEdits(Minecraft client) {
      ClientLevel level = client.level;
      if (level == editedWorld && ingests(level)) {
         if ((++ingestionTick & 3) == 0) {
            for (int i = 0; i < 4 && !EDITED_CHUNKS.isEmpty(); i++) {
               long key = EDITED_CHUNKS.removeFirstLong();
               LevelChunk chunk = level.getChunkSource().getChunk((int)(key >> 32), (int)key, ChunkStatus.FULL, false);
               if (chunk != null) {
                  VoxelIngestService.tryAutoIngestChunk(chunk);
               }
            }
         }
      } else {
         EDITED_CHUNKS.clear();
         editedWorld = null;
      }
   }

   public void onInitializeClient() {
      ClientChunkEvents.CHUNK_LOAD.register((Load)(level, chunk) -> {
         if (ingests(level)) {
            VoxelIngestService.tryAutoIngestChunk(chunk);
         }
      });
      ClientTickEvents.END_CLIENT_TICK.register((EndTick)client -> {
         if (client.level == null) {
            VoxyUploadQueue.INSTANCE.begin(null, 0L);
         }

         localChunkLimit = client.level != null && client.hasSingleplayerServer() && vulkan() ? 8 : 0;
         VoxyTextures.update(client);
         PhysicsBlocks.update(client.level != null && vulkan() ? client.level : null);
         ingestEdits(client);
         VoxyTerrain.INSTANCE.tick(client);
      });
   }
}
