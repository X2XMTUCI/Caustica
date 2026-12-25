package dev.comfyfluffy.caustica.rt.entity;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.diebuddies.physics.Mesh;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.joml.Matrix4fc;
import org.joml.Vector2f;
import org.joml.Vector3f;

public record RtPhysicsMesh(float[] positions, float[] uv, float[] normals, int[] indices) {
   private static final int SNOW_POSITION_BYTES = 12;
   private static final int SNOW_NORMAL_OFFSET = 16;

   public static RtPhysicsMesh readSnow(ByteBuffer var0, ByteBuffer var1, int var2, int var3, float var4) {
      if (var2 > 0 && var2 <= 200000 && var3 > 0 && var3 <= 600000 && var3 % 3 == 0 && Float.isFinite(var4) && !(var4 <= 0.0F)) {
         int var5 = var0.capacity() / var2;
         if ((var5 == 20 || var5 == 24) && var0.capacity() == var2 * var5 && var1.capacity() == var3 * 4) {
            ByteBuffer var6 = var0.duplicate().clear().order(ByteOrder.nativeOrder());
            float[] var7 = new float[var2 * 3];
            float[] var8 = new float[var7.length];
            int[] var9 = new int[var3];
            var1.duplicate().clear().order(ByteOrder.nativeOrder()).asIntBuffer().get(var9);

            for (int var13 : var9) {
               if (var13 < 0 || var13 >= var2) {
                  return null;
               }
            }

            for (int var15 = 0; var15 < var2; var15++) {
               int var16 = var15 * var5;
               int var17 = var6.getInt(var16 + 16);

               for (int var18 = 0; var18 < 3; var18++) {
                  float var14 = var6.getFloat(var16 + var18 * 4) * var4;
                  if (!Float.isFinite(var14)) {
                     return null;
                  }

                  var7[var15 * 3 + var18] = var14;
                  var8[var15 * 3 + var18] = (byte)(var17 >> var18 * 8) / 127.0F;
               }
            }

            return new RtPhysicsMesh(var7, new float[var2 * 2], var8, var9);
         } else {
            return null;
         }
      } else {
         return null;
      }
   }

   static RtPhysicsMesh readDebris(Mesh var0) {
      if (var0.positions != null && var0.indices != null) {
         int var1 = var0.positions.size();
         int var2 = var0.indices.size();
         if (var1 > 0 && var1 <= 16384 && var2 > 0 && var2 % 3 == 0 && var2 <= 49152) {
            int[] var3 = var0.indices.toIntArray();

            for (int var7 : var3) {
               if (var7 < 0 || var7 >= var1) {
                  return null;
               }
            }

            float[] var10 = new float[var1 * 3];
            float[] var11 = new float[var1 * 2];
            float[] var12 = new float[var10.length];

            for (int var13 = 0; var13 < var1; var13++) {
               Vector3f var8 = (Vector3f)var0.positions.get(var13);
               if (!var8.isFinite()) {
                  return null;
               }

               var10[var13 * 3] = var8.x;
               var10[var13 * 3 + 1] = var8.y;
               var10[var13 * 3 + 2] = var8.z;
               if (var0.normals != null && var13 < var0.normals.size() && ((Vector3f)var0.normals.get(var13)).isFinite()) {
                  Vector3f var9 = (Vector3f)var0.normals.get(var13);
                  var12[var13 * 3] = var9.x;
                  var12[var13 * 3 + 1] = var9.y;
                  var12[var13 * 3 + 2] = var9.z;
               }

               if (var0.uvs != null && var13 < var0.uvs.size() && ((Vector2f)var0.uvs.get(var13)).isFinite()) {
                  Vector2f var14 = (Vector2f)var0.uvs.get(var13);
                  var11[var13 * 2] = var14.x;
                  var11[var13 * 2 + 1] = var14.y;
               } else {
                  var11[var13 * 2] = 0.5F;
                  var11[var13 * 2 + 1] = 0.5F;
               }
            }

            return new RtPhysicsMesh(var10, var11, var12, var3);
         } else {
            return null;
         }
      } else {
         return null;
      }
   }

   RtPhysicsMesh withAtlasCoordinates(TextureAtlasSprite var1, Matrix4fc var2) {
      float[] var3 = new float[this.uv.length];

      for (byte var4 = 0; var4 < this.uv.length; var4 += 2) {
         float var5 = Math.clamp(this.uv[var4], 0.0F, 1.0F);
         float var6 = Math.clamp(this.uv[var4 + 1], 0.0F, 1.0F);
         var3[var4] = var2 == null ? var1.getU(var5) : var2.m00() * var5 + var2.m10() * var6 + var2.m30();
         var3[var4 + 1] = var2 == null ? var1.getV(var6) : var2.m01() * var5 + var2.m11() * var6 + var2.m31();
      }

      return new RtPhysicsMesh(this.positions, var3, this.normals, this.indices);
   }

   void appendTo(RtEntityCapture var1, int var2, int var3, int var4, int var5) {
      int var6 = var1.verts.size() / 3;
      var1.verts.addElements(var1.verts.size(), this.positions);
      var1.uvList.addElements(var1.uvList.size(), this.uv);
      Vector3f var7 = new Vector3f();
      Vector3f var8 = new Vector3f();
      float var9 = (var5 >>> 16 & 0xFF) / 255.0F;
      float var10 = (var5 >>> 8 & 0xFF) / 255.0F;
      float var11 = (var5 & 0xFF) / 255.0F;

      for (byte var12 = 0; var12 < this.indices.length; var12 += 3) {
         int var13 = this.indices[var12];
         int var14 = this.indices[var12 + 1];
         int var15 = this.indices[var12 + 2];
         if (var13 != var14 && var13 != var15 && var14 != var15) {
            int var16 = var13 * 3;
            int var17 = var14 * 3;
            int var18 = var15 * 3;
            var7.set(
               this.normals[var16] + this.normals[var17] + this.normals[var18],
               this.normals[var16 + 1] + this.normals[var17 + 1] + this.normals[var18 + 1],
               this.normals[var16 + 2] + this.normals[var17 + 2] + this.normals[var18 + 2]
            );
            if (var7.lengthSquared() < 1.0E-8F) {
               var7.set(
                     this.positions[var17] - this.positions[var16],
                     this.positions[var17 + 1] - this.positions[var16 + 1],
                     this.positions[var17 + 2] - this.positions[var16 + 2]
                  )
                  .cross(
                     var8.set(
                        this.positions[var18] - this.positions[var16],
                        this.positions[var18 + 1] - this.positions[var16 + 1],
                        this.positions[var18 + 2] - this.positions[var16 + 2]
                     )
                  );
            }

            if (!(var7.lengthSquared() < 1.0E-8F)) {
               var7.normalize();
               var1.idx.add(var6 + var13);
               var1.idx.add(var6 + var14);
               var1.idx.add(var6 + var15);
               var1.prim.add(var7.x);
               var1.prim.add(var7.y);
               var1.prim.add(var7.z);
               var1.prim.add(0.0F);
               var1.prim.add(var9);
               var1.prim.add(var10);
               var1.prim.add(var11);
               var1.prim.add(var2);
               var1.prim.add(Float.intBitsToFloat(var3));
               var1.prim.add(0.0F);
               var1.prim.add(0.0F);
               var1.prim.add(0.0F);
               var1.alphaBuckets.add(var4);
            }
         }
      }
   }
}
