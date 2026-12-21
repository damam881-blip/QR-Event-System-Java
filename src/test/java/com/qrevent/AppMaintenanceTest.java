package com.qrevent;

import com.qrevent.db.Database;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CLI maintenance commands: help, init-db, migrate, and backup. Legacy
 * databases are synthetic fixtures created in the temporary directory.
 */
class AppMaintenanceTest {

    private static final String LEGACY_SCHEMA = """
            CREATE TABLE registrations (
              id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, phone TEXT NOT NULL,
              email TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'pending', payment_file TEXT NOT NULL,
              note TEXT, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, decided_at TIMESTAMP);
            CREATE TABLE attendees (
              id INTEGER PRIMARY KEY AUTOINCREMENT, reg_id INTEGER NOT NULL, name TEXT NOT NULL,
              email TEXT NOT NULL, is_leader INTEGER NOT NULL DEFAULT 0, token TEXT NOT NULL UNIQUE,
              email_sent INTEGER NOT NULL DEFAULT 0, used INTEGER NOT NULL DEFAULT 0,
              used_at TIMESTAMP, scanned_by INTEGER);
            CREATE TABLE volunteers (
              id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, token TEXT NOT NULL UNIQUE,
              active INTEGER NOT NULL DEFAULT 1, last_seen TIMESTAMP,
              created_at TEXT DEFAULT CURRENT_TIMESTAMP);
            CREATE TABLE settings (key TEXT PRIMARY KEY, value TEXT NOT NULL);
            """;

    @TempDir
    Path dir;

    private record Run(int exit, String out, String err) {
    }

    private static Run run(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit = App.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Run(exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private Path configFile() throws Exception {
        TestSupport.config(dir, new java.util.Properties(), false);
        return dir.resolve("server.properties");
    }

    private Path legacyDatabase() throws Exception {
        Path target = dir.resolve("legacy.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + target.toAbsolutePath());
             Statement s = c.createStatement()) {
            for (String sql : LEGACY_SCHEMA.split(";")) {
                if (!sql.isBlank()) {
                    s.execute(sql);
                }
            }
            s.executeUpdate("INSERT INTO registrations (id, name, phone, email, status, payment_file, note, "
                    + "created_at, decided_at) VALUES (1, 'Demo Participant', '01012345678', "
                    + "'demo@example.com', 'accepted', 'proof-demo.jpg', 'paid at desk', "
                    + "'2026-01-02 10:00:00', '2026-01-03 11:30:00')");
            s.executeUpdate("INSERT INTO attendees (id, reg_id, name, email, is_leader, token, email_sent, "
                    + "used, used_at, scanned_by) VALUES (1, 1, 'Demo Participant', 'demo@example.com', 1, "
                    + "'tok-demo', 1, 0, NULL, NULL)");
            s.executeUpdate("INSERT INTO volunteers (id, name, token, active) VALUES "
                    + "(1, 'Deyaa', 'vol-token', 1)");
            s.executeUpdate("INSERT INTO settings (key, value) VALUES ('event_name', 'Legacy Gala')");
        }
        return target;
    }

    private static int userVersion(Path database) throws Exception {
        try (Connection c = DriverManager.getConnection(
                "jdbc:sqlite:" + database.toAbsolutePath().toUri() + "?immutable=1");
             Statement s = c.createStatement(); ResultSet r = s.executeQuery("PRAGMA user_version")) {
            return r.next() ? r.getInt(1) : -1;
        }
    }

    private static boolean integrityOk(Path database) throws Exception {
        try (Connection c = DriverManager.getConnection(
                "jdbc:sqlite:" + database.toAbsolutePath().toUri() + "?immutable=1");
             Statement s = c.createStatement(); ResultSet r = s.executeQuery("PRAGMA quick_check")) {
            return r.next() && "ok".equals(r.getString(1));
        }
    }

    // ------------------------------------------------------------------

    @Test
    void helpListsEveryMaintenanceOption() {
        Run run = run("--help");
        assertEquals(0, run.exit());
        for (String expected : List.of("Usage:", "--config", "--db", "--init-db", "--migrate",
                "--backup <path>", "--hash-password", "--help", "multi-event")) {
            assertTrue(run.out().contains(expected), "help should mention " + expected);
        }
        assertTrue(run.err().isEmpty());
    }

    @Test
    void initDbCreatesAFreshV2DatabaseAndRefusesToOverwrite() throws Exception {
        Path config = configFile();
        Path database = dir.resolve("event.db");

        Run first = run("--config", config.toString(), "--init-db");
        assertEquals(0, first.exit(), first.err());
        assertTrue(first.out().contains("Initialized database:"));
        assertTrue(Files.isRegularFile(database));
        assertEquals(Database.SCHEMA_VERSION, userVersion(database));
        assertTrue(integrityOk(database));

        // No fake events are seeded into a fresh database.
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + database.toAbsolutePath());
             Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT COUNT(*) FROM events")) {
            assertTrue(r.next());
            assertEquals(0, r.getInt(1));
        }

        Run second = run("--config", config.toString(), "--init-db");
        assertEquals(1, second.exit());
        assertTrue(second.err().contains("already exists"), second.err());
    }

    @Test
    void dbOptionOverridesTheConfiguredDatabasePath() throws Exception {
        Path config = configFile();
        Path override = dir.resolve("custom").resolve("other.db");
        Run run = run("--config", config.toString(), "--db", override.toString(), "--init-db");
        assertEquals(0, run.exit(), run.err());
        assertTrue(Files.isRegularFile(override));
        assertFalse(Files.exists(dir.resolve("event.db")));
        assertEquals(Database.SCHEMA_VERSION, userVersion(override));
    }

    @Test
    void migrateUpgradesLegacyDatabaseWithAVerifiedBackupAndIsIdempotent() throws Exception {
        Path config = configFile();
        Path legacy = legacyDatabase();
        Path configured = dir.resolve("event.db");
        Files.copy(legacy, configured);

        Run first = run("--config", config.toString(), "--migrate");
        assertEquals(0, first.exit(), first.err());
        assertTrue(first.out().contains("Migrated database from schema version 0 to 2."), first.out());
        assertTrue(first.out().contains("Pre-migration backup:"), first.out());
        assertEquals(Database.SCHEMA_VERSION, userVersion(configured));

        Path backups = dir.resolve("backups");
        List<Path> backupFiles;
        try (Stream<Path> stream = Files.list(backups)) {
            backupFiles = stream.toList();
        }
        assertEquals(1, backupFiles.size());
        Path backup = backupFiles.get(0);
        assertTrue(backup.getFileName().toString().startsWith("pre-v2-"), backup.toString());
        assertTrue(backup.getFileName().toString().endsWith(".db"));
        assertEquals(0, userVersion(backup), "the backup is the untouched legacy database");
        assertTrue(integrityOk(backup));
        assertTrue(first.out().contains(backup.toAbsolutePath().normalize().toString()),
                "the backup path must be printed for the operator");

        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + configured.toAbsolutePath());
             Statement s = c.createStatement()) {
            try (ResultSet r = s.executeQuery("SELECT name, status FROM events WHERE id = 1")) {
                assertTrue(r.next());
                assertEquals("Legacy Gala", r.getString("name"));
                assertEquals("PUBLISHED", r.getString("status"));
            }
            try (ResultSet r = s.executeQuery("SELECT event_id, status, note FROM registrations WHERE id = 1")) {
                assertTrue(r.next());
                assertEquals(1, r.getLong("event_id"));
                assertEquals("accepted", r.getString("status"));
                assertEquals("paid at desk", r.getString("note"));
            }
            try (ResultSet r = s.executeQuery("SELECT COUNT(*) FROM volunteer_events WHERE volunteer_id = 1 AND event_id = 1")) {
                assertTrue(r.next());
                assertEquals(1, r.getInt(1));
            }
        }

        Run second = run("--config", config.toString(), "--migrate");
        assertEquals(0, second.exit(), second.err());
        assertTrue(second.out().contains("already at schema version 2; nothing to do."), second.out());
        try (Stream<Path> stream = Files.list(backups)) {
            assertEquals(1, stream.count(), "a repeated --migrate must not create another backup");
        }
    }

    @Test
    void migrateFailsSafelyOnMissingUnsupportedOrNewerDatabases() throws Exception {
        Path config = configFile();

        Run missing = run("--config", config.toString(), "--migrate");
        assertEquals(1, missing.exit());
        assertTrue(missing.err().contains("Database not found"), missing.err());
        assertTrue(missing.err().contains("--init-db"), missing.err());

        Path database = dir.resolve("event.db");
        run("--config", config.toString(), "--init-db");

        for (int version : new int[]{1, 3, 99}) {
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + database.toAbsolutePath());
                 Statement s = c.createStatement()) {
                s.execute("PRAGMA user_version = " + version);
            }
            Run run = run("--config", config.toString(), "--migrate");
            assertEquals(1, run.exit(), "version " + version);
            if (version > Database.SCHEMA_VERSION) {
                assertTrue(run.err().contains("newer than this server supports"), run.err());
            } else {
                assertTrue(run.err().contains("Unsupported database schema version"), run.err());
            }
            assertEquals(version, userVersion(database), "a refused migration must not modify the file");
        }
    }

    @Test
    void backupWritesAVerifiedCopyAndRefusesToOverwrite() throws Exception {
        Path config = configFile();
        Path database = dir.resolve("event.db");
        assertEquals(0, run("--config", config.toString(), "--init-db").exit());

        Path target = dir.resolve("manual-backups").resolve("copy.db");
        Run first = run("--config", config.toString(), "--backup", target.toString());
        assertEquals(0, first.exit(), first.err());
        assertTrue(first.out().contains("Verified backup written to:"), first.out());
        assertTrue(Files.isRegularFile(target));
        assertTrue(Files.size(target) > 0);
        assertEquals(Database.SCHEMA_VERSION, userVersion(target));
        assertTrue(integrityOk(target));

        Run second = run("--config", config.toString(), "--backup", target.toString());
        assertEquals(1, second.exit());
        assertTrue(second.err().contains("Backup target already exists"), second.err());

        // Refuses to back up a missing database.
        Path absentDir = dir.resolve("absent");
        Files.createDirectories(absentDir);
        TestSupport.config(absentDir, new java.util.Properties(), false);
        Run absent = run("--config", absentDir.resolve("server.properties").toString(),
                "--backup", dir.resolve("never.db").toString());
        assertEquals(1, absent.exit());
        assertTrue(absent.err().contains("Database not found"), absent.err());
        assertFalse(Files.exists(dir.resolve("never.db")));
    }

    @Test
    void badArgumentsAndMissingConfigFailWithClearMessages() throws Exception {
        Run unknown = run("--bogus");
        assertEquals(1, unknown.exit());
        assertTrue(unknown.err().contains("Unknown argument: --bogus"), unknown.err());

        Run missingValue = run("--config");
        assertEquals(1, missingValue.exit());
        assertTrue(missingValue.err().contains("Missing value for --config"), missingValue.err());

        Run missingConfig = run("--config", dir.resolve("nope.properties").toString(), "--init-db");
        assertEquals(1, missingConfig.exit());
        assertTrue(missingConfig.err().contains("Configuration file not found"), missingConfig.err());

        // Failure output never contains stack traces.
        assertFalse(unknown.err().contains("Exception"), unknown.err());
        assertFalse(missingConfig.err().contains("\tat "), missingConfig.err());
    }
}
