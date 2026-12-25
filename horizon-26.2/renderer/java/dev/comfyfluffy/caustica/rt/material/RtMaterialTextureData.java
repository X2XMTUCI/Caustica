package dev.comfyfluffy.caustica.rt.material;

import java.util.ArrayList;
import java.util.List;

final class RtMaterialTextureData {
   static final int CHANNELS = 4;
   private static final float[] SRGB_TO_LINEAR = new float[256];

   static float srgbToLinear(int value8) {
      return SRGB_TO_LINEAR[value8 & 0xFF];
   }

   private RtMaterialTextureData() {
   }

   static List<RtMaterialTextureData.Level> mipChain(RtMaterialTextureData.Level base, int maxLevel) {
      List<RtMaterialTextureData.Level> levels = new ArrayList<>(maxLevel + 1);
      levels.add(base);

      while (levels.size() <= maxLevel) {
         levels.add(reduce(levels.get(levels.size() - 1)));
      }

      return levels;
   }

   static int unorm8(float value) {
      return Math.round(clamp01(value) * 255.0F);
   }

   private static float clamp01(float value) {
      return Math.max(0.0F, Math.min(1.0F, value));
   }

   static {
      for (int i = 0; i < 256; i++) {
         float value = i / 255.0F;
         SRGB_TO_LINEAR[i] = value <= 0.04045F ? value / 12.92F : (float)Math.pow((value + 0.055F) / 1.055F, 2.4F);
      }
   }

   static RtMaterialTextureData.Level reduce(RtMaterialTextureData.Level var0) {
      int var1 = Math.max(1, (var0.width + 1) / 2);
      int var2 = Math.max(1, (var0.height + 1) / 2);
      float[] var3 = new float[var1 * var2 * 4];
      float[] var4 = new float[var3.length];
      float[] var5 = new float[var3.length];
      float[] var6 = var0.emission == null ? null : new float[var3.length];

      for (int var7 = 0; var7 < var2; var7++) {
         for (int var8 = 0; var8 < var1; var8++) {
            float var9 = 0.0F;
            float var10 = 0.0F;
            float var11 = 0.0F;
            float var12 = 0.0F;
            float var13 = 0.0F;
            float var14 = 0.0F;
            float var15 = 0.0F;
            float var16 = 0.0F;
            float var17 = 0.0F;
            float var18 = 0.0F;
            float var19 = 0.0F;
            float var20 = 0.0F;
            float var21 = 0.0F;
            float var22 = 0.0F;
            float var23 = 0.0F;
            float var24 = 0.0F;
            int var25 = 0;

            for (int var26 = 0; var26 < 2; var26++) {
               int var27 = var7 * 2 + var26;
               if (var27 < var0.height) {
                  for (int var28 = 0; var28 < 2; var28++) {
                     int var29 = var8 * 2 + var28;
                     if (var29 < var0.width) {
                        int var30 = (var27 * var0.width + var29) * 4;
                        float var31 = var0.surface0[var30];
                        var9 += var31 * var31;
                        var10 += var0.surface0[var30 + 1];
                        var11 += var0.surface0[var30 + 2];
                        var12 += var0.surface0[var30 + 3];
                        float var32 = var0.normalAo[var30] * 2.0F - 1.0F;
                        float var33 = var0.normalAo[var30 + 1] * 2.0F - 1.0F;
                        float var34 = (float)Math.sqrt(Math.max(0.0F, 1.0F - var32 * var32 - var33 * var33));
                        var13 += var32;
                        var14 += var33;
                        var15 += var34;
                        var16 += var0.normalAo[var30 + 2];
                        var17 += var0.normalAo[var30 + 3];
                        var18 += var0.surface1[var30];
                        var19 += var0.surface1[var30 + 1];
                        var20 += var0.surface1[var30 + 2];
                        var21 += var0.surface1[var30 + 3];
                        if (var6 != null) {
                           var22 += var0.emission[var30 + 1];
                           var23 += var0.emission[var30 + 2];
                           var24 += var0.emission[var30 + 3];
                        }

                        var25++;
                     }
                  }
               }
            }

            float var40 = 1.0F / var25;
            var13 *= var40;
            var14 *= var40;
            var15 *= var40;
            float var41 = (float)Math.sqrt(var13 * var13 + var14 * var14 + var15 * var15);
            if (var41 > 1.0E-6F) {
               var13 /= var41;
               var14 /= var41;
            } else {
               var14 = 0.0F;
               var13 = 0.0F;
            }

            int var42 = (var7 * var1 + var8) * 4;
            var3[var42] = clamp01((float)Math.sqrt(Math.min(1.0F, var9 * var40 + Math.max(0.0F, 1.0F - var41))));
            var3[var42 + 1] = clamp01(var10 * var40);
            var3[var42 + 2] = clamp01(var11 * var40);
            var3[var42 + 3] = clamp01(var12 * var40);
            var4[var42] = clamp01(var13 * 0.5F + 0.5F);
            var4[var42 + 1] = clamp01(var14 * 0.5F + 0.5F);
            var4[var42 + 2] = clamp01(var16 * var40);
            var4[var42 + 3] = clamp01(var17 * var40);
            var5[var42] = clamp01(var18 * var40);
            var5[var42 + 1] = clamp01(var19 * var40);
            var5[var42 + 2] = clamp01(var20 * var40);
            var5[var42 + 3] = clamp01(var21 * var40);
            if (var6 != null) {
               var6[var42 + 1] = var22 * var40;
               var6[var42 + 2] = var23 * var40;
               var6[var42 + 3] = var24 * var40;
            }
         }
      }

      return new RtMaterialTextureData.Level(var1, var2, var3, var4, var5, var6);
   }

   record Level(int width, int height, float[] surface0, float[] normalAo, float[] surface1, float[] emission) {

      Level(int width, int height, float[] surface0, float[] normalAo, float[] surface1) {
         this(width, height, surface0, normalAo, surface1, null);
      }

      Level(int width, int height, float[] surface0, float[] normalAo, float[] surface1, float[] emission) {
         int var7 = Math.multiplyExact(Math.multiplyExact(width, height), 4);
         if (width > 0
            && height > 0
            && surface0.length == var7
            && normalAo.length == var7
            && surface1.length == var7
            && (emission == null || emission.length == var7)) {
            this.width = width;
            this.height = height;
            this.surface0 = surface0;
            this.normalAo = normalAo;
            this.surface1 = surface1;
            this.emission = emission;
         } else {
            throw new IllegalArgumentException("Invalid canonical material level");
         }
      }
   }
}
