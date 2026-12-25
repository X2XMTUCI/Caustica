package dev.comfyfluffy.caustica.rt.entity;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.joml.Vector3i;

public final class RtPhysicsSnow {
   private static final Map<Vector3i, RtPhysicsSnow.Section> SECTIONS = new HashMap<>();
   private static final Map<Object, RtPhysicsSnow.Section> CHUNKS = new IdentityHashMap<>();
   private static final Set<Vector3i> TRACED = new HashSet<>();
   private static Object world;
   private static int nextId = -2;

   public static void put(Object var0, Object var1, Vector3i var2, double var3, double var5, double var7, RtPhysicsMesh var9) {
      if (world != var0) {
         clear(world);
         world = var0;
      }

      Vector3i var10 = new Vector3i(var2);
      RtPhysicsSnow.Section var11 = new RtPhysicsSnow.Section(nextId--, var10, var3, var5, var7, var9);
      SECTIONS.put(var10, var11);
      CHUNKS.put(var1, var11);
   }

   public static void remove(Object var0) {
      RtPhysicsSnow.Section var1 = CHUNKS.remove(var0);
      if (var1 != null) {
         SECTIONS.remove(var1.key, var1);
      }
   }

   public static void clear(Object var0) {
      if (world == var0) {
         world = null;
         SECTIONS.clear();
         CHUNKS.clear();
         TRACED.clear();
      }
   }

   static void beginFrame() {
      TRACED.clear();
   }

   static List<RtPhysicsSnow.Section> nearby(double var0, double var2, double var4) {
      if (SECTIONS.isEmpty()) {
         return List.of();
      } else {
         ArrayList<Section> var6 = new ArrayList<>(SECTIONS.values());
         var6.sort(Comparator.comparingDouble(var6x -> var6x.distanceSquared(var0, var2, var4)));
         return var6;
      }
   }

   static void markTraced(RtPhysicsSnow.Section var0) {
      TRACED.add(var0.key);
   }

   public static boolean isTraced(Vector3i var0) {
      return TRACED.contains(var0);
   }

   private RtPhysicsSnow() {
   }

   record Section(int id, Vector3i key, double x, double y, double z, RtPhysicsMesh mesh) {
      double distanceSquared(double var1, double var3, double var5) {
         double var7 = this.x - var1;
         double var9 = this.y - var3;
         double var11 = this.z - var5;
         return var7 * var7 + var9 * var9 + var11 * var11;
      }
   }
}
