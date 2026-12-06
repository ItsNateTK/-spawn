package dev.tpspawn;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * /settpspawn  - (operators) saves where you are standing as the spawn point
 * /spawn       - 5 second on-screen countdown with a sound each second, then teleports to that spawn
 *
 * Server-side only: players need no mod. Everything is done with vanilla commands run silently
 * as the server, so nothing is announced in chat.
 */
public final class TpSpawnMod implements ModInitializer {

    // ---- settings you can change, then rebuild ----
    static final int COUNTDOWN_SECONDS = 5;
    static final String TICK_SOUND = "minecraft:block.note_block.pling";
    static final String GO_SOUND = "minecraft:entity.player.levelup";
    // ------------------------------------------------

    private static final Logger LOG = LoggerFactory.getLogger("tpspawn");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    static final class Spawn {
        String dim;
        double x, y, z;
        float yaw, pitch;
    }

    private Spawn spawn;
    private Path file;
    /** player -> ticks left */
    private final Map<UUID, Integer> pending = new HashMap<>();

    @Override
    public void onInitialize() {
        file = FabricLoader.getInstance().getConfigDir().resolve("tpspawn").resolve("spawn.json");
        load();

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            dispatcher.register(Commands.literal("settpspawn")
                    // same permission as vanilla /setworldspawn (operators), without version-specific code
                    .requires(src -> {
                        var node = dispatcher.getRoot().getChild("setworldspawn");
                        return node != null && node.canUse(src);
                    })
                    .executes(ctx -> {
                        ServerPlayer p = ctx.getSource().getPlayerOrException();
                        Spawn s = new Spawn();
                        s.dim = dimensionOf(p);
                        s.x = p.getX();
                        s.y = p.getY();
                        s.z = p.getZ();
                        s.yaw = p.getYRot();
                        s.pitch = p.getXRot();
                        spawn = s;
                        save();
                        p.sendSystemMessage(Component.literal("Spawn point set to your current location."));
                        return 1;
                    }));

            dispatcher.register(Commands.literal("spawn").executes(ctx -> {
                ServerPlayer p = ctx.getSource().getPlayerOrException();
                if (spawn == null) {
                    p.sendSystemMessage(Component.literal("The spawn has not been set yet."));
                    return 0;
                }
                if (pending.containsKey(p.getUUID())) {
                    p.sendSystemMessage(Component.literal("You are already teleporting."));
                    return 0;
                }
                pending.put(p.getUUID(), COUNTDOWN_SECONDS * 20);
                run(ctx.getSource().getServer(), "title " + name(p) + " times 0 25 5");
                return 1;
            }));
        });

        ServerTickEvents.END_SERVER_TICK.register(this::tick);
    }

    // ----------------------------------------------------------- countdown

    private void tick(MinecraftServer server) {
        if (pending.isEmpty()) return;
        Iterator<Map.Entry<UUID, Integer>> it = pending.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Integer> e = it.next();
            ServerPlayer p = server.getPlayerList().getPlayer(e.getKey());
            if (p == null) { // logged off
                it.remove();
                continue;
            }
            int ticksLeft = e.getValue();
            if (ticksLeft % 20 == 0) {
                int seconds = ticksLeft / 20;
                if (seconds <= 0) {
                    finish(server, p);
                    it.remove();
                    continue;
                }
                countdown(server, p, seconds);
            }
            e.setValue(ticksLeft - 1);
        }
    }

    private void countdown(MinecraftServer server, ServerPlayer p, int seconds) {
        String n = name(p);
        run(server, "title " + n + " subtitle {\"text\":\"Teleporting to spawn\",\"color\":\"gray\"}");
        run(server, "title " + n + " title {\"text\":\"" + seconds + "\",\"color\":\"gold\",\"bold\":true}");
        run(server, "execute at " + n + " run playsound " + TICK_SOUND + " master " + n + " ~ ~ ~ 1 1");
    }

    private void finish(MinecraftServer server, ServerPlayer p) {
        String n = name(p);
        run(server, String.format(Locale.ROOT, "execute in %s run tp %s %.4f %.4f %.4f %.2f %.2f",
                spawn.dim, n, spawn.x, spawn.y, spawn.z, spawn.yaw, spawn.pitch));
        run(server, "title " + n + " subtitle {\"text\":\"\"}");
        run(server, "title " + n + " title {\"text\":\"Teleported\",\"color\":\"green\",\"bold\":true}");
        run(server, "execute at " + n + " run playsound " + GO_SOUND + " master " + n + " ~ ~ ~ 1 1");
    }

    // ------------------------------------------------------------- helpers

    private static String name(ServerPlayer p) {
        return p.getName().getString();
    }

    /** "ResourceKey[minecraft:dimension / minecraft:overworld]" -> "minecraft:overworld" */
    private static String dimensionOf(ServerPlayer p) {
        String s = p.level().dimension().toString();
        int i = s.lastIndexOf("/ ");
        if (i >= 0 && s.endsWith("]")) return s.substring(i + 2, s.length() - 1).trim();
        return "minecraft:overworld";
    }

    /** Runs a vanilla command as the server with all feedback switched off. */
    private void run(MinecraftServer server, String command) {
        try {
            CommandSourceStack src = server.createCommandSourceStack().withSuppressedOutput();
            server.getCommands().getDispatcher().execute(command, src);
        } catch (CommandSyntaxException e) {
            LOG.error("Command failed: {} -> {}", command, e.getMessage());
        }
    }

    private void load() {
        try {
            if (Files.exists(file)) {
                try (Reader r = Files.newBufferedReader(file)) {
                    spawn = GSON.fromJson(r, Spawn.class);
                }
            }
        } catch (Exception e) {
            LOG.error("Could not read spawn.json", e);
        }
    }

    private void save() {
        try {
            Files.createDirectories(file.getParent());
            try (Writer w = Files.newBufferedWriter(file)) {
                GSON.toJson(spawn, w);
            }
        } catch (IOException e) {
            LOG.error("Could not save spawn.json", e);
        }
    }
}
