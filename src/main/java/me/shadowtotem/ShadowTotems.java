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
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.Level;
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
 * Every totem you put into a barrel gets a hidden "link" tag. The barrel gets a shadow totem with the
 * same tag (it looks like a completely normal totem). When THAT exact totem pops, its shadows vanish.
 * Popping any other totem does nothing.
 */
public final class ShadowTotems {

    private ShadowTotems() {}

    private static final String KEY_LINK = "totem_link";     // on the real totem
    private static final String KEY_SHADOW = "shadow_of";    // on the shadow: which real totem it belongs to
    private static final String KEY_LEGACY = "shadow_owner"; // shadows made by the first version

    // ---------- saved data: which barrels hold a shadow of which totem ----------

    private static class Spot {
        String dim;
        int x, y, z;

        boolean same(Spot o) {
            return dim.equals(o.dim) && x == o.x && y == o.y && z == o.z;
        }
    }

    private static class Data {
        Map<String, List<Spot>> spots = new HashMap<>(); // link id -> barrels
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

    // ---------- item tags ----------

    private static String readTag(ItemStack s, String key) {
        if (s.isEmpty() || !s.is(Items.TOTEM_OF_UNDYING)) return null;
        CustomData d = s.get(DataComponents.CUSTOM_DATA);
        if (d == null) return null;
        return d.copyTag().getString(key).orElse(null);
    }

    /** The link of a shadow totem, or null if this is not a shadow. */
    private static String shadowLink(ItemStack s) {
        String link = readTag(s, KEY_SHADOW);
        return link != null ? link : readTag(s, KEY_LEGACY);
    }

    /** The link of a real (tagged) totem, or null. */
    private static String realLink(ItemStack s) {
        return readTag(s, KEY_LINK);
    }

    private static boolean isReal(ItemStack s) {
        return !s.isEmpty() && s.is(Items.TOTEM_OF_UNDYING) && shadowLink(s) == null;
    }

    private static ItemStack makeShadow(String link) {
        ItemStack s = new ItemStack(Items.TOTEM_OF_UNDYING);
        CompoundTag tag = new CompoundTag();
        tag.putString(KEY_SHADOW, link);
        s.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return s;
    }

    private static void tagReal(ItemStack real, String link) {
        CustomData d = real.get(DataComponents.CUSTOM_DATA);
        CompoundTag tag = d != null ? d.copyTag() : new CompoundTag();
        tag.putString(KEY_LINK, link);
        real.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
    }

    private static boolean hasShadow(BarrelBlockEntity barrel, String link) {
        for (int i = 0; i < barrel.getContainerSize(); i++) {
            if (link.equals(shadowLink(barrel.getItem(i)))) return true;
        }
        return false;
    }

    static void stripShadows(BarrelBlockEntity barrel) {
        for (int i = 0; i < barrel.getContainerSize(); i++) {
            if (shadowLink(barrel.getItem(i)) != null) barrel.setItem(i, ItemStack.EMPTY);
        }
    }

    private static void bar(ServerPlayer p, String text) {
        p.sendSystemMessage(Component.literal(text).withStyle(ChatFormatting.GRAY), true);
    }

    // ---------- every tick ----------

    private static final Map<UUID, Integer> lastPops = new HashMap<>();

    /** What was in a player's hands at the end of the last tick. */
    private static final class Hands {
        boolean mainTotem, offTotem;
        String mainLink, offLink;
    }

    private static final Map<UUID, Hands> hands = new HashMap<>();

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

    private static Hands snapshot(ServerPlayer p) {
        Hands h = new Hands();
        ItemStack m = p.getMainHandItem();
        ItemStack o = p.getOffhandItem();
        h.mainTotem = isReal(m);
        h.mainLink = h.mainTotem ? realLink(m) : null;
        h.offTotem = isReal(o);
        h.offLink = h.offTotem ? realLink(o) : null;
        return h;
    }

    /**
     * A pop adds one to the "totem used" statistic. Vanilla uses the totem in the main hand first,
     * otherwise the offhand, so we look at what was in the hands one tick ago to see WHICH totem popped.
     */
    private static void checkPop(MinecraftServer server, ServerPlayer p) {
        int now = p.getStats().getValue(Stats.ITEM_USED.get(Items.TOTEM_OF_UNDYING));
        Integer prev = lastPops.put(p.getUUID(), now);
        Hands before = hands.get(p.getUUID());
        if (prev != null && now > prev && before != null) {
            String link = before.mainTotem ? before.mainLink : (before.offTotem ? before.offLink : null);
            if (link != null) {
                removeShadows(server, link, p);
            } else {
                ShadowTotemMod.LOGGER.info("{} popped a totem that has no shadow.", p.getName().getString());
            }
        }
        hands.put(p.getUUID(), snapshot(p));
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

    /** A real totem just landed in a barrel slot: tag it, leave a shadow, give the real one back. */
    private static void convert(ServerPlayer p, ChestMenu menu, BarrelBlockEntity barrel, int slot) {
        ItemStack real = barrel.getItem(slot).copy();
        barrel.setItem(slot, ItemStack.EMPTY);

        String link = realLink(real);
        if (link == null) {
            link = UUID.randomUUID().toString();
            tagReal(real, link); // the totem you keep is now the "key" of its shadows
        }

        if (hasShadow(barrel, link)) {
            bar(p, "This totem already has a shadow in this barrel.");
        } else {
            barrel.setItem(slot, makeShadow(link));
            register(link, barrel);
            bar(p, "Shadow totem created.");
            ShadowTotemMod.LOGGER.info("Shadow totem created for {}", p.getName().getString());
        }

        if (menu.getCarried().isEmpty()) menu.setCarried(real);
        else if (!p.getInventory().add(real)) p.drop(real, false);
    }

    private static void register(String link, BarrelBlockEntity barrel) {
        Level level = barrel.getLevel();
        if (level == null) return;
        Spot s = new Spot();
        s.dim = level.dimension().toString();
        s.x = barrel.getBlockPos().getX();
        s.y = barrel.getBlockPos().getY();
        s.z = barrel.getBlockPos().getZ();
        List<Spot> list = data.spots.computeIfAbsent(link, k -> new ArrayList<>());
        for (Spot o : list) if (o.same(s)) return;
        list.add(s);
        dirty = true;
    }

    /** Shadows can't leave a barrel: anything that ends up with a player is deleted. */
    private static void purge(ServerPlayer p, ChestMenu menu) {
        boolean any = false;
        if (menu != null && shadowLink(menu.getCarried()) != null) {
            menu.setCarried(ItemStack.EMPTY);
            any = true;
        }
        Inventory inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (shadowLink(inv.getItem(i)) != null) {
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

    /** Remove every shadow that belongs to this exact totem, in every barrel. */
    private static void removeShadows(MinecraftServer server, String link, ServerPlayer popper) {
        List<Spot> spots = data.spots.remove(link);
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
                    if (link.equals(shadowLink(barrel.getItem(i)))) {
                        barrel.setItem(i, ItemStack.EMPTY);
                        removed++;
                    }
                }
            }
        }
        bar(popper, "Totem popped: " + removed + " shadow totem(s) vanished.");
        ShadowTotemMod.LOGGER.info("Linked totem popped: removed {} shadow totem(s)", removed);
    }
}
