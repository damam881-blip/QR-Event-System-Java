package com.qrevent.db;

import com.qrevent.Config;
import org.sqlite.SQLiteConfig;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * Opens, initializes, validates, backs up, and migrates the SQLite database.
 *
 * <p>Schema versions are tracked with {@code PRAGMA user_version}:
 * 0 = legacy single-event database, 2 = multi-event database. The step from
 * 0 to 2 runs in one immediate transaction after a verified {@code VACUUM INTO}
 * backup has been written to the backups directory.</p>
 */
public final class Database {

    public static final int SCHEMA_VERSION = 2;

    private static final List<String> REQUIRED_TABLES =
            List.of("events", "registrations", "attendees", "volunteers", "volunteer_events", "settings");
    private static final List<String> LEGACY_TABLES =
            List.of("registrations", "attendees", "volunteers", "settings");

    private static final String EVENTS_TABLE_DDL = """
            CREATE TABLE events (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              name TEXT NOT NULL,
              description TEXT NOT NULL DEFAULT '',
              start_datetime TEXT,
              end_datetime TEXT,
              location TEXT NOT NULL DEFAULT '',
              image_path TEXT,
              ticket_price REAL NOT NULL DEFAULT 0 CHECK (ticket_price >= 0),
              currency TEXT NOT NULL DEFAULT 'EGP',
              max_capacity INTEGER NOT NULL CHECK (max_capacity >= 0),
              registration_deadline TEXT,
              registration_opens TEXT,
              payment_required INTEGER NOT NULL DEFAULT 0 CHECK (payment_required IN (0, 1)),
              payment_instructions TEXT NOT NULL DEFAULT '',
              vodafone_cash TEXT NOT NULL DEFAULT '',
              instapay TEXT NOT NULL DEFAULT '',
              status TEXT NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'PUBLISHED', 'CLOSED', 'CANCELLED')),
              created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
              updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
            )""";

    private static final String VOLUNTEER_EVENTS_DDL = """
            CREATE TABLE volunteer_events (
              volunteer_id INTEGER NOT NULL REFERENCES volunteers(id) ON DELETE CASCADE,
              event_id INTEGER NOT NULL REFERENCES events(id) ON DELETE CASCADE,
              assigned_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
              PRIMARY KEY (volunteer_id, event_id)
            )""";

    private Database() {
    }

    /** Result of {@link #migrateIfNeeded(Path, Config)}. */
    public record MigrationResult(boolean migrated, int fromVersion, int toVersion, Path backup) {
    }

    /**
     * Opens an existing database with the normal connection pragmas.
     */
    public static Connection openExisting(Path path) throws SQLException {
        Path absolute = path.toAbsolutePath().normalize();
        if (!Files.isRegularFile(absolute)) {
            throw new SQLException("Database not found: " + absolute + ". Run --init-db first.");
        }
        SQLiteConfig sqliteConfig = new SQLiteConfig();
        // Transactions must start with BEGIN IMMEDIATE so the write lock is
        // taken up front (a deferred transaction that later upgrades fails
        // immediately with SQLITE_BUSY under WAL).
        sqliteConfig.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + absolute, sqliteConfig.toProperties());
        configure(connection, false);
        return connection;
    }

    /**
     * Creates a new database with the current schema and user_version.
     * Refuses to touch an existing file.
     */
    public static void initialize(Path path) throws SQLException, IOException {
        Path absolute = path.toAbsolutePath().normalize();
        if (Files.exists(absolute) || Files.exists(sibling(absolute, "-wal"))
                || Files.exists(sibling(absolute, "-shm"))) {
            throw new IOException("Database already exists: " + absolute);
        }
        Files.createDirectories(absolute.getParent());
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + absolute);
             Statement statement = connection.createStatement()) {
            configure(connection, true);
            for (String sql : schema().split(";")) {
                if (!sql.isBlank()) {
                    statement.execute(sql);
                }
            }
        }
    }

    /**
     * Validates an existing database without modifying it. The schema must
     * already be at {@link #SCHEMA_VERSION}.
     */
    public static void validateExisting(Path path) throws SQLException {
        Path absolute = path.toAbsolutePath().normalize();
        if (!Files.isRegularFile(absolute)) {
            throw new SQLException("Database not found: " + absolute + ". Run --init-db first.");
        }
        String url = "jdbc:sqlite:" + absolute.toUri() + "?immutable=1";
        try (Connection connection = DriverManager.getConnection(url);
             Statement statement = connection.createStatement()) {
            int version = readUserVersion(statement);
            if (version != SCHEMA_VERSION) {
                throw new SQLException("Database schema is version " + version + " but version "
                        + SCHEMA_VERSION + " is required. Run --migrate or start the server to migrate it.");
            }
            for (String table : REQUIRED_TABLES) {
                if (!tableExists(statement, table)) {
                    throw new SQLException("Database is missing table: " + table);
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // migration
    // ------------------------------------------------------------------

    /**
     * Migrates a legacy (version 0) database to the multi-event schema.
     *
     * <p>A consistent backup is written and verified first. The migration then
     * runs inside one {@code BEGIN IMMEDIATE} transaction (SQLite DDL is
     * transactional), and is followed by a post-commit verification. If any
     * step fails, the database file is restored from the backup. Calling this
     * method on an already migrated database is a safe no-op.</p>
     */
    public static MigrationResult migrateIfNeeded(Path path, Config config) throws SQLException, IOException {
        Path absolute = path.toAbsolutePath().normalize();
        if (!Files.isRegularFile(absolute)) {
            throw new SQLException("Database not found: " + absolute + ". Run --init-db first.");
        }
        int version = schemaVersion(absolute);
        if (version == SCHEMA_VERSION) {
            return new MigrationResult(false, version, version, null);
        }
        if (version > SCHEMA_VERSION) {
            throw new SQLException("Database schema version " + version
                    + " is newer than this server supports (" + SCHEMA_VERSION + ")");
        }
        if (version != 0) {
            throw new SQLException("Unsupported database schema version: " + version);
        }
        requireTables(absolute, LEGACY_TABLES);
        if (tableExists(absolute, "events")) {
            throw new SQLException("Cannot migrate: unexpected table 'events' in a version 0 database. "
                    + "Restore a backup or migrate manually.");
        }

        long registrationCount = countRows(absolute, "registrations");
        long attendeeCount = countRows(absolute, "attendees");
        long volunteerCount = countRows(absolute, "volunteers");

        Path backup = backup(absolute, config.backups, "pre-v" + SCHEMA_VERSION);
        try {
            try (Connection connection = openExisting(absolute)) {
                Transactions.immediate(connection, c -> {
                    migrateV0ToV2(c, config);
                    return null;
                });
            }

            if (schemaVersion(absolute) != SCHEMA_VERSION
                    || countRows(absolute, "registrations") != registrationCount
                    || countRows(absolute, "attendees") != attendeeCount
                    || countRows(absolute, "volunteers") != volunteerCount
                    || !integrityOk(absolute)) {
                throw new SQLException("Post-migration verification failed");
            }
            return new MigrationResult(true, 0, SCHEMA_VERSION, backup);
        } catch (SQLException | RuntimeException e) {
            restore(absolute, backup, e);
            throw e;
        }
    }

    private static void migrateV0ToV2(Connection c, Config config) throws SQLException {
        Statement statement = null;
        try {
            statement = c.createStatement();
            Map<String, String> settings = Repositories.Settings.findAll(c);
            String name = settings.getOrDefault("event_name", config.eventName);
            String instructions = settings.getOrDefault("payment_note", config.paymentNote);
            String vodafoneCash = settings.getOrDefault("vodafone_cash", config.vodafoneCash);
            String instapay = settings.getOrDefault("instapay", config.instapay);
            double price = config.ticketPrice;
            boolean paymentRequired = price > 0;

            statement.execute(EVENTS_TABLE_DDL);
            long legacyEventId;
            String insertEvent = "INSERT INTO events (name, description, start_datetime, end_datetime, "
                    + "location, image_path, ticket_price, currency, max_capacity, registration_deadline, "
                    + "registration_opens, payment_required, payment_instructions, vodafone_cash, instapay, status) "
                    + "VALUES (?, '', NULL, NULL, '', NULL, ?, ?, ?, NULL, NULL, ?, ?, ?, ?, 'PUBLISHED')";
            try (PreparedStatement p = c.prepareStatement(insertEvent, Statement.RETURN_GENERATED_KEYS)) {
                p.setString(1, name);
                p.setDouble(2, price);
                p.setString(3, config.eventCurrency);
                p.setInt(4, config.maxSeats);
                p.setInt(5, paymentRequired ? 1 : 0);
                p.setString(6, instructions);
                p.setString(7, vodafoneCash);
                p.setString(8, instapay);
                if (p.executeUpdate() != 1) {
                    throw new SQLException("Failed to insert the legacy event");
                }
                try (ResultSet keys = p.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new SQLException("Failed to read the legacy event id");
                    }
                    legacyEventId = keys.getLong(1);
                }
            }

            statement.execute("ALTER TABLE registrations ADD COLUMN event_id INTEGER REFERENCES events(id)");
            statement.execute("ALTER TABLE attendees ADD COLUMN event_id INTEGER REFERENCES events(id)");

            try (PreparedStatement p = c.prepareStatement(
                    "UPDATE registrations SET event_id = ? WHERE event_id IS NULL")) {
                p.setLong(1, legacyEventId);
                p.executeUpdate();
            }
            statement.executeUpdate("UPDATE attendees SET event_id = "
                    + "(SELECT r.event_id FROM registrations r WHERE r.id = attendees.reg_id) "
                    + "WHERE event_id IS NULL");

            if (countWhereNull(c, "registrations") > 0) {
                throw new SQLException("Migration failed: a registration could not be linked to the legacy event");
            }
            if (countWhereNull(c, "attendees") > 0) {
                throw new SQLException("Migration failed: an attendee has no linked registration");
            }

            statement.execute(VOLUNTEER_EVENTS_DDL);
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO volunteer_events (volunteer_id, event_id) VALUES (?, ?)")) {
                for (long volunteerId : Repositories.Volunteers.ids(c)) {
                    p.setLong(1, volunteerId);
                    p.setLong(2, legacyEventId);
                    p.executeUpdate();
                }
            }

            statement.execute("CREATE INDEX idx_events_status ON events(status)");
            statement.execute("CREATE INDEX idx_reg_event_status ON registrations(event_id, status)");
            statement.execute("CREATE INDEX idx_reg_email ON registrations(email)");
            statement.execute("CREATE INDEX idx_att_event ON attendees(event_id)");
            statement.execute("CREATE INDEX idx_att_event_used ON attendees(event_id, used)");
            statement.execute("CREATE INDEX idx_vevent_event ON volunteer_events(event_id)");

            Repositories.Settings.put(c, "legacy_event_id", String.valueOf(legacyEventId));
            statement.execute("PRAGMA user_version = " + SCHEMA_VERSION);
        } finally {
            if (statement != null) {
                statement.close();
            }
        }
    }

    private static int countWhereNull(Connection c, String table) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "SELECT COUNT(*) FROM " + table + " WHERE event_id IS NULL");
             ResultSet r = p.executeQuery()) {
            return r.next() ? r.getInt(1) : 0;
        }
    }

    // ------------------------------------------------------------------
    // backup / restore
    // ------------------------------------------------------------------

    /**
     * Writes a consistent copy of the database using {@code VACUUM INTO}.
     * The destination must not exist.
     */
    /**
     * Writes a verified consistent copy of the database to an exact target
     * file using {@code VACUUM INTO}. The target must not exist yet.
     */
    public static Path backupTo(Path databasePath, Path targetPath) throws SQLException, IOException {
        Path source = databasePath.toAbsolutePath().normalize();
        if (!Files.isRegularFile(source)) {
            throw new SQLException("Database not found: " + source);
        }
        Path target = targetPath.toAbsolutePath().normalize();
        if (Files.exists(target)) {
            throw new IOException("Backup target already exists: " + target);
        }
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (Connection connection = openExisting(source);
             Statement statement = connection.createStatement()) {
            statement.execute("VACUUM INTO '" + target.toString().replace("'", "''") + "'");
        } catch (SQLException e) {
            Files.deleteIfExists(target);
            throw e;
        }
        if (!Files.isRegularFile(target) || Files.size(target) == 0 || !integrityOk(target)) {
            throw new SQLException("Backup verification failed: " + target);
        }
        return target;
    }

    public static Path backup(Path databasePath, Path backupDir, String label) throws SQLException, IOException {
        Path source = databasePath.toAbsolutePath().normalize();
        if (!Files.isRegularFile(source)) {
            throw new SQLException("Database not found: " + source);
        }
        Path dir = backupDir.toAbsolutePath().normalize();
        Files.createDirectories(dir);
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
        Path target = dir.resolve(label + "-" + stamp + ".db");
        int suffix = 1;
        while (Files.exists(target)) {
            target = dir.resolve(label + "-" + stamp + "-" + suffix++ + ".db");
        }
        try (Connection connection = openExisting(source);
             Statement statement = connection.createStatement()) {
            statement.execute("VACUUM INTO '" + target.toString().replace("'", "''") + "'");
        }
        if (!Files.isRegularFile(target) || Files.size(target) == 0 || !integrityOk(target)) {
            throw new SQLException("Backup verification failed: " + target);
        }
        return target;
    }

    private static void restore(Path database, Path backup, Exception cause) {
        try {
            Files.copy(backup, database, StandardCopyOption.REPLACE_EXISTING);
            Files.deleteIfExists(sibling(database, "-wal"));
            Files.deleteIfExists(sibling(database, "-shm"));
        } catch (IOException restoreError) {
            cause.addSuppressed(restoreError);
        }
    }

    // ------------------------------------------------------------------
    // inspection helpers
    // ------------------------------------------------------------------

    private static int schemaVersion(Path absolute) throws SQLException {
        String url = "jdbc:sqlite:" + absolute.toUri() + "?immutable=1";
        try (Connection connection = DriverManager.getConnection(url);
             Statement statement = connection.createStatement()) {
            return readUserVersion(statement);
        }
    }

    private static int readUserVersion(Statement statement) throws SQLException {
        try (ResultSet r = statement.executeQuery("PRAGMA user_version")) {
            return r.next() ? r.getInt(1) : 0;
        }
    }

    private static boolean tableExists(Path absolute, String table) throws SQLException {
        String url = "jdbc:sqlite:" + absolute.toUri() + "?immutable=1";
        try (Connection connection = DriverManager.getConnection(url);
             Statement statement = connection.createStatement()) {
            return tableExists(statement, table);
        }
    }

    private static boolean tableExists(Statement statement, String table) throws SQLException {
        try (PreparedStatement p = statement.getConnection().prepareStatement(
                "SELECT name FROM sqlite_master WHERE type='table' AND name=?")) {
            p.setString(1, table);
            try (ResultSet r = p.executeQuery()) {
                return r.next();
            }
        }
    }

    private static void requireTables(Path absolute, List<String> tables) throws SQLException {
        String url = "jdbc:sqlite:" + absolute.toUri() + "?immutable=1";
        try (Connection connection = DriverManager.getConnection(url);
             Statement statement = connection.createStatement()) {
            for (String table : tables) {
                if (!tableExists(statement, table)) {
                    throw new SQLException("Database is missing table: " + table);
                }
            }
        }
    }

    private static long countRows(Path absolute, String table) throws SQLException {
        String url = "jdbc:sqlite:" + absolute.toUri() + "?immutable=1";
        try (Connection connection = DriverManager.getConnection(url);
             Statement statement = connection.createStatement();
             ResultSet r = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return r.next() ? r.getLong(1) : 0;
        }
    }

    private static boolean integrityOk(Path absolute) throws SQLException {
        String url = "jdbc:sqlite:" + absolute.toUri() + "?immutable=1";
        try (Connection connection = DriverManager.getConnection(url);
             Statement statement = connection.createStatement()) {
            try (ResultSet r = statement.executeQuery("PRAGMA quick_check")) {
                return r.next() && "ok".equalsIgnoreCase(r.getString(1));
            }
        }
    }

    private static void configure(Connection connection, boolean initialize) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout = 15000");
            statement.execute("PRAGMA foreign_keys = ON");
            statement.execute("PRAGMA synchronous = NORMAL");
            statement.execute("PRAGMA temp_store = MEMORY");
            if (initialize) {
                statement.execute("PRAGMA journal_mode = WAL");
            }
        }
    }

    private static String schema() throws IOException {
        try (InputStream input = Database.class.getResourceAsStream("/schema.sql")) {
            if (input == null) {
                throw new IOException("schema.sql is missing from the classpath");
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Path sibling(Path path, String suffix) {
        return path.resolveSibling(path.getFileName() + suffix);
    }
}
