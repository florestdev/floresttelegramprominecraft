package ru.florestdev.florestTelegramPRO;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.io.File;
import java.sql.*;
import java.util.UUID;
import java.util.logging.Level;

public class TwoFactorDatabase {

    private static final long BLOCK_WINDOW_MS = 600_000L;

    private final FlorestTelegramPRO plugin;
    private HikariDataSource dataSource;

    public TwoFactorDatabase(FlorestTelegramPRO plugin) {
        this.plugin = plugin;
        initializeDatabase();
        createTable();
    }

    private void initializeDatabase() {
        try {
            File dataFolder = plugin.getDataFolder();
            if (!dataFolder.exists()) {
                dataFolder.mkdirs();
            }
            String dbPath = dataFolder.getAbsolutePath() + "/twofa.db";

            HikariConfig config = new HikariConfig();
            config.setJdbcUrl("jdbc:sqlite:" + dbPath);
            config.setDriverClassName("org.sqlite.JDBC");

            config.setMaximumPoolSize(1);
            config.setMinimumIdle(1);
            config.setConnectionTimeout(30000);
            config.setIdleTimeout(600000);
            config.setMaxLifetime(1800000);

            config.addDataSourceProperty("foreign_keys", "true");
            config.addDataSourceProperty("journal_mode", "WAL");
            config.addDataSourceProperty("synchronous", "NORMAL");
            config.addDataSourceProperty("busy_timeout", "5000");

            dataSource = new HikariDataSource(config);
            plugin.getLogger().info("HikariCP + SQLite инициализированы для 2FA");
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, "Не удалось инициализировать БД 2FA", e);
            plugin.getServer().getPluginManager().disablePlugin(plugin);
        }
    }

    private void createTable() {
        String sql = """
            CREATE TABLE IF NOT EXISTS twofa (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                uuid VARCHAR(36),
                username VARCHAR(16) NOT NULL COLLATE NOCASE UNIQUE,
                telegram_id VARCHAR(64) NOT NULL,
                code VARCHAR(10),
                code_expires BIGINT,
                enabled BOOLEAN DEFAULT 0,
                attempts INTEGER DEFAULT 0,
                last_attempt BIGINT DEFAULT 0
            );
        """;

        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute(sql);
            if (!hasColumn(conn, "twofa", "uuid")) {
                stmt.execute("ALTER TABLE twofa ADD COLUMN uuid VARCHAR(36);");
            }
            stmt.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_twofa_uuid ON twofa(uuid);");
            plugin.getLogger().info("Таблица twofa проверена");
        } catch (SQLException e) {
            plugin.getLogger().log(Level.SEVERE, "Ошибка создания таблицы twofa", e);
        }
    }

    private boolean hasColumn(Connection conn, String table, String column) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) {
                    return true;
                }
            }
        }
        return false;
    }

    public void saveOrUpdate(UUID uuid, String username, String telegramId, String code, long expires, boolean enabled) {
        String updateByUuidSql = """
            UPDATE twofa
            SET username = ?, telegram_id = ?, code = ?, code_expires = ?, enabled = ?, attempts = 0, last_attempt = 0
            WHERE uuid = ?
        """;
        String insertSql = """
            INSERT INTO twofa (uuid, username, telegram_id, code, code_expires, enabled, attempts, last_attempt)
            VALUES (?, ?, ?, ?, ?, ?, 0, 0)
            ON CONFLICT(username) DO UPDATE SET
                uuid = COALESCE(excluded.uuid, twofa.uuid),
                telegram_id = excluded.telegram_id,
                code = excluded.code,
                code_expires = excluded.code_expires,
                enabled = excluded.enabled,
                attempts = 0,
                last_attempt = 0
        """;

        try (Connection conn = dataSource.getConnection()) {
            if (uuid != null) {
                try (PreparedStatement up = conn.prepareStatement(updateByUuidSql)) {
                    up.setString(1, username);
                    up.setString(2, telegramId);
                    up.setString(3, code);
                    up.setLong(4, expires);
                    up.setBoolean(5, enabled);
                    up.setString(6, uuid.toString());
                    if (up.executeUpdate() > 0) {
                        return;
                    }
                }
            }
            try (PreparedStatement pstmt = conn.prepareStatement(insertSql)) {
                pstmt.setString(1, uuid != null ? uuid.toString() : null);
                pstmt.setString(2, username);
                pstmt.setString(3, telegramId);
                pstmt.setString(4, code);
                pstmt.setLong(5, expires);
                pstmt.setBoolean(6, enabled);
                pstmt.executeUpdate();
            }
        } catch (SQLException e) {
            plugin.getLogger().log(Level.SEVERE, "Ошибка сохранения 2FA данных для " + username, e);
        }
    }

    public void saveOrUpdate(String username, String telegramId, String code, long expires, boolean enabled) {
        saveOrUpdate(null, username, telegramId, code, expires, enabled);
    }

    public TwoFactorData getByPlayer(UUID uuid, String username) {
        if (uuid != null) {
            TwoFactorData byUuid = querySingle("SELECT * FROM twofa WHERE uuid = ?", uuid.toString());
            if (byUuid != null) {
                return byUuid;
            }
        }
        if (username != null) {
            TwoFactorData byName = querySingle("SELECT * FROM twofa WHERE LOWER(username) = LOWER(?)", username);
            if (byName != null && byName.uuid == null && uuid != null) {
                bindUuid(byName.username, uuid);
                return new TwoFactorData(uuid.toString(), byName.username, byName.telegramId,
                        byName.code, byName.codeExpires, byName.enabled, byName.attempts, byName.lastAttempt);
            }
            return byName;
        }
        return null;
    }

    public TwoFactorData getByUsername(String username) {
        if (username == null) return null;
        return querySingle("SELECT * FROM twofa WHERE LOWER(username) = LOWER(?)", username);
    }

    private TwoFactorData querySingle(String sql, String param) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement pstmt = conn.prepareStatement(sql)) {
            pstmt.setString(1, param);
            try (ResultSet rs = pstmt.executeQuery()) {
                if (rs.next()) {
                    return new TwoFactorData(
                            rs.getString("uuid"),
                            rs.getString("username"),
                            rs.getString("telegram_id"),
                            rs.getString("code"),
                            rs.getLong("code_expires"),
                            rs.getBoolean("enabled"),
                            rs.getInt("attempts"),
                            rs.getLong("last_attempt")
                    );
                }
            }
        } catch (SQLException e) {
            plugin.getLogger().log(Level.SEVERE, "Ошибка чтения данных 2FA", e);
        }
        return null;
    }

    private void bindUuid(String username, UUID uuid) {
        String sql = "UPDATE twofa SET uuid = ? WHERE LOWER(username) = LOWER(?) AND uuid IS NULL";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement pstmt = conn.prepareStatement(sql)) {
            pstmt.setString(1, uuid.toString());
            pstmt.setString(2, username);
            pstmt.executeUpdate();
        } catch (SQLException e) {
            plugin.getLogger().log(Level.WARNING, "Не удалось привязать UUID для " + username, e);
        }
    }

    public void updateCode(UUID uuid, String username, String code, long expires) {
        String sql = uuid != null
                ? "UPDATE twofa SET code = ?, code_expires = ? WHERE uuid = ? OR LOWER(username) = LOWER(?)"
                : "UPDATE twofa SET code = ?, code_expires = ? WHERE LOWER(username) = LOWER(?)";

        try (Connection conn = dataSource.getConnection();
             PreparedStatement pstmt = conn.prepareStatement(sql)) {
            pstmt.setString(1, code);
            pstmt.setLong(2, expires);
            if (uuid != null) {
                pstmt.setString(3, uuid.toString());
                pstmt.setString(4, username);
            } else {
                pstmt.setString(3, username);
            }
            pstmt.executeUpdate();
        } catch (SQLException e) {
            plugin.getLogger().log(Level.SEVERE, "Ошибка обновления кода 2FA", e);
        }
    }

    public void updateCode(String username, String code, long expires) {
        updateCode(null, username, code, expires);
    }

    public int incrementAttemptsAndGet(UUID uuid, String username) {
        long now = System.currentTimeMillis();
        TwoFactorData current = getByPlayer(uuid, username);
        int nextAttempts = (current != null && (now - current.lastAttempt) < BLOCK_WINDOW_MS)
                ? current.attempts + 1
                : 1;

        String sql = uuid != null
                ? "UPDATE twofa SET attempts = ?, last_attempt = ? WHERE uuid = ? OR LOWER(username) = LOWER(?)"
                : "UPDATE twofa SET attempts = ?, last_attempt = ? WHERE LOWER(username) = LOWER(?)";

        try (Connection conn = dataSource.getConnection();
             PreparedStatement pstmt = conn.prepareStatement(sql)) {
            pstmt.setInt(1, nextAttempts);
            pstmt.setLong(2, now);
            if (uuid != null) {
                pstmt.setString(3, uuid.toString());
                pstmt.setString(4, username);
            } else {
                pstmt.setString(3, username);
            }
            pstmt.executeUpdate();
        } catch (SQLException e) {
            plugin.getLogger().log(Level.SEVERE, "Ошибка обновления попыток 2FA", e);
        }
        return nextAttempts;
    }

    public void incrementAttempts(String username) {
        incrementAttemptsAndGet(null, username);
    }

    public void resetAttempts(UUID uuid, String username) {
        String sql = uuid != null
                ? "UPDATE twofa SET attempts = 0, last_attempt = 0 WHERE uuid = ? OR LOWER(username) = LOWER(?)"
                : "UPDATE twofa SET attempts = 0, last_attempt = 0 WHERE LOWER(username) = LOWER(?)";

        try (Connection conn = dataSource.getConnection();
             PreparedStatement pstmt = conn.prepareStatement(sql)) {
            if (uuid != null) {
                pstmt.setString(1, uuid.toString());
                pstmt.setString(2, username);
            } else {
                pstmt.setString(1, username);
            }
            pstmt.executeUpdate();
        } catch (SQLException e) {
            plugin.getLogger().log(Level.SEVERE, "Ошибка сброса попыток 2FA", e);
        }
    }

    public void resetAttempts(String username) {
        resetAttempts(null, username);
    }

    public void setEnabled(String username, boolean enabled) {
        String sql = "UPDATE twofa SET enabled = ? WHERE LOWER(username) = LOWER(?)";

        try (Connection conn = dataSource.getConnection();
             PreparedStatement pstmt = conn.prepareStatement(sql)) {
            pstmt.setBoolean(1, enabled);
            pstmt.setString(2, username);
            pstmt.executeUpdate();
        } catch (SQLException e) {
            plugin.getLogger().log(Level.SEVERE, "Ошибка обновления статуса 2FA", e);
        }
    }

    public void delete(UUID uuid, String username) {
        String sql = uuid != null
                ? "DELETE FROM twofa WHERE uuid = ? OR LOWER(username) = LOWER(?)"
                : "DELETE FROM twofa WHERE LOWER(username) = LOWER(?)";

        try (Connection conn = dataSource.getConnection();
             PreparedStatement pstmt = conn.prepareStatement(sql)) {
            if (uuid != null) {
                pstmt.setString(1, uuid.toString());
                pstmt.setString(2, username);
            } else {
                pstmt.setString(1, username);
            }
            pstmt.executeUpdate();
        } catch (SQLException e) {
            plugin.getLogger().log(Level.SEVERE, "Ошибка удаления 2FA", e);
        }
    }

    public void delete(String username) {
        delete(null, username);
    }

    public void close() {
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
            plugin.getLogger().info("HikariCP пул 2FA закрыт");
        }
    }

    public static class TwoFactorData {
        public final String uuid;
        public final String username;
        public final String telegramId;
        public final String code;
        public final long codeExpires;
        public final boolean enabled;
        public final int attempts;
        public final long lastAttempt;

        public TwoFactorData(String uuid, String username, String telegramId, String code,
                             long codeExpires, boolean enabled, int attempts, long lastAttempt) {
            this.uuid = uuid;
            this.username = username;
            this.telegramId = telegramId;
            this.code = code;
            this.codeExpires = codeExpires;
            this.enabled = enabled;
            this.attempts = attempts;
            this.lastAttempt = lastAttempt;
        }

        public boolean isCodeValid(String inputCode, long currentTime) {
            if (code == null || code.isEmpty() || "0".equals(code)) return false;
            if (!code.equals(inputCode)) return false;
            return currentTime <= codeExpires;
        }

        public boolean isBlocked(int maxAttempts, long blockDuration) {
            if (attempts >= maxAttempts) {
                return (System.currentTimeMillis() - lastAttempt) < blockDuration;
            }
            return false;
        }
    }
}
