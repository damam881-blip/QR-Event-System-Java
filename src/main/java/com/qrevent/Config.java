package com.qrevent;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * Immutable server configuration loaded from an optional properties file.
 * Fields are public and final: this is a plain settings carrier, not a model.
 */
public final class Config {

    public static final Path DEFAULT_CONFIG = Path.of("config", "server.properties");
    public static final Path DEFAULT_DATABASE = Path.of("data", "event.db");
    public static final Path DEFAULT_UPLOADS = Path.of("data", "uploads");

    public final String bindHost;
    public final int port;
    public final int workerThreads;
    public final int queueCapacity;
    public final int handshakeTimeoutSeconds;
    public final int readTimeoutSeconds;

    public final Path database;
    public final Path uploads;
    public final Path logs;
    public final Path backups;
    public final String logLevel;

    public final Path keystore;
    public final char[] keystorePassword;
    public final String keyAlias;
    public final List<String> tlsProtocols;

    public final String eventName;
    public final int maxSeats;
    public final int ticketPrice;
    public final int maxCompanions;
    public final String paymentNote;
    public final String vodafoneCash;
    public final String instapay;
    public final String eventCurrency;

    public final int registerMaxAttempts;
    public final int registerWindowSeconds;
    public final boolean registerExemptLocalhost;
    public final int maxTrackedAddresses;
    public final int lookupMaxAttempts;
    public final int lookupWindowSeconds;

    public final String adminUsername;
    public final String adminPasswordHash;
    public final int sessionTtlSeconds;
    public final int loginMaxAttempts;
    public final int loginWindowSeconds;

    public final boolean mailEnabled;
    public final String mailHost;
    public final int mailPort;
    public final String mailUsername;
    public final String mailPassword;
    public final String mailFrom;
    public final boolean mailSsl;

    public final int imageConcurrency;

    private final Properties source;

    private Config(Properties p) {
        this.source = new Properties();
        this.source.putAll(p);
        bindHost = text(p, "server.bind.host", "0.0.0.0");
        port = number(p, "server.tcp.port", 9000);
        workerThreads = number(p, "server.workerThreads", 8);
        queueCapacity = number(p, "server.queueCapacity", 64);
        handshakeTimeoutSeconds = number(p, "server.handshakeTimeoutSeconds", 10);
        readTimeoutSeconds = number(p, "server.readTimeoutSeconds", 30);

        database = Path.of(text(p, "database.path", DEFAULT_DATABASE.toString()));
        uploads = Path.of(text(p, "runtime.uploads.dir", DEFAULT_UPLOADS.toString()));
        logs = Path.of(text(p, "runtime.logs.dir", "data/logs"));
        backups = Path.of(text(p, "runtime.backups.dir", "data/backups"));
        logLevel = text(p, "logging.level", "INFO");

        keystore = Path.of(text(p, "tls.keystore.path", "certs/server-keystore.p12"));
        keystorePassword = p.getProperty("tls.keystore.password", "").toCharArray();
        keyAlias = text(p, "tls.key.alias", "qrevent-server");
        tlsProtocols = list(p, "tls.protocols", "TLSv1.3,TLSv1.2");

        eventName = text(p, "event.name", "Event");
        maxSeats = number(p, "event.maxSeats", 3000);
        ticketPrice = number(p, "event.ticketPrice", 0);
        maxCompanions = number(p, "event.maxCompanions", 4);
        paymentNote = text(p, "event.paymentNote", "");
        vodafoneCash = text(p, "event.vodafoneCash", "");
        instapay = text(p, "event.instapay", "");
        eventCurrency = text(p, "event.currency", "EGP").toUpperCase(Locale.ROOT);

        registerMaxAttempts = number(p, "security.rateLimit.maxAttempts", 10);
        registerWindowSeconds = number(p, "security.rateLimit.windowSeconds", 3600);
        registerExemptLocalhost = bool(p, "security.rateLimit.exemptLocalhost", true);
        maxTrackedAddresses = number(p, "security.rateLimit.maxTrackedIps", 10000);
        lookupMaxAttempts = number(p, "security.lookup.maxAttempts", 60);
        lookupWindowSeconds = number(p, "security.lookup.windowSeconds", 3600);

        adminUsername = text(p, "admin.username", "");
        adminPasswordHash = text(p, "admin.passwordHash", "");
        sessionTtlSeconds = number(p, "security.session.ttlSeconds", 1800);
        loginMaxAttempts = number(p, "security.adminLogin.maxAttempts", 5);
        loginWindowSeconds = number(p, "security.adminLogin.windowSeconds", 900);

        mailEnabled = bool(p, "mail.enabled", false);
        mailHost = text(p, "mail.host", "");
        mailPort = number(p, "mail.port", 465);
        mailUsername = text(p, "mail.username", "");
        mailPassword = p.getProperty("mail.password", "");
        mailFrom = text(p, "mail.from", mailUsername);
        mailSsl = bool(p, "mail.ssl", true);

        imageConcurrency = number(p, "image.maxConcurrent", 1);

        validate();
    }

    public static Config load(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IOException("Configuration file not found: " + file);
        }
        Properties properties = new Properties();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        return new Config(properties);
    }

    public static Config loadOrDefault(Path file) throws IOException {
        return Files.exists(file) ? load(file) : new Config(new Properties());
    }

    /**
     * Returns a configuration with only the database path replaced.
     */
    public Config withDatabase(Path database) {
        Properties copy = new Properties();
        copy.putAll(source);
        copy.setProperty("database.path", database.toString());
        return new Config(copy);
    }

    private void validate() {
        require(port >= 0 && port <= 65535, "server.tcp.port must be 0-65535");
        require(workerThreads >= 1, "server.workerThreads must be at least 1");
        require(queueCapacity >= 0, "server.queueCapacity must be 0 or greater");
        require(handshakeTimeoutSeconds >= 1, "server.handshakeTimeoutSeconds must be at least 1");
        require(readTimeoutSeconds >= 1, "server.readTimeoutSeconds must be at least 1");
        require(maxSeats >= 0, "event.maxSeats must be 0 or greater");
        require(ticketPrice >= 0, "event.ticketPrice must be 0 or greater");
        require(maxCompanions >= 0 && maxCompanions <= 4, "event.maxCompanions must be 0-4");
        require(eventCurrency.matches("[A-Z]{3}"), "event.currency must be a 3-letter code such as EGP");
        require(registerMaxAttempts >= 1, "security.rateLimit.maxAttempts must be at least 1");
        require(registerWindowSeconds >= 1, "security.rateLimit.windowSeconds must be at least 1");
        require(lookupMaxAttempts >= 1, "security.lookup.maxAttempts must be at least 1");
        require(lookupWindowSeconds >= 1, "security.lookup.windowSeconds must be at least 1");
        require(maxTrackedAddresses >= 1, "security.rateLimit.maxTrackedIps must be at least 1");
        require(sessionTtlSeconds >= 60, "security.session.ttlSeconds must be at least 60");
        require(loginMaxAttempts >= 1, "security.adminLogin.maxAttempts must be at least 1");
        require(loginWindowSeconds >= 1, "security.adminLogin.windowSeconds must be at least 1");
        require(imageConcurrency >= 1, "image.maxConcurrent must be at least 1");
        require(mailPort >= 1 && mailPort <= 65535, "mail.port must be 1-65535");
        for (String protocol : tlsProtocols) {
            require(protocol.equals("TLSv1.3") || protocol.equals("TLSv1.2"),
                    "Unsupported TLS protocol: " + protocol);
        }
        require(!tlsProtocols.isEmpty(), "tls.protocols must not be empty");
        Path legacyDb = Path.of("event.db").toAbsolutePath().normalize();
        require(!database.toAbsolutePath().normalize().equals(legacyDb),
                "Refusing to use the legacy Python database; configure data/event.db");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    private static String text(Properties p, String key, String fallback) {
        String value = p.getProperty(key);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static int number(Properties p, String key, int fallback) {
        String value = p.getProperty(key);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " must be an integer, got: " + value);
        }
    }

    private static boolean bool(Properties p, String key, boolean fallback) {
        String value = p.getProperty(key);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(key + " must be true or false");
        };
    }

    private static List<String> list(Properties p, String key, String fallback) {
        List<String> values = new ArrayList<>();
        for (String part : text(p, key, fallback).split(",")) {
            if (!part.isBlank()) {
                values.add(part.trim());
            }
        }
        return List.copyOf(values);
    }
}
