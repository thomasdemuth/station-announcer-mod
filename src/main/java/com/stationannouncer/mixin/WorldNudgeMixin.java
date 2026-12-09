package com.stationannouncer.mixin;

import com.stationannouncer.block.Nudge;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Every world carries its nudged-block offsets (see {@link Nudge}); null = none. */
@Mixin(World.class)
public abstract class WorldNudgeMixin implements Nudge.Holder {
    @Unique
    private volatile Long2LongMap stationAnnouncer$nudgeMap;

    @Override
    public Long2LongMap stationAnnouncer$nudges() {
        return stationAnnouncer$nudgeMap;
    }

    @Override
    public void stationAnnouncer$setNudges(Long2LongMap map) {
        stationAnnouncer$nudgeMap = map;
    }
}
