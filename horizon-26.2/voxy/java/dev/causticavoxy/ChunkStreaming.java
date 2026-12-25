package dev.causticavoxy;

import dev.causticavoxy.mixin.QueuedClientPacket;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.Future.State;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;
import org.slf4j.LoggerFactory;

public final class ChunkStreaming {
   public static final ChunkStreaming INSTANCE = new ChunkStreaming();
   private static final int LOOKAHEAD = 8;
   private static final long APPLY_BUDGET_NS = 1500000L;
   private final ThreadPoolExecutor workers = (ThreadPoolExecutor)Executors.newFixedThreadPool(2, job -> {
      Thread thread = new Thread(job, "Caustica chunk preparation");
      thread.setDaemon(true);
      thread.setPriority(4);
      return thread;
   });
   private ClientLevel world;
   private volatile ChunkStreaming.Window window;
   private ClientboundLevelChunkPacketData readyData;
   private ChunkStreaming.Prepared ready;
   private boolean warned;
   private long deadline;

   private ChunkStreaming() {
   }

   public void prefetch(ClientPacketListener listener, ClientboundLevelChunkWithLightPacket packet) {
      ChunkStreaming.Window current = this.window;
      if (current != null && current.listener == listener) {
         current.start(packet, false);
      }
   }

   public void selectWorld(ClientLevel level) {
      if (this.world != level) {
         ChunkStreaming.Window previous = this.window;
         this.window = null;
         if (previous != null) {
            for (FutureTask<ChunkStreaming.Prepared> job : previous.jobs.values()) {
               job.cancel(false);
            }

            previous.jobs.clear();
         }

         this.workers.purge();
         this.world = level;
         this.window = level != null && VoxyBridge.streamChunks(level) ? new ChunkStreaming.Window(level) : null;
         this.warned = false;
         this.readyData = null;
         this.ready = null;
      }
   }

   public boolean active(ClientLevel level) {
      return level == this.world && this.window != null;
   }

   public void begin(ClientLevel level) {
      this.selectWorld(level);
      this.readyData = null;
      this.ready = null;
      this.deadline = 0L;
   }

   public boolean yieldBeforeHead(Queue<?> queue) {
      ChunkStreaming.Window current = this.window;
      if (current == null) {
         return false;
      } else if (queue.peek() instanceof QueuedClientPacket head
         && head.chunkStreaming$packet() instanceof ClientboundLevelChunkWithLightPacket packet
         && head.chunkStreaming$listener() instanceof ClientPacketListener listener
         && listener.getLevel() == this.world
         && Minecraft.getInstance().getConnection() == listener) {
         ClientboundLevelChunkPacketData data = packet.getChunkData();
         if (!current.jobs.containsKey(data)) {
            current.start(packet, true);
            int seen = 0;

            for (Object element : queue) {
               if (++seen > 8) {
                  break;
               }

               QueuedClientPacket next = (QueuedClientPacket)element;
               if (next.chunkStreaming$listener() != listener || !(next.chunkStreaming$packet() instanceof ClientboundLevelChunkWithLightPacket chunk)) {
                  break;
               }

               current.start(chunk, false);
            }
         }

         FutureTask<ChunkStreaming.Prepared> job = current.jobs.get(data);
         if (job != null && job.isDone() && (this.deadline == 0L || System.nanoTime() < this.deadline)) {
            current.jobs.remove(data);
            this.readyData = data;
            this.ready = null;
            if (job.state() == State.SUCCESS) {
               this.ready = job.resultNow();
            } else if (job.state() == State.FAILED) {
               Throwable failure = job.exceptionNow();
               if (failure instanceof Error error) {
                  throw error;
               }

               if (!this.warned) {
                  this.warned = true;
                  LoggerFactory.getLogger("Caustica chunk preparation").warn("Using the original chunk reader after a failed preparation", failure);
               }
            }

            if (this.deadline == 0L) {
               this.deadline = System.nanoTime() + 1500000L;
            }

            return false;
         } else {
            return true;
         }
      } else {
         return false;
      }
   }

   static ChunkStreaming.Prepared prepare(ClientboundLevelChunkPacketData data, ChunkPos pos, LevelHeightAccessor bounds, PalettedContainerFactory factory) {
      ProtoChunk staging = new ProtoChunk(pos, UpgradeData.EMPTY, bounds, factory, null);
      FriendlyByteBuf input = data.getReadBuffer();

      ChunkStreaming.Prepared var14;
      try {
         int start = input.readerIndex();

         for (LevelChunkSection section : staging.getSections()) {
            section.read(input);
         }

         staging.initializeLightSources();
         var14 = new ChunkStreaming.Prepared(staging.getSections(), staging.getSkyLightSources(), input.readerIndex() - start);
      } finally {
         input.release();
      }

      return var14;
   }

   public FriendlyByteBuf buffer(ClientboundLevelChunkPacketData data, FriendlyByteBuf original) {
      if (this.readyData == data && this.ready != null) {
         ChunkStreaming.PreparedBuffer result = new ChunkStreaming.PreparedBuffer(original, this.ready);
         this.readyData = null;
         this.ready = null;
         return result;
      } else {
         return original;
      }
   }

   public record Prepared(LevelChunkSection[] sections, ChunkSkyLightSources sky, int bytes) {
   }

   public static final class PreparedBuffer extends FriendlyByteBuf {
      public final ChunkStreaming.Prepared chunk;
      public boolean applied;

      private PreparedBuffer(FriendlyByteBuf original, ChunkStreaming.Prepared chunk) {
         super(original);
         this.chunk = chunk;
      }
   }

   private final class Window {
      final LevelHeightAccessor height;
      final PalettedContainerFactory factory;
      final ClientPacketListener listener;
      final ConcurrentHashMap<ClientboundLevelChunkPacketData, FutureTask<ChunkStreaming.Prepared>> jobs;

      Window(ClientLevel level) {
         Objects.requireNonNull(ChunkStreaming.this);
         super();
         this.jobs = new ConcurrentHashMap<>();
         this.height = LevelHeightAccessor.create(level.getMinY(), level.getHeight());
         this.factory = level.palettedContainerFactory();
         this.listener = Minecraft.getInstance().getConnection();
      }

      void start(ClientboundLevelChunkWithLightPacket packet, boolean head) {
         ClientboundLevelChunkPacketData data = packet.getChunkData();
         if (!this.jobs.containsKey(data) && (head || this.jobs.size() < 16)) {
            ChunkPos pos = new ChunkPos(packet.getX(), packet.getZ());
            FutureTask<ChunkStreaming.Prepared> task = new FutureTask<>(() -> ChunkStreaming.prepare(data, pos, this.height, this.factory));
            if (this.jobs.putIfAbsent(data, task) == null) {
               ChunkStreaming.this.workers.execute(task);
            }
         }
      }
   }
}
