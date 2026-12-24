package com.silentaura.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

public class FriendManager {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_PATH = FabricLoader.getInstance()
            .getConfigDir()
            .resolve("silentaura_friends.json");

    private static final Set<String> FRIENDS = new HashSet<>();

    public static void init() {
        load();
        registerCommands();
    }

    public static boolean isFriend(String name) {
        return name != null && FRIENDS.contains(name.toLowerCase(Locale.ROOT));
    }

    public static boolean addFriend(String name) {
        boolean added = FRIENDS.add(name.toLowerCase(Locale.ROOT));
        if (added) {
            save();
        }
        return added;
    }

    public static boolean removeFriend(String name) {
        boolean removed = FRIENDS.remove(name.toLowerCase(Locale.ROOT));
        if (removed) {
            save();
        }
        return removed;
    }

    public static void clearFriends() {
        FRIENDS.clear();
        save();
    }

    private static void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommandManager.literal("friend")
                        .then(ClientCommandManager.literal("add")
                                .then(ClientCommandManager.argument("nick", StringArgumentType.word())
                                        .executes(ctx -> {
                                            String nick = StringArgumentType.getString(ctx, "nick");
                                            if (addFriend(nick)) {
                                                ctx.getSource().sendFeedback(Component.literal("§a[+] Друг добавлен: §f" + nick));
                                            } else {
                                                ctx.getSource().sendFeedback(Component.literal("§e[!] Игрок уже в списке друзей: §f" + nick));
                                            }
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("remove")
                                .then(ClientCommandManager.argument("nick", StringArgumentType.word())
                                        .executes(ctx -> {
                                            String nick = StringArgumentType.getString(ctx, "nick");
                                            if (removeFriend(nick)) {
                                                ctx.getSource().sendFeedback(Component.literal("§c[-] Друг удалён: §f" + nick));
                                            } else {
                                                ctx.getSource().sendFeedback(Component.literal("§e[!] Игрока нет в списке: §f" + nick));
                                            }
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("list")
                                .executes(ctx -> {
                                    if (FRIENDS.isEmpty()) {
                                        ctx.getSource().sendFeedback(Component.literal("§7Список друзей пуст."));
                                    } else {
                                        ctx.getSource().sendFeedback(Component.literal("§bДрузья (" + FRIENDS.size() + "): §f" + String.join(", ", FRIENDS)));
                                    }
                                    return 1;
                                }))
                        .then(ClientCommandManager.literal("clear")
                                .executes(ctx -> {
                                    clearFriends();
                                    ctx.getSource().sendFeedback(Component.literal("§cСписок друзей очищен."));
                                    return 1;
                                }))
                )
        );
    }

    private static void load() {
        if (!Files.exists(CONFIG_PATH)) {
            return;
        }
        try (Reader reader = Files.newBufferedReader(CONFIG_PATH)) {
            Type type = new TypeToken<Set<String>>() {}.getType();
            Set<String> loaded = GSON.fromJson(reader, type);
            if (loaded != null) {
                FRIENDS.clear();
                for (String name : loaded) {
                    FRIENDS.add(name.toLowerCase(Locale.ROOT));
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static void save() {
        try (Writer writer = Files.newBufferedWriter(CONFIG_PATH)) {
            GSON.toJson(FRIENDS, writer);
        } catch (IOException ignored) {
        }
    }
}
