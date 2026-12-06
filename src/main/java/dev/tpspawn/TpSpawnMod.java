package dev.homes;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * /home menu built from vanilla dialogs. Server-side only: players need no mod.
 *
 * Dialogs are shown with the vanilla "/dialog show" command (run as the server),
 * and every button runs the hidden command "/homesui ...", so no mixins are needed.
 */
public final class HomesMod implements ModInitializer {

    // ---- settings you can change, then rebuild ----
    static final int MAX_HOMES = 5;     // homes per player
    static final int PAGE_SIZE = 3;     // entries per page before "Show More"
    static final int MAX_NAME = 32;     // longest home name
    static final boolean NEWEST_FIRST = true; // newest home sits next to "New Home"; false = oldest first
    static final int ICONS_PER_PAGE = 9; // 3x3 icon chooser
    static final int MENU_BTN = 95;     // button width on the main menu (4 across)
    static final int DETAIL_BTN = 150;  // button width on the home screen (2 across)
    static final int ICON_BTN = 120;    // button width in the icon chooser (3 across)
    static final String DEFAULT_ICON = "minecraft:white_bed";
    // ------------------------------------------------

    private static final Logger LOG = LoggerFactory.getLogger("homesmenu");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    static final class Home {
        int id;
        String name;
        String icon; // null = default
        String dim;
        double x, y, z;
        float yaw, pitch;
    }

    private Map<String, List<Home>> data = new HashMap<>();
    private Path file;

    // icon list (built lazily once the registries exist)
    private List<String> iconIds;
    private Set<String> blockItemIds;

    @Override
    public void onInitialize() {
        file = FabricLoader.getInstance().getConfigDir().resolve("homesmenu").resolve("homes.json");
        load();

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            for (String name : new String[]{"home", "homes"}) {
                dispatcher.register(Commands.literal(name).executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayerOrException();
                    menu(ctx.getSource().getServer(), p, 0);
                    return 1;
                }));
            }
            dispatcher.register(Commands.literal("homesui")
                    .then(Commands.argument("args", StringArgumentType.greedyString()).executes(ctx -> {
                        ServerPlayer p = ctx.getSource().getPlayerOrException();
                        handle(ctx.getSource().getServer(), p, StringArgumentType.getString(ctx, "args"));
                        return 1;
                    })));
        });
    }

    // ------------------------------------------------------------ storage

    private void load() {
        try {
            if (Files.exists(file)) {
                try (Reader r = Files.newBufferedReader(file)) {
                    Type t = new TypeToken<Map<String, List<Home>>>() {}.getType();
                    Map<String, List<Home>> m = GSON.fromJson(r, t);
                    if (m != null) data = m;
                }
            }
        } catch (Exception e) {
            LOG.error("Could not read homes.json", e);
        }
    }

    private void save() {
        try {
            Files.createDirectories(file.getParent());
            try (Writer w = Files.newBufferedWriter(file)) {
                GSON.toJson(data, w);
            }
        } catch (IOException e) {
            LOG.error("Could not save homes.json", e);
        }
    }

    private List<Home> homesOf(ServerPlayer p) {
        return data.computeIfAbsent(p.getStringUUID(), k -> new ArrayList<>());
    }

    private Home find(ServerPlayer p, String idText) {
        int id = parseInt(idText, -1);
        for (Home h : homesOf(p)) if (h.id == id) return h;
        return null;
    }

    private static int parseInt(String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    // ------------------------------------------------------ click handling

    private void handle(MinecraftServer server, ServerPlayer p, String args) {
        String[] parts = args.split(" ", 3);
        String action = parts[0];
        String a1 = parts.length > 1 ? parts[1] : "";
        String a2 = parts.length > 2 ? parts[2] : "";

        switch (action) {
            case "menu" -> menu(server, p, parseInt(a1, 0));
            case "new" -> createHome(server, p);
            default -> {
                Home h = find(p, a1);
                if (h == null) {
                    menu(server, p, 0);
                    return;
                }
                switch (action) {
                    case "open" -> detail(server, p, h);
                    case "tp" -> teleport(server, p, h);
                    case "icon" -> iconChooser(server, p, h, "", 0);
                    case "iconsearch" -> iconChooser(server, p, h, a2, 0);
                    case "iconpage" -> {
                        String[] pq = a2.split(" ", 2);
                        iconChooser(server, p, h, pq.length > 1 ? pq[1] : "", parseInt(pq[0], 0));
                    }
                    case "icondefault" -> {
                        h.icon = null;
                        save();
                        detail(server, p, h);
                    }
                    case "iconpick" -> {
                        if (!a2.isBlank()) {
                            h.icon = a2.trim();
                            save();
                        }
                        detail(server, p, h);
                    }
                    case "rename" -> rename(server, p, h);
                    case "renamesave" -> {
                        String n = a2.trim();
                        if (!n.isEmpty()) {
                            h.name = n.length() > MAX_NAME ? n.substring(0, MAX_NAME) : n;
                            save();
                        }
                        detail(server, p, h);
                    }
                    case "delete" -> {
                        homesOf(p).remove(h);
                        save();
                        p.sendSystemMessage(Component.literal("Deleted home " + h.name));
                        menu(server, p, 0);
                    }
                    default -> menu(server, p, 0);
                }
            }
        }
    }

    private void createHome(MinecraftServer server, ServerPlayer p) {
        List<Home> list = homesOf(p);
        if (list.size() >= MAX_HOMES) {
            p.sendSystemMessage(Component.literal("You have reached your home limit."));
            menu(server, p, 0);
            return;
        }
        int id = list.stream().mapToInt(h -> h.id).max().orElse(0) + 1;
        int n = list.size() + 1;
        String name;
        while (true) {
            final String candidate = "Home " + n;
            if (list.stream().noneMatch(h -> h.name.equalsIgnoreCase(candidate))) {
                name = candidate;
                break;
            }
            n++;
        }
        Home h = new Home();
        h.id = id;
        h.name = name;
        h.dim = dimensionOf(p);
        h.x = p.getX();
        h.y = p.getY();
        h.z = p.getZ();
        h.yaw = p.getYRot();
        h.pitch = p.getXRot();
        list.add(h);
        save();
        p.sendSystemMessage(Component.literal("Set " + h.name + " at your current location."));
        detail(server, p, h);
    }

    private void teleport(MinecraftServer server, ServerPlayer p, Home h) {
        String cmd = String.format(Locale.ROOT, "execute in %s run tp %s %.4f %.4f %.4f %.2f %.2f",
                h.dim, p.getStringUUID(), h.x, h.y, h.z, h.yaw, h.pitch);
        if (runAsServer(server, cmd)) {
            p.sendSystemMessage(Component.literal("Teleported to " + h.name));
        } else {
            p.sendSystemMessage(Component.literal("Could not teleport to that home."));
        }
    }

    /** "ResourceKey[minecraft:dimension / minecraft:overworld]" -> "minecraft:overworld" */
    private static String dimensionOf(ServerPlayer p) {
        String s = p.level().dimension().toString();
        int i = s.lastIndexOf("/ ");
        if (i >= 0 && s.endsWith("]")) return s.substring(i + 2, s.length() - 1).trim();
        return "minecraft:overworld";
    }

    // ------------------------------------------------------------- dialogs

    private void menu(MinecraftServer server, ServerPlayer p, int page) {
        List<Home> homes = homesOf(p);
        boolean full = homes.size() >= MAX_HOMES;

        List<String> entries = new ArrayList<>();
        List<Home> ordered = new ArrayList<>(homes);
        if (NEWEST_FIRST) Collections.reverse(ordered);
        for (Home h : ordered) {
            entries.add(button(label(h.icon, h.name), null, MENU_BTN, run("homesui open " + h.id)));
        }
        String newHome = full
                ? button(colored("New Home", "dark_gray"), q("You have reached your home limit"), MENU_BTN, run("homesui menu " + page))
                : button(q("New Home"), q("Set a new home here"), MENU_BTN, run("homesui new"));
        entries.add(0, newHome); // always the leftmost slot

        int pages = (entries.size() + PAGE_SIZE - 1) / PAGE_SIZE;
        int pg = Math.floorMod(page, pages);
        List<String> actions = new ArrayList<>(entries.subList(pg * PAGE_SIZE, Math.min(entries.size(), (pg + 1) * PAGE_SIZE)));
        if (pages > 1) actions.add(button(q("Show More"), null, MENU_BTN, run("homesui menu " + (pg + 1))));

        show(server, p, "{type:\"minecraft:multi_action\",title:" + q("Homes")
                + ",body:[" + itemBody(DEFAULT_ICON) + "]"
                + ",actions:[" + String.join(",", actions) + "],columns:4}");
    }

    private void detail(MinecraftServer server, ServerPlayer p, Home h) {
        List<String> actions = List.of(
                button(q("Teleport"), null, DETAIL_BTN, run("homesui tp " + h.id)),
                button(q("Change Icon"), null, DETAIL_BTN, run("homesui icon " + h.id)),
                button(q("Rename"), null, DETAIL_BTN, run("homesui rename " + h.id)),
                button(colored("Delete", "red"), null, DETAIL_BTN, run("homesui delete " + h.id)));
        show(server, p, "{type:\"minecraft:multi_action\",title:" + q(h.name)
                + ",body:[" + itemBody(h.icon == null ? DEFAULT_ICON : h.icon) + "]"
                + ",actions:[" + String.join(",", actions) + "],columns:2"
                + ",exit_action:" + button(q("Back"), null, DETAIL_BTN, run("homesui menu 0")) + "}");
    }

    private void iconChooser(MinecraftServer server, ServerPlayer p, Home h, String query, int page) {
        ensureIcons();
        String qLower = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);

        List<String> matches = new ArrayList<>();
        for (String id : iconIds) {
            if (qLower.isEmpty() || pretty(id).toLowerCase(Locale.ROOT).contains(qLower)) matches.add(id);
        }
        int pages = Math.max(1, (matches.size() + ICONS_PER_PAGE - 1) / ICONS_PER_PAGE);
        int pg = Math.floorMod(page, pages);

        List<String> actions = new ArrayList<>();
        // the 3x3 grid
        int from = pg * ICONS_PER_PAGE;
        int to = Math.min(matches.size(), from + ICONS_PER_PAGE);
        for (int i = from; i < to; i++) {
            String id = matches.get(i);
            String pretty = pretty(id);
            actions.add(button(label(id, pretty), q(pretty), ICON_BTN, run("homesui iconpick " + h.id + " " + id)));
        }
        // pad empty slots so the buttons below stay in their own rows
        while (actions.size() % 3 != 0) {
            actions.add(button(colored(" ", "gray"), null, ICON_BTN, run("homesui iconpage " + h.id + " " + pg + " " + qLower)));
        }
        // navigation: the text box is read live ($(search)) so typing then paging keeps what you typed
        actions.add(button(q("< Prev"), null, ICON_BTN, dyn("homesui iconpage " + h.id + " " + (pg - 1) + " $(search)")));
        actions.add(button(q((pg + 1) + " / " + pages), null, ICON_BTN, run("homesui iconpage " + h.id + " " + pg + " " + qLower)));
        actions.add(button(q("Next >"), null, ICON_BTN, dyn("homesui iconpage " + h.id + " " + (pg + 1) + " $(search)")));
        actions.add(button(q("Search"), null, ICON_BTN, dyn("homesui iconsearch " + h.id + " $(search)")));
        actions.add(button(q("Default"), null, ICON_BTN, run("homesui icondefault " + h.id)));
        actions.add(button(q("Back"), null, ICON_BTN, run("homesui open " + h.id)));

        String input = "{type:\"minecraft:text\",key:\"search\",label:" + q("Search") + ",width:360,initial:"
                + q(qLower) + ",max_length:" + MAX_NAME + "}";
        show(server, p, "{type:\"minecraft:multi_action\",title:" + q("Choose Icon")
                + ",body:[" + itemBody(h.icon == null ? DEFAULT_ICON : h.icon) + "]"
                + ",inputs:[" + input + "]"
                + ",actions:[" + String.join(",", actions) + "],columns:3}");
    }

    private void rename(MinecraftServer server, ServerPlayer p, Home h) {
        String input = "{type:\"minecraft:text\",key:\"name\",label:" + q("New Name") + ",width:300,initial:"
                + q(h.name) + ",max_length:" + MAX_NAME + "}";
        show(server, p, "{type:\"minecraft:confirmation\",title:" + q("Rename")
                + ",inputs:[" + input + "]"
                + ",yes:" + button(q("Save"), null, 150, dyn("homesui renamesave " + h.id + " $(name)"))
                + ",no:" + button(q("Cancel"), null, 150, run("homesui open " + h.id)) + "}");
    }

    private void show(MinecraftServer server, ServerPlayer p, String dialogSnbt) {
        // A player NAME selects only players; a UUID selector counts as "any entity" and /dialog rejects it.
        runAsServer(server, "dialog show " + p.getName().getString() + " " + dialogSnbt);
    }

    private boolean runAsServer(MinecraftServer server, String command) {
        try {
            server.getCommands().getDispatcher().execute(command, server.createCommandSourceStack().withSuppressedOutput());
            return true;
        } catch (CommandSyntaxException e) {
            String shown = command.length() > 300 ? command.substring(0, 300) + "..." : command;
            LOG.error("Command failed: {} -> {}", shown, e.getMessage());
            return false;
        }
    }

    // ----------------------------------------------------- SNBT helpers

    private static String q(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String colored(String text, String color) {
        return "{text:" + q(text) + ",color:" + q(color) + "}";
    }

    private static String run(String command) {
        return "{type:\"minecraft:run_command\",command:" + q(command) + "}";
    }

    private static String dyn(String template) {
        return "{type:\"minecraft:dynamic/run_command\",template:" + q(template) + "}";
    }

    private static String button(String label, String tooltip, int width, String action) {
        return "{label:" + label + (tooltip == null ? "" : ",tooltip:" + tooltip)
                + ",width:" + width + ",action:" + action + "}";
    }

    private static String itemBody(String itemId) {
        return "{type:\"minecraft:item\",item:{id:" + q(itemId) + ",count:1},show_decorations:false,show_tooltip:false}";
    }

    /** sprite + name, e.g. [bed icon] Home 1 */
    private String label(String iconId, String name) {
        return "[" + sprite(iconId == null ? DEFAULT_ICON : iconId) + "," + q(" " + name) + "]";
    }

    // --------------------------------------------------------------- icons

    private static final Set<String> WOOD = Set.of("oak", "spruce", "birch", "jungle", "acacia", "dark_oak",
            "mangrove", "cherry", "pale_oak", "bamboo", "crimson", "warped");
    private static final List<String> SHAPE_SUFFIXES = List.of("_fence_gate", "_fence", "_stairs", "_slab",
            "_button", "_pressure_plate", "_wall");
    // items that have their own picture in the items atlas (everything else uses the blocks atlas)
    private static final List<String> ITEM_TEXTURE_SUFFIXES = List.of("_door", "_sign", "_hanging_sign", "_boat",
            "_chest_boat", "_raft", "_chest_raft");
    private static final Set<String> ITEM_TEXTURE_BLOCKS = Set.of("cauldron", "brewing_stand", "flower_pot",
            "hopper", "repeater", "comparator", "campfire", "soul_campfire", "bell", "sugar_cane", "cake",
            "bamboo", "candle");

    private void ensureIcons() {
        if (iconIds != null) return;
        List<String> ids = new ArrayList<>();
        Set<String> blocks = new HashSet<>();
        for (var key : BuiltInRegistries.ITEM.keySet()) {
            String id = key.toString();
            if (id.equals("minecraft:air")) continue;
            ids.add(id);
            if (BuiltInRegistries.BLOCK.containsKey(key)) blocks.add(id);
        }
        ids.sort(Comparator.comparing(HomesMod::pretty));
        blockItemIds = blocks;
        iconIds = ids;
    }

    private static String pathOf(String id) {
        int i = id.indexOf(':');
        return i >= 0 ? id.substring(i + 1) : id;
    }

    private static String pretty(String id) {
        StringBuilder sb = new StringBuilder();
        for (String part : pathOf(id).split("[_/]")) {
            if (part.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
        return sb.toString();
    }

    /** Small inline item picture next to a name (an "object" text component). */
    private String sprite(String id) {
        ensureIcons();
        String name = pathOf(id);
        String atlas = "minecraft:items";
        String path = "item/" + name;

        if (name.endsWith("_bed") || name.endsWith("_banner")) {
            // beds and banners have no flat picture, so show their colour as wool
            String color = name.substring(0, name.lastIndexOf('_'));
            atlas = "minecraft:blocks";
            path = "block/" + color + "_wool";
        } else if (blockItemIds.contains(id)) {
            boolean itemTextured = ITEM_TEXTURE_BLOCKS.contains(name)
                    || ITEM_TEXTURE_SUFFIXES.stream().anyMatch(name::endsWith);
            if (!itemTextured) {
                atlas = "minecraft:blocks";
                String base = name;
                for (String suffix : SHAPE_SUFFIXES) {
                    if (name.endsWith(suffix)) {
                        base = name.substring(0, name.length() - suffix.length());
                        if (WOOD.contains(base)) base = base + "_planks";
                        else if (base.endsWith("_brick") || base.endsWith("_tile")) base = base + "s";
                        break;
                    }
                }
                if (base.endsWith("_wood")) base = base.substring(0, base.length() - 5) + "_log";
                else if (base.endsWith("_hyphae")) base = base.substring(0, base.length() - 7) + "_stem";
                path = "block/" + base;
            }
        }
        return "{type:\"object\",object:\"atlas\",atlas:" + q(atlas) + ",sprite:" + q(path) + "}";
    }
}
