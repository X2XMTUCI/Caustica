package dev.comfyfluffy.caustica.mixin;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassDescriptor.Attachment;
import dev.comfyfluffy.caustica.client.PhysicsModCompat;
import java.util.List;
import java.util.Optional;
import org.joml.Vector4fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(RenderPass.class)
public abstract class PhysicsModPipelineMixin {
   @Shadow
   @Final
   private List<Attachment<Optional<Vector4fc>>> colorAttachments;

   @ModifyVariable(method = "setPipeline", at = @At("HEAD"), argsOnly = true)
   private RenderPipeline caustica$physicsOverlayBlend(RenderPipeline var1) {
      return this.colorAttachments.size() != 1 ? var1 : PhysicsModCompat.pipeline(this.colorAttachments.getFirst().textureView(), var1);
   }
}
