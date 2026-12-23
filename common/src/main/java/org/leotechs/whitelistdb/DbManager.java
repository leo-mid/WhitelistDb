package org.leotechs.whitelistdb;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.*;
import java.util.HashSet;
import java.util.Set;
import java.util.Properties;
import java.util.UUID;
import java.util.regex.Pattern;

public class DbManager implements AutoCloseable {

    // Only allow simple identifiers: letters, digits, underscores, dots – no spaces or SQL metacharacters.
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[\\w.]{1,64}$");

    private static final String CONNECT_TIMEOUT_SECONDS = "5";
    private static final String LOGIN_TIMEOUT_SECONDS = "10";
    private static final String SOCKET_TIMEOUT_SECONDS = "10";
    private static final int VALIDATE_TIMEOUT_SECONDS = 2;

    // volatile: close() deliberately runs without the lock that the login threads hold while querying.
    private volatile Connection conn;
    private volatile boolean closed;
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
            conn = openConnection();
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

    /** Opens a new connection with bounded connect/login/read times. */
    private Connection openConnection() throws SQLException {
        try {
            Class.forName("org.postgresql.Driver");
        } catch (ClassNotFoundException e) {
            throw new SQLException("PostgreSQL JDBC driver not found in classpath", e);
        }
        ConfigManager.Config cfg = configManager.get();
        Properties props = new Properties();
        if (cfg.getUsername() != null) props.setProperty("user", cfg.getUsername());
        if (cfg.getPassword() != null) props.setProperty("password", cfg.getPassword());
        props.setProperty("connectTimeout", CONNECT_TIMEOUT_SECONDS);
        props.setProperty("loginTimeout", LOGIN_TIMEOUT_SECONDS);
        props.setProperty("socketTimeout", SOCKET_TIMEOUT_SECONDS);
        props.setProperty("tcpKeepAlive", "true");
        return DriverManager.getConnection(cfg.jdbcUrl(), props);
    }

    /**
     * Drops a connection without waiting on it. {@link Connection#abort} closes the socket from the
     * calling thread, so it also unblocks any thread that is stuck reading from it.
     */
    private static void discard(Connection c) {
        try {
            c.abort(Runnable::run);
        } catch (SQLException | RuntimeException ignored) {
            // nothing useful to do; the connection is being thrown away anyway
        }
    }

    private Connection getConnection() {
        if (closed) return null;
        Connection c = conn;
        try {
            // isClosed() only reflects local state, so a connection the network silently dropped still
            // looks open. isValid() actually talks to the server and is bounded by its timeout.
            if (c != null && c.isValid(VALIDATE_TIMEOUT_SECONDS)) return c;
            if (c != null) {
                conn = null;
                discard(c);
            }
            c = openConnection();
            conn = c;
            if (closed) {
                // close() ran while we were connecting
                conn = null;
                discard(c);
                return null;
            }
            LOGGER.info("Reconnected to database.");
            return c;
        } catch (SQLException e) {
            LOGGER.error("Failed to reconnect to database", e);
            conn = null;
            return null;
        }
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
                    discard(c);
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

    synchronized Set<UUID> bannedPlayers() {
        Connection c = getConnection();
        if (c == null) return Set.of();
        String sql = "SELECT uuid FROM " + table + " WHERE " + banColumn + " = true";
        try (PreparedStatement st = c.prepareStatement(sql); ResultSet rs = st.executeQuery()) {
            Set<UUID> banned = new HashSet<>();
            while (rs.next()) banned.add(rs.getObject(1, UUID.class));
            return banned;
        } catch (SQLException e) {
            LOGGER.error("Failed to load banned players for tab completion", e);
            return Set.of();
        }
    }

    public boolean isPlayerBanned(UUID uuid) {
        return readPlayer(uuid, "SELECT " + banColumn + " FROM " + table + " WHERE uuid = CAST(? AS uuid) LIMIT 1",
                rs -> rs.next() && rs.getBoolean(1), false, "Failed to check ban status for {}");
    }

    /**
     * Marks the player as banned. When ban reasons are enabled the reason column is set too
     * (cleared if {@code reason} is null); when they're disabled the reason is ignored.
     */
    public synchronized boolean banPlayer(UUID uuid, String reason) {
        Connection c = getConnection();
        if (c == null) return false;
        String sql = banReasonsEnabled
                ? "UPDATE " + table + " SET " + banColumn + " = true, " + banReasonColumn + " = ? WHERE uuid = CAST(? AS uuid)"
                : "UPDATE " + table + " SET " + banColumn + " = true WHERE uuid = CAST(? AS uuid)";
        try (PreparedStatement st = c.prepareStatement(sql)) {
            int i = 1;
            if (banReasonsEnabled) st.setString(i++, reason);
            st.setString(i, uuid.toString());
            return st.executeUpdate() > 0;
        } catch (SQLException e) {
            LOGGER.error("Failed to ban player {}", uuid, e);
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
            return st.executeUpdate() > 0;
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
    public void close() {
        closed = true;
        Connection c = conn;
        conn = null;
        if (c != null) {
            discard(c);
            LOGGER.info("[WhitelistDB] Database connection closed.");
        }
    }
}