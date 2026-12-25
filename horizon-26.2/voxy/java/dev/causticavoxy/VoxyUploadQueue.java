package dev.causticavoxy;

import dev.comfyfluffy.caustica.client.DhLodCapture.SectionSnapshot;
import dev.comfyfluffy.caustica.rt.entity.DhPackedQuads;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.nio.ByteBuffer;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Future.State;
import net.minecraft.client.multiplayer.ClientLevel;

public final class VoxyUploadQueue {
   private static final int MAX_PENDING = 8;
   private static final int BUFFER_BUDGET = 16777216;
   public static final VoxyUploadQueue INSTANCE = new VoxyUploadQueue();
   private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), job -> {
      Thread thread = new Thread(job, "Caustica Voxy upload preparation");
      thread.setDaemon(true);
      thread.setPriority(4);
      return thread;
   });
   private final Long2ObjectOpenHashMap<VoxyUploadQueue.Entry> pending = new Long2ObjectOpenHashMap();
   private long reserved;
   private long frame;
   private ClientLevel world;

   private VoxyUploadQueue() {
   }

   static byte[] pack(SectionSnapshot section, int size) {
      byte[] bytes = new byte[size];
      DhPackedQuads.write(ByteBuffer.wrap(bytes), section);
      return bytes;
   }

   public void begin(ClientLevel level, long frameNumber) {
      this.frame = frameNumber;
      ObjectIterator<VoxyUploadQueue.Entry> it = this.pending.values().iterator();

      while (it.hasNext()) {
         VoxyUploadQueue.Entry entry = (VoxyUploadQueue.Entry)it.next();
         if (this.world != level || entry.offered || this.frame - entry.lastSeen > 8L) {
            this.discard(entry);
            it.remove();
         }
      }

      this.world = level;
   }

   private void discard(VoxyUploadQueue.Entry entry) {
      entry.task.cancel(false);
      this.worker.remove(entry.task);
      this.reserved = this.reserved - entry.size;
   }

   public boolean ready(SectionSnapshot section) {
      long key = section.pos();
      VoxyUploadQueue.Entry entry = (VoxyUploadQueue.Entry)this.pending.get(key);
      if (entry != null && entry.section != section) {
         this.discard(entry);
         this.pending.remove(key);
         entry = null;
      }

      if (entry == null) {
         if (this.pending.size() >= 8) {
            return false;
         }

         int size = Math.toIntExact(DhPackedQuads.bytes(section.quads().size()));
         if (this.reserved + size > 16777216L && (size <= 16777216 || this.reserved > 16777216L)) {
            return false;
         }

         entry = new VoxyUploadQueue.Entry(section, size);
         this.pending.put(key, entry);
         this.reserved += size;
         this.worker.execute(entry.task);
      }

      entry.lastSeen = this.frame;
      entry.offered = entry.task.isDone();
      return entry.offered;
   }

   public void upload(ByteBuffer destination, SectionSnapshot section) {
      VoxyUploadQueue.Entry entry = (VoxyUploadQueue.Entry)this.pending.remove(section.pos());
      this.reserved = this.reserved - entry.size;
      if (entry.task.state() == State.FAILED) {
         throw new IllegalStateException("Could not prepare Voxy geometry", entry.task.exceptionNow());
      } else {
         destination.put(0, entry.task.resultNow());
      }
   }

   private static final class Entry {
      final SectionSnapshot section;
      final int size;
      final FutureTask<byte[]> task;
      long lastSeen;
      boolean offered;

      Entry(SectionSnapshot section, int size) {
         this.section = section;
         this.size = size;
         this.task = new FutureTask<>(() -> VoxyUploadQueue.pack(section, size));
      }
   }
}
