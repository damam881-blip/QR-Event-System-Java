package com.qrevent.db;

import com.qrevent.Config;
import com.qrevent.TestSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Migration tests for legacy (schema version 0) single-event databases. Every
 * test builds its own legacy database file in a temporary directory; the real
 * {@code data/event.db} is never touched.
 */
class MigrationTest {

    private static final String LEGACY_SCHEMA = """
            CREATE TABLE registrations (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              name TEXT NOT NULL,
              phone TEXT NOT NULL,
              email TEXT NOT NULL,
              status TEXT NOT NULL DEFAULT 'pending',
              payment_file TEXT NOT NULL,
              note TEXT,
              created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
              decided_at TIMESTAMP
            );
            CREATE TABLE attendees (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              reg_id INTEGER NOT NULL,
              name TEXT NOT NULL,
              email TEXT NOT NULL,
              is_leader INTEGER NOT NULL DEFAULT 0,
              token TEXT NOT NULL UNIQUE,
              email_sent INTEGER NOT NULL DEFAULT 0,
              used INTEGER NOT NULL DEFAULT 0,
              used_at TIMESTAMP,
              scanned_by INTEGER
            );
            CREATE TABLE volunteers (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              name TEXT NOT NULL,
              token TEXT NOT NULL UNIQUE,
              active INTEGER NOT NULL DEFAULT 1,
              last_seen TIMESTAMP,
              created_at TEXT DEFAULT CURRENT_TIMESTAMP
            );
            CREATE TABLE settings (
              key TEXT PRIMARY KEY,
              value TEXT NOT NULL
            );
            CREATE INDEX idx_att_token ON attendees(token);
            CREATE INDEX idx_att_reg_id ON attendees(reg_id);
            CREATE INDEX idx_att_used ON attendees(used);
            CREATE INDEX idx_reg_status ON registrations(status);
            CREATE INDEX idx_vol_token ON volunteers(token);
            """;

    @TempDir
    Path dir;

    // ------------------------------------------------------------------
    // legacy fixture
    // ------------------------------------------------------------------

    private Path legacyDatabase(Path target, boolean orphanAttendee) throws Exception {
        Files.createDirectories(target.getParent());
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + target.toAbsolutePath());
             Statement s = c.createStatement()) {
            for (String sql : LEGACY_SCHEMA.split(";")) {
                if (!sql.isBlank()) {
                    s.execute(sql);
                }
            }
            s.executeUpdate("INSERT INTO registrations (id, name, phone, email, status, payment_file, note, "
                    + "created_at, decided_at) VALUES (1, 'Demo Participant', '01012345678', 'demo@example.com', "
                    + "'accepted', 'proof-demo.jpg', 'paid at desk', '2026-01-02 10:00:00', '2026-01-03 11:30:00')");
            s.executeUpdate("INSERT INTO registrations (id, name, phone, email, status, payment_file, note, "
                    + "created_at, decided_at) VALUES (2, 'Pending Person', '01111111111', 'pending@example.com', "
                    + "'pending', 'proof-pending.jpg', NULL, '2026-01-04 09:15:00', NULL)");
            s.executeUpdate("INSERT INTO registrations (id, name, phone, email, status, payment_file, note, "
                    + "created_at, decided_at) VALUES (3, 'Rejected Person', '01222222222', 'rejected@example.com', "
                    + "'rejected', 'proof-rejected.jpg', 'no transfer found', '2026-01-05 08:00:00', '2026-01-05 12:00:00')");
            s.executeUpdate("INSERT INTO attendees (id, reg_id, name, email, is_leader, token, email_sent, used, "
                    + "used_at, scanned_by) VALUES (1, 1, 'Demo Participant', 'demo@example.com', 1, 'tok-demo-leader', "
                    + "1, 1, '2026-01-10 17:00:00', 1)");
            s.executeUpdate("INSERT INTO attendees (id, reg_id, name, email, is_leader, token, email_sent, used, "
                    + "used_at, scanned_by) VALUES (2, 1, 'Demo Companion', 'companion@example.com', 0, "
                    + "'tok-demo-companion', 1, 0, NULL, NULL)");
            s.executeUpdate("INSERT INTO attendees (id, reg_id, name, email, is_leader, token, email_sent, used, "
                    + "used_at, scanned_by) VALUES (3, 2, 'Pending Person', 'pending@example.com', 1, "
                    + "'tok-pending', 0, 0, NULL, NULL)");
            s.executeUpdate("INSERT INTO attendees (id, reg_id, name, email, is_leader, token, email_sent, used, "
                    + "used_at, scanned_by) VALUES (4, 3, 'Rejected Person', 'rejected@example.com', 1, "
                    + "'tok-rejected', 0, 0, NULL, NULL)");
            if (orphanAttendee) {
                s.executeUpdate("INSERT INTO attendees (id, reg_id, name, email, is_leader, token, email_sent, "
                        + "used, used_at, scanned_by) VALUES (99, 999, 'Orphan Person', 'orphan@example.com', 1, "
                        + "'tok-orphan', 0, 0, NULL, NULL)");
            }
            s.executeUpdate("INSERT INTO volunteers (id, name, token, active, last_seen) VALUES "
                    + "(1, 'Deyaa', 'volunteer-token-deyaa', 1, '2026-01-10 16:00:00')");
            s.executeUpdate("INSERT INTO volunteers (id, name, token, active) VALUES "
                    + "(2, 'Retired Volunteer', 'volunteer-token-retired', 0)");
            s.executeUpdate("INSERT INTO settings (key, value) VALUES ('event_name', 'Legacy Gala')");
            s.executeUpdate("INSERT INTO settings (key, value) VALUES ('payment_note', 'Send screenshot to 01000000000')");
            s.executeUpdate("INSERT INTO settings (key, value) VALUES ('vodafone_cash', '01000000000')");
            s.executeUpdate("INSERT INTO settings (key, value) VALUES ('instapay', 'legacy@example.com')");
        }
        return target;
    }

    private Config configForMigration(Properties extra) throws Exception {
        Properties overrides = new Properties();
        overrides.setProperty("event.maxSeats", "3000");
        overrides.setProperty("event.ticketPrice", "150");
        overrides.setProperty("event.name", "Config Fallback Name");
        overrides.setProperty("event.paymentNote", "Config note");
        overrides.setProperty("event.vodafoneCash", "01099999999");
        overrides.setProperty("event.instapay", "config@example.com");
        if (extra != null) {
            overrides.putAll(extra);
        }
        return TestSupport.config(dir, overrides, false);
    }

    private static int userVersion(Path db) throws SQLException {
        String url = "jdbc:sqlite:" + db.toAbsolutePath().toUri() + "?immutable=1";
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("PRAGMA user_version")) {
            return r.next() ? r.getInt(1) : -1;
        }
    }

    private static long scalar(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            return r.next() ? r.getLong(1) : -1;
        }
    }

    private static String text(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            return r.next() ? r.getString(1) : null;
        }
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().withUpperCase().formatHex(digest.digest(Files.readAllBytes(file)));
    }

    // ------------------------------------------------------------------
    // tests
    // ------------------------------------------------------------------

    @Test
    void migratesLegacyDatabasePreservingEveryRowAndLink() throws Exception {
        Path db = legacyDatabase(dir.resolve("event.db"), false);
        Config config = configForMigration(null);
        assertEquals(0, userVersion(db));

        Database.MigrationResult result = Database.migrateIfNeeded(db, config);

        assertTrue(result.migrated());
        assertEquals(0, result.fromVersion());
        assertEquals(2, result.toVersion());
        assertNotNull(result.backup());
        assertTrue(Files.isRegularFile(result.backup()));
        assertTrue(result.backup().getFileName().toString().startsWith("pre-v2-"));
        assertTrue(result.backup().startsWith(config.backups.toAbsolutePath().normalize()));
        // The backup is a verified, untouched copy of the legacy database.
        assertEquals(0, userVersion(result.backup()));
        try (Connection backup = DriverManager.getConnection("jdbc:sqlite:" + result.backup().toAbsolutePath())) {
            assertEquals(3, scalar(backup, "SELECT COUNT(*) FROM registrations"));
            assertEquals(4, scalar(backup, "SELECT COUNT(*) FROM attendees"));
            assertEquals(0, scalar(backup, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='events'"));
        }

        assertEquals(2, userVersion(db));
        Database.validateExisting(db);
        try (Connection c = Database.openExisting(db)) {
            // Exactly one legacy event built from settings (which override config).
            assertEquals(1, scalar(c, "SELECT COUNT(*) FROM events"));
            long eventId = scalar(c, "SELECT id FROM events");
            try (Statement s = c.createStatement();
                 ResultSet r = s.executeQuery("SELECT * FROM events WHERE id = " + eventId)) {
                assertTrue(r.next());
                assertEquals("Legacy Gala", r.getString("name"));
                assertEquals("", r.getString("description"));
                assertNull(r.getString("start_datetime"));
                assertNull(r.getString("end_datetime"));
                assertEquals("", r.getString("location"));
                assertNull(r.getString("image_path"));
                assertEquals(150.0, r.getDouble("ticket_price"), 0.0001);
                assertEquals("EGP", r.getString("currency"));
                assertEquals(3000, r.getInt("max_capacity"));
                assertNull(r.getString("registration_deadline"));
                assertNull(r.getString("registration_opens"));
                assertEquals(1, r.getInt("payment_required"));
                assertEquals("Send screenshot to 01000000000", r.getString("payment_instructions"));
                assertEquals("01000000000", r.getString("vodafone_cash"));
                assertEquals("legacy@example.com", r.getString("instapay"));
                assertEquals("PUBLISHED", r.getString("status"));
            }
            assertEquals(String.valueOf(eventId), Repositories.Settings.find(c, "legacy_event_id"));

            // Registrations: ids, status, notes, payment files and timestamps preserved.
            assertEquals(3, scalar(c, "SELECT COUNT(*) FROM registrations"));
            assertEquals(3, scalar(c, "SELECT COUNT(*) FROM registrations WHERE event_id = " + eventId));
            assertEquals("accepted", text(c, "SELECT status FROM registrations WHERE id = 1"));
            assertEquals("paid at desk", text(c, "SELECT note FROM registrations WHERE id = 1"));
            assertEquals("proof-demo.jpg", text(c, "SELECT payment_file FROM registrations WHERE id = 1"));
            assertEquals("Demo Participant", text(c, "SELECT name FROM registrations WHERE id = 1"));
            assertEquals("demo@example.com", text(c, "SELECT email FROM registrations WHERE id = 1"));
            assertEquals("01012345678", text(c, "SELECT phone FROM registrations WHERE id = 1"));
            assertEquals("2026-01-02 10:00:00", text(c, "SELECT created_at FROM registrations WHERE id = 1"));
            assertEquals("2026-01-03 11:30:00", text(c, "SELECT decided_at FROM registrations WHERE id = 1"));
            assertEquals("pending", text(c, "SELECT status FROM registrations WHERE id = 2"));
            assertEquals("rejected", text(c, "SELECT status FROM registrations WHERE id = 3"));
            assertEquals("no transfer found", text(c, "SELECT note FROM registrations WHERE id = 3"));

            // Attendees: ids, tokens, check-in state and scanner preserved.
            assertEquals(4, scalar(c, "SELECT COUNT(*) FROM attendees"));
            assertEquals(4, scalar(c, "SELECT COUNT(*) FROM attendees WHERE event_id = " + eventId));
            assertEquals("tok-demo-leader", text(c, "SELECT token FROM attendees WHERE id = 1"));
            assertEquals(1, scalar(c, "SELECT used FROM attendees WHERE id = 1"));
            assertEquals("2026-01-10 17:00:00", text(c, "SELECT used_at FROM attendees WHERE id = 1"));
            assertEquals(1, scalar(c, "SELECT scanned_by FROM attendees WHERE id = 1"));
            assertEquals("tok-demo-companion", text(c, "SELECT token FROM attendees WHERE id = 2"));
            assertEquals(0, scalar(c, "SELECT used FROM attendees WHERE id = 2"));
            assertEquals("tok-pending", text(c, "SELECT token FROM attendees WHERE id = 3"));
            assertEquals(2, scalar(c, "SELECT reg_id FROM attendees WHERE id = 3"));

            // Volunteers preserved and assigned to the legacy event.
            assertEquals(2, scalar(c, "SELECT COUNT(*) FROM volunteers"));
            assertEquals("Deyaa", text(c, "SELECT name FROM volunteers WHERE id = 1"));
            assertEquals("volunteer-token-deyaa", text(c, "SELECT token FROM volunteers WHERE id = 1"));
            assertEquals(0, scalar(c, "SELECT active FROM volunteers WHERE id = 2"));
            assertEquals(2, scalar(c, "SELECT COUNT(*) FROM volunteer_events WHERE event_id = " + eventId));
            assertEquals(1, scalar(c, "SELECT COUNT(*) FROM volunteer_events WHERE volunteer_id = 1 AND event_id = " + eventId));
            assertEquals(1, scalar(c, "SELECT COUNT(*) FROM volunteer_events WHERE volunteer_id = 2 AND event_id = " + eventId));

            // Occupied seats: accepted (2) + pending (1); the rejected attendee released its seat.
            assertEquals(3, Repositories.Events.countOccupiedSeats(c, eventId));
            assertEquals(1, Repositories.Events.countCheckedIn(c, eventId));

            // Required v2 tables exist.
            for (String table : List.of("events", "registrations", "attendees", "volunteers", "volunteer_events", "settings")) {
                assertEquals(1, scalar(c, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='" + table + "'"),
                        "missing table " + table);
            }
        }
    }

    @Test
    void migrationIsIdempotentAndDoesNotCreateSecondEventOrBackup() throws Exception {
        Path db = legacyDatabase(dir.resolve("event.db"), false);
        Config config = configForMigration(null);
        Database.MigrationResult first = Database.migrateIfNeeded(db, config);
        assertTrue(first.migrated());
        String afterFirst = sha256(db);
        List<String> backupsAfterFirst = listBackups(config.backups);

        Database.MigrationResult second = Database.migrateIfNeeded(db, config);

        assertFalse(second.migrated());
        assertEquals(2, second.fromVersion());
        assertEquals(2, second.toVersion());
        assertNull(second.backup());
        assertEquals(afterFirst, sha256(db), "an already migrated database is not modified");
        assertEquals(backupsAfterFirst, listBackups(config.backups));
        try (Connection c = Database.openExisting(db)) {
            assertEquals(1, scalar(c, "SELECT COUNT(*) FROM events"));
            assertEquals("1", Repositories.Settings.find(c, "legacy_event_id"));
        }
    }

    @Test
    void migratedLegacyEventIsPublishedAndUsableByAllServices() throws Exception {
        Path db = legacyDatabase(dir.resolve("event.db"), false);
        Config config = configForMigration(null);
        Database.migrateIfNeeded(db, config);
        TestSupport.Services services = TestSupport.services(config, new com.qrevent.tickets.EmailSender.Disabled());

        var catalogue = com.qrevent.TestSupport.call(services.router(), com.qrevent.protocol.Command.GET_PUBLISHED_EVENTS,
                new com.google.gson.JsonObject(), null);
        assertTrue(catalogue.success());
        assertEquals(1, catalogue.payload().getAsJsonArray("events").size());
        var event = catalogue.payload().getAsJsonArray("events").get(0).getAsJsonObject();
        assertEquals(1, event.get("id").getAsLong());
        assertEquals("Legacy Gala", event.get("name").getAsString());
        assertEquals("PUBLISHED", event.get("status").getAsString());
        assertEquals("REGISTRATION_OPEN", event.get("availability").getAsString());
        assertEquals(2997, event.get("remainingSeats").getAsInt());
        assertEquals(true, event.get("paymentRequired").getAsBoolean());

        var legacy = com.qrevent.TestSupport.call(services.router(), com.qrevent.protocol.Command.GET_PUBLIC_CONFIG,
                new com.google.gson.JsonObject(), null);
        assertTrue(legacy.success());
        assertEquals("Legacy Gala", legacy.payload().get("eventName").getAsString());
        assertEquals(1, legacy.payload().get("eventId").getAsLong());
        assertFalse(legacy.payload().get("closed").getAsBoolean());

        // The legacy volunteer keeps working, now scoped to the legacy event.
        var login = new com.google.gson.JsonObject();
        login.addProperty("token", "volunteer-token-deyaa");
        var session = com.qrevent.TestSupport.call(services.router(),
                com.qrevent.protocol.Command.VOLUNTEER_LOGIN, login, null);
        assertTrue(session.success());
        String volunteerToken = session.payload().get("sessionToken").getAsString();
        var events = com.qrevent.TestSupport.call(services.router(),
                com.qrevent.protocol.Command.VOLUNTEER_EVENTS, new com.google.gson.JsonObject(), volunteerToken);
        assertEquals(1, events.payload().getAsJsonArray("events").size());

        // The companion ticket from the legacy database can be checked in at the legacy event.
        var scan = new com.google.gson.JsonObject();
        scan.addProperty("eventId", 1);
        scan.addProperty("qrContent", "QREVENT:TICKET:tok-demo-companion");
        var checked = com.qrevent.TestSupport.call(services.router(),
                com.qrevent.protocol.Command.VOLUNTEER_CHECK_TICKET, scan, volunteerToken);
        assertTrue(checked.success(), String.valueOf(checked.message()));
        assertEquals(2, checked.payload().get("attendeeId").getAsLong());

        // The already-used legacy leader ticket is still reported as used.
        var scanUsed = new com.google.gson.JsonObject();
        scanUsed.addProperty("eventId", 1);
        scanUsed.addProperty("qrContent", "QREVENT:TICKET:tok-demo-leader");
        var used = com.qrevent.TestSupport.call(services.router(),
                com.qrevent.protocol.Command.VOLUNTEER_CHECK_TICKET, scanUsed, volunteerToken);
        assertEquals(com.qrevent.protocol.ResponseCode.CONFLICT, used.code());
        assertEquals("Ticket already used", used.message());
    }

    @Test
    void migrationFallsBackToConfigWhenSettingsAreEmpty() throws Exception {
        Path db = dir.resolve("event.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement s = c.createStatement()) {
            for (String sql : LEGACY_SCHEMA.split(";")) {
                if (!sql.isBlank()) {
                    s.execute(sql);
                }
            }
        }
        Config config = configForMigration(null);
        Database.migrateIfNeeded(db, config);
        try (Connection c = Database.openExisting(db)) {
            assertEquals(1, scalar(c, "SELECT COUNT(*) FROM events"));
            assertEquals("Config Fallback Name", text(c, "SELECT name FROM events"));
            assertEquals("Config note", text(c, "SELECT payment_instructions FROM events"));
            assertEquals("01099999999", text(c, "SELECT vodafone_cash FROM events"));
            assertEquals("config@example.com", text(c, "SELECT instapay FROM events"));
            assertEquals(3000, scalar(c, "SELECT max_capacity FROM events"));
            assertEquals(150, scalar(c, "SELECT CAST(ticket_price AS INTEGER) FROM events"));
            assertEquals(1, scalar(c, "SELECT payment_required FROM events"));
            assertEquals(0, scalar(c, "SELECT COUNT(*) FROM registrations"));
        }
    }

    @Test
    void freeLegacyEventHasPaymentNotRequired() throws Exception {
        Path db = legacyDatabase(dir.resolve("event.db"), false);
        Config config = configForMigration(new Properties() {{
            setProperty("event.ticketPrice", "0");
        }});
        Database.migrateIfNeeded(db, config);
        try (Connection c = Database.openExisting(db)) {
            assertEquals(0, scalar(c, "SELECT payment_required FROM events"));
            assertEquals(0.0, scalar(c, "SELECT CAST(ticket_price AS INTEGER) FROM events"));
        }
    }

    @Test
    void refusesToMigrateWhenAnEventsTableAlreadyExistsAndLeavesFileUntouched() throws Exception {
        Path db = legacyDatabase(dir.resolve("event.db"), false);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement s = c.createStatement()) {
            s.execute("CREATE TABLE events (id INTEGER PRIMARY KEY, name TEXT)");
        }
        Config config = configForMigration(null);
        String before = sha256(db);

        SQLException error = assertThrows(SQLException.class, () -> Database.migrateIfNeeded(db, config));

        assertTrue(error.getMessage().contains("unexpected table 'events'"), error.getMessage());
        assertEquals(before, sha256(db));
        assertEquals(0, userVersion(db));
        assertTrue(listBackups(config.backups).isEmpty(), "no backup is needed when nothing is changed");
    }

    @Test
    void failedMigrationRestoresTheVerifiedBackup() throws Exception {
        // An attendee pointing at a missing registration cannot be linked to the legacy event.
        Path db = legacyDatabase(dir.resolve("event.db"), true);
        Config config = configForMigration(null);
        String before = sha256(db);

        SQLException error = assertThrows(SQLException.class, () -> Database.migrateIfNeeded(db, config));
        assertTrue(error.getMessage().contains("attendee"), error.getMessage());

        // The database is logically back to its original legacy state, restored from the backup.
        List<String> backups = listBackups(config.backups);
        assertEquals(1, backups.size(), "the pre-migration backup is kept");
        assertEquals(sha256(config.backups.resolve(backups.get(0))), sha256(db),
                "the database file is restored from the verified backup");
        assertEquals(0, userVersion(db));
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement s = c.createStatement()) {
            assertEquals(0, scalar(c, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='events'"));
            assertEquals(0, scalar(c, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='volunteer_events'"));
            assertEquals(5, scalar(c, "SELECT COUNT(*) FROM attendees"));
            assertEquals(3, scalar(c, "SELECT COUNT(*) FROM registrations"));
            assertEquals(0, scalar(c, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='events'"));
        }
        // No partial column additions remain.
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement s = c.createStatement();
             ResultSet r = s.executeQuery("PRAGMA table_info(registrations)")) {
            List<String> columns = new ArrayList<>();
            while (r.next()) {
                columns.add(r.getString("name"));
            }
            assertFalse(columns.contains("event_id"), "ALTER TABLE was rolled back: " + columns);
        }
    }

    @Test
    void rejectsNewerOrUnknownSchemaVersions() throws Exception {
        Path db = legacyDatabase(dir.resolve("event.db"), false);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement s = c.createStatement()) {
            s.execute("PRAGMA user_version = 3");
        }
        Config config = configForMigration(null);
        SQLException newer = assertThrows(SQLException.class, () -> Database.migrateIfNeeded(db, config));
        assertTrue(newer.getMessage().contains("newer"), newer.getMessage());

        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement s = c.createStatement()) {
            s.execute("PRAGMA user_version = 1");
        }
        SQLException unknown = assertThrows(SQLException.class, () -> Database.migrateIfNeeded(db, config));
        assertTrue(unknown.getMessage().contains("Unsupported"), unknown.getMessage());
    }

    @Test
    void refusesToMigrateAMissingDatabaseOrMissingLegacyTables() throws Exception {
        Config config = configForMigration(null);
        assertThrows(SQLException.class, () -> Database.migrateIfNeeded(dir.resolve("missing.db"), config));

        Path db = dir.resolve("empty.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement s = c.createStatement()) {
            s.execute("CREATE TABLE settings (key TEXT PRIMARY KEY, value TEXT NOT NULL)");
        }
        SQLException error = assertThrows(SQLException.class, () -> Database.migrateIfNeeded(db, config));
        assertTrue(error.getMessage().contains("missing table"), error.getMessage());
        assertEquals(0, userVersion(db));
    }

    @Test
    void freshDatabaseInitializesAtVersionTwoAndRefusesToOverwrite() throws Exception {
        Config config = configForMigration(null);
        Database.initialize(config.database);
        assertEquals(2, userVersion(config.database));
        Database.validateExisting(config.database);
        try (Connection c = Database.openExisting(config.database)) {
            assertEquals(0, scalar(c, "SELECT COUNT(*) FROM events"), "fresh databases get no fake events");
            assertEquals(0, scalar(c, "SELECT COUNT(*) FROM registrations"));
        }
        assertThrows(java.io.IOException.class, () -> Database.initialize(config.database));
    }

    @Test
    void backupToExplicitPathIsConsistentAndDoesNotOverwrite() throws Exception {
        Path db = legacyDatabase(dir.resolve("event.db"), false);
        Path target = dir.resolve("manual-backups").resolve("copy.db");

        Path written = Database.backupTo(db, target);

        assertEquals(target.toAbsolutePath().normalize(), written);
        assertEquals(0, userVersion(written));
        try (Connection backup = DriverManager.getConnection("jdbc:sqlite:" + written.toAbsolutePath())) {
            assertEquals(3, scalar(backup, "SELECT COUNT(*) FROM registrations"));
        }
        assertThrows(java.io.IOException.class, () -> Database.backupTo(db, target));
    }

    private static List<String> listBackups(Path backupDir) throws Exception {
        if (!Files.isDirectory(backupDir)) {
            return List.of();
        }
        try (var files = Files.list(backupDir)) {
            return files.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }
}
