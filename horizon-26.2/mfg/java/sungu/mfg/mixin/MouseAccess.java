package sungu.mfg.mixin;
import sungu.mfg.Warp;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
@Mixin(value=MouseHandler.class,remap=false)
public interface MouseAccess {
    @Accessor("accumulatedDX") double mfgDX();
    @Accessor("accumulatedDY") double mfgDY();
}
