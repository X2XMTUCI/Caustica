package dev.causticavoxy;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.comfyfluffy.caustica.mixin.SpriteContentsAccessor;
import dev.comfyfluffy.caustica.mixin.TextureAtlasAccessor;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.entity.RtEntityTextures;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.BakedQuad.MaterialInfo;
import net.minecraft.core.Direction;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;

public final class VoxyTextures extends AbstractTexture {
   private static final Identifier ID = Identifier.fromNamespaceAndPath("caustica_horizon_voxy", "block_ratios");
   private static volatile VoxyTextures current;
   private static int frameSlot = -1;
   private final List<TextureAtlasSprite> source;
   private final BlockStateModelSet models;
   private final Map<TextureAtlasSprite, VoxyTextures.Tile> tiles = new IdentityHashMap<>();
   private final Map<BlockState, VoxyTextures.Face[]> states = new ConcurrentHashMap<>();

   static VoxyTextures current() {
      return current;
   }

   public static int frameSlot() {
      return frameSlot;
   }

   public static void bind() {
      Minecraft client = Minecraft.getInstance();
      frameSlot = !VoxyBridge.active(client.level) ? -1 : (current == null ? 0 : RtEntityTextures.INSTANCE.slotForAtlas(ID));
   }

   static void update(Minecraft client) {
      RtContext ctx = RtContext.currentOrNull();
      if (ctx != null && VoxyBridge.active(client.level)) {
         TextureAtlas atlas = client.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
         List<TextureAtlasSprite> sprites = ((TextureAtlasAccessor)atlas).caustica$sprites();
         if (current == null || current.source != sprites) {
            VoxyTextures next = new VoxyTextures(sprites, client.getModelManager().getBlockStateModelSet());
            if (current != null) {
               ctx.waitIdle();
            }

            client.getTextureManager().register(ID, next);
            current = next;
         }
      }
   }

   VoxyTextures.Face[] faces(BlockState state) {
      return this.states.computeIfAbsent(state, this::resolve);
   }

   private VoxyTextures.Face[] resolve(BlockState state) {
      VoxyTextures.Face[] faces = new VoxyTextures.Face[6];
      BlockStateModel model = this.models.get(state);
      if (model == null) {
         return faces;
      } else {
         VoxyTextures.Tile fallback = this.tiles.get(model.particleMaterial().sprite());
         ArrayList<BlockStateModelPart> parts = new ArrayList<>();
         model.collectParts(RandomSource.create(42L), parts);

         for (Direction dir : Direction.values()) {
            VoxyTextures.Face face = new VoxyTextures.Face(fallback, false);

            for (BlockStateModelPart part : parts) {
               List<BakedQuad> quads = part.getQuads(dir);
               if (quads.isEmpty()) {
                  quads = part.getQuads(null);
               }

               for (BakedQuad quad : quads) {
                  if (quad.direction() == dir) {
                     MaterialInfo info = quad.materialInfo();
                     VoxyTextures.Tile tile = this.tiles.get(info.sprite());
                     if (tile != null) {
                        face = new VoxyTextures.Face(tile, info.isTinted());
                        break;
                     }
                  }
               }

               if (face.tile != fallback || face.tinted) {
                  break;
               }
            }

            faces[dir.get3DDataValue()] = face;
         }

         return faces;
      }
   }

   private VoxyTextures(List<TextureAtlasSprite> sprites, BlockStateModelSet models) {
      this.source = sprites;
      this.models = models;
      List<TextureAtlasSprite> sorted = sprites.stream().sorted(Comparator.comparing(s -> s.contents().name())).limit(65534L).toList();
      int rows = Math.ceilDiv(sorted.size() + 1, 256);
      GpuDevice device = RenderSystem.getDevice();
      this.texture = device.createTexture("Voxy block ratios", 5, GpuFormat.RGBA8_UNORM, 4096, rows * 16, 1, 5);
      NativeImage[] mips = new NativeImage[5];
      try {
         for (int failure = 0; failure < 5; failure++) {
            mips[failure] = new NativeImage(4096 >> failure, rows * (16 >> failure), true);
         }

         for (int i = 0; i < sorted.size(); i++) {
            this.bake(sorted.get(i), i + 1, mips);
         }

         CommandEncoder encoder = device.createCommandEncoder();

         for (int l = 0; l < 5; l++) {
            NativeImage image = mips[l];
            encoder.writeToTexture(this.texture, image.getPixelBytes(), l, 0, 0, 0, image.getWidth(), image.getHeight());
         }

         encoder.submit();
         this.textureView = device.createTextureView(this.texture);
      } catch (Error | RuntimeException var19) {
         this.close();
         throw var19;
      } finally {
         for (NativeImage mip : mips) {
            if (mip != null) mip.close();
         }
      }
   }

   private void bake(TextureAtlasSprite sprite, int id, NativeImage[] mips) {
      SpriteContents contents = sprite.contents();
      NativeImage sourceImage = ((SpriteContentsAccessor)contents).caustica$originalImage();
      if (sourceImage != null && !sourceImage.isClosed()) {
         int[] pixels = new int[256];
         long r = 0L;
         long g = 0L;
         long b = 0L;
         long weight = 0L;

         for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
               int p = sourceImage.getPixel((2 * x + 1) * contents.width() / 32, (2 * y + 1) * contents.height() / 32);
               pixels[y * 16 + x] = p;
               int a = p >>> 24;
               weight += a;
               r += (p >> 16 & 0xFF) * a;
               g += (p >> 8 & 0xFF) * a;
               b += (p & 0xFF) * a;
            }
         }

         if (weight != 0L) {
            int red = (int)(r / weight);
            int green = (int)(g / weight);
            int blue = (int)(b / weight);
            this.tiles.put(sprite, new VoxyTextures.Tile((short)id, 0xFF000000 | red << 16 | green << 8 | blue));

            for (int mip = 0; mip < 5; mip++) {
               int side = 16 >> mip;
               int block = 1 << mip;

               for (int y = 0; y < side; y++) {
                  for (int x = 0; x < side; x++) {
                     int sr = 0;
                     int sg = 0;
                     int sb = 0;
                     int alpha = 0;

                     for (int dy = 0; dy < block; dy++) {
                        for (int dx = 0; dx < block; dx++) {
                           int p = pixels[(y * block + dy) * 16 + x * block + dx];
                           int a = p >>> 24;
                           sr += (p >> 16 & 0xFF) * a;
                           sg += (p >> 8 & 0xFF) * a;
                           sb += (p & 0xFF) * a;
                           alpha += a;
                        }
                     }

                     int ratio = alpha == 0
                        ? 8421504
                        : alpha / (block * block) << 24 | channel(sr, alpha, red) << 16 | channel(sg, alpha, green) << 8 | channel(sb, alpha, blue);
                     mips[mip].setPixel(id % 256 * side + x, id / 256 * side + y, ratio);
                  }
               }
            }
         }
      }
   }

   private static int channel(int sum, int weight, int average) {
      return average == 0 ? 128 : Math.min(255, Math.round(127.5F * sum / (weight * average)));
   }

   record Face(VoxyTextures.Tile tile, boolean tinted) {
   }

   record Tile(short id, int color) {
   }
}
