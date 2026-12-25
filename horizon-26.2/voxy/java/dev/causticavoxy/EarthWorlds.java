package dev.causticavoxy;

import java.lang.reflect.Method;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.multiplayer.ClientLevel;

final class EarthWorlds {
   private static final Method CUBIC = find();

   private EarthWorlds() {
   }

   static boolean isCubic(ClientLevel level) {
      if (CUBIC == null) {
         return false;
      } else {
         try {
            return CUBIC.invoke(null, level) != null;
         } catch (ReflectiveOperationException var2) {
            throw new IllegalStateException("Could not check the active Earth Platform dimension", var2);
         }
      }
   }

   private static Method find() {
      if (!FabricLoader.getInstance().isModLoaded("earthplatform")) {
         return null;
      } else {
         try {
            Class<?> cubic = Class.forName("io.earthplatform.minecraft.cubic.CubicLevel");

            for (Method method : cubic.getMethods()) {
               if (method.getName().equals("of") && method.getParameterCount() == 1 && method.getParameterTypes()[0].isAssignableFrom(ClientLevel.class)) {
                  return method;
               }
            }

            return null;
         } catch (ClassNotFoundException var5) {
            return null;
         }
      }
   }
}
