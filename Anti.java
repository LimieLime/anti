package anti;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.Commands;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundOpenBookPacket;
import net.minecraft.network.protocol.game.ClientboundSetPlayerInventoryPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.Filterable;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.WrittenBookContent;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

public class Anti implements ModInitializer {
    static class Jailed {
        String dim; double x, y, z; float yaw, pitch; boolean release;
    }

    private final Path file = FabricLoader.getInstance().getConfigDir().resolve("anti-jail.json");
    private final Map<String, Jailed> jail = new HashMap<>();   // key = lowercase name
    private final Map<UUID, Integer> airTicks = new HashMap<>();
    private final Map<UUID, Double> lastY = new HashMap<>();

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTING.register(s -> load());

        CommandRegistrationCallback.EVENT.register((d, access, env) -> {
            d.register(Commands.literal("rules").executes(c -> {
                openRules(c.getSource().getPlayerOrException());
                return 1;
            }));
            d.register(Commands.literal("anti")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("catch")
                    .then(Commands.argument("user", StringArgumentType.word())
                        .executes(c -> {
                            ServerPlayer p = c.getSource().getServer().getPlayerList()
                                .getPlayerByName(StringArgumentType.getString(c, "user"));
                            if (p == null) return 0;
                            catchPlayer(p, "manual / anticheat");
                            return 1;
                        })))
                .then(Commands.literal("appeal")
                    .then(Commands.argument("user", StringArgumentType.word())
                        .executes(c -> {
                            String name = StringArgumentType.getString(c, "user");
                            Jailed j = jail.get(name.toLowerCase(Locale.ROOT));
                            if (j == null) {
                                c.getSource().sendFailure(Component.literal(name + " isn't stuck"));
                                return 0;
                            }
                            ServerPlayer p = c.getSource().getServer().getPlayerList().getPlayerByName(name);
                            if (p != null) release(p, j);
                            else { j.release = true; save(); }
                            c.getSource().sendSuccess(() -> Component.literal("Released " + name
                                + (p == null ? " (when they rejoin)" : "")), true);
                            return 1;
                        }))));
        });

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayer p = handler.getPlayer();
            Component button = Component.literal("rules").withStyle(s -> s
                .withColor(ChatFormatting.GREEN).withBold(true).withItalic(true).withUnderlined(true)
                .withClickEvent(new ClickEvent.RunCommand("/rules")));
            p.sendSystemMessage(Component.literal("imma be stricter now, check ").append(button));
            Jailed j = jail.get(key(p));
            if (j != null && j.release) release(p, j);
        });

        // the underworld is in the void, so block all damage or they just die
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((e, source, amount) ->
            !(e instanceof ServerPlayer p && jail.containsKey(key(p))));

        ServerTickEvents.END_SERVER_TICK.register(this::tick);
    }

    private static String key(ServerPlayer p) {
        return p.getGameProfile().name().toLowerCase(Locale.ROOT);
    }

    private void tick(MinecraftServer server) {
        for (ServerPlayer p : List.copyOf(server.getPlayerList().getPlayers())) {
            if (jail.containsKey(key(p))) {
                ServerLevel nether = server.getLevel(Level.NETHER);
                if (nether == null) continue;
                if (p.level() != nether || p.position().distanceToSqr(0, -150, 0) > 0.25) {
                    p.teleportTo(nether, 0, -150, 0, Set.of(), p.getYRot(), p.getXRot(), true);
                    p.setDeltaMovement(Vec3.ZERO);
                }
            } else {
                checkFly(p);
            }
        }
    }

    // careful on purpose: only flags hovering or rising in pure air for 4+ seconds
    private void checkFly(ServerPlayer p) {
        UUID id = p.getUUID();
        Double before = lastY.put(id, p.getY());
        AABB around = p.getBoundingBox().inflate(0.5, 1.0, 0.5);
        boolean suspicious = before != null
            && p.gameMode.getGameModeForPlayer().isSurvival()
            && !p.getAbilities().mayfly
            && !p.isFallFlying() && !p.isPassenger() && !p.isAutoSpinAttack()
            && !p.hasEffect(MobEffects.LEVITATION)
            && p.getY() >= before - 0.03
            && p.level().getBlockStates(around).allMatch(BlockState::isAir)
            && p.level().getEntities(p, around).isEmpty();
        int ticks = suspicious ? airTicks.getOrDefault(id, 0) + 1 : 0;
        airTicks.put(id, ticks);
        if (ticks >= 80) {
            airTicks.put(id, 0);
            catchPlayer(p, "fly");
        }
    }

    private void catchPlayer(ServerPlayer p, String reason) {
        if (jail.containsKey(key(p))) return;
        p.stopRiding();
        Jailed j = new Jailed();
        j.dim = p.level().dimension().identifier().toString();
        j.x = p.getX(); j.y = p.getY(); j.z = p.getZ();
        j.yaw = p.getYRot(); j.pitch = p.getXRot();
        jail.put(key(p), j);
        save();
        p.sendSystemMessage(Component.literal("Hacks detected, explain urself")
            .withStyle(ChatFormatting.RED, ChatFormatting.BOLD));
        for (ServerPlayer op : p.level().getServer().getPlayerList().getPlayers()) {
            if (Commands.hasPermission(Commands.LEVEL_GAMEMASTERS).test(op.createCommandSourceStack())) {
                op.sendSystemMessage(Component.literal("[Anti] " + p.getGameProfile().name()
                    + " caught (" + reason + ") at " + p.blockPosition().toShortString()
                    + ". /anti appeal " + p.getGameProfile().name()));
            }
        }
    }

    private void release(ServerPlayer p, Jailed j) {
        ServerLevel level = p.level().getServer().getLevel(
            ResourceKey.create(Registries.DIMENSION, Identifier.parse(j.dim)));
        if (level == null) return;
        jail.remove(key(p));
        save();
        airTicks.remove(p.getUUID());
        lastY.remove(p.getUUID());
        p.setDeltaMovement(Vec3.ZERO);
        p.teleportTo(level, j.x, j.y, j.z, Set.of(), j.yaw, j.pitch, true);
        p.fallDistance = 0;
    }

    private void openRules(ServerPlayer p) {
        List<Filterable<Component>> pages = java.util.stream.Stream.of(
            "Note to my Admins: last na ito",
            "SERVER RULES\n\n1. No hacking (had an incident)\n2. Xray is allowed\n3. No asking admin for stuff\n"
                + "4. Griefing is allowed\n5. Stealing is allowed",
            "6. Duping is allowed\n7. PvP anytime\n8. Traps are fair game\n9. Got raided? Skill issue\n\n"
                + "-The Owner(13zacliam)"
        ).map(t -> Filterable.<Component>passThrough(Component.literal(t))).toList();
        ItemStack book = new ItemStack(Items.WRITTEN_BOOK);
        book.set(DataComponents.WRITTEN_BOOK_CONTENT, new WrittenBookContent(
            Filterable.passThrough("Rules"), "Server", 0,
            pages, true));
        // fake the book in their hand, open it, put the real item back
        int slot = p.getInventory().getSelectedSlot();
        p.connection.send(new ClientboundSetPlayerInventoryPacket(slot, book));
        p.connection.send(new ClientboundOpenBookPacket(InteractionHand.MAIN_HAND));
        p.connection.send(new ClientboundSetPlayerInventoryPacket(slot, p.getInventory().getItem(slot)));
    }

    private void load() {
        jail.clear();
        try {
            if (Files.exists(file)) {
                Map<String, Jailed> m = new Gson().fromJson(Files.readString(file),
                    new TypeToken<Map<String, Jailed>>() {}.getType());
                if (m != null) jail.putAll(m);
            }
        } catch (IOException e) { throw new RuntimeException(e); }
    }

    private void save() {
        try { Files.writeString(file, new Gson().toJson(jail)); }
        catch (IOException e) { e.printStackTrace(); }
    }
}
