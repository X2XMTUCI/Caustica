package dev.causticavoxy;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public enum LodGrid {
   ADAPTIVE(0, 0),
   FOUR(4, 3),
   EIGHT(8, 4);

   private static final Logger LOGGER = LoggerFactory.getLogger("Caustica Horizon Voxy Bridge");
   private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("caustica-voxy-lod-grid.txt");
   private static LodGrid current = load();
   private final int blocks;
   private final int pageLevel;

   private LodGrid(int blocks, int pageLevel) {
      this.blocks = blocks;
      this.pageLevel = pageLevel;
   }

   int blocks() {
      return this.blocks;
   }

   int pageLevel() {
      return this.pageLevel;
   }

   public static LodGrid current() {
      return current;
   }

   public Component label() {
      return this == ADAPTIVE ? Component.translatable("caustica_horizon_voxy.grid.adaptive") : Component.literal(this.blocks + "×" + this.blocks);
   }

   public static void save(LodGrid grid) {
      if (grid != current) {
         Path temp = FILE.resolveSibling(FILE.getFileName() + ".tmp");

         try {
            Files.writeString(temp, grid.name() + "\n");

            try {
               Files.move(temp, FILE, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException var3) {
               Files.move(temp, FILE, StandardCopyOption.REPLACE_EXISTING);
            }

            current = grid;
         } catch (IOException var4) {
            LOGGER.warn("Could not save Voxy LOD grid size", var4);
         }
      }
   }

   private static LodGrid load() {
      try {
         return valueOf(Files.readString(FILE).strip());
      } catch (NoSuchFileException var1) {
         return ADAPTIVE;
      } catch (IllegalArgumentException | IOException var2) {
         LOGGER.warn("Could not load Voxy LOD grid size", var2);
         return ADAPTIVE;
      }
   }
}
