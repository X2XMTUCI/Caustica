package dev.causticavoxy;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import net.diebuddies.physics.Model;
import net.diebuddies.physics.PhysicsMod;
import net.diebuddies.physics.PhysicsRenderable;
import net.diebuddies.physics.ragdoll.DynamicRagdoll;
import net.diebuddies.physics.ragdoll.Ragdoll;
import net.diebuddies.physics.ragdoll.Ragdoll.LinkedBody;
import net.diebuddies.util.DoublyLinkedList;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

final class PhysicsBlockOwners {
   static Long2ObjectMap<Block> collect(ClientLevel level) {
      Long2ObjectOpenHashMap<Block> owned = new Long2ObjectOpenHashMap();
      PhysicsMod physics = PhysicsMod.getInstanceNullable(level);
      if (physics == null) {
         return owned;
      } else {
         DoublyLinkedList<Ragdoll> groups = physics.getPhysicsWorld().getRagdolls();
         Iterator<Ragdoll> iterator = groups.iterator();
         HashSet<Block> visibleBlocks = new HashSet<>();
         int i = 0;

         for (int count = groups.size(); i < count; i++) {
            if (iterator.next() instanceof DynamicRagdoll group && !group.markedForRemoval) {
               visibleBlocks.clear();

               for (LinkedBody link : group.btBodies) {
                  PhysicsRenderable entity = link.rigid().getEntity();
                  if (entity != null && entity.info instanceof BlockState block && entity.models != null) {
                     for (Model model : entity.models) {
                        if (model.mesh != null
                           && model.textureID != null
                           && !model.textureID.isClosed()
                           && (model.hasRenderData() || model.mesh.indices != null && model.mesh.indices.size() >= 3)) {
                           visibleBlocks.add(block.getBlock());
                           break;
                        }
                     }
                  }
               }

               List<BlockPos> positions = group.getBlockPositions();
               List<BlockState> states = group.getBlockStates();

               for (int j = 0; j < Math.min(positions.size(), states.size()); j++) {
                  BlockPos pos = positions.get(j);
                  BlockState state = level.getBlockState(pos);
                  if (visibleBlocks.contains(state.getBlock()) && state.is(states.get(j).getBlock())) {
                     owned.put(pos.asLong(), state.getBlock());
                     if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)) {
                        DoubleBlockHalf half = (DoubleBlockHalf)state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF);
                        BlockPos other = half == DoubleBlockHalf.LOWER ? pos.above() : pos.below();
                        BlockState otherState = level.getBlockState(other);
                        if (otherState.is(state.getBlock()) && otherState.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) != half) {
                           owned.put(other.asLong(), state.getBlock());
                        }
                     }
                  }
               }
            }
         }

         return owned;
      }
   }

   private PhysicsBlockOwners() {
   }
}
