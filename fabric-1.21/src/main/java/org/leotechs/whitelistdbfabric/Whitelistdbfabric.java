package org.leotechs.whitelistdbfabric;

import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import eu.pb4.placeholders.api.PlaceholderHandler;
import eu.pb4.placeholders.api.PlaceholderResult;
import me.lucko.fabric.api.permissions.v0.Permissions;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerLoginConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import org.leotechs.whitelistdb.*;
import org.leotechs.whitelistdbfabric.compat.PlaceholderCompat;
import org.leotechs.whitelistdbfabric.compat.ProfileCompat;
import org.leotechs.whitelistdbfabric.mixin.ServerLoginNetworkHandlerAccessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.nio.file.Path;
import java.util.UUID;

public class Whitelistdbfabric implements ModInitializer {

    public static final String MODID = "whitelistdb";
    private static final Logger LOGGER = LoggerFactory.getLogger(MODID);

    private static WhitelistHandler whitelistHandler;
    private static ConfigManager configManager;
    private static DbManager dbManager;
    private static ApiManager apiManager;

    @Override
    public void onInitialize() {
        File configDir = new File("config");
        if (!configDir.exists()) configDir.mkdirs();

        configManager = new ConfigManager(configDir);
        dbManager     = new DbManager(configManager);
        apiManager    = new ApiManager(configManager);

        PlayerCache.init(Path.of("config"));

        whitelistHandler = new WhitelistHandler(dbManager, configManager, apiManager);

        registerCommands();
        registerEvents();
        registerPlaceholders();

        LOGGER.info("[WhitelistDB] Loaded. Whitelist enabled = {}", configManager.isEnabled());
    }

    private void registerPlaceholders() {
        PlaceholderHandler handler = (ctx, arg) -> {
            if (ctx.player() == null) return PlaceholderResult.invalid("No player context");
            UUID uuid  = ctx.player().getUUID();
            String val = whitelistHandler.getPlayerPlaceholder(uuid);
            return val != null ? PlaceholderResult.value(val) : PlaceholderResult.value("");
        };

        // Same name as the 26.x builds
        PlaceholderCompat.register(MODID, "playerinfo", handler);
        // Old 1.21.x name, kept so existing configs using %whitelistdb:school% keep working
        PlaceholderCompat.register(MODID, "school", handler);
    }

    private void registerEvents() {

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
                PlayerCache.cachePlayer(
                        ProfileCompat.name(handler.getPlayer().getGameProfile()),
                        handler.getPlayer().getUUID()
                );
                whitelistHandler.refreshTag(handler.getPlayer().getUUID());
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) ->
                whitelistHandler.removeTag(handler.getPlayer().getUUID()));

        ServerLoginConnectionEvents.QUERY_START.register((handler, server, sender, synchronizer) -> {
            GameProfile profile = ((ServerLoginNetworkHandlerAccessor) handler).getProfile();
            if (profile == null) return;
            UUID uuid = ProfileCompat.id(profile);

            if (!whitelistHandler.allowPlayer(uuid)) {
                handler.disconnect(Component.literal(configManager.getMessage()));
                return;
            }
            if (whitelistHandler.checkBanned(uuid)) {
                handler.disconnect(Component.literal(configManager.getBanReason())
                        .withStyle(ChatFormatting.RED));
            }
        });

        ServerLifecycleEvents.SERVER_STARTED.register(server ->
                LOGGER.info("[WhitelistDB] Server started. Whitelist enabled = {}",
                        whitelistHandler.isWhitelistEnabled()));

        // Close the JDBC connection cleanly when the server stops to prevent connection leaks
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            if (dbManager != null) {
                dbManager.close();
            }
        });
    }

    private void registerCommands() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(
                Commands.literal("whitelistdb")
                    .requires(src -> Permissions.check(src, "whitelistdb.admin", 3))
                    .executes(ctx -> {
                        ctx.getSource().sendSuccess(() -> Component.literal("Usage: /whitelistdb toggle"), false);
                        return 1;
                    })
                    .then(Commands.literal("toggle")
                        .executes(ctx -> {
                            whitelistHandler.toggleWhitelist();
                            boolean enabled = whitelistHandler.isWhitelistEnabled();
                            ctx.getSource().sendSuccess(
                                () -> Component.literal("Whitelist is now " + (enabled ? "ENABLED" : "DISABLED")),
                        true
                            );
                            return 1;
                        })
                    )
            )
        );

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(
                Commands.literal("wban")
                    .requires(src -> Permissions.check(src, "whitelistdb.admin", 3))
                    .then(Commands.argument("player", StringArgumentType.string())
                        .suggests((ctx, builder) -> {
                            PlayerCache.suggestPlayers(builder.getRemaining()).forEach(builder::suggest);
                            return builder.buildFuture();
                        })
                        .executes(ctx -> banPlayer(ctx, null))
                        .then(Commands.argument("reason", StringArgumentType.greedyString())
                            .executes(ctx -> banPlayer(ctx, StringArgumentType.getString(ctx, "reason")))))
            )
        );

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(
                Commands.literal("wunban")
                    .requires(src -> Permissions.check(src, "whitelistdb.admin", 3))
                    .then(Commands.argument("player", StringArgumentType.greedyString())
                        .suggests((ctx, builder) -> {
                            whitelistHandler.suggestBannedPlayers(builder.getRemaining()).forEach(builder::suggest);
                            return builder.buildFuture();
                        })
                        .executes(this::unbanPlayer))
            )
        );
    }

    private int banPlayer(CommandContext<CommandSourceStack> ctx, String reason) {
        CommandSourceStack source = ctx.getSource();
        String name = StringArgumentType.getString(ctx, "player");

        MinecraftServer server   = source.getServer();
        PlayerList playerList    = server.getPlayerList();
        ServerPlayer onlinePlayer = playerList.getPlayerByName(name);

        UUID uuid;
        if (onlinePlayer != null) {
            uuid = onlinePlayer.getUUID();
        } else {
            uuid = PlayerCache.getUuid(name);
        }

        if (uuid == null) {
            source.sendFailure(Component.literal("Player '" + name + "' not found in cache."));
            return 0;
        }

        if (whitelistHandler.banPlayer(uuid, reason)) {
            if (onlinePlayer != null) {
                onlinePlayer.connection.disconnect(
                        Component.literal(configManager.getBanReason()).withStyle(ChatFormatting.RED));
            }
            source.sendSuccess(() -> Component.literal("Banned player: " + name), true);
            return 1;
        }

        source.sendFailure(Component.literal("Failed to ban player: " + name));
        return 0;
    }

    private int unbanPlayer(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        String name = StringArgumentType.getString(ctx, "player");

        UUID uuid = PlayerCache.getUuid(name);
        if (uuid == null) {
            source.sendFailure(Component.literal("Player '" + name + "' not found in cache."));
            return 0;
        }

        if (whitelistHandler.unbanPlayer(uuid)) {
            source.sendSuccess(() -> Component.literal("Unbanned player: " + name), true);
            return 1;
        }

        source.sendFailure(Component.literal("Failed to unban player: " + name));
        return 0;
    }
}
