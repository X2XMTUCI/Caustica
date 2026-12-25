package dev.causticavoxy;

import dev.comfyfluffy.caustica.rt.entity.DynamicBlockMeshes;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrain;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap.Entry;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

public final class PhysicsBlocks {
   private static volatile Long2ObjectMap<Block> hidden = Long2ObjectMaps.emptyMap();
   private static final boolean INSTALLED = FabricLoader.getInstance().isModLoaded("physicsmod");
   private static final Direction[] DIRECTIONS = Direction.values();
   private static ClientLevel world;

   private PhysicsBlocks() {
   }

   public static boolean replaced(BlockState state, BlockPos pos) {
      return hidden.get(pos.asLong()) == state.getBlock();
   }

   static void update(ClientLevel level) {
      if (world != level) {
         if (world != null && INSTALLED) {
            DynamicBlockMeshes.clearWorld();
         }

         world = level;
         hidden = Long2ObjectMaps.emptyMap();
      }

      if (INSTALLED && level != null) {
         Long2ObjectMap<Block> next = PhysicsBlockOwners.collect(level);
         Long2ObjectMap<Block> old = hidden;
         if (!old.equals(next)) {
            hidden = next;
            LongOpenHashSet dirty = new LongOpenHashSet();
            ObjectIterator var4 = old.long2ObjectEntrySet().iterator();

            while (var4.hasNext()) {
               Entry<Block> entry = (Entry<Block>)var4.next();
               if (next.get(entry.getLongKey()) != entry.getValue()) {
                  mark(dirty, entry.getLongKey());
               }
            }

            var4 = next.long2ObjectEntrySet().iterator();

            while (var4.hasNext()) {
               Entry<Block> entry = (Entry<Block>)var4.next();
               if (old.get(entry.getLongKey()) != entry.getValue()) {
                  mark(dirty, entry.getLongKey());
               }
            }

            LongIterator var11 = dirty.iterator();

            while (var11.hasNext()) {
               long section = (Long)var11.next();
               int x = SectionPos.sectionToBlockCoord(SectionPos.x(section), 8);
               int y = SectionPos.sectionToBlockCoord(SectionPos.y(section), 8);
               int z = SectionPos.sectionToBlockCoord(SectionPos.z(section), 8);
               RtTerrain.markBlocksDirty(x, y, z, x, y, z);
            }
         }
      }
   }

   private static void mark(LongOpenHashSet dirty, long pos) {
      dirty.add(SectionPos.blockToSection(pos));

      for (Direction face : DIRECTIONS) {
         dirty.add(SectionPos.blockToSection(BlockPos.offset(pos, face)));
      }
   }
}
