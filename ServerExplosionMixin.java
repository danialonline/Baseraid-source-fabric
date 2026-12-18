package dev.baseraid.mixin;

import dev.baseraid.BaseRaidMod;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.ServerExplosion;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Removes claimed blocks from every explosion's block list unless the explosion was
 * caused by primed TNT (and the base is raidable).
 */
@Mixin(ServerExplosion.class)
public abstract class ServerExplosionMixin {

    @Inject(method = "interactWithBlocks", at = @At("HEAD"))
    private void baseraid$filterBlocks(List<BlockPos> blocks, CallbackInfo ci) {
        Explosion self = (Explosion) (Object) this;
        BaseRaidMod.filterExplosion(self.level(), self.getDirectSourceEntity(), blocks);
    }

    @Inject(method = "createFire", at = @At("HEAD"))
    private void baseraid$filterFire(List<BlockPos> blocks, CallbackInfo ci) {
        Explosion self = (Explosion) (Object) this;
        BaseRaidMod.filterExplosion(self.level(), self.getDirectSourceEntity(), blocks);
    }
}
