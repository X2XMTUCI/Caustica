package dev.causticavoxy.mixin;

import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(targets = "net.minecraft.network.PacketProcessor$ListenerAndPacket")
public interface QueuedClientPacket {
   @Accessor("listener")
   PacketListener chunkStreaming$listener();

   @Accessor("packet")
   Packet<?> chunkStreaming$packet();
}
