package com.qrevent.registration;

import com.google.gson.JsonObject;
import com.qrevent.Config;
import com.qrevent.ServiceException;
import com.qrevent.TestSupport;
import com.qrevent.db.Database;
import com.qrevent.db.Repositories;
import com.qrevent.protocol.ResponseCode;
import com.qrevent.tickets.EmailSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RegistrationServiceTest {

    @TempDir
    Path dir;

    private record Env(TestSupport.Services services, String adminToken, long eventId) {
    }

    private Env env(int capacity, int price) throws Exception {
        TestSupport.Services services = TestSupport.services(TestSupport.initializedConfig(dir),
                new EmailSender.Disabled());
        String token = TestSupport.adminLogin(services.router());
        long eventId = TestSupport.createPublishedEvent(services, token, "Summer Festival", capacity, price);
        return new Env(services, token, eventId);
    }

    @Test
    void registersLeaderAndCompanions() throws Exception {
        Env env = env(10, 100);

        long id = env.services().registration().register(
                TestSupport.registrationPayloadFor(env.eventId(), "Ahmed Ali", "01012345678",
                        "ahmed@example.com", TestSupport.companion("Mona Hassan", "mona@example.com")),
                "203.0.113.5");

        assertTrue(id > 0);
        try (Connection connection = Database.openExisting(env.services().config().database)) {
            assertEquals(2, Repositories.Attendees.findByRegistration(connection, id).size());
            assertEquals(2, Repositories.Events.countOccupiedSeats(connection, env.eventId()));
        }
        try (var files = Files.list(env.services().config().uploads)) {
            assertEquals(1, files.count());
        }
    }

    @Test
    void rejectsDuplicateActiveEmailAndRemovesStoredImage() throws Exception {
        Env env = env(10, 100);
        env.services().registration().register(
                TestSupport.registrationPayloadFor(env.eventId(), "Ahmed Ali", "01012345678",
                        "ahmed@example.com"),
                "203.0.113.5");

        ServiceException error = assertThrows(ServiceException.class, () -> env.services().registration().register(
                TestSupport.registrationPayloadFor(env.eventId(), "Other Name", "01098765432",
                        "AHMED@example.com"),
                "203.0.113.6"));

        assertEquals(ResponseCode.CONFLICT, error.getCode());
        try (var files = Files.list(env.services().config().uploads)) {
            assertEquals(1, files.count(), "only the first registration's proof remains");
        }
    }

    @Test
    void rejectsWhenTheWholeRequestDoesNotFit() throws Exception {
        Env env = env(1, 100);

        ServiceException error = assertThrows(ServiceException.class, () -> env.services().registration().register(
                TestSupport.registrationPayloadFor(env.eventId(), "Ahmed Ali", "01012345678",
                        "ahmed@example.com", TestSupport.companion("Mona Hassan", "mona@example.com")),
                "203.0.113.5"));

        assertEquals(ResponseCode.CAPACITY_FULL, error.getCode());
        try (Connection connection = Database.openExisting(env.services().config().database)) {
            assertEquals(0, Repositories.Attendees.findByRegistration(connection, 0).size());
        }
        try (var files = Files.list(env.services().config().uploads)) {
            assertEquals(0, files.count(), "stored image is cleaned up when capacity fails");
        }
    }

    @Test
    void rateLimitsAfterConfiguredAttempts() throws Exception {
        Properties overrides = new Properties();
        overrides.setProperty("security.rateLimit.maxAttempts", "1");
        TestSupport.Services services = TestSupport.services(dir, overrides);
        String adminToken = TestSupport.adminLogin(services.router());
        long eventId = TestSupport.createPublishedEvent(services, adminToken, "Limited", 10, 0);

        services.registration().register(
                TestSupport.registrationPayloadFor(eventId, "Ahmed Ali", "01012345678", "ahmed@example.com"),
                "203.0.113.5");
        ServiceException error = assertThrows(ServiceException.class, () -> services.registration().register(
                TestSupport.registrationPayloadFor(eventId, "Other Name", "01098765432", "other@example.com"),
                "203.0.113.5"));

        assertEquals(ResponseCode.RATE_LIMITED, error.getCode());
    }

    @Test
    void freeEventAcceptsRegistrationWithoutPaymentProof() throws Exception {
        Env env = env(10, 0);
        long id = env.services().registration().register(
                TestSupport.freeRegistrationPayloadFor(env.eventId(), "Ahmed Ali", "01012345678",
                        "ahmed@example.com"),
                "203.0.113.5");
        assertTrue(id > 0);
        try (Connection connection = Database.openExisting(env.services().config().database)) {
            assertEquals("", Repositories.Registrations.findPaymentFile(connection, env.eventId(), id));
        }
        try (var files = Files.list(env.services().config().uploads)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void paidEventStillRequiresPaymentProof() throws Exception {
        Env env = env(10, 100);
        ServiceException error = assertThrows(ServiceException.class, () -> env.services().registration().register(
                TestSupport.freeRegistrationPayloadFor(env.eventId(), "Ahmed Ali", "01012345678",
                        "ahmed@example.com"),
                "203.0.113.5"));
        assertEquals(ResponseCode.VALIDATION_ERROR, error.getCode());
    }

    @Test
    void registrationRequiresAnExistingEventId() throws Exception {
        Env env = env(10, 100);
        JsonObject missing = TestSupport.registrationPayload("Ahmed Ali", "01012345678", "ahmed@example.com");
        ServiceException error = assertThrows(ServiceException.class,
                () -> env.services().registration().register(missing, "203.0.113.5"));
        assertEquals(ResponseCode.VALIDATION_ERROR, error.getCode());

        JsonObject unknown = TestSupport.registrationPayloadFor(9999, "Ahmed Ali", "01012345678",
                "ahmed@example.com");
        ServiceException notFound = assertThrows(ServiceException.class,
                () -> env.services().registration().register(unknown, "203.0.113.5"));
        assertEquals(ResponseCode.NOT_FOUND, notFound.getCode());
    }

    @Test
    void configUsesDefaultCurrencyAndLookupLimits() throws Exception {
        Config config = Config.loadOrDefault(dir.resolve("does-not-exist.properties"));
        assertEquals("EGP", config.eventCurrency);
        assertEquals(60, config.lookupMaxAttempts);
        assertEquals(3600, config.lookupWindowSeconds);
    }
}
