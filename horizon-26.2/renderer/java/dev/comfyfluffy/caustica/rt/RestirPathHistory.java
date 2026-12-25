package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import net.minecraft.client.multiplayer.ClientLevel;

final class RestirPathHistory {
   private static final int RECORD_BYTES = 64;
   private RtBuffer buffer;
   private long halfSize;
   private long submittedFrame = Long.MIN_VALUE;
   private ClientLevel level;
   private int lightCount;
   private boolean allocationFailed;

   boolean prepare(RtContext var1, int var2, int var3) {
      if (this.buffer != null) {
         return true;
      } else if (this.allocationFailed) {
         return false;
      } else {
         this.halfSize = (long)var2 * var3 * 64L;

         try {
            this.buffer = var1.createBuffer(this.halfSize * 2L, 32, false, "ReSTIR PT path history " + var2 + "x" + var3);
            CausticaMod.LOGGER.info("ReSTIR PT path history allocated for {}x{} ({} MiB)", new Object[]{var2, var3, this.halfSize * 2L >> 20});
            return true;
         } catch (RuntimeException var5) {
            this.allocationFailed = true;
            CausticaMod.LOGGER.warn("ReSTIR PT path history unavailable at {}x{}", new Object[]{var2, var3, var5});
            return false;
         }
      }
   }

   long readAddress(long var1, ClientLevel var3, int var4, boolean var5) {
      return !var5 && this.level == var3 && this.lightCount == var4 && this.submittedFrame + 1L == var1 ? this.writeAddress(this.submittedFrame) : 0L;
   }

   long writeAddress(long var1) {
      return this.buffer.deviceAddress + (var1 & 1L) * this.halfSize;
   }

   void submitted(long var1, ClientLevel var3, int var4) {
      this.submittedFrame = var1;
      this.level = var3;
      this.lightCount = var4;
   }

   void destroy() {
      if (this.buffer != null) {
         this.buffer.destroy();
      }

      this.buffer = null;
      this.submittedFrame = Long.MIN_VALUE;
      this.level = null;
      this.allocationFailed = false;
   }
}
