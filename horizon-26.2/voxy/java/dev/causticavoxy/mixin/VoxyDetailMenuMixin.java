package dev.causticavoxy.mixin;

import dev.causticavoxy.LodGrid;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import me.cortex.voxy.client.config.VoxyConfigMenu;
import me.cortex.voxy.client.config.SodiumConfigBuilder.EnumOption;
import me.cortex.voxy.client.config.SodiumConfigBuilder.Group;
import me.cortex.voxy.client.config.SodiumConfigBuilder.Option;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.ModifyArgs;
import org.spongepowered.asm.mixin.injection.Slice;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;

@Mixin(value = VoxyConfigMenu.class, remap = false)
abstract class VoxyDetailMenuMixin {
   @ModifyArg(
      method = "registerConfigLate",
      slice = @Slice(from = @At(value = "CONSTANT", args = "stringValue=voxy.config.rendering")),
      at = @At(
         value = "INVOKE",
         target = "Lme/cortex/voxy/client/config/SodiumConfigBuilder$Page;<init>(Lnet/minecraft/network/chat/Component;[Lme/cortex/voxy/client/config/SodiumConfigBuilder$Group;)V"
      ),
      index = 1
   )
   private Group[] causticaVoxy$addGridSize(Group[] groups) {
      EnumOption<LodGrid> option = new EnumOption<LodGrid>(
            "caustica_horizon_voxy:grid_size", LodGrid.class, Component.translatable("caustica_horizon_voxy.grid"), LodGrid::current, LodGrid::save
         )
         .setNameProvider(LodGrid::label);
      Group[] updated = Arrays.copyOf(groups, groups.length + 1);
      updated[groups.length] = new Group(new Option[]{option});
      return updated;
   }

   @ModifyArgs(
      method = "registerConfigLate",
      slice = @Slice(
         from = @At(value = "CONSTANT", args = "stringValue=voxy:subdivsize"),
         to = @At(value = "CONSTANT", args = "stringValue=voxy:render_distance")
      ),
      at = @At(
         value = "INVOKE",
         target = "Lme/cortex/voxy/client/config/SodiumConfigBuilder$IntOption;<init>(Ljava/lang/String;Lnet/minecraft/network/chat/Component;Ljava/util/function/Supplier;Ljava/util/function/Consumer;Lnet/caffeinemc/mods/sodium/api/config/option/Range;)V"
      )
   )
   private void causticaVoxy$showDetail(Args args) {
      Supplier<Integer> readSubdivision = (Supplier<Integer>)args.get(2);
      Consumer<Integer> writeSubdivision = (Consumer<Integer>)args.get(3);
      args.set(1, Component.translatable("caustica_horizon_voxy.detail"));
      args.set(2, (Supplier<Integer>)() -> Math.clamp((long)(100 - readSubdivision.get()), 0, 100));
      args.set(3, (Consumer<Integer>)detail -> writeSubdivision.accept(100 - detail));
   }

   @ModifyArg(
      method = "registerConfigLate",
      slice = @Slice(
         from = @At(value = "CONSTANT", args = "stringValue=voxy:subdivsize"),
         to = @At(value = "CONSTANT", args = "stringValue=voxy:render_distance")
      ),
      at = @At(
         value = "INVOKE",
         target = "Lme/cortex/voxy/client/config/SodiumConfigBuilder$IntOption;setFormatter(Ljava/util/function/IntFunction;)Lme/cortex/voxy/client/config/SodiumConfigBuilder$IntOption;"
      ),
      index = 0
   )
   private IntFunction<Component> causticaVoxy$formatDetail(IntFunction<Component> original) {
      return detail -> Component.literal(detail + "%");
   }
}
