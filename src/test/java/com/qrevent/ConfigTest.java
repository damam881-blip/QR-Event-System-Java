package com.qrevent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Configuration defaults, new multi-event settings, validation, and the
 * database-path override helper.
 */
class ConfigTest {

    @TempDir
    Path dir;

    private Properties base() {
        Properties p = new Properties();
        p.setProperty("database.path", dir.resolve("event.db").toString());
        return p;
    }

    private Config load(Properties properties) throws IOException {
        Path file = dir.resolve("test.properties");
        try (var writer = Files.newBufferedWriter(file)) {
            properties.store(writer, null);
        }
        return Config.load(file);
    }

    @Test
    void defaultsMatchTheDocumentedSingleEventSettings() throws Exception {
        Config config = Config.loadOrDefault(dir.resolve("does-not-exist.properties"));
        assertEquals(9000, config.port);
        assertEquals("0.0.0.0", config.bindHost);
        assertEquals(3000, config.maxSeats);
        assertEquals(0, config.ticketPrice);
        assertEquals(4, config.maxCompanions);
        assertEquals("Event", config.eventName);
        assertEquals("EGP", config.eventCurrency);
        assertEquals(10, config.registerMaxAttempts);
        assertEquals(3600, config.registerWindowSeconds);
        assertTrue(config.registerExemptLocalhost);
        assertEquals(60, config.lookupMaxAttempts);
        assertEquals(3600, config.lookupWindowSeconds);
        assertEquals(1800, config.sessionTtlSeconds);
        assertEquals(5, config.loginMaxAttempts);
        assertEquals(900, config.loginWindowSeconds);
        assertFalse(config.mailEnabled);
        assertEquals(Path.of("data", "event.db"), config.database);
        assertEquals("", config.adminUsername);
        assertEquals("", config.adminPasswordHash);
        assertTrue(config.keystorePassword.length == 0);
    }

    @Test
    void readsMultiEventLookupAndCurrencySettings() throws Exception {
        Properties p = base();
        p.setProperty("event.currency", "usd");
        p.setProperty("security.lookup.maxAttempts", "7");
        p.setProperty("security.lookup.windowSeconds", "120");
        p.setProperty("event.maxCompanions", "0");
        p.setProperty("security.rateLimit.exemptLocalhost", "false");
        Config config = load(p);
        assertEquals("USD", config.eventCurrency);
        assertEquals(7, config.lookupMaxAttempts);
        assertEquals(120, config.lookupWindowSeconds);
        assertEquals(0, config.maxCompanions);
        assertFalse(config.registerExemptLocalhost);
    }

    @Test
    void rejectsInvalidNewSettings() {
        for (String[] bad : new String[][]{
                {"event.currency", "E£"}, {"event.currency", "EGPX"}, {"event.currency", "12"},
                {"security.lookup.maxAttempts", "0"}, {"security.lookup.maxAttempts", "-3"},
                {"security.lookup.maxAttempts", "many"},
                {"security.lookup.windowSeconds", "0"}, {"security.lookup.windowSeconds", "abc"},
                {"event.maxCompanions", "5"}, {"event.maxCompanions", "-1"},
                {"event.maxSeats", "-1"}, {"event.ticketPrice", "-5"},
                {"server.tcp.port", "70000"}, {"server.workerThreads", "0"},
                {"mail.port", "0"}, {"tls.protocols", "SSLv3"},
                {"security.rateLimit.exemptLocalhost", "yes"}}) {
            Properties p = base();
            p.setProperty(bad[0], bad[1]);
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> load(p),
                    bad[0] + "=" + bad[1]);
            assertTrue(error.getMessage().contains(bad[0]) || error.getMessage().contains("Unsupported TLS"),
                    "unexpected message for " + bad[0] + ": " + error.getMessage());
        }
    }

    @Test
    void refusesLegacyPythonDatabasePath() {
        Properties p = new Properties();
        p.setProperty("database.path", "event.db");
        assertThrows(IllegalArgumentException.class, () -> load(p));
    }

    @Test
    void withDatabaseReplacesOnlyTheDatabasePath() throws Exception {
        Properties p = base();
        p.setProperty("event.currency", "eur");
        p.setProperty("event.name", "Custom");
        p.setProperty("security.lookup.maxAttempts", "12");
        Config original = load(p);
        Path other = dir.resolve("other").resolve("copy.db");
        Config copy = original.withDatabase(other);
        assertEquals(other, copy.database);
        assertEquals("EUR", copy.eventCurrency);
        assertEquals("Custom", copy.eventName);
        assertEquals(12, copy.lookupMaxAttempts);
        assertEquals(original.port, copy.port);
        assertEquals(original.adminPasswordHash, copy.adminPasswordHash);
        assertFalse(original.database.equals(other), "original must stay unchanged");
    }

    @Test
    void missingConfigFileIsReported() {
        assertThrows(IOException.class, () -> Config.load(dir.resolve("missing.properties")));
    }
}
