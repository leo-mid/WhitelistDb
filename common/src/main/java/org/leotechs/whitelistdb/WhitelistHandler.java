package org.leotechs.whitelistdb;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

public class WhitelistHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger("whitelistdb");

    private volatile boolean whitelistEnabled;
    private final DbManager db;
    private final ConfigManager config;
    private final ApiManager api;
    private volatile boolean isDatabase;

    public WhitelistHandler(DbManager db, ConfigManager config, ApiManager api) {
        this.db = db;
        this.config = config;
        this.whitelistEnabled = config.isEnabled();
        this.isDatabase = config.isDatabase();
        this.api = api;
        refreshBansIfNeeded();
    }

    private final ConcurrentHashMap<UUID, CompletableFuture<String>> tags = new ConcurrentHashMap<>();

    public String getPlayerPlaceholder(UUID uuid) {
        if (!config.get().isTagsEnabled()) return "";
        // Also handles players already online when the plugin loads.
        return tags.computeIfAbsent(uuid, this::loadTag).getNow(null);
    }

    public void refreshTag(UUID uuid) {
        if (!config.get().isTagsEnabled()) return;
        tags.put(uuid, loadTag(uuid));
    }

    public void removeTag(UUID uuid) {
        tags.remove(uuid);
    }

    private CompletableFuture<String> loadTag(UUID uuid) {
        return CompletableFuture.supplyAsync(() -> isDatabase
                ? db.getPlayerPlaceholder(uuid)
                : api.getPlayerPlaceholder(uuid)).exceptionally(error -> {
            LOGGER.warn("Failed to load tag for {}", uuid, error);
            return null;
        });
    }

    public boolean isWhitelistEnabled() {
        return whitelistEnabled;
    }

    public synchronized void toggleWhitelist() {
        whitelistEnabled = !whitelistEnabled;
        config.setWhitelistEnabled(whitelistEnabled);
        config.save();
    }

    
    public boolean allowPlayer(UUID uuid) {
        if (!whitelistEnabled) return true;
        boolean allowed;
        if (isDatabase){
            allowed = db.isPlayerWhitelisted(uuid);
        } else {
            allowed = api.isPlayerWhitelisted(uuid);
        }
        if (!allowed) {
            LOGGER.warn("Whitelist denied UUID {}. If using a proxy, verify forwarding is enabled "
                    + "and that this UUID has a row in the whitelist database.", uuid);
        }
        return allowed;
    }

    
    private final Set<UUID> knownBans = ConcurrentHashMap.newKeySet();
    private long lastRefresh;
    private boolean refreshing;

    public List<String> suggestBannedPlayers(String prefix) {
        refreshBansIfNeeded();
        return PlayerCache.suggestPlayers(prefix, knownBans::contains);
    }

    private synchronized void refreshBansIfNeeded() {
        if (isDatabase && !refreshing && (lastRefresh == 0
                || System.nanoTime() - lastRefresh >= TimeUnit.SECONDS.toNanos(15))) {
            refreshing = true;
            CompletableFuture.runAsync(this::refreshBans);
        }
    }

    private void refreshBans() {
        // Keep the snapshot ordered with local ban updates without blocking tab completion.
        synchronized (db) {
            try {
                Set<UUID> snapshot = db.bannedPlayers();
                knownBans.retainAll(snapshot);
                knownBans.addAll(snapshot);
            } finally {
                synchronized (this) {
                    lastRefresh = System.nanoTime();
                    refreshing = false;
                }
            }
        }
    }

    private boolean recordBan(UUID uuid, boolean banned) {
        if (banned) knownBans.add(uuid);
        else knownBans.remove(uuid);
        return banned;
    }

    public boolean checkBanned(UUID uuid) {
        if (!isDatabase) return recordBan(uuid, api.isPlayerBanned(uuid));
        synchronized (db) {
            return recordBan(uuid, db.isPlayerBanned(uuid));
        }
    }

    public boolean banPlayer(UUID uuid, String reason) {
        return updateBan(uuid, true, reason);
    }

    public boolean unbanPlayer(UUID uuid) {
        return updateBan(uuid, false, null);
    }

    private boolean updateBan(UUID uuid, boolean banned, String reason) {
        if (isDatabase) {
            synchronized (db) {
                boolean success = banned ? db.banPlayer(uuid, reason) : db.unbanPlayer(uuid);
                if (success) recordBan(uuid, banned);
                return success;
            }
        }
        boolean success = banned ? api.banPlayer(uuid, reason) : api.unbanPlayer(uuid);
        if (success) recordBan(uuid, banned);
        return success;
    }
}
