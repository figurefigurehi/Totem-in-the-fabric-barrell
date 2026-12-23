package me.shadowtotem;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ShadowTotemMod implements ModInitializer {

    public static final Logger LOGGER = LoggerFactory.getLogger("shadowtotem");

    @Override
    public void onInitialize() {
        LOGGER.info("Shadow Totem loaded.");
        ShadowTotems.load();

        ServerTickEvents.END_SERVER_TICK.register(ShadowTotems::tick);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> ShadowTotems.save());

        // Proof that the mod is running (shown once when you join a world).
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
                handler.player.sendSystemMessage(
                        Component.literal("[Shadow Totem] active").withStyle(ChatFormatting.DARK_GRAY)));

        // Breaking a barrel must not drop its shadow totems.
        PlayerBlockBreakEvents.BEFORE.register((level, player, pos, state, blockEntity) -> {
            if (blockEntity instanceof BarrelBlockEntity barrel) ShadowTotems.stripShadows(barrel);
            return true;
        });
    }
}
