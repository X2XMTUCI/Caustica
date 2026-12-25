package dev.causticavoxy.mixin;

import dev.comfyfluffy.caustica.rt.entity.RtEntityTextures;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(value = RtEntityTextures.class, remap = false)
public interface PhysicsTextureSlot {
   @Invoker("slotForView")
   int causticaVoxy$slot(long var1);
}
