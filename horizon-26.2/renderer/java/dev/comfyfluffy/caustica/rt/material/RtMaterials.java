package dev.comfyfluffy.caustica.rt.material;

import java.util.Locale;
import java.util.Set;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;

public final class RtMaterials {
   private static final String[] ORE_SPRITES = new String[]{
      "coal_ore", "iron_ore", "copper_ore", "gold_ore", "redstone_ore", "emerald_ore", "lapis_ore", "diamond_ore", "nether_gold_ore", "nether_quartz_ore"
   };
   public static final float WATER_ROUGH = RtMaterials.Profile.WATER.roughness();
   public static final float LAVA_ROUGH = RtMaterials.Profile.LAVA.roughness();
   public static final float ENTITY_ROUGH = 0.8F;
   private static final Set<Block> SMOOTH = Set.of(
      Blocks.QUARTZ_BLOCK,
      Blocks.SMOOTH_QUARTZ,
      Blocks.QUARTZ_BRICKS,
      Blocks.QUARTZ_PILLAR,
      Blocks.SMOOTH_STONE,
      Blocks.OBSIDIAN,
      Blocks.CRYING_OBSIDIAN,
      Blocks.POLISHED_GRANITE,
      Blocks.POLISHED_DIORITE,
      Blocks.POLISHED_ANDESITE,
      Blocks.POLISHED_DEEPSLATE,
      Blocks.POLISHED_BLACKSTONE,
      Blocks.PRISMARINE,
      Blocks.PRISMARINE_BRICKS,
      Blocks.DARK_PRISMARINE
   );

   private RtMaterials() {
   }

   public static boolean refractiveSprite(String name, boolean translucent) {
      if (translucent && name != null) {
         String p = name.toLowerCase(Locale.ROOT);
         return p.contains("glass") || p.contains("ice") || p.contains("slime") || p.contains("honey");
      } else {
         return false;
      }
   }

   public static boolean clearGlass(BlockState state) {
      if (state != null && state.getSoundType() == SoundType.GLASS) {
         String path = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
         return path.endsWith("glass") || path.endsWith("glass_pane");
      } else {
         return false;
      }
   }

   public static boolean clearGlassSprite(String name) {
      if (name == null) {
         return false;
      } else {
         String p = name.toLowerCase(Locale.ROOT);
         return p.endsWith("glass") || p.endsWith("glass_pane_top");
      }
   }

   public static boolean refractiveItemSprite(String name, boolean translucent) {
      return name != null && name.toLowerCase(Locale.ROOT).contains("block/") ? refractiveSprite(name, translucent || clearGlassSprite(name)) : false;
   }

   public static boolean oreSprite(String name) {
      if (name == null) {
         return false;
      } else {
         String path = name.substring(name.lastIndexOf(47) + 1).toLowerCase(Locale.ROOT);
         if (path.endsWith(".png")) {
            path = path.substring(0, path.length() - 4);
         }

         if (path.startsWith("deepslate_")) {
            path = path.substring(10);
         }

         for (String ore : ORE_SPRITES) {
            if (path.equals(ore) || path.startsWith(ore + "_")) {
               return true;
            }
         }

         return false;
      }
   }

   public static int coloredLightKind(String name) {
      if (name != null && name.startsWith("minecraft:") && name.contains("block/")) {
         String path = name.substring(name.lastIndexOf(47) + 1);
         if (path.endsWith(".png")) {
            path = path.substring(0, path.length() - 4);
         }
         return switch (path) {
            case "redstone_block" -> 1;
            case "emerald_block" -> 2;
            case "lapis_block" -> 3;
            default -> 0;
         };
      } else {
         return 0;
      }
   }

   public static boolean refractive(BlockState state, boolean translucent) {
      boolean isGlass = state != null && state.getSoundType() == SoundType.GLASS;
      return translucent
         && state != null
         && (isGlass || state.is(Blocks.ICE) || state.is(Blocks.FROSTED_ICE) || state.is(Blocks.SLIME_BLOCK) || state.is(Blocks.HONEY_BLOCK));
   }

   public static float roughness(BlockState state) {
      return profile(state).roughness();
   }

   public static RtMaterials.Profile profile(BlockState state) {
      if (state == null) {
         return RtMaterials.Profile.DEFAULT;
      } else {
         SoundType sound = state.getSoundType();
         if (isMetal(sound)) {
            return RtMaterials.Profile.METAL;
         } else if (sound == SoundType.GLASS) {
            return RtMaterials.Profile.GLASS;
         } else {
            return SMOOTH.contains(state.getBlock()) ? RtMaterials.Profile.SMOOTH : RtMaterials.Profile.DEFAULT;
         }
      }
   }

   public static float metalness(BlockState state) {
      return profile(state).metalness();
   }

   private static boolean isMetal(SoundType sound) {
      return sound == SoundType.METAL
         || sound == SoundType.COPPER
         || sound == SoundType.NETHERITE_BLOCK
         || sound == SoundType.ANVIL
         || sound == SoundType.CHAIN;
   }

   public static boolean glassTexture(String var0) {
      return var0.equals("block/glass")
         || var0.endsWith("/glass")
         || var0.endsWith("_glass")
         || var0.contains("/glass/")
         || var0.contains("/glass_")
         || var0.contains("_glass_");
   }

   public static enum Profile {
      DEFAULT(0.9F, 0.0F),
      METAL(0.3F, 1.0F),
      GLASS(0.1F, 0.0F),
      SMOOTH(0.35F, 0.0F),
      WATER(0.08F, 0.0F),
      LAVA(0.7F, 0.0F);

      private final float roughness;
      private final float metalness;

      private Profile(float roughness, float metalness) {
         this.roughness = roughness;
         this.metalness = metalness;
      }

      public float roughness() {
         return this.roughness;
      }

      public float metalness() {
         return this.metalness;
      }
   }
}
