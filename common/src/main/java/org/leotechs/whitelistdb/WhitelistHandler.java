package org.leotechs.whitelistdb;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;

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
    }

    public String getPlayerPlaceholder(UUID uuid) {
        if (isDatabase){
            return db.getPlayerPlaceholder(uuid);
        } else {
            return api.getPlayerPlaceholder(uuid);
        }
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

    
    public boolean checkBanned(UUID uuid) {
        if(isDatabase){
            return db.isPlayerBanned(uuid);
        } else {
            return api.isPlayerBanned(uuid);
        }
    }

    public boolean banPlayer(UUID uuid, String reason) {
        if (isDatabase){
            return db.banPlayer(uuid, reason);
        } else {
            return api.banPlayer(uuid, reason);
        }
    }

    public boolean unbanPlayer(UUID uuid) {
        if (isDatabase){
            return db.unbanPlayer(uuid);
        } else {
            return api.unbanPlayer(uuid);
        }
    }
}
