package me.shadowtotem;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.level.Level;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A shadow totem is a completely normal-looking totem that carries a hidden tag with its owner.
 * Put a real totem in a barrel: you keep it, the barrel gets a shadow. Pop a totem: your shadows vanish.
 */
public final class ShadowTotems {

    private ShadowTotems() {}

    private static final String KEY = "shadow_owner";

    // ---------- saved data: which barrels hold a shadow of which player ----------

    private static class Spot {
        String dim;
        int x, y, z;

        boolean same(Spot o) {
            return dim.equals(o.dim) && x == o.x && y == o.y && z == o.z;
        }
    }

    private static class Data {
        Map<String, List<Spot>> spots = new HashMap<>();
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static Data data = new Data();
    private static boolean dirty;

    private static Path path() {
        return FabricLoader.getInstance().getConfigDir().resolve("shadowtotem.json");
    }

    static void load() {
        Path p = path();
        if (!Files.exists(p)) return;
        try {
            Data d = GSON.fromJson(Files.readString(p), Data.class);
            if (d != null && d.spots != null) data = d;
        } catch (Exception ex) {
            System.err.println("[shadowtotem] Could not read data: " + ex.getMessage());
        }
    }

    static void save() {
        try {
            Files.createDirectories(path().getParent());
            Files.writeString(path(), GSON.toJson(data));
            dirty = false;
        } catch (IOException ex) {
            System.err.println("[shadowtotem] Could not save data: " + ex.getMessage());
        }
    }

    // ---------- the shadow item ----------

    private static ItemStack makeShadow(UUID owner) {
        ItemStack s = new ItemStack(Items.TOTEM_OF_UNDYING);
        CompoundTag tag = new CompoundTag();
        tag.putString(KEY, owner.toString());
        s.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return s;
    }

    /** The owner's UUID if this is a shadow totem, otherwise null. */
    private static String shadowOwner(ItemStack s) {
        if (s.isEmpty() || !s.is(Items.TOTEM_OF_UNDYING)) return null;
        CustomData d = s.get(DataComponents.CUSTOM_DATA);
        if (d == null) return null;
        return d.copyTag().getString(KEY).orElse(null);
    }

    private static boolean isReal(ItemStack s) {
        return !s.isEmpty() && s.is(Items.TOTEM_OF_UNDYING) && shadowOwner(s) == null;
    }

    private static boolean hasShadow(BarrelBlockEntity barrel, String owner) {
        for (int i = 0; i < barrel.getContainerSize(); i++) {
            if (owner.equals(shadowOwner(barrel.getItem(i)))) return true;
        }
        return false;
    }

    static void stripShadows(BarrelBlockEntity barrel) {
        for (int i = 0; i < barrel.getContainerSize(); i++) {
            if (shadowOwner(barrel.getItem(i)) != null) barrel.setItem(i, ItemStack.EMPTY);
        }
    }

    private static void bar(ServerPlayer p, String text) {
        p.sendSystemMessage(Component.literal(text).withStyle(ChatFormatting.GRAY), true);
    }

    // ---------- every tick ----------

    private static final Map<UUID, Integer> lastPops = new HashMap<>();

    /** What a player's open barrel looked like last tick (so we only react to NEW totems). */
    private static final class Watch {
        BlockPos pos;
        boolean[] real;
    }

    private static final Map<UUID, Watch> watches = new HashMap<>();

    static void tick(MinecraftServer server) {
        try {
            tickInner(server);
        } catch (Exception ex) {
            if (server.getTickCount() % 100 == 0) ShadowTotemMod.LOGGER.error("Shadow Totem tick failed", ex);
        }
    }

    private static void tickInner(MinecraftServer server) {
        int t = server.getTickCount();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            checkPop(server, p);

            AbstractContainerMenu menu = p.containerMenu;
            if (menu instanceof ChestMenu chest && chest.getContainer() instanceof BarrelBlockEntity barrel) {
                watchBarrel(p, chest, barrel);
                purge(p, chest);
            } else {
                watches.remove(p.getUUID());
                if (t % 5 == 0) purge(p, null);
            }
        }
        if (dirty && t % 600 == 0) save();
    }

    /** A pop adds one to the player's "totem used" statistic. */
    private static void checkPop(MinecraftServer server, ServerPlayer p) {
        int now = p.getStats().getValue(Stats.ITEM_USED.get(Items.TOTEM_OF_UNDYING));
        Integer prev = lastPops.put(p.getUUID(), now);
        if (prev != null && now > prev) removeAllShadows(server, p.getUUID().toString());
    }

    private static void watchBarrel(ServerPlayer p, ChestMenu menu, BarrelBlockEntity barrel) {
        int size = barrel.getContainerSize();
        Watch w = watches.get(p.getUUID());
        if (w == null || !w.pos.equals(barrel.getBlockPos()) || w.real.length != size) {
            w = new Watch();
            w.pos = barrel.getBlockPos().immutable();
            w.real = new boolean[size];
            for (int i = 0; i < size; i++) w.real[i] = isReal(barrel.getItem(i));
            watches.put(p.getUUID(), w);
            return;
        }
        boolean changed = false;
        for (int i = 0; i < size; i++) {
            boolean real = isReal(barrel.getItem(i));
            if (real && !w.real[i]) {
                convert(p, menu, barrel, i);
                changed = true;
                real = isReal(barrel.getItem(i));
            }
            w.real[i] = real;
        }
        if (changed) menu.broadcastChanges();
    }

    /** A real totem just landed in a barrel slot: swap it for a shadow and give the real one back. */
    private static void convert(ServerPlayer p, ChestMenu menu, BarrelBlockEntity barrel, int slot) {
        ItemStack real = barrel.getItem(slot).copy();
        barrel.setItem(slot, ItemStack.EMPTY);

        String owner = p.getUUID().toString();
        if (hasShadow(barrel, owner)) {
            bar(p, "You already have a shadow totem in this barrel.");
        } else {
            barrel.setItem(slot, makeShadow(p.getUUID()));
            register(owner, barrel);
            bar(p, "Shadow totem created.");
            ShadowTotemMod.LOGGER.info("Shadow totem created for {}", p.getName().getString());
        }

        if (menu.getCarried().isEmpty()) menu.setCarried(real);
        else if (!p.getInventory().add(real)) p.drop(real, false);
    }

    private static void register(String owner, BarrelBlockEntity barrel) {
        Level level = barrel.getLevel();
        if (level == null) return;
        Spot s = new Spot();
        s.dim = level.dimension().toString();
        s.x = barrel.getBlockPos().getX();
        s.y = barrel.getBlockPos().getY();
        s.z = barrel.getBlockPos().getZ();
        List<Spot> list = data.spots.computeIfAbsent(owner, k -> new ArrayList<>());
        for (Spot o : list) if (o.same(s)) return;
        list.add(s);
        dirty = true;
    }

    /** Shadows can't leave a barrel: anything that ends up with a player is deleted. */
    private static void purge(ServerPlayer p, ChestMenu menu) {
        boolean any = false;
        if (menu != null && shadowOwner(menu.getCarried()) != null) {
            menu.setCarried(ItemStack.EMPTY);
            any = true;
        }
        Inventory inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (shadowOwner(inv.getItem(i)) != null) {
                inv.setItem(i, ItemStack.EMPTY);
                any = true;
            }
        }
        if (any) p.containerMenu.broadcastChanges();
    }

    // ---------- the pop ----------

    private static ServerLevel findLevel(MinecraftServer server, String dim) {
        for (ServerLevel l : server.getAllLevels()) {
            if (l.dimension().toString().equals(dim)) return l;
        }
        return null;
    }

    /** Remove every shadow totem belonging to this player, in every barrel. */
    private static void removeAllShadows(MinecraftServer server, String owner) {
        List<Spot> spots = data.spots.remove(owner);
        if (spots == null) return;
        dirty = true;
        int removed = 0;
        for (Spot s : spots) {
            ServerLevel level = findLevel(server, s.dim);
            if (level == null) continue;
            BlockPos pos = new BlockPos(s.x, s.y, s.z);
            level.getChunkAt(pos); // make sure the barrel's chunk is loaded
            if (level.getBlockEntity(pos) instanceof BarrelBlockEntity barrel) {
                for (int i = 0; i < barrel.getContainerSize(); i++) {
                    if (owner.equals(shadowOwner(barrel.getItem(i)))) {
                        barrel.setItem(i, ItemStack.EMPTY);
                        removed++;
                    }
                }
            }
        }
        ServerPlayer who = server.getPlayerList().getPlayer(UUID.fromString(owner));
        if (who != null) bar(who, "Totem popped: " + removed + " shadow totem(s) vanished.");
        ShadowTotemMod.LOGGER.info("Totem pop: removed {} shadow totem(s)", removed);
    }
}
