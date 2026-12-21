package org.leotechs.whitelistdb.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.event.ResultedEvent;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.LoginEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.event.player.ServerConnectedEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.geysermc.floodgate.api.FloodgateApi;
import org.geysermc.floodgate.api.player.FloodgatePlayer;
import org.leotechs.whitelistdb.ConfigManager;
import org.leotechs.whitelistdb.DbManager;
import org.leotechs.whitelistdb.PlayerCache;
import org.leotechs.whitelistdb.WhitelistHandler;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

@Plugin(
        id = "whitelistdb",
        name = "WhitelistDb",
        version = "1.10.0-beta",
        description = "Database-backed whitelist for Minecraft proxy servers.",
        authors = {"Leo Midili"}
)
public class WhitelistDbVelocity {

    private final ProxyServer proxy;
    private final Logger logger;
    private ConfigManager configManager;
    private DbManager dbManager;
    private WhitelistHandler whitelistHandler;
    private FloodgateApi floodgateApi;

    @Inject
    public WhitelistDbVelocity(ProxyServer proxy, Logger logger, @DataDirectory Path dataDirectory) {
        this.proxy = proxy;
        this.logger = logger;

        configManager = new ConfigManager(dataDirectory.toFile());
        dbManager = new DbManager(configManager);
        whitelistHandler = new WhitelistHandler(dbManager, configManager);
        PlayerCache.init(dataDirectory);
    }

    @Subscribe
    public void onProxyInitialize(ProxyInitializeEvent event) {
        proxy.getCommandManager().register(
                proxy.getCommandManager().metaBuilder("whitelistdb").plugin(this).build(),
                new WhitelistDbCommand());
        proxy.getCommandManager().register(
                proxy.getCommandManager().metaBuilder("wban").plugin(this).build(),
                new BanCommand());
        proxy.getCommandManager().register(
                proxy.getCommandManager().metaBuilder("wunban").plugin(this).build(),
                new UnbanCommand());

        logger.info("[WhitelistDB] Velocity plugin enabled. Whitelist = {}", configManager.isEnabled());
        if (proxy.getPluginManager().getPlugin("floodgate").isPresent()) {
            floodgateApi = FloodgateApi.getInstance();
            logger.info("[WhitelistDB] Floodgate detected; Bedrock players will be checked by Floodgate UUID.");
        }
    }

    public void shutdown() {
        if (dbManager != null) dbManager.close();
        logger.info("[WhitelistDB] Velocity plugin disabled.");
    }

    @Subscribe
    public void onProxyShutdown(ProxyShutdownEvent event) {
        shutdown();
    }

    @Subscribe
    public void onLogin(LoginEvent event) {
        UUID uuid = getWhitelistUuid(event.getPlayer().getUniqueId());

        if (whitelistHandler.checkBanned(uuid)) {
            event.setResult(ResultedEvent.ComponentResult.denied(
                    Component.text(configManager.getBanReason()).color(NamedTextColor.RED)));
            return;
        }

        if (!whitelistHandler.allowPlayer(uuid)) {
            event.setResult(ResultedEvent.ComponentResult.denied(
                    Component.text(configManager.getMessage()).color(NamedTextColor.RED)));
        }
    }

    @Subscribe
    public void onServerConnected(ServerConnectedEvent event) {
        Player player = event.getPlayer();
        PlayerCache.cachePlayer(player.getUsername(), getWhitelistUuid(player.getUniqueId()));
    }

    private UUID getWhitelistUuid(UUID uuid) {
        if (floodgateApi == null || !floodgateApi.isFloodgatePlayer(uuid)) {
            return uuid;
        }

        FloodgatePlayer floodgatePlayer = Objects.requireNonNull(
                floodgateApi.getPlayer(uuid),
                "Floodgate identified a player but returned no player data");
        UUID correctUuid = floodgatePlayer.getCorrectUniqueId();
        if (!uuid.equals(correctUuid)) {
            logger.debug("[WhitelistDB] Using Floodgate profile UUID {} instead of login UUID {}.",
                    correctUuid, uuid);
        }
        return correctUuid;
    }

    private void handleBan(com.velocitypowered.api.command.CommandSource sender, String name, String reason) {
        Player online = proxy.getPlayer(name).orElse(null);
        UUID uuid = online != null
                ? getWhitelistUuid(online.getUniqueId())
                : PlayerCache.getUuid(name);

        if (uuid == null) {
            sender.sendMessage(Component.text("Player '" + name + "' not found in cache.").color(NamedTextColor.RED));
            return;
        }

        if (dbManager.banPlayer(uuid, reason)) {
            if (online != null) {
                online.disconnect(Component.text(configManager.getBanReason()).color(NamedTextColor.RED));
            }
            sender.sendMessage(Component.text("Banned player: " + name));
        } else {
            sender.sendMessage(Component.text("Failed to ban player: " + name).color(NamedTextColor.RED));
        }
    }

    private void handleUnban(com.velocitypowered.api.command.CommandSource sender, String name) {
        UUID uuid = PlayerCache.getUuid(name);

        if (uuid == null) {
            sender.sendMessage(Component.text("Player '" + name + "' not found in cache.").color(NamedTextColor.RED));
            return;
        }

        if (dbManager.unbanPlayer(uuid)) {
            sender.sendMessage(Component.text("Unbanned player: " + name));
        } else {
            sender.sendMessage(Component.text("Failed to unban player: " + name).color(NamedTextColor.RED));
        }
    }

    public DbManager getDatabaseManager() {
        return dbManager;
    }

    private abstract class BaseCommand implements com.velocitypowered.api.command.SimpleCommand {
        protected boolean requireAdmin(com.velocitypowered.api.command.CommandSource source) {
            if (!source.hasPermission("whitelistdb.admin")) {
                source.sendMessage(Component.text("You don't have permission.").color(NamedTextColor.RED));
                return false;
            }
            return true;
        }

        @Override
        public CompletableFuture<List<String>> suggestAsync(Invocation invocation) {
            return CompletableFuture.completedFuture(Collections.emptyList());
        }
    }

    private class WhitelistDbCommand extends BaseCommand {
        @Override
        public void execute(Invocation invocation) {
            String[] args = invocation.arguments();
            if (args.length == 1 && args[0].equalsIgnoreCase("toggle")) {
                if (!requireAdmin(invocation.source())) return;
                whitelistHandler.toggleWhitelist();
                boolean enabled = whitelistHandler.isWhitelistEnabled();
                invocation.source().sendMessage(Component.text(
                        "Whitelist is now " + (enabled ? "ENABLED" : "DISABLED")));
            } else {
                invocation.source().sendMessage(Component.text("Usage: /whitelistdb toggle"));
            }
        }
    }

    private class BanCommand extends BaseCommand {
        @Override
        public void execute(Invocation invocation) {
            if (!requireAdmin(invocation.source())) return;
            String[] args = invocation.arguments();
            if (args.length < 1) {
                invocation.source().sendMessage(Component.text("Usage: /wban <player> [reason]"));
                return;
            }
            String reason = args.length > 1
                    ? String.join(" ", Arrays.copyOfRange(args, 1, args.length))
                    : null;
            handleBan(invocation.source(), args[0], reason);
        }

        @Override
        public CompletableFuture<List<String>> suggestAsync(Invocation invocation) {
            if (!invocation.source().hasPermission("whitelistdb.admin")) {
                return CompletableFuture.completedFuture(Collections.emptyList());
            }
            String prefix = invocation.arguments().length == 0
                    ? ""
                    : invocation.arguments()[0].toLowerCase(Locale.ROOT);
            List<String> suggestions = proxy.getAllPlayers().stream()
                    .map(Player::getUsername)
                    .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(prefix))
                    .toList();
            return CompletableFuture.completedFuture(suggestions);
        }
    }

    private class UnbanCommand extends BaseCommand {
        @Override
        public void execute(Invocation invocation) {
            if (!requireAdmin(invocation.source())) return;
            if (invocation.arguments().length < 1) {
                invocation.source().sendMessage(Component.text("Usage: /wunban <player>"));
                return;
            }
            handleUnban(invocation.source(), String.join(" ", invocation.arguments()));
        }
    }
}
