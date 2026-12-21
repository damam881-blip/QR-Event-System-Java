package com.qrevent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.qrevent.admin.AdminService;
import com.qrevent.db.Database;
import com.qrevent.event.EventService;
import com.qrevent.protocol.Command;
import com.qrevent.protocol.Message;
import com.qrevent.registration.ImageStore;
import com.qrevent.registration.RegistrationService;
import com.qrevent.registration.RegistrationValidator;
import com.qrevent.server.Router;
import com.qrevent.tickets.EmailSender;
import com.qrevent.volunteer.VolunteerService;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shared fixtures: a temporary configuration, an initialized database, all
 * services wired together, and small JSON/image/event builders.
 */
public final class TestSupport {

    public static final String ADMIN_USER = "admin";
    public static final String ADMIN_PASSWORD = "admin-password";
    public static final String KEYSTORE_PASSWORD = "changeit";
    private static final String ADMIN_HASH =
            Auth.PasswordHasher.hash(ADMIN_PASSWORD.toCharArray());
    private static final AtomicInteger REQUEST_IDS = new AtomicInteger();

    private TestSupport() {
    }

    public static Config config(Path dir) throws IOException {
        return config(dir, new Properties());
    }

    public static Config config(Path dir, Properties overrides) throws IOException {
        return config(dir, overrides, true);
    }

    /**
     * @param initializeDatabase when false the caller creates (or copies) the
     *                           database file itself, e.g. for migration tests
     */
    public static Config config(Path dir, Properties overrides, boolean initializeDatabase) throws IOException {
        Properties properties = new Properties();
        properties.setProperty("database.path", dir.resolve("event.db").toString());
        properties.setProperty("runtime.uploads.dir", dir.resolve("uploads").toString());
        properties.setProperty("runtime.logs.dir", dir.resolve("logs").toString());
        properties.setProperty("runtime.backups.dir", dir.resolve("backups").toString());
        properties.setProperty("admin.username", ADMIN_USER);
        properties.setProperty("admin.passwordHash", ADMIN_HASH);
        properties.setProperty("security.rateLimit.exemptLocalhost", "false");
        properties.setProperty("security.rateLimit.maxAttempts", "100");
        properties.setProperty("security.lookup.maxAttempts", "1000");
        properties.setProperty("security.lookup.windowSeconds", "3600");
        properties.setProperty("security.adminLogin.maxAttempts", "100");
        properties.setProperty("event.maxSeats", "10");
        properties.setProperty("event.maxCompanions", "2");
        properties.putAll(overrides);
        Path file = dir.resolve("server.properties");
        try (var writer = Files.newBufferedWriter(file)) {
            properties.store(writer, null);
        }
        return Config.load(file);
    }

    public static Config initializedConfig(Path dir) throws Exception {
        Config config = config(dir);
        Database.initialize(config.database);
        return config;
    }

    public record Services(Config config, ImageStore images, EventService events,
                           RegistrationService registration, Auth.Sessions sessions, AdminService admin,
                           VolunteerService volunteer, Router router) {
    }

    public static Services services(Config config, EmailSender email) throws Exception {
        Database.validateExisting(config.database);
        ImageStore images = new ImageStore(config.uploads, config.imageConcurrency);
        RegistrationService registration = new RegistrationService(config,
                new RegistrationValidator(config.maxCompanions), images,
                new RateLimiter(config.registerMaxAttempts, config.registerWindowSeconds,
                        config.registerExemptLocalhost, config.maxTrackedAddresses),
                new RateLimiter(config.lookupMaxAttempts, config.lookupWindowSeconds,
                        false, config.maxTrackedAddresses));
        EventService events = new EventService(config, images);
        Auth.Sessions sessions = new Auth.Sessions(config.sessionTtlSeconds);
        AdminService admin = new AdminService(config, sessions,
                new RateLimiter(config.loginMaxAttempts, config.loginWindowSeconds, false,
                        config.maxTrackedAddresses),
                images, email);
        VolunteerService volunteer = new VolunteerService(config, sessions,
                new RateLimiter(config.loginMaxAttempts, config.loginWindowSeconds, false,
                        config.maxTrackedAddresses));
        Router router = new Router(events, registration, admin, volunteer, sessions);
        return new Services(config, images, events, registration, sessions, admin, volunteer, router);
    }

    public static Services services(Path dir, Properties overrides) throws Exception {
        Config config = config(dir, overrides);
        Database.initialize(config.database);
        return services(config, new EmailSender.Disabled());
    }

    public static Message.Response call(Router router, Command command, JsonObject payload,
                                        String sessionToken) {
        Message.Request request = new Message.Request(1, "req-" + REQUEST_IDS.incrementAndGet(),
                command, sessionToken, payload == null ? new JsonObject() : payload);
        return router.route(request, "203.0.113.9");
    }

    public static String adminLogin(Router router) {
        JsonObject credentials = new JsonObject();
        credentials.addProperty("username", ADMIN_USER);
        credentials.addProperty("password", ADMIN_PASSWORD);
        Message.Response response = call(router, Command.ADMIN_LOGIN, credentials, null);
        if (!response.success()) {
            throw new IllegalStateException("Admin login failed: " + response.code());
        }
        return response.payload().get("sessionToken").getAsString();
    }

    public static JsonObject json(Object... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < kv.length; i += 2) {
            Object value = kv[i + 1];
            if (value == null) {
                o.add((String) kv[i], com.google.gson.JsonNull.INSTANCE);
            } else if (value instanceof Boolean b) {
                o.addProperty((String) kv[i], b);
            } else if (value instanceof Number n) {
                o.addProperty((String) kv[i], n);
            } else {
                o.addProperty((String) kv[i], value.toString());
            }
        }
        return o;
    }

    // ------------------------------------------------------------------
    // event fixtures
    // ------------------------------------------------------------------

    public static String fmt(LocalDateTime value) {
        return value.withSecond(0).withNano(0).format(EventService.STORAGE_FORMAT);
    }

    /**
     * A complete event payload that can be published: starts in a few days, a
     * registration deadline before the start, and payment instructions present
     * so it is also valid for paid tickets.
     */
    public static JsonObject eventPayload(String name, int maxCapacity, double ticketPrice) {
        return eventPayload(name, maxCapacity, ticketPrice, "Cairo Hall", 5);
    }

    public static JsonObject eventPayload(String name, int maxCapacity, double ticketPrice,
                                          String location, int startsInDays) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime start = now.plusDays(startsInDays);
        LocalDateTime end = start.plusHours(4);
        LocalDateTime deadline = start.minusHours(12);
        JsonObject p = new JsonObject();
        p.addProperty("name", name);
        p.addProperty("description", "About " + name);
        p.addProperty("location", location);
        p.addProperty("startDatetime", fmt(start));
        p.addProperty("endDatetime", fmt(end));
        p.addProperty("registrationDeadline", fmt(deadline));
        p.addProperty("ticketPrice", ticketPrice);
        p.addProperty("maxCapacity", maxCapacity);
        p.addProperty("paymentInstructions", "Pay at the venue desk");
        p.addProperty("vodafoneCash", "01000000000");
        p.addProperty("instapay", "pay@example.com");
        return p;
    }

    /** Creates a draft event and returns its id. */
    public static long createDraftEvent(Services services, String adminToken, JsonObject payload) {
        Message.Response response = call(services.router(), Command.CREATE_EVENT, payload, adminToken);
        if (!response.success()) {
            throw new IllegalStateException("CREATE_EVENT failed: " + response.code() + " " + response.message());
        }
        return response.payload().get("eventId").getAsLong();
    }

    public static long publishEvent(Services services, String adminToken, long eventId) {
        Message.Response response = call(services.router(), Command.PUBLISH_EVENT,
                json("eventId", eventId), adminToken);
        if (!response.success()) {
            throw new IllegalStateException("PUBLISH_EVENT failed: " + response.code() + " " + response.message());
        }
        return eventId;
    }

    /** Creates and publishes an event, returning its id. */
    public static long createPublishedEvent(Services services, String adminToken, String name,
                                            int maxCapacity, double ticketPrice) {
        long id = createDraftEvent(services, adminToken, eventPayload(name, maxCapacity, ticketPrice));
        return publishEvent(services, adminToken, id);
    }

    public static long createPublishedFreeEvent(Services services, String adminToken, String name,
                                                int maxCapacity) {
        return createPublishedEvent(services, adminToken, name, maxCapacity, 0);
    }

    // ------------------------------------------------------------------
    // registration fixtures
    // ------------------------------------------------------------------

    /** Registration payload including the event id and a payment proof. */
    public static JsonObject registrationPayloadFor(long eventId, String name, String phone, String email,
                                                    JsonObject... companions) {
        JsonObject payload = registrationPayload(name, phone, email, companions);
        payload.addProperty("eventId", eventId);
        return payload;
    }

    /** Registration payload for a free event: no payment proof attached. */
    public static JsonObject freeRegistrationPayloadFor(long eventId, String name, String phone, String email,
                                                        JsonObject... companions) {
        JsonObject payload = registrationPayloadFor(eventId, name, phone, email, companions);
        payload.remove("paymentProof");
        return payload;
    }

    /** Validator-only payload (no eventId): includes a payment proof. */
    public static JsonObject registrationPayload(String name, String phone, String email,
                                                 JsonObject... companions) {
        JsonObject payload = new JsonObject();
        payload.addProperty("name", name);
        payload.addProperty("phone", phone);
        payload.addProperty("email", email);
        JsonArray companionArray = new JsonArray();
        for (JsonObject companion : companions) {
            companionArray.add(companion);
        }
        payload.add("companions", companionArray);
        JsonObject proof = new JsonObject();
        proof.addProperty("data", Base64.getEncoder().encodeToString(jpegBytes()));
        proof.addProperty("fileName", "proof.jpg");
        proof.addProperty("mimeType", "image/jpeg");
        payload.add("paymentProof", proof);
        return payload;
    }

    public static JsonObject companion(String name, String email) {
        JsonObject companion = new JsonObject();
        companion.addProperty("name", name);
        companion.addProperty("email", email);
        return companion;
    }

    /** Reads an attendee row straight from the database (test inspection only). */
    public static List<Map<String, Object>> attendeeRows(Path database, long registrationId) throws Exception {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (var connection = Database.openExisting(database)) {
            for (var attendee : com.qrevent.db.Repositories.Attendees.findByRegistration(connection, registrationId)) {
                rows.add(Map.of("id", attendee.id(), "token", attendee.token(), "name", attendee.name(),
                        "email", attendee.email(), "eventId", attendee.eventId()));
            }
        }
        return rows;
    }

    public static byte[] jpegBytes() {
        try {
            BufferedImage image = new BufferedImage(120, 90, BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = image.createGraphics();
            try {
                graphics.setColor(new Color(30, 120, 200));
                graphics.fillRect(0, 0, 120, 90);
                graphics.setColor(Color.YELLOW);
                graphics.fillOval(20, 15, 70, 55);
            } finally {
                graphics.dispose();
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            ImageIO.write(image, "jpg", output);
            return output.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static List<String> lines(String... values) {
        List<String> list = new ArrayList<>();
        for (String value : values) {
            list.add(value);
        }
        return list;
    }
}
