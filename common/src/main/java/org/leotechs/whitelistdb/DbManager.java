package org.leotechs.whitelistdb;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.*;
import java.util.UUID;
import java.util.regex.Pattern;

public class DbManager implements AutoCloseable {

    // Only allow simple identifiers: letters, digits, underscores, dots – no spaces or SQL metacharacters.
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[\\w.]{1,64}$");

    private Connection conn;
    private boolean closed;
    private final ConfigManager configManager;
    public static final Logger LOGGER = LoggerFactory.getLogger("whitelistdb");
    private final String table;
    private final String placeholderColumn;
    private final String banColumn;
    private final boolean banReasonsEnabled;
    private final String banReasonColumn;

    /** Whether a player is banned and, if ban reasons are enabled, why. */
    public record BanStatus(boolean banned, String reason) {
        public static final BanStatus NOT_BANNED = new BanStatus(false, null);
    }

    public DbManager(ConfigManager configManager) {
        this.configManager = configManager;
        ConfigManager.Config cfg = configManager.get();

        // Table and column names can't be passed as SQL parameters, so they're validated here and
        // then embedded in the queries below.
        this.table             = requireSafeIdentifier("table", cfg.getTable());
        this.placeholderColumn = requireSafeIdentifier("placeholder_column", cfg.getPlaceholderColumn());
        this.banColumn         = requireSafeIdentifier("ban_column", cfg.getBanColumn());
        this.banReasonsEnabled = cfg.isBanReasonsEnabled();
        this.banReasonColumn   = banReasonsEnabled
                ? requireSafeIdentifier("ban_reason_column", cfg.getBanReasonColumn())
                : null;

        try {
            Class.forName("org.postgresql.Driver");
        } catch (ClassNotFoundException e) {
            LOGGER.error("PostgreSQL JDBC driver not found in classpath", e);
            return;
        }
        try {
            conn = DriverManager.getConnection(cfg.jdbcUrl(), cfg.getUsername(), cfg.getPassword());
            LOGGER.info("Connected to database successfully.");
        } catch (SQLException e) {
            LOGGER.error("Failed to connect to database", e);
        }
    }

    private static String requireSafeIdentifier(String setting, String value) {
        if (value == null || !SAFE_IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException("Unsafe " + setting + " name in config: " + value);
        }
        return value;
    }

    private Connection getConnection() {
        if (closed) return null;
        ConfigManager.Config cfg = configManager.get();
        try {
            if (conn == null || conn.isClosed()) {
                try {
                    Class.forName("org.postgresql.Driver");
                } catch (ClassNotFoundException e) {
                    LOGGER.error("PostgreSQL JDBC driver not found", e);
                    return null;
                }
                conn = DriverManager.getConnection(cfg.jdbcUrl(), cfg.getUsername(), cfg.getPassword());
                LOGGER.info("Reconnected to database.");
            }
        } catch (SQLException e) {
            LOGGER.error("Failed to reconnect to database", e);
            conn = null;
        }
        return conn;
    }

    @FunctionalInterface
    private interface ResultReader<T> {
        T read(ResultSet result) throws SQLException;
    }

    private synchronized <T> T readPlayer(UUID uuid, String sql, ResultReader<T> reader,
                                          T fallback, String errorMessage) {
        for (int attempt = 0; attempt < 2; attempt++) {
            Connection c = getConnection();
            if (c == null) return fallback;

            try (PreparedStatement st = c.prepareStatement(sql)) {
                st.setString(1, uuid.toString());
                try (ResultSet rs = st.executeQuery()) {
                    return reader.read(rs);
                }
            } catch (SQLException e) {
                String state = e.getSQLState();
                boolean connectionFailure = state != null && state.startsWith("08");
                if (connectionFailure) {
                    conn = null;
                    try {
                        c.close();
                    } catch (SQLException closeError) {
                        e.addSuppressed(closeError);
                    }
                    if (attempt == 0) {
                        LOGGER.debug("Retrying player lookup after a database connection failure", e);
                        continue;
                    }
                }
                LOGGER.error(errorMessage, uuid, e);
                return fallback;
            }
        }
        return fallback;
    }

    public boolean isPlayerWhitelisted(UUID uuid) {
        return readPlayer(uuid, "SELECT 1 FROM " + table + " WHERE uuid = CAST(? AS uuid) LIMIT 1",
                ResultSet::next, false, "Failed to check whitelist for {}");
    }

    public boolean isPlayerBanned(UUID uuid) {
        return readPlayer(uuid, "SELECT banned FROM " + table + " WHERE uuid = CAST(? AS uuid) LIMIT 1",
                rs -> rs.next() && rs.getBoolean("banned"), false, "Failed to check ban status for {}");
    }

    /**
     * Marks the player as banned. When ban reasons are enabled the reason column is set too
     * (cleared if {@code reason} is null); when they're disabled the reason is ignored.
     */
    public synchronized boolean banPlayer(UUID uuid, String reason) {
        Connection c = getConnection();
        if (c == null) return false;
        if(configManager.isBanReasonsEnabled()){
            try (PreparedStatement st = c.prepareStatement(
                    "UPDATE " + table + " SET banned = true, " + configManager.getBanReasonColumn() + " = ? WHERE uuid = CAST(? AS uuid)")) {
                st.setString(1, reason);
                st.setString(2, uuid.toString());
                st.executeUpdate();
                return true;
            } catch (SQLException e) {
                LOGGER.error("Failed to ban player {}", uuid, e);
            }
        } else{
            try (PreparedStatement st = c.prepareStatement(
                    "UPDATE " + table + " SET banned = true WHERE uuid = CAST(? AS uuid)")) {
                st.setString(1, uuid.toString());
                st.executeUpdate();
                return true;
            } catch (SQLException e) {
                LOGGER.error("Failed to ban player {}", uuid, e);
            }
        }
        return false;
    }

    /** Unbans the player and, when ban reasons are enabled, clears the stored reason. */
    public synchronized boolean unbanPlayer(UUID uuid) {
        Connection c = getConnection();
        if (c == null) return false;
        String sql = banReasonsEnabled
                ? "UPDATE " + table + " SET " + banColumn + " = false, " + banReasonColumn + " = NULL WHERE uuid = CAST(? AS uuid)"
                : "UPDATE " + table + " SET " + banColumn + " = false WHERE uuid = CAST(? AS uuid)";
        try (PreparedStatement st = c.prepareStatement(sql)) {
            st.setString(1, uuid.toString());
            st.executeUpdate();
            return true;
        } catch (SQLException e) {
            LOGGER.error("Failed to unban player {}", uuid, e);
        }
        return false;
    }

    public String getPlayerPlaceholder(UUID uuid) {
        return readPlayer(uuid, "SELECT " + placeholderColumn + " FROM " + table + " WHERE uuid = CAST(? AS uuid)",
                rs -> rs.next() ? rs.getString(placeholderColumn) : null, null, "Failed to get placeholder for {}");
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (conn != null) {
            try {
                conn.close();
                LOGGER.info("[WhitelistDB] Database connection closed.");
            } catch (SQLException e) {
                LOGGER.error("Error closing database connection", e);
            } finally {
                conn = null;
            }
        }
    }
}