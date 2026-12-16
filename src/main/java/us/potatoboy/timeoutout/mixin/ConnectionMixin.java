package us.potatoboy.timeoutout.mixin;

import net.minecraft.network.Connection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import us.potatoboy.timeoutout.TimeOutOut;

@Mixin(Connection.class)
public abstract class ConnectionMixin {
    @ModifyArg(method = "fromChannel", at = @At(
            value = "INVOKE",
            target = "Lio/netty/handler/timeout/ReadTimeoutHandler;<init>(I)V"
    ))
    private static int getReadTimeout(int timeout) {
        return TimeOutOut.getConfig().readTimeoutSeconds;
    }
}