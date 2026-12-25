package dev.causticavoxy;

import dev.comfyfluffy.caustica.client.DhPackedSourceQuads;
import dev.comfyfluffy.caustica.client.DhLodCapture.SectionSnapshot;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.Map.Entry;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.RegistryAccess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class VoxyTerrain {
   static final int MAX_LEVEL = 4;
   private static final int MAX_COLUMNS = 768;
   private static final int MAX_ROOT_COLUMNS = 384;
   private static final int FIXED_PAGE_RADIUS = 12;
   private static final int WORKERS = Math.clamp((long)(Runtime.getRuntime().availableProcessors() / 4), 1, 3);
   private static final int MAX_IN_FLIGHT = 2 * WORKERS;
   private static final int MAX_CHANGED_SECTIONS = 4096;
   private static final int REFINEMENT_COOLDOWN = 200;
   private static final long SOURCE_PREFIX = -3458764513820540928L;
   private static final Logger LOGGER = LoggerFactory.getLogger("Caustica Horizon Voxy Bridge");
   public static final VoxyTerrain INSTANCE = new VoxyTerrain();
   private final ExecutorService worker = Executors.newFixedThreadPool(WORKERS, job -> {
      Thread thread = new Thread(job, "Caustica Voxy LOD worker");
      thread.setDaemon(true);
      thread.setPriority(4);
      return thread;
   });
   private final LinkedHashMap<VoxyTerrain.Tile, VoxyTerrain.Result> cache = new LinkedHashMap<>();
   private final LongOpenHashSet changedSections = new LongOpenHashSet();
   private boolean changesOverflowed;
   private final LinkedHashSet<VoxyTerrain.Tile> dirtyTiles = new LinkedHashSet<>();
   private final Long2IntOpenHashMap requestedDetail = new Long2IntOpenHashMap();
   private volatile WorldEngine observedEngine;
   private Map<Long, List<VoxyTerrain.Tile>> pagesByRoot = Map.of();
   private VoxyTerrain.View layout;
   private List<VoxyTerrain.Tile> desired = List.of();
   private Set<VoxyTerrain.Tile> wanted = Set.of();
   private List<SectionSnapshot> visible = List.of();
   private List<SectionSnapshot> detailHandoff = List.of();
   private final Map<VoxyTerrain.Tile, CompletableFuture<VoxyTerrain.Built>> processing = new LinkedHashMap<>();
   private ClientLevel world;
   private long epoch;
   private VoxyTextures textures;
   private int dispatch;
   private int coverageBand;
   private int tick;
   private long revision;
   private boolean warned;

   private VoxyTerrain() {
   }

   public static boolean owns(long key) {
      return (key & -1152921504606846976L) == -3458764513820540928L;
   }

   public List<SectionSnapshot> sections(ClientLevel level) {
      return this.world == level ? this.visible : List.of();
   }

   public void sectionChanged(WorldEngine engine, WorldSection section) {
      if (engine == this.observedEngine && section.lvl <= 4) {
         synchronized (this.changedSections) {
            if (engine == this.observedEngine && !this.changesOverflowed) {
               this.changedSections.add(WorldEngine.getWorldSectionId(section.lvl, section.x, 0, section.z));
               if (this.changedSections.size() >= 4096) {
                  this.changesOverflowed = true;
               }
            }
         }
      }
   }

   private void watch(WorldEngine engine) {
      if (engine != this.observedEngine) {
         synchronized (this.changedSections) {
            this.observedEngine = engine;
            this.changedSections.clear();
            this.changesOverflowed = false;
         }
      }
   }

   private void reset(ClientLevel level, WorldEngine engine) {
      this.world = level;
      this.epoch++;
      this.watch(engine);
      this.cache.clear();
      this.dirtyTiles.clear();
      this.requestedDetail.clear();
      this.layout = null;
      this.pagesByRoot = Map.of();
      this.desired = List.of();
      this.wanted = Set.of();
      this.visible = List.of();
      this.detailHandoff = List.of();
      this.warned = false;
   }

   void tick(Minecraft client) {
      ClientLevel level = VoxyBridge.active(client.level) ? client.level : null;
      if (this.world != level) {
         this.reset(level, null);
      }

      if (level != null && client.player != null && VoxyCommon.isAvailable()) {
         this.tick++;
         WorldEngine engine = WorldIdentifier.ofEngine(level);
         if (engine != null) {
            if (this.observedEngine != engine || this.textures != VoxyTextures.current()) {
               this.textures = VoxyTextures.current();
               this.reset(level, engine);
            }

            int radius = Math.clamp((long)Math.round(VoxyConfig.CONFIG.sectionRenderDistance * 512.0F), 512, 8192);
            float subdivision = VoxyConfig.CONFIG.subDivisionSize;
            double detailScale = Float.isFinite(subdivision) ? Math.sqrt(64.0 / Math.clamp(subdivision, 28.0F, 256.0F)) : 1.0;
            LodGrid grid = LodGrid.current();
            VoxyTerrain.View view = new VoxyTerrain.View(
               client.player.getBlockX(),
               client.player.getBlockZ(),
               client.options.getEffectiveRenderDistance() * 16,
               radius,
               grid == LodGrid.ADAPTIVE ? detailScale : 1.0,
               grid
            );
            boolean moved = !view.equals(this.layout)
               && (this.layout == null || (this.tick & 3) == 0 || Math.abs(view.x - this.layout.x) >= 16 || Math.abs(view.z - this.layout.z) >= 16);
            if (moved) {
               if (this.layout != null && (this.layout.detail != view.detail || this.layout.grid != view.grid)) {
                  this.detailHandoff = this.visible;
               }

               this.layout = view;
               this.desired = select(view);
               Set<VoxyTerrain.Tile> previous = this.wanted;
               this.wanted = new HashSet<>(this.desired);
               this.pagesByRoot = new LinkedHashMap<>();

               for (VoxyTerrain.Tile tile : this.desired) {
                  this.pagesByRoot.computeIfAbsent(rootKey(tile.minX(), tile.minZ()), ignored -> new ArrayList<>()).add(tile);
               }

               this.dirtyTiles.retainAll(this.wanted);
               this.cache.keySet().retainAll(this.wanted);

               for (VoxyTerrain.Tile tile : this.processing.keySet()) {
                  if (this.wanted.contains(tile) && !previous.contains(tile)) {
                     this.dirtyTiles.add(tile);
                  }
               }
            }

            this.markChangedTiles();
            if (this.collect() || moved) {
               this.publish();
            }

            if (this.processing.size() < MAX_IN_FLIGHT) {
               for (boolean seedGen = SeedGenDetail.active(level); this.processing.size() < MAX_IN_FLIGHT; this.dispatch++) {
                  VoxyTerrain.Choice next = this.nextTile(this.layout);
                  if (next == null) {
                     break;
                  }

                  this.dirtyTiles.remove(next.tile);
                  VoxyTerrain.Result prior = this.cache.get(next.tile);
                  int generationLevel = this.layout.sourceLevel(next.tile);
                  int source = next.refineFully ? 0 : generationLevel;
                  if (prior != null) {
                     source = Math.min(source, prior.sourceLevel);
                  }

                  this.start(engine, level, next.tile, source, generationLevel, seedGen);
               }
            }
         }
      } else {
         this.collect();
      }
   }

   private VoxyTerrain.Choice nextTile(VoxyTerrain.View view) {
      VoxyTerrain.Tile upgrade = null;
      VoxyTerrain.Tile nearby = null;
      VoxyTerrain.Tile retry = null;
      VoxyTerrain.Tile background = null;
      int oldest = Integer.MAX_VALUE;
      VoxyTerrain.Tile[] missing = new VoxyTerrain.Tile[5];

      for (VoxyTerrain.Tile tile : this.desired) {
         if (!this.processing.containsKey(tile)) {
            VoxyTerrain.Result old = this.cache.get(tile);
            boolean near = view.distance(tile) <= view.near + 512;
            if (old == null) {
               if (missing[tile.level] == null) {
                  missing[tile.level] = tile;
               }

               if (near && nearby == null) {
                  nearby = tile;
               }
            } else {
               int target = view.sourceLevel(tile);
               if (upgrade == null && (old.sourceLevel > target || old.refreshTick != Integer.MAX_VALUE && old.generationLevel > target)) {
                  upgrade = tile;
               }

               if (near && nearby == null && this.dirtyTiles.contains(tile)) {
                  nearby = tile;
               }

               if (old.refreshTick <= this.tick && old.refreshTick < oldest) {
                  retry = tile;
                  oldest = old.refreshTick;
               }

               if (background == null && tile.grid != LodGrid.ADAPTIVE && old.sourceLevel > 0 && old.mesh != null) {
                  background = tile;
               }
            }
         }
      }

      VoxyTerrain.Tile dirty = null;

      for (VoxyTerrain.Tile tilex : this.dirtyTiles) {
         if (!this.processing.containsKey(tilex)) {
            dirty = tilex;
            break;
         }
      }

      VoxyTerrain.Tile coverage = null;

      for (int i = 0; i <= 4; i++) {
         VoxyTerrain.Tile tilexx = missing[Math.floorMod(this.coverageBand - i, 5)];
         if (tilexx != null) {
            coverage = tilexx;
            break;
         }
      }

      int slot = this.dispatch & 7;

      VoxyTerrain.Tile next = switch (slot) {
         case 1, 5 -> coverage;
         default -> upgrade != null ? upgrade : nearby;
         case 3 -> dirty;
         case 7 -> (this.dispatch & 8) != 0 && background != null ? background : retry;
      };
      if (next == null) {
         next = upgrade;
      }

      if (next == null) {
         next = nearby;
      }

      if (next == null) {
         next = coverage;
      }

      if (next == null) {
         next = dirty;
      }

      if (next == null) {
         next = retry;
      }

      if (next == null) {
         next = background;
      }

      if (next == null) {
         return null;
      } else {
         if (next == coverage) {
            this.coverageBand = coverage.level - 1;
         }

         return new VoxyTerrain.Choice(next, next == background);
      }
   }

   private void start(WorldEngine engine, ClientLevel level, VoxyTerrain.Tile tile, int source, int generationLevel, boolean seedGen) {
      long version = ++this.revision;
      long issuedEpoch = this.epoch;
      int issued = this.tick;
      int minY = level.getMinY();
      int maxY = minY + level.getHeight();
      RegistryAccess registries = level.registryAccess();
      VoxyTerrain.Result prior = this.cache.get(tile);
      engine.acquireRef();
      this.processing.put(tile, CompletableFuture.supplyAsync(() -> {
         VoxyTerrain.Built var17;
         try {
            VoxyMesh mesher = new VoxyMesh(engine, registries, minY, maxY, seedGen);
            SectionSnapshot mesh = mesher.build(tile, version, source, generationLevel);
            if (prior != null && sameGeometry(prior.mesh, mesh)) {
               mesh = prior.mesh;
            }

            int retry = mesher.incomplete() ? issued + (mesh == null ? 80 : 200) : Integer.MAX_VALUE;
            var17 = new VoxyTerrain.Built(issuedEpoch, new VoxyTerrain.Result(mesh, retry, source, generationLevel), mesher.detailRequests());
         } finally {
            engine.releaseRef();
         }

         return var17;
      }, this.worker));
   }

   private static boolean sameGeometry(SectionSnapshot previous, SectionSnapshot fresh) {
      return previous != null
         && fresh != null
         && previous.minY() == fresh.minY()
         && ((DhPackedSourceQuads)previous.quads()).sameRtGeometry((DhPackedSourceQuads)fresh.quads());
   }

   private void markChangedTiles() {
      long[] changes;
      synchronized (this.changedSections) {
         if (this.changesOverflowed) {
            this.dirtyTiles.addAll(this.cache.keySet());

            for (VoxyTerrain.Tile tile : this.processing.keySet()) {
               if (this.wanted.contains(tile)) {
                  this.dirtyTiles.add(tile);
               }
            }

            this.changesOverflowed = false;
            this.changedSections.clear();
            return;
         }

         if (this.changedSections.isEmpty()) {
            return;
         }

         changes = this.changedSections.toLongArray();
         this.changedSections.clear();
      }

      int rootWidth = 512;

      for (long key : changes) {
         int width = 32 << WorldEngine.getLevel(key);
         int minX = WorldEngine.getX(key) * width - 16;
         int minZ = WorldEngine.getZ(key) * width - 16;
         int maxX = minX + width + 31;
         int maxZ = minZ + width + 31;
         int rootX = Math.floorDiv(minX, rootWidth) * rootWidth;
         int rootZ = Math.floorDiv(minZ, rootWidth) * rootWidth;

         for (int z = rootZ; z <= maxZ; z += rootWidth) {
            for (int x = rootX; x <= maxX; x += rootWidth) {
               List<VoxyTerrain.Tile> pages = this.pagesByRoot.get(rootKey(x, z));
               if (pages != null) {
                  for (VoxyTerrain.Tile tilex : pages) {
                     if (tilex.minX() <= maxX && tilex.minZ() <= maxZ && tilex.minX() + tilex.width() > minX && tilex.minZ() + tilex.width() > minZ) {
                        this.dirtyTiles.add(tilex);
                     }
                  }
               }
            }
         }
      }
   }

   private void publish() {
      Set<Long> retained = Set.of();
      if (!this.detailHandoff.isEmpty()) {
         HashSet<Long> loading = new HashSet<>();

         for (VoxyTerrain.Tile tile : this.desired) {
            if (!this.cache.containsKey(tile)) {
               loading.add(rootKey(tile.minX(), tile.minZ()));
            }
         }

         this.detailHandoff = this.detailHandoff.stream().filter(mesh -> loading.contains(rootKey(mesh.minBlockX(), mesh.minBlockZ()))).toList();
         retained = new HashSet<>();

         for (SectionSnapshot mesh : this.detailHandoff) {
            retained.add(rootKey(mesh.minBlockX(), mesh.minBlockZ()));
         }
      }

      ArrayList<SectionSnapshot> ready = new ArrayList<>(this.detailHandoff);

      for (VoxyTerrain.Tile tilex : this.desired) {
         VoxyTerrain.Result result = this.cache.get(tilex);
         if (result != null && result.mesh != null && (retained.isEmpty() || !retained.contains(rootKey(tilex.minX(), tilex.minZ())))) {
            ready.add(result.mesh);
         }
      }

      this.visible = List.copyOf(ready);
   }

   private static long rootKey(int x, int z) {
      int shift = 9;
      return (long)(x >> shift) << 32 | Integer.toUnsignedLong(z >> shift);
   }

   private boolean collect() {
      boolean changed = false;
      Iterator<Entry<VoxyTerrain.Tile, CompletableFuture<VoxyTerrain.Built>>> iterator = this.processing.entrySet().iterator();

      while (iterator.hasNext()) {
         Entry<VoxyTerrain.Tile, CompletableFuture<VoxyTerrain.Built>> job = iterator.next();
         if (job.getValue().isDone()) {
            VoxyTerrain.Tile tile = job.getKey();

            try {
               VoxyTerrain.Built built = job.getValue().join();
               if (built.epoch == this.epoch && this.wanted.contains(tile)) {
                  VoxyTerrain.Result prior = this.cache.get(tile);
                  VoxyTerrain.Result result = built.result;
                  this.cache.put(tile, result);
                  changed |= prior == null || prior.mesh != result.mesh;
                  this.requestRefinement(built.detailRequests);
               }
            } catch (CompletionException var11) {
               if (this.wanted.contains(tile)) {
                  this.dirtyTiles.add(tile);
               }

               if (!this.warned) {
                  this.warned = true;
                  LOGGER.warn("Could not convert Voxy terrain for Caustica", var11.getCause());
               }
            } finally {
               iterator.remove();
            }
         }
      }

      return changed;
   }

   private void requestRefinement(long[] sections) {
      if (sections.length != 0 && SeedGenDetail.active(this.world)) {
         this.requestedDetail.long2IntEntrySet().removeIf(entry -> this.tick - entry.getIntValue() >= 200);

         for (long section : sections) {
            if (!this.requestedDetail.containsKey(section)) {
               SeedGenDetail.request(section);
               this.requestedDetail.put(section, this.tick);
            }
         }
      }
   }

   private static List<VoxyTerrain.Tile> select(VoxyTerrain.View view) {
      if (view.grid != LodGrid.ADAPTIVE) {
         int level = view.grid.pageLevel();
         int radius = Math.min(view.radius, 12 * (32 << level));
         ArrayList<VoxyTerrain.Tile> pages = pages(view, radius, level);
         pages.sort(Comparator.comparingInt(view::distance));
         return pages;
      } else {
         ArrayList<VoxyTerrain.Tile> roots = pages(view, view.radius, 4);
         roots.sort(Comparator.comparingInt(view::distance));
         LinkedHashSet<VoxyTerrain.Tile> selected = new LinkedHashSet<>(roots.subList(0, Math.min(roots.size(), 384)));
         PriorityQueue<VoxyTerrain.Tile> splits = new PriorityQueue<>(
            Comparator.<VoxyTerrain.Tile>comparingDouble(tile -> view.distance(tile) / view.splitDistance(tile))
               .thenComparing(Comparator.comparingInt(VoxyTerrain.Tile::level).reversed())
         );

         for (VoxyTerrain.Tile tile : selected) {
            if (view.distance(tile) < view.splitDistance(tile)) {
               splits.add(tile);
            }
         }

         while (!splits.isEmpty() && selected.size() + 3 <= 768) {
            VoxyTerrain.Tile tilex = splits.remove();
            selected.remove(tilex);

            for (int dz = 0; dz < 2; dz++) {
               for (int dx = 0; dx < 2; dx++) {
                  VoxyTerrain.Tile child = new VoxyTerrain.Tile(tilex.level - 1, tilex.x * 2 + dx, tilex.z * 2 + dz);
                  selected.add(child);
                  if (child.level > 0 && view.distance(child) < view.splitDistance(child)) {
                     splits.add(child);
                  }
               }
            }
         }

         ArrayList<VoxyTerrain.Tile> result = new ArrayList<>(selected);
         result.sort(Comparator.comparingInt(view::distance));
         return result;
      }
   }

   private static ArrayList<VoxyTerrain.Tile> pages(VoxyTerrain.View view, int radius, int level) {
      int width = 32 << level;
      ArrayList<VoxyTerrain.Tile> result = new ArrayList<>();

      for (int z = Math.floorDiv(view.z - radius, width); z <= Math.floorDiv(view.z + radius, width); z++) {
         for (int x = Math.floorDiv(view.x - radius, width); x <= Math.floorDiv(view.x + radius, width); x++) {
            result.add(new VoxyTerrain.Tile(level, x, z, view.grid));
         }
      }

      return result;
   }

   private record Built(long epoch, VoxyTerrain.Result result, long[] detailRequests) {
   }

   private record Choice(VoxyTerrain.Tile tile, boolean refineFully) {
   }

   private record Result(SectionSnapshot mesh, int refreshTick, int sourceLevel, int generationLevel) {
   }

   record Tile(int level, int x, int z, LodGrid grid) {
      Tile(int level, int x, int z) {
         this(level, x, z, LodGrid.ADAPTIVE);
      }

      int width() {
         return 32 << this.level;
      }

      int minX() {
         return this.x * this.width();
      }

      int minZ() {
         return this.z * this.width();
      }

      VoxyTerrain.Tile parent() {
         return new VoxyTerrain.Tile(this.level + 1, this.x >> 1, this.z >> 1);
      }

      long key() {
         return -3458764513820540928L | (long)this.level << 56 | (long)this.grid.ordinal() << 54 | (this.x & 134217727L) << 27 | this.z & 134217727L;
      }

      int distance(int bx, int bz) {
         int dx = Math.max(this.minX() - bx, bx - (this.minX() + this.width() - 1));
         int dz = Math.max(this.minZ() - bz, bz - (this.minZ() + this.width() - 1));
         return Math.max(0, Math.max(dx, dz));
      }
   }

   private record View(int x, int z, int near, int radius, double detail, LodGrid grid) {
      double splitDistance(VoxyTerrain.Tile tile) {
         double margin = Math.max(64, tile.width() * 2 - this.near);
         return this.near + margin * this.detail;
      }

      int distance(VoxyTerrain.Tile tile) {
         return tile.distance(this.x, this.z);
      }

      int sourceLevel(VoxyTerrain.Tile tile) {
         if (this.grid == LodGrid.ADAPTIVE) {
            return tile.level;
         } else {
            int distance = this.distance(tile);
            if (distance <= this.near + 256) {
               return 0;
            } else {
               return distance <= this.near + 512 ? 1 : Integer.numberOfTrailingZeros(this.grid.blocks());
            }
         }
      }
   }
}
