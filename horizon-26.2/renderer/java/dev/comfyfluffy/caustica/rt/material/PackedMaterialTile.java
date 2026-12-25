package dev.comfyfluffy.caustica.rt.material;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.List;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

final class PackedMaterialTile {
   final int width;
   final int height;
   final int levels;
   private final byte[] bytes;
   private final int hash;
   final boolean hasEmission;

   InputStream open() {
      return new InflaterInputStream(new ByteArrayInputStream(this.bytes));
   }

   @Override
   public int hashCode() {
      return this.hash;
   }

   PackedMaterialTile(List<RtMaterialTextureData.Level> var1) {
      if (var1.isEmpty()) {
         throw new IllegalArgumentException("Empty material tile");
      } else {
         boolean var2 = isUniform(var1);
         this.hasEmission = ((RtMaterialTextureData.Level)var1.getFirst()).emission() != null;
         this.width = var2 ? 1 : ((RtMaterialTextureData.Level)var1.getFirst()).width();
         this.height = var2 ? 1 : ((RtMaterialTextureData.Level)var1.getFirst()).height();
         this.levels = var1.size();
         ByteArrayOutputStream var3 = new ByteArrayOutputStream();

         try (DeflaterOutputStream var4 = new DeflaterOutputStream(var3)) {
            for (RtMaterialTextureData.Level var6 : var1) {
               write(var4, var6.surface0(), var2);
               write(var4, var6.normalAo(), var2);
               write(var4, var6.surface1(), var2);
               if (this.hasEmission) {
                  write(var4, var6.emission(), var2);
               }
            }
         } catch (IOException var9) {
            throw new UncheckedIOException(var9);
         }

         this.bytes = var3.toByteArray();
         this.hash = 31 * (31 * (31 * this.width + this.height) + this.levels) + Arrays.hashCode(this.bytes);
      }
   }

   @Override
   public boolean equals(Object var1) {
      return var1 instanceof PackedMaterialTile var2
         && this.width == var2.width
         && this.height == var2.height
         && this.levels == var2.levels
         && this.hasEmission == var2.hasEmission
         && Arrays.equals(this.bytes, var2.bytes);
   }

   private static boolean isUniform(List<RtMaterialTextureData.Level> var0) {
      RtMaterialTextureData.Level var1 = (RtMaterialTextureData.Level)var0.getFirst();
      float[][] var2 = new float[][]{var1.surface0(), var1.normalAo(), var1.surface1()};

      for (RtMaterialTextureData.Level var4 : var0) {
         float[][] var5 = new float[][]{var4.surface0(), var4.normalAo(), var4.surface1()};

         for (int var6 = 0; var6 < 3; var6++) {
            for (int var7 = 0; var7 < var5[var6].length; var7++) {
               if (RtMaterialTextureData.unorm8(var5[var6][var7]) != RtMaterialTextureData.unorm8(var2[var6][var7 % 4])) {
                  return false;
               }
            }
         }

         if (var4.emission() != null) {
            for (int var8 = 0; var8 < var4.emission().length; var8++) {
               if (RtMaterialTextureData.unorm8(var4.emission()[var8]) != RtMaterialTextureData.unorm8(var1.emission()[var8 % 4])) {
                  return false;
               }
            }
         }
      }

      return true;
   }

   private static void write(OutputStream var0, float[] var1, boolean var2) throws IOException {
      byte[] var3 = new byte[var2 ? 4 : var1.length];

      for (int var4 = 0; var4 < var3.length; var4++) {
         var3[var4] = (byte)RtMaterialTextureData.unorm8(var1[var4]);
      }

      var0.write(var3);
   }
}
