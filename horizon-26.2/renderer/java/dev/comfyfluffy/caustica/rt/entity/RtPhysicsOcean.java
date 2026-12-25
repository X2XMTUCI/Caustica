package dev.comfyfluffy.caustica.rt.entity;

import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.diebuddies.config.ConfigClient;
import net.diebuddies.opengl.RawMesh;
import net.diebuddies.physics.PhysicsWorld;
import net.diebuddies.physics.ocean.OceanMesh;
import net.diebuddies.physics.ocean.OceanWorld;
import net.diebuddies.render.fft.FftOceanCpuSampler;
import org.joml.Matrix4d;
import org.joml.Vector3d;

public final class RtPhysicsOcean {
   private static final int VERTEX_STRIDE = 32;
   private static final int MAX_VERTICES_PER_FRAME = 24576;
   private static final Map<OceanMesh, RtPhysicsOcean.Source> SOURCES = Collections.synchronizedMap(new WeakHashMap<>());
   private static final Map<RtPhysicsOcean.Source, RtPhysicsOcean.Cached> CACHE = new WeakHashMap<>();
   private static final List<RtPhysicsOcean.Surface> FRAME = new ArrayList<>();
   private static final AtomicInteger NEXT_ID = new AtomicInteger(-1000000000);
   private static long fftSnapshot;
   private static boolean fftReady;

   public static void stage(OceanMesh var0) {
      if (var0.mesh != null && var0.transformation != null) {
         RawMesh var1 = var0.mesh;
         if (var1.data != null && var1.indexData != null && var1.data.capacity() % 32 == 0 && var1.indexData.capacity() % 6 == 0) {
            int var2 = var1.data.capacity() / 32;
            if (var2 != 0 && var2 <= 65536) {
               ByteBuffer var3 = var1.data.duplicate().clear().order(ByteOrder.nativeOrder());
               ShortBuffer var4 = var1.indexData.duplicate().clear().order(ByteOrder.nativeOrder()).asShortBuffer();
               float[] var5 = new float[var2 * 3];
               float[] var6 = new float[var2];
               float[] var7 = new float[var2 * 2];
               int[] var8 = new int[var4.remaining()];

               for (int var9 = 0; var9 < var8.length; var9++) {
                  var8[var9] = Short.toUnsignedInt(var4.get());
                  if (var8[var9] >= var2) {
                     return;
                  }
               }

               for (int var13 = 0; var13 < var2; var13++) {
                  int var10 = var13 * 32;

                  for (int var11 = 0; var11 < 3; var11++) {
                     float var12 = var3.getFloat(var10 + var11 * 4);
                     if (!Float.isFinite(var12)) {
                        return;
                     }

                     var5[var13 * 3 + var11] = var12;
                  }

                  var7[var13 * 2] = var3.getFloat(var10 + 16);
                  var7[var13 * 2 + 1] = var3.getFloat(var10 + 20);
                  var6[var13] = var3.getFloat(var10 + 28);
               }

               Matrix4d var14 = var0.transformation;
               SOURCES.put(var0, new RtPhysicsOcean.Source(NEXT_ID.getAndIncrement(), var14.m30(), var14.m31(), var14.m32(), var5, var6, var7, var8));
            }
         }
      }
   }

   public static void capture(PhysicsWorld var0, double var1, double var3) {
      OceanWorld var5 = var0.getOceanWorld();
      if (ConfigClient.areOceanPhysicsEnabled() && var5 != null) {
         ArrayList<Source> var6 = new ArrayList<>();
         ObjectIterator var7 = var5.getOceanMeshes().values().iterator();

         while (var7.hasNext()) {
            OceanMesh var8 = (OceanMesh)var7.next();
            RtPhysicsOcean.Source var9 = SOURCES.get(var8);
            if (var9 != null) {
               var6.add(var9);
            }
         }

         var6.sort(Comparator.comparingDouble(var4 -> var4.distanceSquared(var1, var3)));
         int var16 = 24576;

         for (RtPhysicsOcean.Source var18 : var6) {
            if (var18.waviness.length <= var16) {
               long var10 = var5.isFftOceanEnabled() && fftReady ? fftSnapshot : -1L - Integer.toUnsignedLong(Float.floatToIntBits(var5.getOceanTime()));
               RtPhysicsOcean.Cached var12 = CACHE.get(var18);
               boolean var13 = var12 != null && var12.version == var10;
               RtPhysicsMesh var14 = var13 ? var12.mesh : displace(var5, var18);
               float[] var15 = var12 != null && !var13 ? displacement(var12.mesh.positions(), var14.positions()) : null;
               FRAME.add(new RtPhysicsOcean.Surface(var18.id, var18.x, var18.y, var18.z, var14, var15, var13));
               if (!var13) {
                  CACHE.put(var18, new RtPhysicsOcean.Cached(var10, var14));
               }

               var16 -= var18.waviness.length;
               if (var16 == 0) {
                  break;
               }
            }
         }
      }
   }

   private static RtPhysicsMesh displace(OceanWorld var0, RtPhysicsOcean.Source var1) {
      float[] var2 = (float[])var1.base.clone();
      Vector3d var3 = new Vector3d();
      boolean var4 = var0.isFftOceanEnabled();

      for (int var5 = 0; var5 < var1.waviness.length; var5++) {
         int var6 = var5 * 3;
         double var7 = var1.x + var2[var6];
         double var9 = var1.y + var2[var6 + 1];
         double var11 = var1.z + var2[var6 + 2];
         float var13 = var1.waviness[var5];
         if (Float.isFinite(var13) && !(var13 <= 0.0F)) {
            if (var4) {
               FftOceanCpuSampler.sample(
                  ConfigClient.fftOcean,
                  var0.getFftTime() * ConfigClient.fftOcean.timeScale,
                  var7,
                  var11,
                  var0.getWaveAnchorX(),
                  var0.getWaveAnchorZ(),
                  var13,
                  var0.getFftWeatherAmplitudeScale(),
                  var3
               );
               var2[var6 + 1] = var2[var6 + 1] + (float)var3.y;
            } else {
               var2[var6 + 1] = var2[var6 + 1] + (float)var0.calculateYOffset(var7, var9, var11);
            }
         }
      }

      return new RtPhysicsMesh(var2, var1.uv, new float[var2.length], var1.indices);
   }

   private static float[] displacement(float[] var0, float[] var1) {
      float[] var2 = new float[var1.length / 3 * 4];

      for (int var3 = 0; var3 < var1.length / 3; var3++) {
         var2[var3 * 4 + 1] = var1[var3 * 3 + 1] - var0[var3 * 3 + 1];
      }

      return var2;
   }

   public static void nextFftSnapshot() {
      fftReady = true;
      fftSnapshot++;
   }

   public static void clearFftSnapshot() {
      fftReady = false;
      fftSnapshot++;
   }

   public static void beginFrame() {
      FRAME.clear();
   }

   static List<RtPhysicsOcean.Surface> frame() {
      return FRAME;
   }

   private RtPhysicsOcean() {
   }

   private record Cached(long version, RtPhysicsMesh mesh) {
   }

   private record Source(int id, double x, double y, double z, float[] base, float[] waviness, float[] uv, int[] indices) {
      double distanceSquared(double var1, double var3) {
         double var5 = this.x - var1;
         double var7 = this.z - var3;
         return var5 * var5 + var7 * var7;
      }
   }

   record Surface(int id, double x, double y, double z, RtPhysicsMesh mesh, float[] displacement, boolean unchanged) {
   }
}
