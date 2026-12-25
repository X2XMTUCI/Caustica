package dev.causticavoxy;

import java.util.List;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

public final class BridgeMixins implements IMixinConfigPlugin {
   public boolean shouldApplyMixin(String target, String mixin) {
      return !mixin.startsWith("dev.causticavoxy.mixin.Physics") || FabricLoader.getInstance().isModLoaded("physicsmod");
   }

   public void onLoad(String name) {
   }

   public String getRefMapperConfig() {
      return null;
   }

   public void acceptTargets(Set<String> own, Set<String> others) {
   }

   public List<String> getMixins() {
      return null;
   }

   public void preApply(String target, ClassNode node, String name, IMixinInfo info) {
   }

   public void postApply(String target, ClassNode node, String name, IMixinInfo info) {
   }
}
