package dev.comfyfluffy.caustica.rt.material;

import com.mojang.blaze3d.platform.NativeImage;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.CausticaConfig.Rt.Material;
import dev.comfyfluffy.caustica.client.LitematicaCompat;
import dev.comfyfluffy.caustica.mixin.SpriteContentsAccessor;
import dev.comfyfluffy.caustica.mixin.TextureAtlasAccessor;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.material.RtEmissionGrid.Builder;
import dev.comfyfluffy.caustica.rt.material.RtEmissionHeuristic.Result;
import dev.comfyfluffy.caustica.rt.material.RtLabPbr.Specular;
import dev.comfyfluffy.caustica.rt.material.RtMaterialDesc.EmissionSummary;
import dev.comfyfluffy.caustica.rt.material.RtMaterialOverrides.Rule;
import dev.comfyfluffy.caustica.rt.material.RtMaterialTextureData.Level;
import dev.comfyfluffy.caustica.rt.pipeline.RtPipeline;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.util.ARGB;

public final class RtBlockMaterials {
   public static final RtBlockMaterials INSTANCE = new RtBlockMaterials();
   private static final int DEFAULT_PAGE_SIZE = 2048;
   private static final int MAX_PAGE_SIZE = 8192;
   private static final int ENTITY_PBR_MAX = 512;
   private static final int GUTTER = 8;
   private static final int MAX_VALID_LOD = 3;
   private static final int PACK_ALIGNMENT = 8;
   private final Map<TextureAtlasSprite, RtBlockMaterials.Entry> entries = new IdentityHashMap<>();
   private final Map<Identifier, RtBlockMaterials.Entry> resourceEntries = new HashMap<>();
   private final Map<TextureAtlasSprite, RtBlockMaterials.Entry[]> animatedFrames = new IdentityHashMap<>();
   private static final long FRAME_PIXEL_BUDGET = 2097152L;
   private final List<RtBlockMaterials.Page> pages = new ArrayList<>();
   private RtBlockMaterials.Entry fallback;
   private boolean loggedFailure;

   private RtBlockMaterials() {
   }

   public void reset() {
      LitematicaCompat.releaseMaterialBindings();
      this.entries.clear();
      this.resourceEntries.clear();
      this.animatedFrames.clear();
      this.fallback = null;

      for (RtBlockMaterials.Page var2 : this.pages) {
         var2.destroy();
      }

      this.pages.clear();
   }

   private static long constantKey(float[] var0) {
      if (var0.length < 4) {
         return -1L;
      } else {
         int var1 = RtMaterialTextureData.unorm8(var0[0]);
         int var2 = RtMaterialTextureData.unorm8(var0[1]);
         int var3 = RtMaterialTextureData.unorm8(var0[2]);
         int var4 = RtMaterialTextureData.unorm8(var0[3]);

         for (byte var5 = 4; var5 < var0.length; var5 += 4) {
            if (RtMaterialTextureData.unorm8(var0[var5]) != var1
               || RtMaterialTextureData.unorm8(var0[var5 + 1]) != var2
               || RtMaterialTextureData.unorm8(var0[var5 + 2]) != var3
               || RtMaterialTextureData.unorm8(var0[var5 + 3]) != var4) {
               return -1L;
            }
         }

         return (long)var1 << 24 | var2 << 16 | var3 << 8 | var4;
      }
   }

   private static byte[] constantTexels(long var0) {
      byte[] var2 = new byte[64];

      for (byte var3 = 0; var3 < var2.length; var3 += 4) {
         var2[var3] = (byte)(var0 >>> 24);
         var2[var3 + 1] = (byte)(var0 >>> 16);
         var2[var3 + 2] = (byte)(var0 >>> 8);
         var2[var3 + 3] = (byte)var0;
      }

      return var2;
   }

   private static void packAppend(List<RtBlockMaterials.LayoutPage> var0, List<RtBlockMaterials.Candidate> var1, int var2) {
      int var3 = var0.size();

      for (RtBlockMaterials.Candidate var5 : var1) {
         boolean var6 = false;

         for (int var7 = var3; var7 < var0.size(); var7++) {
            if (((RtBlockMaterials.LayoutPage)var0.get(var7)).place(var5)) {
               var5.page = var7;
               var6 = true;
               break;
            }
         }

         if (!var6) {
            RtBlockMaterials.LayoutPage var8 = new RtBlockMaterials.LayoutPage(var2, false);
            if (!var8.place(var5)) {
               throw new IllegalStateException("RT material tile does not fit an empty page");
            }

            var5.page = var0.size();
            var0.add(var8);
         }
      }
   }

   private static List<RtBlockMaterials.LayoutPage> pack(List<RtBlockMaterials.Candidate> var0, int var1) {
      ArrayList<LayoutPage> var2 = new ArrayList<>();
      var2.add(new RtBlockMaterials.LayoutPage(var1, true));

      for (RtBlockMaterials.Candidate var4 : var0) {
         boolean var5 = false;

         for (int var6 = 0; var6 < var2.size(); var6++) {
            if (((RtBlockMaterials.LayoutPage)var2.get(var6)).place(var4)) {
               var4.page = var6;
               var5 = true;
               break;
            }
         }

         if (!var5) {
            RtBlockMaterials.LayoutPage var7 = new RtBlockMaterials.LayoutPage(var1, false);
            if (var7.place(var4)) {
               var4.page = var2.size();
               var2.add(var7);
            }
         }
      }

      return var2;
   }

   private static RtMaterialPageTexture[] uploadPage(
      RtContext var0, int var1, int var2, List<byte[]> var3, Map<RtBlockMaterials.PageKey, RtMaterialPageTexture[]> var4
   ) {
      List var5 = MaterialPageCrop.levels(var3, var1, var2);
      return var4.computeIfAbsent(
         new RtBlockMaterials.PageKey(var5),
         var5x -> {
            short var6 = 141;
            RtMaterialPageTexture var7 = new RtMaterialPageTexture(
               var0, var1, var2, MaterialPageBc5.encode(var5, var1, var2, 0), "material channel " + var4.size() + " rg", var6
            );

            try {
               return new RtMaterialPageTexture[]{
                  var7,
                  new RtMaterialPageTexture(var0, var1, var2, MaterialPageBc5.encode(var5, var1, var2, 2), "material channel " + var4.size() + " ba", var6)
               };
            } catch (Throwable var9) {
               var7.destroy();
               throw var9;
            }
         }
      );
   }

   private static void writeHeightBox(byte[] var0, byte[] var1, int var2, int var3, RtBlockMaterials.Candidate var4) {
      int var5 = var4.storageWidth;
      int var6 = var4.storageHeight;

      for (int var7 = 0; var7 <= var6; var7++) {
         int var8 = var4.y + var7;
         if (var8 < var3) {
            int var9 = var4.y + Math.floorMod(var7 - 1, var6);

            for (int var10 = 0; var10 <= var5; var10++) {
               int var11 = var4.x + var10;
               if (var11 < var2) {
                  int var12 = var4.x + Math.floorMod(var10 - 1, var5);
                  int var13 = var1[(var9 * var2 + var12) * 4 + 3] & 255;
                  var0[var8 * var2 + var11] = (byte)(var13 == 0 ? 255 : var13);
               }
            }
         }
      }
   }

   public void bindPages(RtPipeline var1, long var2, long var4) {
      for (RtBlockMaterials.Page var7 : this.pages) {
         var1.setMaterialPage(
            var7.index(),
            var7.surface0().view(),
            var7.normalAo().view(),
            var7.surface1().view(),
            var7.heightBox().view(),
            var7.surface0B().view(),
            var7.normalAoB().view(),
            var7.surface1B().view(),
            var2,
            var4
         );
      }
   }

   public RtBlockMaterials.Entry entry(TextureAtlasSprite var1) {
      return this.entries.getOrDefault(var1, this.fallback);
   }

   public List<RtBlockMaterials.PageImages> pageImages() {
      return this.pages
         .stream()
         .map(
            var0 -> new RtBlockMaterials.PageImages(
               new long[]{
                  var0.surface0.view(), var0.normalAo.view(), var0.surface1.view(), var0.surface0B.view(), var0.normalAoB.view(), var0.surface1B.view()
               },
               var0.surface0.width,
               var0.surface0.height,
               var0.surface0.mipCount
            )
         )
         .toList();
   }

   public Map<TextureAtlasSprite, RtBlockMaterials.Entry> preparedEntries() {
      return Collections.unmodifiableMap(new IdentityHashMap<>(this.entries));
   }

   public Map<TextureAtlasSprite, RtBlockMaterials.Entry[]> preparedAnimatedFrames() {
      IdentityHashMap var1 = new IdentityHashMap();
      this.animatedFrames.forEach((var1x, var2) -> {
         if (Arrays.stream(var2).allMatch(Objects::nonNull)) {
            var1.put(var1x, var2);
         }
      });
      return var1;
   }

   public Map<Identifier, RtBlockMaterials.Entry> preparedResourceEntries() {
      return Collections.unmodifiableMap(new HashMap<>(this.resourceEntries));
   }

   public void destroy() {
      this.reset();
   }

   private RtBlockMaterials.Entry fallbackFor(TextureAtlasSprite var1) {
      return new RtBlockMaterials.Entry(
         0,
         this.fallback.pageIndex(),
         0,
         this.fallback.materialU,
         this.fallback.materialV,
         this.fallback.materialDu,
         this.fallback.materialDv,
         var1.getU0(),
         var1.getV0(),
         inverseExtent(var1.getU1() - var1.getU0()),
         inverseExtent(var1.getV1() - var1.getV0()),
         EmissionSummary.NONE,
         EmissionSummary.NONE,
         null,
         null
      );
   }

   private static RtEmissionGrid emissionGrid(float[] var0, float[] var1, int var2, int var3) {
      Builder var4 = new Builder(var2, var3);

      for (int var5 = 0; var5 < var3; var5++) {
         for (int var6 = 0; var6 < var2; var6++) {
            int var7 = var5 * var2 + var6;
            float var8 = Math.max(0.0F, Math.min(1.0F, var1[var7]));
            int var9 = var7 * 4;
            var4.add(var6, var5, var0[var9] * var8, var0[var9 + 1] * var8, var0[var9 + 2] * var8, var8);
         }
      }

      return var4.build();
   }

   private static boolean heightVaries(NativeImage var0, int var1, int var2, RtBlockMaterials.Candidate var3) {
      int var4 = ARGB.alpha(sample(var0, 0, 0, var1, var2, var3.blockSprite(), var3.frame));

      for (int var5 = 0; var5 < var2; var5++) {
         for (int var6 = 0; var6 < var1; var6++) {
            if (ARGB.alpha(sample(var0, var6, var5, var1, var2, var3.blockSprite(), var3.frame)) != var4) {
               return true;
            }
         }
      }

      return false;
   }

   static List<TextureAtlasSprite> blockSprites() {
      TextureAtlas var0 = (TextureAtlas)Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
      List var1 = ((TextureAtlasAccessor)var0).caustica$sprites();
      return var1 != null ? var1 : List.of();
   }

   private static Map<Identifier, Integer> discoverEntityMaterialResources(List<TextureAtlasSprite> var0, RtMaterialOverrides var1) {
      HashSet<Identifier> var2 = new HashSet<>();

      for (TextureAtlasSprite var4 : var0) {
         if (var4 != null) {
            var2.add(var4.contents().name());
         }
      }

      LinkedHashMap<Identifier, Integer> var13 = new LinkedHashMap<>();
      Map var14 = Minecraft.getInstance()
         .getResourceManager()
         .listResources("textures", var0x -> var0x.getPath().endsWith("_s.png") || var0x.getPath().endsWith("_n.png"));
      ArrayList<Identifier> var5 = new ArrayList<>(var14.keySet());
      var5.sort(Comparator.comparing(Identifier::toString));

      for (Identifier var7 : var5) {
         String var8 = var7.getPath();
         boolean var9 = var8.endsWith("_s.png");
         String var10 = var8.substring(0, var8.length() - 6) + ".png";
         Identifier var11 = Identifier.fromNamespaceAndPath(var7.getNamespace(), var10);
         Identifier var12 = logicalTextureName(var11);
         if (!var2.contains(var12) && resourceExists(var11)) {
            var13.merge(var11, var9 ? 1 : 2, (var0x, var1x) -> var0x | var1x);
         }
      }

      for (Rule var16 : var1.rules()) {
         if (var16.block() == null && !var2.contains(var16.sprite())) {
            Identifier var17 = textureLocation(var16.sprite());
            if (resourceExists(var17)) {
               int var18 = var16.emissionStrength() != null && var16.emissionStrength() > 0.0F ? 8 : 0;
               var13.merge(var17, var18, (var0x, var1x) -> var0x | var1x);
            }
         }
      }

      return var13;
   }

   private static Identifier sibling(Identifier var0, String var1) {
      return Identifier.fromNamespaceAndPath(var0.getNamespace(), "textures/" + var0.getPath() + var1);
   }

   private static Identifier textureLocation(Identifier var0) {
      return Identifier.fromNamespaceAndPath(var0.getNamespace(), "textures/" + var0.getPath() + ".png");
   }

   static Identifier logicalTextureName(Identifier var0) {
      String var1 = var0.getPath();
      if (var1.startsWith("textures/")) {
         var1 = var1.substring("textures/".length());
      }

      if (var1.endsWith(".png")) {
         var1 = var1.substring(0, var1.length() - 4);
      }

      return Identifier.fromNamespaceAndPath(var0.getNamespace(), var1);
   }

   static int maxLodFor(int var0, int var1) {
      return Math.min(3, 31 - Integer.numberOfLeadingZeros(Math.max(var0, var1)));
   }

   private static Identifier siblingTexture(Identifier var0, String var1) {
      String var2 = var0.getPath();
      if (var2.endsWith(".png")) {
         var2 = var2.substring(0, var2.length() - 4);
      }

      return Identifier.fromNamespaceAndPath(var0.getNamespace(), var2 + var1 + ".png");
   }

   private static boolean resourceExists(Identifier var0) {
      return Minecraft.getInstance().getResourceManager().getResource(var0).isPresent();
   }

   private static NativeImage load(Identifier var0) throws Exception {
      Optional var1 = Minecraft.getInstance().getResourceManager().getResource(var0);
      if (var1.isEmpty()) {
         return null;
      } else {
         NativeImage var3;
         try (InputStream var2 = ((Resource)var1.get()).open()) {
            var3 = NativeImage.read(var2);
         }

         return var3;
      }
   }

   private static int sample(NativeImage var0, int var1, int var2, int var3, int var4, boolean var5) {
      return sample(var0, var1, var2, var3, var4, var5, 0);
   }

   private static int sample(NativeImage var0, int var1, int var2, int var3, int var4, boolean var5, int var6) {
      int var7 = var5 ? Math.min(var0.getHeight(), var0.getWidth()) : var0.getHeight();
      int var8 = var5 ? Math.min(var6, var0.getHeight() / Math.max(1, var7) - 1) * var7 : 0;
      int var9 = Math.min(var0.getWidth() - 1, var1 * var0.getWidth() / var3);
      int var10 = Math.min(var7 - 1, var2 * var7 / var4);
      return var0.getPixel(var9, var8 + var10);
   }

   static float inverseExtent(float var0) {
      return Math.abs(var0) > 1.0E-12F ? 1.0F / var0 : 0.0F;
   }

   private static int nextPowerOfTwo(int var0) {
      return var0 <= 1 ? 1 : 1 << 32 - Integer.numberOfLeadingZeros(var0 - 1);
   }

   private static int align(int var0, int var1) {
      return var0 + var1 - 1 & -var1;
   }

   private synchronized void warnOnce(String var1, Throwable var2) {
      if (!this.loggedFailure) {
         this.loggedFailure = true;
         CausticaMod.LOGGER.warn(var1, var2);
      }
   }

   private static RtBlockMaterials.Decoded decode(RtBlockMaterials.Candidate var0) throws Exception {
      NativeImage var1 = (var0.features & 1) != 0 ? load(var0.specLocation) : null;

      RtBlockMaterials.Decoded var59;
      try {
         NativeImage var2 = (var0.features & 2) != 0 ? load(var0.normalLocation) : null;

         try {
            NativeImage var3 = var0.blockSprite() ? null : load(var0.albedoLocation);

            try {
               NativeImage var4 = !var0.emissiveSelf && (var0.features & 134217728) != 0 ? loadEmissive(var0.emissiveLocation) : null;

               try {
                  int var5 = var0.width;
                  int var6 = var0.height;
                  float[] var7 = new float[var5 * var6 * 4];
                  float[] var8 = new float[var7.length];
                  float[] var9 = new float[var7.length];
                  float[] var10 = new float[var7.length];
                  float[] var11 = var1 != null ? new float[var5 * var6] : null;
                  boolean var12 = var4 != null || var0.emissiveSelf;
                  int var13 = var4 == null ? 0 : emissiveFrameHeight(var4, var0);
                  int var14 = var4 == null ? 0 : Math.min(var0.frame, var4.getHeight() / var13 - 1) * var13;
                  float[] var15 = var12 ? new float[var7.length] : null;
                  Builder var16 = var12 ? new Builder(var5, var6) : null;
                  double var17 = 0.0;
                  double var19 = 0.0;
                  double var21 = 0.0;
                  int var23 = 0;
                  NativeImage var24 = var0.blockSprite() ? ((SpriteContentsAccessor)var0.sprite.contents()).caustica$originalImage() : var3;
                  boolean var25 = var2 != null && heightVaries(var2, var5, var6, var0);

                  for (int var26 = 0; var26 < var6; var26++) {
                     for (int var27 = 0; var27 < var5; var27++) {
                        int var28 = (var26 * var5 + var27) * 4;
                        int var29 = var24 == null
                           ? -1
                           : (
                              var0.blockSprite()
                                 ? var24.getPixel(var27, Math.min(var24.getHeight() - 1, var26 + var0.frame * var6))
                                 : sample(var24, var27, var26, var5, var6, false)
                           );
                        float var30 = RtMaterialTextureData.srgbToLinear(ARGB.red(var29));
                        float var31 = RtMaterialTextureData.srgbToLinear(ARGB.green(var29));
                        float var32 = RtMaterialTextureData.srgbToLinear(ARGB.blue(var29));
                        float var33 = ARGB.alpha(var29) / 255.0F;
                        var10[var28] = var30;
                        var10[var28 + 1] = var31;
                        var10[var28 + 2] = var32;
                        var10[var28 + 3] = var33;
                        if (var12) {
                           int var34 = var0.emissiveSelf ? var29 : var4.getPixel(var27 * var4.getWidth() / var5, var14 + var26 * var13 / var6);
                           float var35 = var0.emissiveSelf && ARGB.alpha(var34) != 0 ? 1.0F : ARGB.alpha(var34) / 255.0F;
                           float var36 = var15[var28 + 1] = RtMaterialTextureData.srgbToLinear(ARGB.red(var34)) * var35;
                           float var37 = var15[var28 + 2] = RtMaterialTextureData.srgbToLinear(ARGB.green(var34)) * var35;
                           float var38 = var15[var28 + 3] = RtMaterialTextureData.srgbToLinear(ARGB.blue(var34)) * var35;
                           float var39 = Math.max(var36, Math.max(var37, var38)) > 0.0F ? var33 * var35 : 0.0F;
                           var16.add(var27, var26, var36 * var33, var37 * var33, var38 * var33, var39);
                           var17 += var36 * var33;
                           var19 += var37 * var33;
                           var21 += var38 * var33;
                           if (var39 > 0.003921569F) {
                              var23++;
                           }
                        }

                        if (var1 != null) {
                           int var60 = sample(var1, var27, var26, var5, var6, var0.blockSprite(), var0.frame);
                           Specular var64 = RtLabPbr.decodeSpec(
                              ARGB.red(var60) / 255.0F, ARGB.green(var60) / 255.0F, ARGB.blue(var60) / 255.0F, ARGB.alpha(var60) / 255.0F, var30, var31, var32
                           );
                           var7[var28] = var64.roughness();
                           var7[var28 + 1] = var64.metalness();
                           var7[var28 + 2] = var64.emission();
                           var11[var26 * var5 + var27] = var64.emission() * var33;
                           var7[var28 + 3] = var64.sss();
                           var9[var28] = var64.f0r();
                           var9[var28 + 1] = var64.f0g();
                           var9[var28 + 2] = var64.f0b();
                           var9[var28 + 3] = RtLabPbr.decodePorosity(ARGB.blue(var60) / 255.0F);
                        } else {
                           var7[var28] = 1.0F;
                           var9[var28] = var9[var28 + 1] = var9[var28 + 2] = 0.04F;
                        }

                        if (var2 != null) {
                           int var61 = sample(var2, var27, var26, var5, var6, var0.blockSprite(), var0.frame);
                           float var65 = ARGB.red(var61) / 127.5F - 1.0F;
                           float var66 = ARGB.green(var61) / 127.5F - 1.0F;
                           float var67 = var65 * var65 + var66 * var66;
                           if (var67 > 1.0F) {
                              float var68 = 1.0F / (float)Math.sqrt(var67);
                              var65 *= var68;
                              var66 *= var68;
                           }

                           var8[var28] = var65 * 0.5F + 0.5F;
                           var8[var28 + 1] = var66 * 0.5F + 0.5F;
                           var8[var28 + 2] = ARGB.blue(var61) / 255.0F;
                           var8[var28 + 3] = ARGB.alpha(var61) / 255.0F;
                        } else {
                           var8[var28] = var8[var28 + 1] = 0.5F;
                           var8[var28 + 2] = 1.0F;
                           var8[var28 + 3] = 1.0F;
                        }
                     }
                  }

                  if (var2 != null && !var25) {
                     for (byte var48 = 3; var48 < var8.length; var48 += 4) {
                        var8[var48] = 1.0F;
                     }
                  }

                  EmissionSummary var49 = EmissionSummary.NONE;
                  RtEmissionGrid var50 = null;
                  RtEmissionGrid var51 = null;
                  if (var16 != null) {
                     float var52 = 1.0F / (var5 * var6);
                     var49 = new EmissionSummary(
                        (float)var17 * var52,
                        (float)var19 * var52,
                        (float)var21 * var52,
                        (float)(0.2126 * var17 + 0.7152 * var19 + 0.0722 * var21) * var52,
                        var23 * var52
                     );
                     var50 = var16.build();
                  } else if (var1 != null) {
                     var49 = RtEmissionHeuristic.summarize(var10, var11);
                     var50 = emissionGrid(var10, var11, var5, var6);
                  }

                  EmissionSummary var53 = EmissionSummary.NONE;
                  boolean var54 = (var0.features & 4) != 0;
                  boolean var55 = (var0.features & 8) != 0;
                  if (var54 || var55) {
                     Result var56 = RtEmissionHeuristic.compile(var10);
                     float[] var58 = var56.mask();

                     for (int var62 = 0; var62 < var58.length; var62++) {
                        if (var54) {
                           var7[var62 * 4 + 2] = var58[var62];
                        }

                        if (var55) {
                           var9[var62 * 4 + 3] = var58[var62];
                        }
                     }

                     if (var54) {
                        var49 = var56.summary();
                     }

                     if (var55) {
                        var53 = var56.summary();
                     }

                     RtEmissionGrid var63 = emissionGrid(var10, var58, var5, var6);
                     if (var54) {
                        var50 = var63;
                     }

                     if (var55) {
                        var51 = var63;
                     }
                  }

                  int var57 = maxLodFor(var5, var6);
                  var59 = new RtBlockMaterials.Decoded(
                     RtMaterialTextureData.mipChain(new Level(var5, var6, var7, var8, var9, var15), var57), var49, var53, var50, var51
                  );
               } catch (Throwable var44) {
                  if (var4 != null) {
                     try {
                        var4.close();
                     } catch (Throwable var43) {
                        var44.addSuppressed(var43);
                     }
                  }

                  throw var44;
               }

               if (var4 != null) {
                  var4.close();
               }
            } catch (Throwable var45) {
               if (var3 != null) {
                  try {
                     var3.close();
                  } catch (Throwable var42) {
                     var45.addSuppressed(var42);
                  }
               }

               throw var45;
            }

            if (var3 != null) {
               var3.close();
            }
         } catch (Throwable var46) {
            if (var2 != null) {
               try {
                  var2.close();
               } catch (Throwable var41) {
                  var46.addSuppressed(var41);
               }
            }

            throw var46;
         }

         if (var2 != null) {
            var2.close();
         }
      } catch (Throwable var47) {
         if (var1 != null) {
            try {
               var1.close();
            } catch (Throwable var40) {
               var47.addSuppressed(var40);
            }
         }

         throw var47;
      }

      if (var1 != null) {
         var1.close();
      }

      return var59;
   }

   private static Map<Identifier, Integer> discoverEntityMaterialResources(List<TextureAtlasSprite> var0, RtMaterialOverrides var1, String var2) {
      HashSet<Identifier> var3 = new HashSet<>();

      for (TextureAtlasSprite var5 : var0) {
         if (var5 != null) {
            var3.add(var5.contents().name());
         }
      }

      LinkedHashMap<Identifier, Integer> var15 = new LinkedHashMap<>();
      Map var16 = Minecraft.getInstance()
         .getResourceManager()
         .listResources("textures", var1x -> var1x.getPath().endsWith("_s.png") || var1x.getPath().endsWith("_n.png") || var1x.getPath().endsWith(var2));
      ArrayList<Identifier> var6 = new ArrayList<>(var16.keySet());
      var6.sort(Comparator.comparing(Identifier::toString));

      for (Identifier var8 : var6) {
         String var9 = var8.getPath();
         boolean var10 = var9.endsWith(var2);
         if (var10 && !var3.contains(logicalTextureName(var8))) {
            var15.merge(var8, 134217728, (var0x, var1x) -> var0x | var1x);
         }

         String var11 = var9.substring(0, var9.length() - (var10 ? var2.length() : 6)) + ".png";
         Identifier var12 = Identifier.fromNamespaceAndPath(var8.getNamespace(), var11);
         Identifier var13 = logicalTextureName(var12);
         if (!var3.contains(var13) && resourceExists(var12)) {
            int var14 = var10 ? 134217728 : (var9.endsWith("_s.png") ? 1 : 2);
            var15.merge(var12, var14, (var0x, var1x) -> var0x | var1x);
         }
      }

      for (Rule var18 : var1.rules()) {
         if (var18.block() == null && !var3.contains(var18.sprite())) {
            Identifier var19 = textureLocation(var18.sprite());
            if (resourceExists(var19)) {
               int var20 = var18.emissionStrength() != null && var18.emissionStrength() > 0.0F ? 8 : 0;
               var15.merge(var19, var20, (var0x, var1x) -> var0x | var1x);
            }
         }
      }

      return var15;
   }

   private static int emissiveFrameHeight(NativeImage var0, RtBlockMaterials.Candidate var1) {
      int var2 = var0.getHeight();
      if (var1.blockSprite() && var1.sprite.contents().isAnimated()) {
         int var3 = Math.max(1, (int)Math.round((double)var0.getWidth() * var1.height / var1.width));
         if (var3 < var2 && var2 % var3 == 0) {
            return var3;
         }
      }

      return var2;
   }

   private static String emissiveSuffix() {
      Optional var0 = Minecraft.getInstance().getResourceManager().getResource(Identifier.withDefaultNamespace("optifine/emissive.properties"));
      if (var0.isPresent()) {
         try (InputStream var1 = ((Resource)var0.get()).open()) {
            Properties var2 = new Properties();
            var2.load(var1);
            String var3 = var2.getProperty("suffix.emissive", "_e").strip();
            if (var3.matches("[a-z0-9_.-]+") && !var3.equals("_s") && !var3.equals("_n")) {
               return var3 + ".png";
            }

            return "_e.png";
         } catch (IllegalArgumentException | IOException var7) {
            CausticaMod.LOGGER.warn("Could not read OptiFine emissive texture suffix", var7);
         }
      }

      return "_e.png";
   }

   private static NativeImage loadEmissive(Identifier var0) {
      try {
         return load(var0);
      } catch (Exception var2) {
         CausticaMod.LOGGER.warn("Could not read emissive texture {}", var0, var2);
         return null;
      }
   }

   public void prepareAll(RtContext var1, int var2, RtEmissionSemantics var3, RtMaterialOverrides var4) {
      List<TextureAtlasSprite> var5 = blockSprites();
      ArrayList<Candidate> var6 = new ArrayList<>();
      String var7 = emissiveSuffix();
      int var8 = 0;
      int var9 = 0;
      int var10 = 0;
      int var11 = 0;
      int var12 = 17;

      for (TextureAtlasSprite var14 : var5) {
         if (var14 != null) {
            Identifier var15 = var14.contents().name();
            Identifier var16 = sibling(var15, "_s.png");
            Identifier var17 = sibling(var15, "_n.png");
            Identifier var18 = var15.getPath().endsWith(var7.substring(0, var7.length() - 4)) ? textureLocation(var15) : sibling(var15, var7);
            int var19 = 0;
            if (resourceExists(var16)) {
               var19 |= 1;
               var8++;
            }

            if (resourceExists(var17)) {
               var19 |= 2;
               var9++;
            }

            if (resourceExists(var18)) {
               var19 |= 134217728;
            }

            if ((var19 & 134217729) == 0 && var3.permits(var14)) {
               var19 |= 4;
               var10++;
            }

            if (var4.requestsEmissionMask(var14)) {
               var19 |= 8;
               var11++;
            }

            if (var19 != 0) {
               int var20 = var14.contents().width();
               int var21 = var14.contents().height();
               var12 = Math.max(var12, Math.max(var20, var21) + 16);
               var6.add(new RtBlockMaterials.Candidate(var14, var15, null, var19, var16, var17, var18, var20, var21));
            }
         }
      }

      ArrayList<Candidate> var48 = new ArrayList<>();

      for (RtBlockMaterials.Candidate var51 : var6) {
         if ((var51.features & 134217731) != 0 && var51.sprite.contents().isAnimated()) {
            NativeImage var52 = ((SpriteContentsAccessor)var51.sprite.contents()).caustica$originalImage();
            if (var52 != null && var52.getWidth() == var51.width) {
               var51.frameCount = Math.min(64, var52.getHeight() / var51.height);
               if (var51.frameCount > 1) {
                  var48.add(var51);
               }
            }
         }
      }

      var48.sort(Comparator.comparingLong(var0 -> (long)var0.frameCount * var0.width * var0.height));
      long var50 = 0L;

      for (RtBlockMaterials.Candidate var55 : var48) {
         long var59 = (long)(var55.frameCount - 1) * var55.width * var55.height;
         if (var50 + var59 > 2097152L) {
            var55.frameCount = 1;
         } else {
            var50 += var59;

            for (int var64 = 1; var64 < var55.frameCount; var64++) {
               RtBlockMaterials.Candidate var67 = new RtBlockMaterials.Candidate(
                  var55.sprite, var55.name, null, var55.features, var55.specLocation, var55.normalLocation, var55.emissiveLocation, var55.width, var55.height
               );
               var67.frame = var64;
               var67.frameCount = var55.frameCount;
               var6.add(var67);
            }
         }
      }

      Map<Identifier, Integer> var54 = discoverEntityMaterialResources(var5, var4, var7);

      for (Map.Entry var60 : var54.entrySet()) {
         Identifier var62 = (Identifier)var60.getKey();
         int var65 = (Integer)var60.getValue();

         try {
            NativeImage var68 = load(var62);

            label408: {
               try {
                  if (var68 != null && var68.getWidth() > 0 && var68.getHeight() > 0) {
                     Identifier var22 = logicalTextureName(var62);
                     int var23 = var68.getWidth();
                     int var24 = var68.getHeight();
                     int var25 = Math.max(var23, var24);
                     if (var25 > 512) {
                        var23 = Math.max(1, var23 * 512 / var25);
                        var24 = Math.max(1, var24 * 512 / var25);
                     }

                     Identifier var26 = siblingTexture(var62, "_s");
                     Identifier var27 = siblingTexture(var62, "_n");
                     var12 = Math.max(var12, Math.max(var23, var24) + 16);
                     Identifier var28 = var62.getPath().endsWith(var7) ? var62 : var62.withPath(var1x -> var1x.substring(0, var1x.length() - 4) + var7);
                     var6.add(new RtBlockMaterials.Candidate(null, var22, var62, var65, var26, var27, var28, var23, var24));
                     if ((var65 & 1) != 0) {
                        var8++;
                     }

                     if ((var65 & 2) != 0) {
                        var9++;
                     }

                     if ((var65 & 8) != 0) {
                        var11++;
                     }
                     break label408;
                  }
               } catch (Throwable var46) {
                  if (var68 != null) {
                     try {
                        var68.close();
                     } catch (Throwable var44) {
                        var46.addSuppressed(var44);
                     }
                  }

                  throw var46;
               }

               if (var68 != null) {
                  var68.close();
               }
               continue;
            }

            if (var68 != null) {
               var68.close();
            }
         } catch (Throwable var47) {
            this.warnOnce("RT entity material albedo load failed for " + var62, var47);
         }
      }

      int var57 = var6.isEmpty() ? 32 : Math.max(2048, nextPowerOfTwo(var12));
      if (var57 > 8192) {
         CausticaMod.LOGGER.warn("RT material sprite exceeds canonical page limit ({} > {}); oversized maps use neutral fallback", var57, 8192);
         var57 = 8192;
         var6.removeIf(var0 -> var0.width + 16 > 8192 || var0.height + 16 > 8192);
         if (var6.isEmpty()) {
            var57 = 32;
         }
      }

      var6.sort(
         Comparator.<RtBlockMaterials.Candidate>comparingInt(var0 -> var0.height)
            .reversed()
            .thenComparing(Comparator.<RtBlockMaterials.Candidate>comparingInt(var0 -> var0.width).reversed())
            .thenComparing(var0 -> var0.name.toString())
      );
      HashMap<PackedMaterialTile, Candidate> var61 = new HashMap<>();
      ArrayList<Candidate> var63 = new ArrayList<>();
      var6.parallelStream().forEach(var1x -> {
         try {
            RtBlockMaterials.Decoded var2x = decode(var1x);
            var1x.emissionSummary = var2x.emissionSummary();
            var1x.overrideEmissionSummary = var2x.overrideEmissionSummary();
            var1x.emissionGrid = var2x.emissionGrid();
            var1x.overrideEmissionGrid = var2x.overrideEmissionGrid();
            List var3x = var2x.levels();
            int var4x = Material.PBR_MAX_SIZE.value();
            int var5x = 0;

            while (var4x > 0 && var3x.size() - var5x > 1 && Math.max(((Level)var3x.get(var5x)).width(), ((Level)var3x.get(var5x)).height()) > var4x) {
               var5x++;
            }

            var1x.lodShift = Math.min(var5x, 15);
            var1x.surface1Key = constantKey(((Level)var3x.get(0)).surface1());
            var1x.tile = new PackedMaterialTile(var5x == 0 ? var3x : var3x.subList(var5x, var3x.size()));
            var1x.hasEmissiveTile = var1x.tile.hasEmission;
         } catch (Throwable var6x) {
            this.warnOnce("RT canonical material decode failed for " + var1x.name, var6x);
         }
      });

      for (RtBlockMaterials.Candidate var69 : var6) {
         if (var69.tile != null) {
            RtBlockMaterials.Candidate var71 = var61.putIfAbsent(var69.tile, var69);
            var69.storageWidth = var69.tile.width;
            var69.storageHeight = var69.tile.height;
            if (var71 == null) {
               var63.add(var69);
            } else {
               var69.alias = var71;
               var69.tile = null;
            }
         }
      }

      var61.clear();
      int var70 = var57;
      long var72 = Long.MAX_VALUE;

      for (int var73 = var57; var73 <= 8192; var73 += 128) {
         List<LayoutPage> var75 = pack(var63, var73);
         if (var75.size() <= var2) {
            long var77 = 0L;

            for (RtBlockMaterials.LayoutPage var29 : var75) {
               var77 += MaterialPageCrop.bytes(var73, MaterialPageCrop.height(var73, var29.occupiedHeight, 3));
            }

            if (var77 < var72) {
               var72 = var77;
               var70 = var73;
            }
         }
      }

      var57 = var70;
      List<LayoutPage> var74 = pack(var63, var70);
      long var76 = -1L;
      int var78 = var74.size();
      HashMap<Long, Long> var81 = new HashMap<>();

      for (RtBlockMaterials.Candidate var30 : var63) {
         if (var30.surface1Key >= 0L) {
            var81.merge(var30.surface1Key, (long)var30.storageWidth * var30.storageHeight, Long::sum);
         }
      }

      long var84 = 0L;

      for (Map.Entry var32 : var81.entrySet()) {
         if ((Long)var32.getValue() > var84) {
            var84 = (Long)var32.getValue();
            var76 = (Long)var32.getKey();
         }
      }

      if (Boolean.getBoolean("caustica.test.noConstSurface1")) {
         var76 = -1L;
      }

      if (var76 >= 0L) {
         long var88 = var76;
         ArrayList<Candidate> var33 = new ArrayList<>();
         ArrayList<Candidate> var34 = new ArrayList<>();

         for (RtBlockMaterials.Candidate var36 : var63) {
            (var36.surface1Key == var88 ? var34 : var33).add(var36);
         }

         List<LayoutPage> var100 = pack(var33, var70);
         var78 = var100.size();
         packAppend(var100, var34, var70);
         if (var100.size() <= var2) {
            var74 = var100;
         } else {
            var76 = -1L;
            var78 = Integer.MAX_VALUE;
            var74 = pack(var63, var70);
         }

         CausticaMod.LOGGER
            .info(
               "RT material constant-surface1 pages: tiles={}, pages={}..{}, key={}",
               new Object[]{var34.size(), var78, var74.size() - 1, Long.toHexString(Math.max(var76, 0L))}
            );
      } else {
         var78 = Integer.MAX_VALUE;
      }

      if (var74.size() > var2) {
         throw new IllegalStateException("RT material pages require " + var74.size() + " descriptor slots but capacity is " + var2);
      } else {
         int[] var82 = new int[var74.size()];

         for (int var85 = 0; var85 < var74.size(); var85++) {
            var82[var85] = MaterialPageCrop.height(var57, ((RtBlockMaterials.LayoutPage)var74.get(var85)).occupiedHeight, 3);
         }

         int var86 = 32 - Integer.numberOfLeadingZeros(var57);
         RtBlockMaterials.PagePixels[] var87 = new RtBlockMaterials.PagePixels[var74.size()];
         boolean[] var89 = new boolean[var74.size()];

         for (RtBlockMaterials.Candidate var95 : var63) {
            if (var95.page >= 0 && var95.tile.hasEmission) {
               var89[var95.page] = true;
            }
         }

         for (int var91 = 0; var91 < var74.size(); var91++) {
            var87[var91] = new RtBlockMaterials.PagePixels(var57, var82[var91], var86, var89[var91]);
         }

         var87[0].writeFallback();
         var63.parallelStream().forEach(var1x -> var87[var1x.page].write(var1x, var1x.tile));

         for (RtBlockMaterials.Candidate var96 : var6) {
            if (var96.alias != null) {
               var96.page = var96.alias.page;
               var96.x = var96.alias.x;
               var96.y = var96.alias.y;
            }
         }

         CausticaMod.LOGGER.info("RT material storage: {} authored tiles, {} exact unique tiles", var6.size(), var63.size());

         for (RtBlockMaterials.Candidate var97 : var63) {
            var97.tile = null;
         }

         var63.parallelStream()
            .filter(var0 -> var0.page >= 0 && (var0.features & 2) != 0)
            .forEach(var2x -> var87[var2x.page].writeHeightBox(var2x, var82[var2x.page]));
         HashMap<PageKey, RtMaterialPageTexture[]> var94 = new HashMap<>();
         ArrayList<RtMaterialPageTexture> var98 = new ArrayList<>();
         int var99 = this.pages.size();

         try {
            for (int var101 = 0; var101 < var74.size(); var101++) {
               RtBlockMaterials.PagePixels var105 = var87[var101];
               int var107 = var82[var101];
               RtMaterialPageTexture var109 = new RtMaterialPageTexture(
                  var1, var57, var107, var105.heightBox, "material height and emission " + var101, var89[var101] ? 37 : 9
               );
               var98.add(var109);
               RtMaterialPageTexture[] var112 = uploadPage(var1, var57, var107, var105.surface0, var94);
               RtMaterialPageTexture[] var115 = uploadPage(var1, var57, var107, var105.normalAo, var94);
               RtMaterialPageTexture[] var118 = var101 >= var78
                  ? uploadPage(var1, 4, 4, List.of(constantTexels(var76)), var94)
                  : uploadPage(var1, var57, var107, var105.surface1, var94);
               this.pages.add(new RtBlockMaterials.Page(var112[0], var115[0], var118[0], var112[1], var115[1], var118[1], var109, var101));
            }
         } catch (Throwable var45) {
            for (RtMaterialPageTexture[] var37 : var94.values()) {
               for (RtMaterialPageTexture var41 : var37) {
                  var41.destroy();
               }
            }

            for (RtMaterialPageTexture var106 : var98) {
               var106.destroy();
            }

            this.pages.subList(var99, this.pages.size()).clear();
            throw var45;
         }

         long var102 = var94.values().stream().flatMap(Arrays::stream).mapToLong(RtMaterialPageTexture::allocatedBytes).sum()
            + var98.stream().mapToLong(RtMaterialPageTexture::allocatedBytes).sum();
         var94.clear();
         CausticaMod.LOGGER.info("RT material actual Vulkan allocation: {} MiB", var102 / 1048576.0);
         float var108 = 8.0F / var57;
         this.fallback = new RtBlockMaterials.Entry(
            0, 0, 0, var108, 8.0F / var82[0], 1.0F / var57, 1.0F / var82[0], 0.0F, 0.0F, 1.0F, 1.0F, EmissionSummary.NONE, EmissionSummary.NONE, null, null
         );

         for (TextureAtlasSprite var113 : var5) {
            if (var113 != null) {
               this.entries.put(var113, this.fallbackFor(var113));
            }
         }

         for (RtBlockMaterials.Candidate var114 : var6) {
            if (var114.page >= 0) {
               int var116 = var114.alias != null ? var114.alias.lodShift : var114.lodShift;
               int var119 = Math.min(15, Math.max(0, maxLodFor(var114.width, var114.height) - var116)) | var116 << 4;
               int var42 = var114.features;
               if (!var89[var114.page] || !var114.hasEmissiveTile) {
                  var42 &= -134217729;
               }

               RtBlockMaterials.Entry var43 = new RtBlockMaterials.Entry(
                  var42,
                  var114.page,
                  var119,
                  (float)var114.x / var57,
                  (float)var114.y / var82[var114.page],
                  (float)var114.storageWidth / var57,
                  (float)var114.storageHeight / var82[var114.page],
                  var114.blockSprite() ? var114.sprite.getU0() : 0.0F,
                  var114.blockSprite() ? var114.sprite.getV0() : 0.0F,
                  var114.blockSprite() ? inverseExtent(var114.sprite.getU1() - var114.sprite.getU0()) : 1.0F,
                  var114.blockSprite() ? inverseExtent(var114.sprite.getV1() - var114.sprite.getV0()) : 1.0F,
                  var114.emissionSummary,
                  var114.overrideEmissionSummary,
                  var114.emissionGrid,
                  var114.overrideEmissionGrid
               );
               if (var114.blockSprite() && var114.frameCount > 1) {
                  this.animatedFrames.computeIfAbsent(var114.sprite, var1x -> new RtBlockMaterials.Entry[var114.frameCount])[var114.frame] = var43;
               }

               if (var114.blockSprite()) {
                  if (var114.frame == 0) {
                     this.entries.put(var114.sprite, var43);
                  }
               } else {
                  this.resourceEntries.put(var114.name, var43);
               }
            }
         }

         long var117 = var6.stream().filter(var0 -> var0.page >= 0 && var0.hasEmissiveTile).count();
         CausticaMod.LOGGER
            .info(
               "RT canonical material pages: blockSprites={}, entityResources={}, spec={}, normal={}, emissiveOverlays={}, heuristicEmission={}, overrideMasks={}, pages={}, width={}, heights={}, validLod<={}, gpuMiB={}",
               new Object[]{
                  var5.size(),
                  this.resourceEntries.size(),
                  var8,
                  var9,
                  var117,
                  var10,
                  var11,
                  this.pages.size(),
                  var57,
                  Arrays.toString(var82),
                  3,
                  String.format(Locale.ROOT, "%.2f", var102 / 1048576.0)
               }
            );
      }
   }

   private static void writeHeightBox(byte[] var0, byte[] var1, int var2, int var3, int var4, RtBlockMaterials.Candidate var5) {
      int var6 = var5.storageWidth;
      int var7 = var5.storageHeight;

      for (int var8 = 0; var8 <= var7; var8++) {
         int var9 = var5.y + var8;
         if (var9 < var3) {
            int var10 = var5.y + Math.floorMod(var8 - 1, var7);

            for (int var11 = 0; var11 <= var6; var11++) {
               int var12 = var5.x + var11;
               if (var12 < var2) {
                  int var13 = var5.x + Math.floorMod(var11 - 1, var6);
                  int var14 = var1[(var10 * var2 + var13) * 4 + 3] & 255;
                  var0[(var9 * var2 + var12) * var4] = (byte)(var14 == 0 ? 255 : var14);
               }
            }
         }
      }
   }

   private static final class Candidate {
      final TextureAtlasSprite sprite;
      final Identifier name;
      final Identifier albedoLocation;
      final int features;
      final Identifier specLocation;
      final Identifier normalLocation;
      final int width;
      final int height;
      int storageWidth;
      int storageHeight;
      int page = -1;
      int lodShift;
      long surface1Key = -1L;
      PackedMaterialTile tile;
      RtBlockMaterials.Candidate alias;
      int x;
      int y;
      int frame;
      int frameCount = 1;
      EmissionSummary emissionSummary = EmissionSummary.NONE;
      EmissionSummary overrideEmissionSummary = EmissionSummary.NONE;
      RtEmissionGrid emissionGrid;
      RtEmissionGrid overrideEmissionGrid;
      final Identifier emissiveLocation;
      final boolean emissiveSelf;
      boolean hasEmissiveTile;

      Candidate(TextureAtlasSprite var1, Identifier var2, Identifier var3, int var4, Identifier var5, Identifier var6, int var7, int var8) {
         this.sprite = var1;
         this.name = var2;
         this.albedoLocation = var3;
         this.features = var4;
         this.specLocation = var5;
         this.normalLocation = var6;
         this.width = var7;
         this.height = var8;
         this.emissiveLocation = null;
         this.emissiveSelf = false;
      }

      boolean blockSprite() {
         return this.sprite != null;
      }

      Candidate(TextureAtlasSprite var1, Identifier var2, Identifier var3, int var4, Identifier var5, Identifier var6, Identifier var7, int var8, int var9) {
         this.sprite = var1;
         this.name = var2;
         this.albedoLocation = var3;
         this.features = var4;
         this.specLocation = var5;
         this.normalLocation = var6;
         this.emissiveLocation = var7;
         this.emissiveSelf = RtBlockMaterials.textureLocation(var2).equals(var7);
         this.width = var8;
         this.height = var9;
      }
   }

   private record Decoded(
      List<Level> levels,
      EmissionSummary emissionSummary,
      EmissionSummary overrideEmissionSummary,
      RtEmissionGrid emissionGrid,
      RtEmissionGrid overrideEmissionGrid
   ) {
   }

   public record Entry(
      int features,
      int pageIndex,
      int maxLod,
      float materialU,
      float materialV,
      float materialDu,
      float materialDv,
      float albedoU,
      float albedoV,
      float albedoInvDu,
      float albedoInvDv,
      EmissionSummary emissionSummary,
      EmissionSummary overrideEmissionSummary,
      RtEmissionGrid emissionGrid,
      RtEmissionGrid overrideEmissionGrid
   ) {
   }

   private static final class LayoutPage {
      final int size;
      int x;
      int y;
      int rowHeight;
      int occupiedHeight;

      LayoutPage(int var1, boolean var2) {
         this.size = var1;
         if (var2) {
            this.y = RtBlockMaterials.align(17, 8);
         }

         this.occupiedHeight = this.y;
      }

      boolean place(RtBlockMaterials.Candidate var1) {
         int var2 = RtBlockMaterials.align(var1.storageWidth + 16, 8);
         int var3 = RtBlockMaterials.align(var1.storageHeight + 16, 8);
         if (var2 <= this.size && var3 <= this.size) {
            if (this.x + var2 > this.size) {
               this.x = 0;
               this.y = this.y + this.rowHeight;
               this.rowHeight = 0;
            }

            if (this.y + var3 > this.size) {
               return false;
            } else {
               var1.x = this.x + 8;
               var1.y = this.y + 8;
               this.occupiedHeight = Math.max(this.occupiedHeight, this.y + var3);
               this.x += var2;
               this.rowHeight = Math.max(this.rowHeight, var3);
               return true;
            }
         } else {
            return false;
         }
      }
   }

   private record Page(
      RtMaterialPageTexture surface0,
      RtMaterialPageTexture normalAo,
      RtMaterialPageTexture surface1,
      RtMaterialPageTexture surface0B,
      RtMaterialPageTexture normalAoB,
      RtMaterialPageTexture surface1B,
      RtMaterialPageTexture heightBox,
      int index
   ) {
      void destroy() {
         this.surface0.destroy();
         this.normalAo.destroy();
         this.surface1.destroy();
         this.surface0B.destroy();
         this.normalAoB.destroy();
         this.surface1B.destroy();
         this.heightBox.destroy();
      }
   }

   public record PageImages(long[] views, int width, int height, int mips) {
   }

   private record PageKey(List<byte[]> levels) {
      @Override
      public int hashCode() {
         int var1 = 1;

         for (byte[] var3 : this.levels) {
            var1 = 31 * var1 + Arrays.hashCode(var3);
         }

         return var1;
      }

      @Override
      public boolean equals(Object var1) {
         if (var1 instanceof RtBlockMaterials.PageKey var2 && this.levels.size() == var2.levels.size()) {
            for (int var3 = 0; var3 < this.levels.size(); var3++) {
               if (!Arrays.equals(this.levels.get(var3), var2.levels.get(var3))) {
                  return false;
               }
            }

            return true;
         } else {
            return false;
         }
      }
   }

   private static final class PagePixels {
      final List<byte[]> surface0;
      final List<byte[]> normalAo;
      final List<byte[]> surface1;
      final int pageSize;
      final boolean emissive;
      final List<byte[]> heightBox;

      PagePixels(int var1, int var2, int var3) {
         this.pageSize = var1;
         this.surface0 = allocate(var1, var2, var3, 255, 0, 0, 0);
         this.normalAo = allocate(var1, var2, var3, 128, 128, 255, 0);
         this.surface1 = allocate(var1, var2, var3, 10, 10, 10, 0);
         this.emissive = false;
         this.heightBox = null;
      }

      void writeFallback() {
      }

      private static void blitPacked(byte[] var0, int var1, int var2, int var3, int var4, int var5, int var6, byte[] var7) {
         for (int var8 = -var4; var8 < var6 + var4; var8++) {
            int var9 = var3 + var8;
            if (var9 >= 0 && var9 < var0.length / (var1 * 4)) {
               int var10 = Math.max(0, Math.min(var6 - 1, var8));

               for (int var11 = -var4; var11 < var5 + var4; var11++) {
                  int var12 = var2 + var11;
                  if (var12 >= 0 && var12 < var1) {
                     int var13 = Math.max(0, Math.min(var5 - 1, var11));
                     System.arraycopy(var7, (var10 * var5 + var13) * 4, var0, (var9 * var1 + var12) * 4, 4);
                  }
               }
            }
         }
      }

      private static List<byte[]> allocate(int var0, int var1, int var2, int var3, int var4, int var5, int var6) {
         ArrayList var7 = new ArrayList(var2);
         int var8 = var0;

         for (int var9 = 0; var9 < var2; var9++) {
            byte[] var10 = new byte[var8 * var1 * 4];

            for (byte var11 = 0; var11 < var10.length; var11 += 4) {
               var10[var11] = (byte)var3;
               var10[var11 + 1] = (byte)var4;
               var10[var11 + 2] = (byte)var5;
               var10[var11 + 3] = (byte)var6;
            }

            var7.add(var10);
            var8 = Math.max(1, var8 / 2);
            var1 = Math.max(1, var1 / 2);
         }

         return var7;
      }

      PagePixels(int var1, int var2, int var3, boolean var4) {
         this.pageSize = var1;
         this.emissive = var4;
         this.surface0 = allocate(var1, var2, var3, 255, 0, 0, 0);
         this.normalAo = allocate(var1, var2, var3, 128, 128, 255, 0);
         this.surface1 = allocate(var1, var2, var3, 10, 10, 10, 0);
         this.heightBox = var4 ? allocate(var1, var2, var3, 0, 0, 0, 0) : List.of(new byte[var1 * var2]);
      }

      void write(RtBlockMaterials.Candidate var1, PackedMaterialTile var2) {
         try {
            try (InputStream var3 = var2.open()) {
               int var4 = var1.storageWidth;
               int var5 = var1.storageHeight;

               for (int var6 = 0; var6 < var2.levels; var6++) {
                  int var7 = Math.max(1, this.pageSize >> var6);
                  int var8 = var1.x >> var6;
                  int var9 = var1.y >> var6;
                  int var10 = Math.max(1, 8 >> var6);

                  for (byte[] var14 : new byte[][]{this.surface0.get(var6), this.normalAo.get(var6), this.surface1.get(var6)}) {
                     byte[] var15 = var3.readNBytes(Math.multiplyExact(Math.multiplyExact(var4, var5), 4));
                     if (var15.length != var4 * var5 * 4) {
                        throw new EOFException("Truncated material tile");
                     }

                     blitPacked(var14, var7, var8, var9, var10, var4, var5, var15);
                  }

                  if (var2.hasEmission) {
                     byte[] var19 = var3.readNBytes(Math.multiplyExact(Math.multiplyExact(var4, var5), 4));
                     if (var19.length != var4 * var5 * 4) {
                        throw new EOFException("Truncated emissive tile");
                     }

                     blitPacked(this.heightBox.get(var6), var7, var8, var9, var10, var4, var5, var19);
                  }

                  var4 = Math.max(1, (var4 + 1) / 2);
                  var5 = Math.max(1, (var5 + 1) / 2);
               }
            }
         } catch (IOException var18) {
            throw new UncheckedIOException(var18);
         }
      }

      void writeHeightBox(RtBlockMaterials.Candidate var1, int var2) {
         RtBlockMaterials.writeHeightBox(this.heightBox.getFirst(), this.normalAo.getFirst(), this.pageSize, var2, this.emissive ? 4 : 1, var1);
      }
   }
}
