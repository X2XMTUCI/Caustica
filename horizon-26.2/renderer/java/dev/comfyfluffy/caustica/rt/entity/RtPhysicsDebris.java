package dev.comfyfluffy.caustica.rt.entity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import net.diebuddies.physics.IRigidBody;
import net.diebuddies.physics.Mesh;
import net.diebuddies.physics.Model;
import net.diebuddies.physics.PhysicsRenderable;
import net.diebuddies.physics.PhysicsWorld;
import net.diebuddies.physics.PhysicsEntity.Type;
import net.diebuddies.physics.animation.AnimationType;
import net.diebuddies.render.MainRenderer;
import net.diebuddies.util.DoublyLinkedList;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;
import org.joml.Vector3d;
import org.joml.Vector3f;

public final class RtPhysicsDebris {
   private static final List<RtPhysicsDebris.Body> FRAME = new ArrayList<>();
   private static final Map<Mesh, RtPhysicsMesh> MESHES = new WeakHashMap<>();
   private static final Map<Model, RtPhysicsDebris.ModelData> MODELS = new WeakHashMap<>();
   private static final Map<Model, RtPhysicsDebris.Transform> LAST = new WeakHashMap<>();
   private static final Set<Object> TRACED = Collections.newSetFromMap(new IdentityHashMap<>());
   private static final int MAX_BODIES = 192;
   private static int nextId = Integer.MIN_VALUE;

   public static void capture(MainRenderer var0, PhysicsWorld var1, ClientLevel var2) {
      Vector3d var3 = var1.getOffset();
      DoublyLinkedList var4 = var1.getBodies();
      Iterator var5 = var4.iterator();
      int var6 = var4.size();

      for (int var7 = 0; var7 < var6 && FRAME.size() < 192; var7++) {
         IRigidBody var8 = (IRigidBody)var5.next();
         PhysicsRenderable var9 = var8.getEntity();
         if (var9 != null && var9.type == Type.BLOCK && var9.models != null && var9.models.size() == 1) {
            Model var10 = (Model)var9.models.getFirst();
            if (var10.texture != null && var10.mesh != null && !var10.translucent) {
               RtPhysicsDebris.ModelData var11 = MODELS.get(var10);
               if (var11 == null) {
                  RtPhysicsMesh var12 = MESHES.computeIfAbsent(var10.mesh, RtPhysicsMesh::readDebris);
                  if (var12 == null) {
                     continue;
                  }

                  var11 = new RtPhysicsDebris.ModelData(nextId++, var12.withAtlasCoordinates(var10.texture, var10.textureMatrix));
                  MODELS.put(var10, var11);
               }

               var0.setTransformation(var1, var8, var9);
               Matrix4f var22 = new Matrix4f(var9.getRenderTransformation());
               double var13 = var22.m30() + var3.x;
               double var15 = var22.m31() + var3.y;
               double var17 = var22.m32() + var3.z;
               float var19 = var9.getAnimationType() == AnimationType.Vanish ? 1.0F : var9.getDespawnScale(var2);
               if (var22.isFinite() && Float.isFinite(var19) && !(var19 <= 0.0F)) {
                  var22.setTranslation(0.0F, 0.0F, 0.0F).scale(var19);
                  RtPhysicsDebris.Transform var20 = new RtPhysicsDebris.Transform(var22, var13, var15, var17);
                  int var21 = 0xFF000000 | (int)(255.0F * var9.getRed()) << 16 | (int)(255.0F * var9.getGreen()) << 8 | (int)(255.0F * var9.getBlue());
                  FRAME.add(new RtPhysicsDebris.Body(var8, var11.id, var11.mesh, var10.texture.atlasLocation(), var21, var20, LAST.put(var10, var20)));
               }
            }
         }
      }
   }

   static List<RtPhysicsDebris.Body> frame() {
      return FRAME;
   }

   public static void beginFrame() {
      FRAME.clear();
      TRACED.clear();
   }

   static void markTraced(RtPhysicsDebris.Body var0) {
      TRACED.add(var0.identity);
   }

   public static boolean isTraced(Object var0) {
      return TRACED.contains(var0);
   }

   private RtPhysicsDebris() {
   }

   record Body(Object identity, int id, RtPhysicsMesh mesh, Identifier atlas, int tint, RtPhysicsDebris.Transform transform, RtPhysicsDebris.Transform previous) {
   }

   private record ModelData(int id, RtPhysicsMesh mesh) {
   }

   record Transform(Matrix4f pose, double x, double y, double z) {
      float[] relativeTo(int var1, int var2, int var3) {
         return new float[]{
            this.pose.m00(),
            this.pose.m10(),
            this.pose.m20(),
            (float)(this.x - var1),
            this.pose.m01(),
            this.pose.m11(),
            this.pose.m21(),
            (float)(this.y - var2),
            this.pose.m02(),
            this.pose.m12(),
            this.pose.m22(),
            (float)(this.z - var3)
         };
      }

      float[] displacementFrom(RtPhysicsDebris.Transform var1, float[] var2) {
         if (var1 == null) {
            return null;
         } else {
            float[] var3 = new float[var2.length / 3 * 4];
            Vector3f var4 = new Vector3f();
            Vector3f var5 = new Vector3f();
            float var6 = (float)(this.x - var1.x);
            float var7 = (float)(this.y - var1.y);
            float var8 = (float)(this.z - var1.z);

            for (int var9 = 0; var9 < var2.length / 3; var9++) {
               int var10 = var9 * 3;
               int var11 = var9 * 4;
               this.pose.transformDirection(var2[var10], var2[var10 + 1], var2[var10 + 2], var4);
               var1.pose.transformDirection(var2[var10], var2[var10 + 1], var2[var10 + 2], var5);
               var3[var11] = var4.x - var5.x + var6;
               var3[var11 + 1] = var4.y - var5.y + var7;
               var3[var11 + 2] = var4.z - var5.z + var8;
            }

            return var3;
         }
      }
   }
}
