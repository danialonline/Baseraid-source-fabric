package dev.baseraid;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * BaseRaid (Fabric, server-side):
 *  1. TNT-only base protection and raiding
 *  2. Pumpkin helmet restriction
 *  3. Player interrogation and loot transfer
 */
public class BaseRaidMod implements ModInitializer {
    public static final Logger LOG = LoggerFactory.getLogger("baseraid");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    // ------------------------------------------------------------------ data

    public static final class Config {
        public int claimRadius = 16;
        public int maxClaimsPerPlayer = 1;
        public boolean offlineProtection = false;   // true = base can't be TNT'd while all members are offline
        public boolean pumpkinRestricted = true;
        /** Player names (case-insensitive). "*" = everyone. */
        public List<String> pumpkinAllowed = new ArrayList<>();
        public List<String> interrogators = new ArrayList<>();
        public List<String> bypass = new ArrayList<>();   // ignore base protection
        public double interrogationRange = 5.0;
        public int interrogationSeconds = 30;
        public int maxItems = 3;
        public int cooldownSeconds = 300;
    }

    public static final class Claim {
        public String owner;
        public String ownerName;
        public String dim;
        public int cx, cz, r;
        public Map<String, String> members = new HashMap<>();   // uuid -> name

        boolean contains(String d, int x, int z) {
            return dim.equals(d) && Math.abs(x - cx) <= r && Math.abs(z - cz) <= r;
        }

        boolean overlaps(String d, int x, int z, int rr) {
            return dim.equals(d) && Math.abs(cx - x) <= r + rr && Math.abs(cz - z) <= r + rr;
        }

        boolean isMember(UUID u) {
            String s = u.toString();
            return owner.equals(s) || (members != null && members.containsKey(s));
        }
    }

    public static final class Session {
        final UUID cop, target;
        final SimpleContainer gui = new SimpleContainer(54);
        int taken = 0;
        long endTick;
        double x, y, z;

        Session(UUID cop, UUID target) { this.cop = cop; this.target = target; }
    }

    static Config cfg = new Config();
    static final List<Claim> claims = new ArrayList<>();
    static final Map<UUID, Session> sessions = new HashMap<>();   // keyed by target
    static final Map<UUID, Long> cooldownUntil = new HashMap<>(); // keyed by interrogator, server tick
    static MinecraftServer server;

    // ------------------------------------------------------------- lifecycle

    @Override
    public void onInitialize() {
        load();

        ServerLifecycleEvents.SERVER_STARTED.register(s -> server = s);
        ServerLifecycleEvents.SERVER_STOPPING.register(s -> {
            for (Session sess : new ArrayList<>(sessions.values())) end(sess, true);
            saveClaims();
        });

        // ---- 1. protection: players
        PlayerBlockBreakEvents.BEFORE.register((level, player, pos, state, be) -> {
            if (level.isClientSide()) return true;
            if (!canBuild(player, level, pos)) {
                player.displayClientMessage(Component.literal("This base can only be broken into with TNT."), true);
                return false;
            }
            return true;
        });

        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (level.isClientSide()) return InteractionResult.PASS;
            BlockPos clicked = hit.getBlockPos();
            BlockPos placed = clicked.relative(hit.getDirection());
            if (!canBuild(player, level, clicked) || !canBuild(player, level, placed)) {
                player.displayClientMessage(Component.literal("You can't use or build in someone else's base."), true);
                return InteractionResult.FAIL;
            }
            return InteractionResult.PASS;
        });

        // ---- 2 + 3. per-tick work
        ServerTickEvents.END_SERVER_TICK.register(s -> {
            if (cfg.pumpkinRestricted) {
                for (ServerPlayer p : s.getPlayerList().getPlayers()) enforcePumpkin(p);
            }
            tickSessions(s);
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, s) -> endFor(handler.getPlayer().getUUID()));
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> endFor(entity.getUUID()));

        // ---- commands
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            dispatcher.register(Commands.literal("base")
                .then(Commands.literal("claim").executes(c -> claim(c.getSource().getPlayerOrException())))
                .then(Commands.literal("unclaim").executes(c -> unclaim(c.getSource().getPlayerOrException())))
                .then(Commands.literal("info").executes(c -> info(c.getSource().getPlayerOrException())))
                .then(Commands.literal("trust").then(Commands.argument("player", EntityArgument.player())
                    .executes(c -> trust(c.getSource().getPlayerOrException(), EntityArgument.getPlayer(c, "player")))))
                .then(Commands.literal("untrust").then(Commands.argument("name", StringArgumentType.word())
                    .executes(c -> untrust(c.getSource().getPlayerOrException(), StringArgumentType.getString(c, "name"))))));

            dispatcher.register(Commands.literal("interrogate")
                .then(Commands.literal("release").executes(c -> release(c.getSource().getPlayerOrException())))
                .then(Commands.argument("player", EntityArgument.player())
                    .executes(c -> interrogate(c.getSource().getPlayerOrException(), EntityArgument.getPlayer(c, "player")))));
        });

        LOG.info("BaseRaid loaded: {} claims", claims.size());
    }

    // --------------------------------------------------------------- storage

    private static Path dir() { return FabricLoader.getInstance().getConfigDir(); }

    private static void load() {
        try {
            Path cf = dir().resolve("baseraid-config.json");
            if (Files.exists(cf)) {
                cfg = GSON.fromJson(Files.readString(cf), Config.class);
            } else {
                Files.writeString(cf, GSON.toJson(cfg));
            }
            Path cl = dir().resolve("baseraid-claims.json");
            if (Files.exists(cl)) {
                Type t = new TypeToken<List<Claim>>() {}.getType();
                List<Claim> loaded = GSON.fromJson(Files.readString(cl), t);
                if (loaded != null) {
                    for (Claim c : loaded) if (c.members == null) c.members = new HashMap<>();
                    claims.addAll(loaded);
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.error("Could not load BaseRaid data", e);
        }
    }

    static void saveClaims() {
        try {
            Files.writeString(dir().resolve("baseraid-claims.json"), GSON.toJson(claims));
        } catch (IOException e) {
            LOG.error("Could not save claims", e);
        }
    }

    // --------------------------------------------------------------- helpers

    private static void msg(Player p, String text) { p.displayClientMessage(Component.literal(text), false); }

    private static String name(Player p) { return p.getName().getString(); }

    private static boolean listed(List<String> list, Player p) {
        if (list == null) return false;
        String n = name(p);
        for (String s : list) if (s.equals("*") || s.equalsIgnoreCase(n)) return true;
        return false;
    }

    private static String dimOf(Level level) { return level.dimension().toString(); }

    private static Claim claimAt(String dim, int x, int z) {
        for (Claim c : claims) if (c.contains(dim, x, z)) return c;
        return null;
    }

    private static boolean canBuild(Player p, Level level, BlockPos pos) {
        Claim c = claimAt(dimOf(level), pos.getX(), pos.getZ());
        return c == null || c.isMember(p.getUUID()) || listed(cfg.bypass, p);
    }

    private static boolean raidable(MinecraftServer s, Claim c) {
        if (!cfg.offlineProtection) return true;
        if (s.getPlayerList().getPlayer(UUID.fromString(c.owner)) != null) return true;
        for (String m : c.members.keySet()) {
            if (s.getPlayerList().getPlayer(UUID.fromString(m)) != null) return true;
        }
        return false;
    }

    // ========================================== 1. TNT-ONLY PROTECTION (explosions)

    /** Called from the explosion mixin: strip protected blocks unless this is primed TNT on a raidable base. */
    public static void filterExplosion(ServerLevel level, Entity source, List<BlockPos> blocks) {
        boolean tnt = source instanceof PrimedTnt;
        String dim = dimOf(level);
        MinecraftServer s = level.getServer();
        try {
            blocks.removeIf(pos -> {
                Claim c = claimAt(dim, pos.getX(), pos.getZ());
                return c != null && !(tnt && raidable(s, c));
            });
        } catch (UnsupportedOperationException e) {
            LOG.error("Explosion block list was immutable; base protection skipped", e);
        }
    }

    // ================================================ 2. PUMPKIN HELMET RESTRICTION

    private static void enforcePumpkin(ServerPlayer p) {
        ItemStack head = p.getItemBySlot(EquipmentSlot.HEAD);
        if (head.isEmpty() || !head.is(Items.CARVED_PUMPKIN)) return;
        if (listed(cfg.pumpkinAllowed, p)) return;
        ItemStack removed = head.copy();
        p.setItemSlot(EquipmentSlot.HEAD, ItemStack.EMPTY);
        if (!p.getInventory().add(removed)) p.drop(removed, false);
        p.displayClientMessage(Component.literal("You are not allowed to wear a pumpkin helmet."), true);
    }

    // ============================================ 3. INTERROGATION & LOOT TRANSFER

    private static void refresh(Session s, ServerPlayer target) {
        for (int i = 0; i < 54; i++) {
            if (i <= 40) {
                s.gui.setItem(i, target.getInventory().getItem(i).copy());
            } else {
                ItemStack pane = new ItemStack(Items.GRAY_STAINED_GLASS_PANE);
                pane.set(DataComponents.CUSTOM_NAME, Component.literal(" "));
                s.gui.setItem(i, pane);
            }
        }
    }

    private static Session byCop(UUID cop) {
        for (Session s : sessions.values()) if (s.cop.equals(cop)) return s;
        return null;
    }

    private static int interrogate(ServerPlayer cop, ServerPlayer target) {
        if (!listed(cfg.interrogators, cop)) { msg(cop, "You are not allowed to interrogate."); return 0; }
        if (cop == target) { msg(cop, "You can't interrogate yourself."); return 0; }
        if (byCop(cop.getUUID()) != null) { msg(cop, "You are already interrogating someone."); return 0; }
        if (sessions.containsKey(target.getUUID())) { msg(cop, "That player is already being interrogated."); return 0; }
        if (cop.level() != target.level() || cop.distanceTo(target) > cfg.interrogationRange) {
            msg(cop, "You must be closer to your target.");
            return 0;
        }
        long now = server.getTickCount();
        Long until = cooldownUntil.get(cop.getUUID());
        if (until != null && now < until) {
            msg(cop, "Interrogation on cooldown for " + ((until - now) / 20 + 1) + "s.");
            return 0;
        }
        cooldownUntil.put(cop.getUUID(), now + cfg.cooldownSeconds * 20L);

        Session s = new Session(cop.getUUID(), target.getUUID());
        s.endTick = now + cfg.interrogationSeconds * 20L;
        s.x = target.getX(); s.y = target.getY(); s.z = target.getZ();
        refresh(s, target);
        target.closeContainer();
        sessions.put(target.getUUID(), s);

        msg(target, name(cop) + " is interrogating you. You cannot move.");
        cop.openMenu(new SimpleMenuProvider(
            (id, inv, p) -> new InterrogationMenu(id, inv, s.gui, s),
            Component.literal("Interrogating " + name(target))));
        msg(cop, "Click an item to take it (max " + cfg.maxItems + " stacks).");
        return 1;
    }

    static void transfer(Session s, ServerPlayer cop, int slot) {
        if (!cop.getUUID().equals(s.cop)) return;
        ServerPlayer target = server.getPlayerList().getPlayer(s.target);
        if (target == null) { end(s, true); return; }
        ItemStack it = target.getInventory().getItem(slot);
        if (it.isEmpty()) return;
        if (s.taken >= cfg.maxItems) { msg(cop, "Transfer limit reached."); return; }

        ItemStack moving = it.copy();
        int before = moving.getCount();
        boolean fully = cop.getInventory().add(moving);
        if (fully || moving.isEmpty()) {
            target.getInventory().setItem(slot, ItemStack.EMPTY);
        } else if (moving.getCount() == before) {
            msg(cop, "Your inventory is full.");
            return;
        } else {
            it.setCount(moving.getCount());
        }
        s.taken++;
        refresh(s, target);
    }

    static void end(Session s, boolean closeGui) {
        if (sessions.remove(s.target) == null) return;
        ServerPlayer cop = server.getPlayerList().getPlayer(s.cop);
        ServerPlayer target = server.getPlayerList().getPlayer(s.target);
        if (cop != null) {
            if (closeGui && cop.containerMenu instanceof InterrogationMenu m && m.session == s) cop.closeContainer();
            msg(cop, "Interrogation ended.");
        }
        if (target != null) msg(target, "The interrogation is over.");
    }

    private static void endFor(UUID id) {
        Session asTarget = sessions.get(id);
        if (asTarget != null) end(asTarget, true);
        Session asCop = byCop(id);
        if (asCop != null) end(asCop, true);
    }

    private static void tickSessions(MinecraftServer s) {
        if (sessions.isEmpty()) return;
        long now = s.getTickCount();
        for (Session sess : new ArrayList<>(sessions.values())) {
            ServerPlayer cop = s.getPlayerList().getPlayer(sess.cop);
            ServerPlayer target = s.getPlayerList().getPlayer(sess.target);
            if (cop == null || target == null || now >= sess.endTick) { end(sess, true); continue; }
            if (target.distanceToSqr(sess.x, sess.y, sess.z) > 0.04) {
                target.connection.teleport(sess.x, sess.y, sess.z, target.getYRot(), target.getXRot());
            }
        }
    }

    private static int release(ServerPlayer cop) {
        Session s = byCop(cop.getUUID());
        if (s == null) { msg(cop, "You aren't interrogating anyone."); return 0; }
        end(s, true);
        return 1;
    }

    // ------------------------------------------------------------ base commands

    private static int claim(ServerPlayer p) {
        String owner = p.getUUID().toString();
        long owned = claims.stream().filter(c -> c.owner.equals(owner)).count();
        if (owned >= cfg.maxClaimsPerPlayer) { msg(p, "You already have the maximum number of bases."); return 0; }
        String dim = dimOf(p.level());
        int x = p.blockPosition().getX(), z = p.blockPosition().getZ();
        for (Claim c : claims) {
            if (c.overlaps(dim, x, z, cfg.claimRadius)) { msg(p, "That would overlap another base."); return 0; }
        }
        Claim c = new Claim();
        c.owner = owner; c.ownerName = name(p); c.dim = dim; c.cx = x; c.cz = z; c.r = cfg.claimRadius;
        claims.add(c);
        saveClaims();
        msg(p, "Base claimed. Only TNT can damage it from now on.");
        return 1;
    }

    private static Claim here(ServerPlayer p) {
        return claimAt(dimOf(p.level()), p.blockPosition().getX(), p.blockPosition().getZ());
    }

    private static int unclaim(ServerPlayer p) {
        Claim c = here(p);
        if (c == null || (!c.owner.equals(p.getUUID().toString()) && !listed(cfg.bypass, p))) {
            msg(p, "Stand inside your own base.");
            return 0;
        }
        claims.remove(c);
        saveClaims();
        msg(p, "Base removed.");
        return 1;
    }

    private static int info(ServerPlayer p) {
        Claim c = here(p);
        if (c == null) { msg(p, "You're not in a base."); return 0; }
        msg(p, "Owner: " + c.ownerName + " | Trusted: " + String.join(", ", c.members.values()));
        return 1;
    }

    private static int trust(ServerPlayer p, ServerPlayer other) {
        Claim c = here(p);
        if (c == null || !c.owner.equals(p.getUUID().toString())) { msg(p, "Stand inside your own base."); return 0; }
        c.members.put(other.getUUID().toString(), name(other));
        saveClaims();
        msg(p, name(other) + " can now build in your base.");
        return 1;
    }

    private static int untrust(ServerPlayer p, String who) {
        Claim c = here(p);
        if (c == null || !c.owner.equals(p.getUUID().toString())) { msg(p, "Stand inside your own base."); return 0; }
        boolean removed = c.members.values().removeIf(n -> n.equalsIgnoreCase(who));
        if (!removed) { msg(p, "That player isn't trusted."); return 0; }
        saveClaims();
        msg(p, who + " was removed.");
        return 1;
    }
}
