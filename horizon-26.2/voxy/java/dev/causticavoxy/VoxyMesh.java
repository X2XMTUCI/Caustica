package dev.causticavoxy;

import dev.comfyfluffy.caustica.client.DhLodCapture.SectionSnapshot;
import dev.comfyfluffy.caustica.client.DhPackedSourceQuads.Builder;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrays;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import java.util.Arrays;
import java.util.Objects;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.other.Mapper.BiomeEntry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.Direction.Axis;
import net.minecraft.core.Direction.AxisDirection;
import net.minecraft.core.Direction.Plane;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.ARGB;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

final class VoxyMesh {
   private static final int SIDE = 32;
   private static final int MAX_FACES_PER_COLUMN = 2048;
   private static final Direction[] DIRECTIONS = Direction.values();
   private static final VoxyMesh.Look AIR = new VoxyMesh.Look(0, (byte)0, false, false, -1, null);
   private final WorldEngine engine;
   private final Mapper mapper;
   private final VoxyTextures textures = VoxyTextures.current();
   private final int minY;
   private final int maxY;
   private final Biome[] biomes;
   private final LongLinkedOpenHashSet detailRequests;
   private boolean incomplete;
   private int requestedLevel;
   private final Long2ObjectOpenHashMap<VoxyMesh.Look> looks = new Long2ObjectOpenHashMap();
   private byte[] waterByBlock = new byte[256];
   private final VoxyMesh.Look[] mask = new VoxyMesh.Look[1024];
   private static final long[] EMPTY = new long[0];

   VoxyMesh(WorldEngine engine, RegistryAccess registries, int minY, int maxY) {
      this(engine, registries, minY, maxY, false);
   }

   VoxyMesh(WorldEngine engine, RegistryAccess registries, int minY, int maxY, boolean requestDetail) {
      this.engine = engine;
      this.mapper = engine.getMapper();
      this.minY = minY;
      this.maxY = maxY;
      this.detailRequests = requestDetail ? new LongLinkedOpenHashSet() : null;
      BiomeEntry[] entries = this.mapper.getBiomeEntries();
      this.biomes = new Biome[entries.length];
      Registry<Biome> registry = registries.lookupOrThrow(Registries.BIOME);

      for (BiomeEntry entry : entries) {
         if (entry != null && entry.id >= 0 && entry.id < this.biomes.length) {
            Identifier identifier = Identifier.tryParse(entry.biome);
            if (identifier != null) {
               this.biomes[entry.id] = (Biome)registry.getValue(identifier);
            }
         }
      }
   }

   long[] detailRequests() {
      return this.detailRequests == null ? LongArrays.EMPTY_ARRAY : this.detailRequests.toLongArray();
   }

   boolean incomplete() {
      return this.incomplete;
   }

   private void refine(int sourceLevel, int desiredLevel, int x, int z) {
      if (sourceLevel > desiredLevel) {
         this.incomplete = true;
         if (this.detailRequests != null && sourceLevel > this.requestedLevel && this.requestedLevel < 4) {
            int parentLevel = this.requestedLevel + 1;
            int shift = 5 + parentLevel;
            this.detailRequests.add(WorldEngine.getWorldSectionId(parentLevel, (x & -128) >> shift, 0, (z & -128) >> shift));
         }
      }
   }

   SectionSnapshot build(VoxyTerrain.Tile tile, long version) {
      int source = tile.grid() == LodGrid.ADAPTIVE ? tile.level() : Integer.numberOfTrailingZeros(tile.grid().blocks());
      return this.build(tile, version, source);
   }

   SectionSnapshot build(VoxyTerrain.Tile tile, long version, int sourceLevel) {
      return this.build(tile, version, sourceLevel, sourceLevel);
   }

   SectionSnapshot build(VoxyTerrain.Tile tile, long version, int sourceLevel, int generationLevel) {
      this.incomplete = false;
      this.requestedLevel = generationLevel;
      if (this.detailRequests != null) {
         this.detailRequests.clear();
      }

      if (tile.grid() != LodGrid.ADAPTIVE) {
         return this.buildFixedSurface(tile, version, sourceLevel);
      } else {
         VoxyTerrain.Tile source = tile;

         while (true) {
            SectionSnapshot mesh = this.build(tile, source, version);
            if (mesh != null) {
               this.refine(source.level(), tile.level(), tile.minX(), tile.minZ());
               return mesh;
            }

            if (source.level() == 4) {
               this.refine(source.level() + 1, tile.level(), tile.minX(), tile.minZ());
               return null;
            }

            source = source.parent();
         }
      }
   }

   private SectionSnapshot buildFixedSurface(VoxyTerrain.Tile tile, long version, int preferredLevel) {
      int cell = tile.grid().blocks();
      int side = tile.width() / cell;
      int stride = side + 2;
      VoxyMesh.Surface[] top = new VoxyMesh.Surface[stride * stride];
      VoxyMesh.Surface[] ground = new VoxyMesh.Surface[top.length];
      byte[] sourceLevels = new byte[top.length];
      int originX = tile.minX() - cell / 2;
      int originZ = tile.minZ() - cell / 2;
      long[] slab = new long[32768];
      int[] pending = new int[top.length];
      int remaining = top.length;

      for (int level = preferredLevel; level <= 4 && remaining > 0; level++) {
         int shift = 5 + level;
         int z = 0;

         while (z < stride) {
            int sz = originZ + z * cell >> shift;
            int endZ = Math.min(stride, Math.ceilDiv((sz + 1 << shift) - originZ, cell));
            int x = 0;

            while (x < stride) {
               int sx = originX + x * cell >> shift;
               int endX = Math.min(stride, Math.ceilDiv((sx + 1 << shift) - originX, cell));
               int count = 0;

               for (int rz = z; rz < endZ; rz++) {
                  for (int rx = x; rx < endX; rx++) {
                     int i = rz * stride + rx;
                     if (top[i] == null) {
                        pending[count++] = i;
                     }
                  }
               }

               for (int sy = this.maxY - 1 >> shift; sy >= this.minY >> shift && count > 0; sy--) {
                  WorldSection section = this.engine.acquireIfExists(level, sx, sy, sz);
                  if (section != null) {
                     try {
                        section.copyDataTo(slab);
                     } finally {
                        section.release();
                     }

                     for (int var37 = count - 1; var37 >= 0; var37--) {
                        int i = pending[var37];
                        int bx = originX + i % stride * cell;
                        int bz = originZ + i / stride * cell;
                        boolean empty = top[i] == null;
                        this.sampleSlab(slab, sy << shift, level, bx, bz, i, top, ground);
                        if (empty && top[i] != null) {
                           sourceLevels[i] = (byte)level;
                           remaining--;
                           this.refine(level, preferredLevel, bx, bz);
                        }

                        if (ground[i] != null) {
                           pending[var37] = pending[--count];
                        }
                     }
                  }
               }

               x = endX;
            }

            z = endZ;
         }
      }

      if (remaining > 0) {
         for (int ix = 0; ix < top.length; ix++) {
            if (top[ix] == null) {
               this.refine(5, preferredLevel, originX + ix % stride * cell, originZ + ix / stride * cell);
            }
         }
      }

      return this.fixedFaces(tile, version, top, ground, sourceLevels, slab);
   }

   private void sampleSlab(long[] slab, int baseY, int level, int x, int z, int i, VoxyMesh.Surface[] top, VoxyMesh.Surface[] ground) {
      int lx = x >> level & 31;
      int lz = z >> level & 31;

      for (int y = 31; y >= 0; y--) {
         long voxel = slab[WorldSection.getIndex(lx, y, lz)];
         if (!VoxyGroundCover.skip(voxel, this.mapper)) {
            int height = baseY + (y + 1 << level) - this.minY;
            if (height > 0 && height <= this.maxY - this.minY + (1 << level) - 1) {
               VoxyMesh.Look material = this.look(voxel);
               if (top[i] == null) {
                  top[i] = new VoxyMesh.Surface(height, material);
               }

               if (!material.water && !material.plant) {
                  ground[i] = top[i].height == height ? top[i] : new VoxyMesh.Surface(height, material);
                  return;
               }
            }
         }
      }
   }

   private SectionSnapshot fixedFaces(VoxyTerrain.Tile tile, long version, VoxyMesh.Surface[] top, VoxyMesh.Surface[] ground, byte[] levels, long[] slab) {
      int cell = tile.grid().blocks();
      int side = tile.width() / cell;
      int stride = side + 2;
      VoxyMesh.Relief[] columns = new VoxyMesh.Relief[top.length];

      for (int i = 0; i < top.length; i++) {
         if (top[i] != null) {
            int low = ground[i] == null ? Math.max(0, top[i].height - 2 * cell) : ground[i].height;
            int x = i % stride;
            int z = i / stride;

            for (Direction face : Plane.HORIZONTAL) {
               int nx = x + face.getStepX();
               int nz = z + face.getStepZ();
               if (nx >= 0 && nx < stride && nz >= 0 && nz < stride) {
                  VoxyMesh.Surface adjacent = ground[nz * stride + nx];
                  int base = adjacent == null ? Math.max(0, top[i].height - 2 * cell) : adjacent.height;
                  low = Math.min(low, base);
               }
            }

            columns[i] = new VoxyMesh.Relief(top[i], ground[i], low, new VoxyMesh.Look[top[i].height - low]);
         }
      }

      this.readLayers(tile, columns, levels, stride, cell, slab);
      Builder mesh = new Builder(side * side);
      int water = 0;

      for (int z = 0; z < side; z++) {
         for (int x = 0; x < side; x++) {
            int ix = (z + 1) * stride + x + 1;
            VoxyMesh.Relief column = columns[ix];
            if (column != null) {
               int px = x * cell;
               int pz = z * cell;
               addQuad(mesh, Direction.UP, px, column.top.height, pz, cell, cell, column.top.look);
               if (column.top.look.water) {
                  water++;
               }

               for (int y = column.low; y < column.top.height; y++) {
                  VoxyMesh.Look mat = column.at(y);
                  VoxyMesh.Look below = column.at(y - 1);
                  if (below != AIR && (mat == AIR || mat.water && !below.water)) {
                     addQuad(mesh, Direction.UP, px, y, pz, cell, cell, below);
                     if (below.water) {
                        water++;
                     }
                  }

                  if (mat != AIR && !mat.water && below == AIR) {
                     addQuad(mesh, Direction.DOWN, px, y, pz, cell, cell, mat);
                  }
               }

               for (Direction facex : Plane.HORIZONTAL) {
                  VoxyMesh.Relief adjacent = columns[ix + facex.getStepX() + facex.getStepZ() * stride];
                  int y = column.low;

                  while (y < column.top.height) {
                     VoxyMesh.Look matx = column.at(y);
                     if (!exposed(matx, adjacent, y)) {
                        y++;
                     } else {
                        int end = y + 1;

                        while (end < column.top.height && end - y < cell && column.at(end) == matx && exposed(matx, adjacent, end)) {
                           end++;
                        }

                        addQuad(mesh, facex, px + Math.max(0, facex.getStepX()) * cell, y, pz + Math.max(0, facex.getStepZ()) * cell, cell, end - y, matx);
                        if (matx.water) {
                           water++;
                        }

                        y = end;
                     }
                  }
               }
            }
         }
      }

      return mesh.size() == 0 ? null : new SectionSnapshot(tile.key(), 5 + tile.level(), tile.minX(), tile.minZ(), mesh.build(), water, version, this.minY);
   }

   private static boolean exposed(VoxyMesh.Look mat, VoxyMesh.Relief adjacent, int y) {
      if (mat == AIR) {
         return false;
      } else {
         VoxyMesh.Look other = adjacent == null ? AIR : adjacent.at(y);
         return other == AIR || other.water && !mat.water;
      }
   }

   private void readLayers(VoxyTerrain.Tile tile, VoxyMesh.Relief[] columns, byte[] levels, int stride, int cell, long[] slab) {
      int ox = tile.minX() - cell / 2;
      int oz = tile.minZ() - cell / 2;

      for (int level = 0; level <= 4; level++) {
         int shift = 5 + level;
         int z = 0;

         while (z < stride) {
            int sz = oz + z * cell >> shift;
            int ez = Math.min(stride, Math.ceilDiv((sz + 1 << shift) - oz, cell));
            int x = 0;

            while (x < stride) {
               int sx = ox + x * cell >> shift;
               int ex = Math.min(stride, Math.ceilDiv((sx + 1 << shift) - ox, cell));
               int lowest = Integer.MAX_VALUE;
               int highest = Integer.MIN_VALUE;

               for (int rz = z; rz < ez; rz++) {
                  for (int rx = x; rx < ex; rx++) {
                     int i = rz * stride + rx;
                     VoxyMesh.Relief c = columns[i];
                     if (levels[i] == level && c != null && c.layers.length >= 2) {
                        lowest = Math.min(lowest, this.minY + c.low >> shift);
                        highest = Math.max(highest, this.minY + c.top.height - 2 >> shift);
                     }
                  }
               }

               for (int sy = lowest; sy <= highest; sy++) {
                  WorldSection section = this.engine.acquireIfExists(level, sx, sy, sz);
                  if (section != null) {
                     try {
                        section.copyDataTo(slab);
                     } finally {
                        section.release();
                     }

                     int var39 = (sy << shift) - this.minY;

                     for (int var40 = z; var40 < ez; var40++) {
                        for (int rxx = x; rxx < ex; rxx++) {
                           int i = var40 * stride + rxx;
                           VoxyMesh.Relief c = columns[i];
                           if (levels[i] == level && c != null) {
                              int lx = ox + rxx * cell >> level & 31;
                              int lz = oz + var40 * cell >> level & 31;
                              int end = Math.min(c.top.height - 1, var39 + (1 << shift));
                              int y = Math.max(c.low, var39);

                              while (y < end) {
                                 int ly = y - var39 >> level;
                                 long voxel = slab[WorldSection.getIndex(lx, ly, lz)];
                                 VoxyMesh.Look mat = VoxyGroundCover.skip(voxel, this.mapper) ? AIR : this.look(voxel);
                                 int next = Math.min(end, var39 + (ly + 1 << level));
                                 Arrays.fill(c.layers, y - c.low, next - c.low, mat);
                                 y = next;
                              }
                           }
                        }
                     }
                  }
               }

               x = ex;
            }

            z = ez;
         }
      }
   }

   private SectionSnapshot build(VoxyTerrain.Tile tile, VoxyTerrain.Tile source, long version) {
      int width = source.width();
      int step = 1 << source.level();
      int startX = (tile.minX() - source.minX()) / step;
      int startZ = (tile.minZ() - source.minZ()) / step;
      int size = tile.width() / step;
      int lower = Math.floorDiv(this.minY, width);
      int upper = Math.floorDiv(this.maxY - 1, width);
      int baseY = lower * width;
      VoxyMesh.Column column = new VoxyMesh.Column(source, lower, upper);
      Builder mesh = null;
      int water = 0;

      for (int sy = lower; sy <= upper; sy++) {
         column.releaseBefore(sy - 1);
         long[] slab = column.section(source.x(), sy, source.z());
         if (slab.length != 0) {
            if (mesh == null) {
               mesh = new Builder(512);
            }

            for (Direction side : DIRECTIONS) {
               Axis axis = side.getAxis();
               int firstPlane = axis.choose(startX, 0, startZ);
               int planeCount = axis == Axis.Y ? 32 : size;
               int minU = axis == Axis.X ? startZ : startX;
               VoxyMesh.FaceBounds bounds = axis == Axis.Y
                  ? new VoxyMesh.FaceBounds(minU, minU + size, startZ, startZ + size)
                  : new VoxyMesh.FaceBounds(minU, minU + size, 0, 32);

               for (int plane = firstPlane; plane < firstPlane + planeCount; plane++) {
                  if (this.fillMask(column, slab, sy, side, plane, bounds)) {
                     water += this.emit(mesh, side, plane, (sy - lower) * width, step, bounds, startX, startZ);
                     if (mesh.size() > 2048) {
                        return this.buildSurface(tile, source, version);
                     }
                  }
               }
            }
         }
      }

      return mesh != null && mesh.size() != 0
         ? new SectionSnapshot(tile.key(), 5 + tile.level(), tile.minX(), tile.minZ(), mesh.build(), water, version, baseY)
         : null;
   }

   private SectionSnapshot buildSurface(VoxyTerrain.Tile tile, VoxyTerrain.Tile source, long version) {
      int width = source.width();
      int step = 1 << source.level();
      int startX = (tile.minX() - source.minX()) / step;
      int startZ = (tile.minZ() - source.minZ()) / step;
      int stride = Math.max(1, tile.width() / (16 * step));
      int side = tile.width() / (stride * step);
      int cell = stride * step;
      int lower = Math.floorDiv(this.minY, width);
      int upper = Math.floorDiv(this.maxY - 1, width);
      int baseY = lower * width;
      VoxyMesh.Surface[] top = new VoxyMesh.Surface[side * side];
      VoxyMesh.Surface[] ground = new VoxyMesh.Surface[top.length];
      int remaining = top.length;

      for (int sy = upper; sy >= lower && remaining > 0; sy--) {
         long[] slab = this.readSection(WorldEngine.getWorldSectionId(source.level(), source.x(), sy, source.z()));
         if (slab.length != 0) {
            for (int z = 0; z < side; z++) {
               for (int x = 0; x < side; x++) {
                  int index = z * side + x;
                  if (ground[index] == null) {
                     int sampleX = startX + x * stride + stride / 2;
                     int sampleZ = startZ + z * stride + stride / 2;

                     for (int syLocal = 31; syLocal >= 0; syLocal--) {
                        long voxel = slab[WorldSection.getIndex(sampleX, syLocal, sampleZ)];
                        if (!Mapper.isAir(voxel)) {
                           VoxyMesh.Look material = this.look(voxel);
                           if (top[index] == null) {
                              top[index] = new VoxyMesh.Surface((sy - lower) * width + (syLocal + 1) * step, material);
                           }

                           if (!material.water) {
                              ground[index] = top[index].look.water ? new VoxyMesh.Surface((sy - lower) * width + (syLocal + 1) * step, material) : top[index];
                              remaining--;
                              break;
                           }
                        }
                     }
                  }
               }
            }
         }
      }

      return emitSurface(tile, version, baseY, cell, side, 0, top, ground);
   }

   private static SectionSnapshot emitSurface(
      VoxyTerrain.Tile tile, long version, int baseY, int cell, int side, int border, VoxyMesh.Surface[] top, VoxyMesh.Surface[] ground
   ) {
      int stride = side + 2 * border;
      Builder mesh = new Builder(side * side);
      int water = 0;

      for (int z = 0; z < side; z++) {
         for (int x = 0; x < side; x++) {
            int i = (z + border) * stride + x + border;
            int px = x * cell;
            int pz = z * cell;
            if (top[i] != null) {
               addQuad(mesh, Direction.UP, px, top[i].height, pz, cell, cell, top[i].look);
               if (top[i].look.water) {
                  water++;
               }

               VoxyMesh.Surface land = ground[i];
               if (land != null) {
                  if (land != top[i]) {
                     addQuad(mesh, Direction.UP, px, land.height, pz, cell, cell, land.look);
                  }

                  for (Direction direction : Plane.HORIZONTAL) {
                     int nx = x + border + direction.getStepX();
                     int nz = z + border + direction.getStepZ();
                     VoxyMesh.Surface adjacent = nx >= 0 && nx < stride && nz >= 0 && nz < stride ? ground[nz * stride + nx] : null;
                     int low = adjacent == null ? Math.max(0, land.height - 2 * cell) : adjacent.height;
                     if (low < land.height) {
                        addQuad(
                           mesh,
                           direction,
                           px + Math.max(0, direction.getStepX()) * cell,
                           low,
                           pz + Math.max(0, direction.getStepZ()) * cell,
                           cell,
                           land.height - low,
                           land.look
                        );
                     }
                  }
               }
            }
         }
      }

      return mesh.size() == 0 ? null : new SectionSnapshot(tile.key(), 5 + tile.level(), tile.minX(), tile.minZ(), mesh.build(), water, version, baseY);
   }

   private long[] readSection(long key) {
      WorldSection section = this.engine.acquireIfExists(key);
      if (section == null) {
         return EMPTY;
      } else {
         long[] var4;
         try {
            var4 = section.copyData();
         } finally {
            section.release();
         }

         return var4;
      }
   }

   private static void addQuad(Builder mesh, Direction side, int x, int y, int z, int width, int height, VoxyMesh.Look material) {
      VoxyTextures.Face face = material.faces == null ? null : material.faces[side.get3DDataValue()];
      int color = material.color;
      short tile = 0;
      if (face != null && face.tile() != null) {
         tile = face.tile().id();
         color = face.tile().color();
         if (face.tinted()) {
            color = ARGB.multiply(color, material.tint);
         }
      }

      mesh.add(
         (short)x,
         (short)y,
         (short)z,
         (short)width,
         (short)height,
         color,
         tile,
         material.material,
         (byte)15,
         (byte)0,
         side.get3DDataValue(),
         material.water,
         material.water,
         false
      );
   }

   private boolean fillMask(VoxyMesh.Column column, long[] slab, int sy, Direction side, int plane, VoxyMesh.FaceBounds bounds) {
      Axis axis = side.getAxis();
      boolean visible = false;

      for (int v = bounds.minV; v < bounds.maxV; v++) {
         for (int u = bounds.minU; u < bounds.maxU; u++) {
            int x = axis == Axis.X ? plane : u;
            int y = axis == Axis.Y ? plane : v;
            int z = axis == Axis.Y ? v : (axis == Axis.Z ? plane : u);
            long value = slab[WorldSection.getIndex(x, y, z)];
            if (!Mapper.isAir(value)) {
               long adjacent = column.sample(slab, sy, x + side.getStepX(), y + side.getStepY(), z + side.getStepZ());
               if (!Mapper.isAir(adjacent)) {
                  int neighbor = Mapper.getBlockId(adjacent);
                  int block = Mapper.getBlockId(value);
                  if (block == neighbor || !this.isWater(neighbor) || this.isWater(block)) {
                     continue;
                  }
               }

               this.mask[v * 32 + u] = this.look(value);
               visible = true;
            }
         }
      }

      return visible;
   }

   private boolean isWater(int block) {
      if (block >= this.waterByBlock.length) {
         this.waterByBlock = Arrays.copyOf(this.waterByBlock, Math.max(block + 1, this.waterByBlock.length * 2));
      }

      if (this.waterByBlock[block] == 0) {
         BlockState state = this.mapper.getBlockStateFromBlockId(block);
         this.waterByBlock[block] = (byte)(waterBlock(state) ? 2 : 1);
      }

      return this.waterByBlock[block] == 2;
   }

   private static boolean waterBlock(BlockState state) {
      return state.is(Blocks.WATER) || state.is(Blocks.BUBBLE_COLUMN);
   }

   private int emit(Builder mesh, Direction side, int plane, int slabY, int step, VoxyMesh.FaceBounds bounds, int startX, int startZ) {
      int water = 0;
      Axis axis = side.getAxis();
      int facePlane = (plane + (side.getAxisDirection() == AxisDirection.POSITIVE ? 1 : 0)) * step;

      for (int v = bounds.minV; v < bounds.maxV; v++) {
         for (int u = bounds.minU; u < bounds.maxU; u++) {
            int index = v * 32 + u;
            VoxyMesh.Look look = this.mask[index];
            if (look != null) {
               int w = 1;
               int h = 1;

               while (u + w < bounds.maxU && look.equals(this.mask[index + w])) {
                  w++;
               }

               label76:
               while (v + h < bounds.maxV) {
                  for (int dx = 0; dx < w; dx++) {
                     if (!look.equals(this.mask[index + h * 32 + dx])) {
                        break label76;
                     }
                  }

                  h++;
               }

               for (int row = 0; row < h; row++) {
                  Arrays.fill(this.mask, index + row * 32, index + row * 32 + w, null);
               }

               int x = (axis == Axis.X ? facePlane : u * step) - startX * step;
               int y = slabY + (axis == Axis.Y ? facePlane : v * step);
               int z = (axis == Axis.Y ? v * step : (axis == Axis.Z ? facePlane : u * step)) - startZ * step;
               addQuad(mesh, side, x, y, z, w * step, h * step, look);
               if (look.water) {
                  water++;
               }
            }
         }
      }

      return water;
   }

   private VoxyMesh.Look look(long voxel) {
      int block = Mapper.getBlockId(voxel);
      int biome = Mapper.getBiomeId(voxel);
      long key = (long)block << 32 | Integer.toUnsignedLong(biome);
      VoxyMesh.Look cached = (VoxyMesh.Look)this.looks.get(key);
      if (cached != null) {
         return cached;
      } else {
         BlockState state = this.mapper.getBlockStateFromBlockId(block);
         Biome climate = biome >= 0 && biome < this.biomes.length ? this.biomes[biome] : null;
         FluidState fluid = state.getFluidState();
         boolean water = waterBlock(state);
         int color = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
         int material = 0;
         if (water) {
            color = climate == null ? 4159204 : climate.getWaterColor();
            material = 12;
         } else if (fluid.is(FluidTags.LAVA)) {
            material = 6;
         } else if (state.getLightEmission() > 0) {
            material = 15;
         } else if (state.is(Blocks.GRASS_BLOCK)) {
            if (climate != null) {
               color = climate.getGrassColor(0.0, 0.0);
            }

            material = 13;
         } else if (state.is(BlockTags.LEAVES)) {
            if (climate != null) {
               color = climate.getFoliageColor();
            }

            material = 1;
         } else if (state.is(BlockTags.SNOW) || state.is(BlockTags.ICE)) {
            material = 8;
         } else if (state.is(BlockTags.BASE_STONE_OVERWORLD)) {
            material = 2;
         } else if (state.is(BlockTags.BASE_STONE_NETHER)) {
            material = 11;
         } else if (state.is(BlockTags.SAND)) {
            material = 9;
         } else if (state.is(BlockTags.DIRT)) {
            material = 5;
         } else if (state.is(BlockTags.LOGS) || state.is(BlockTags.PLANKS)) {
            material = 3;
         }

         boolean plant = state.is(BlockTags.LEAVES)
            || state.is(BlockTags.LOGS)
            || state.is(Blocks.TALL_GRASS)
            || state.is(Blocks.SHORT_GRASS)
            || state.is(Blocks.TALL_DRY_GRASS)
            || state.is(Blocks.SHORT_DRY_GRASS);
         int tint = climate == null ? color : (state.is(BlockTags.LEAVES) ? climate.getFoliageColor() : climate.getGrassColor(0.0, 0.0));
         VoxyMesh.Look result = new VoxyMesh.Look(
            0xFF000000 | color, (byte)material, water, plant, 0xFF000000 | tint, this.textures != null && !water ? this.textures.faces(state) : null
         );
         this.looks.put(key, result);
         return result;
      }
   }

   private final class Column {
      private final VoxyTerrain.Tile tile;
      private final int lower;
      private final int upper;
      private final Long2ObjectOpenHashMap<long[]> sections;

      Column(VoxyTerrain.Tile tile, int lower, int upper) {
         Objects.requireNonNull(VoxyMesh.this);
         super();
         this.sections = new Long2ObjectOpenHashMap();
         this.tile = tile;
         this.lower = lower;
         this.upper = upper;
      }

      long[] section(int x, int y, int z) {
         return (long[])this.sections.computeIfAbsent(WorldEngine.getWorldSectionId(this.tile.level(), x, y, z), VoxyMesh.this::readSection);
      }

      void releaseBefore(int y) {
         this.sections.long2ObjectEntrySet().removeIf(entry -> WorldEngine.getY(entry.getLongKey()) < y);
      }

      long sample(long[] slab, int sy, int x, int y, int z) {
         if ((x | y | z) >= 0 && x < 32 && y < 32 && z < 32) {
            return slab[WorldSection.getIndex(x, y, z)];
         } else {
            int ny = sy + (y >> 5);
            if (ny >= this.lower && ny <= this.upper) {
               long[] neighbor = this.section(this.tile.x() + (x >> 5), ny, this.tile.z() + (z >> 5));
               return neighbor.length == 0 ? 0L : neighbor[WorldSection.getIndex(x & 31, y & 31, z & 31)];
            } else {
               return 0L;
            }
         }
      }
   }

   private record FaceBounds(int minU, int maxU, int minV, int maxV) {
   }

   record Look(int color, byte material, boolean water, boolean plant, int tint, VoxyTextures.Face[] faces) {
   }

   private record Relief(VoxyMesh.Surface top, VoxyMesh.Surface ground, int low, VoxyMesh.Look[] layers) {
      VoxyMesh.Look at(int y) {
         if (y >= this.top.height) {
            return VoxyMesh.AIR;
         } else if (y == this.top.height - 1) {
            return this.top.look;
         } else {
            if (y >= this.low) {
               VoxyMesh.Look layer = this.layers[y - this.low];
               if (layer != null) {
                  return layer;
               }
            }

            if (this.ground != null && y < this.ground.height) {
               return this.ground.look;
            } else {
               return this.top.look.water ? this.top.look : VoxyMesh.AIR;
            }
         }
      }
   }

   private record Surface(int height, VoxyMesh.Look look) {
   }
}
