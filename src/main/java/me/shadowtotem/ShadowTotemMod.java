package me.shadowtotem;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;

public class ShadowTotemMod implements ModInitializer {

    @Override
    public void onInitialize() {
        ShadowTotems.load();

        ServerTickEvents.END_SERVER_TICK.register(ShadowTotems::tick);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> ShadowTotems.save());

        // Breaking a barrel must not drop its shadow totems.
        PlayerBlockBreakEvents.BEFORE.register((level, player, pos, state, blockEntity) -> {
            if (blockEntity instanceof BarrelBlockEntity barrel) ShadowTotems.stripShadows(barrel);
            return true;
        });
    }
}
