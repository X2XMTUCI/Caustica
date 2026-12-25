package dev.causticavoxy;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.resources.ResourceKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class SeedGenDetail {
   private static final Logger LOGGER = LoggerFactory.getLogger("Caustica Horizon Voxy Bridge");
   private static SeedGenDetail.Hooks hooks = find();

   private SeedGenDetail() {
   }

   static boolean active(ClientLevel level) {
      SeedGenDetail.Hooks api = hooks;
      if (api == null) {
         return false;
      } else {
         try {
            return (Boolean)api.running.invoke(null, level.dimension()) && api.continuous.getBoolean(api.config.invoke(null));
         } catch (ReflectiveOperationException var3) {
            disable(var3);
            return false;
         }
      }
   }

   static void request(long key) {
      SeedGenDetail.Hooks api = hooks;
      if (api != null) {
         try {
            api.ask.invoke(null, key);
         } catch (ReflectiveOperationException var4) {
            disable(var4);
         }
      }
   }

   private static SeedGenDetail.Hooks find() {
      if (!FabricLoader.getInstance().isModLoaded("voxyseedgen")) {
         return null;
      } else {
         try {
            Class<?> fill = Class.forName("mobius.voxyseedgen.voxy.SeedFill");
            Class<?> requests = Class.forName("mobius.voxyseedgen.voxy.DetailRequests");
            Class<?> config = Class.forName("mobius.voxyseedgen.config.VoxySeedGenConfig");
            return new SeedGenDetail.Hooks(
               fill.getMethod("runningIn", ResourceKey.class), config.getMethod("get"), config.getField("continuous"), requests.getMethod("asked", long.class)
            );
         } catch (LinkageError | ReflectiveOperationException var3) {
            LOGGER.warn("Voxy SeedGen detail requests unavailable", var3);
            return null;
         }
      }
   }

   private static void disable(ReflectiveOperationException e) {
      hooks = null;
      LOGGER.warn("Could not send Voxy SeedGen detail requests", e);
   }

   private record Hooks(Method running, Method config, Field continuous, Method ask) {
   }
}
