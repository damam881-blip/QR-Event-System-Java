package com.qrevent.registration;

import com.google.gson.JsonObject;
import com.qrevent.ServiceException;
import com.qrevent.TestSupport;
import com.qrevent.db.Database;
import com.qrevent.db.Repositories;
import com.qrevent.protocol.Command;
import com.qrevent.protocol.Message;
import com.qrevent.protocol.ResponseCode;
import com.qrevent.tickets.EmailSender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Registration rules across events: duplicate policy, capacity reservation and
 * release, concurrency, event windows, and participant self-service lookups.
 */
class EventRegistrationRulesTest {

    @TempDir
    Path dir;

    private TestSupport.Services services;
    private String adminToken;

    @BeforeEach
    void setUp() throws Exception {
        services = TestSupport.services(TestSupport.initializedConfig(dir), new EmailSender.Disabled());
        adminToken = TestSupport.adminLogin(services.router());
    }

    private long event(String name, int capacity, double price) {
        return TestSupport.createPublishedEvent(services, adminToken, name, capacity, price);
    }

    private long register(long eventId, String name, String phone, String email, JsonObject... companions)
            throws ServiceException {
        return services.registration().register(
                TestSupport.registrationPayloadFor(eventId, name, phone, email, companions), "203.0.113.5");
    }

    private long registerFree(long eventId, String name, String phone, String email, JsonObject... companions)
            throws ServiceException {
        return services.registration().register(
                TestSupport.freeRegistrationPayloadFor(eventId, name, phone, email, companions), "203.0.113.5");
    }

    private Message.Response admin(Command command, JsonObject payload) {
        return TestSupport.call(services.router(), command, payload, adminToken);
    }

    private Message.Response decide(long eventId, long registrationId, String action) {
        return admin(Command.ADMIN_DECIDE, TestSupport.json("eventId", eventId, "registrationId", registrationId, "action", action));
    }

    private int occupied(long eventId) throws Exception {
        try (Connection c = Database.openExisting(services.config().database)) {
            return Repositories.Events.countOccupiedSeats(c, eventId);
        }
    }

    private void sql(String statement) throws Exception {
        try (Connection connection = Database.openExisting(services.config().database);
             Statement s = connection.createStatement()) {
            s.executeUpdate(statement);
        }
    }

    // ------------------------------------------------------------------
    // duplicate policy
    // ------------------------------------------------------------------

    @Test
    void duplicatePolicyIsOneActiveRegistrationPerEmailPerEvent() throws Exception {
        long eventA = event("Event A", 20, 0);
        long eventB = event("Event B", 20, 0);

        long first = registerFree(eventA, "Ahmed Ali", "01012345678", "Ahmed@Example.com");
        assertTrue(first > 0);

        // Pending registration blocks the same email in the same event (case-insensitive).
        ServiceException pendingDup = assertThrows(ServiceException.class,
                () -> registerFree(eventA, "Other Name", "01098765432", "ahmed@example.com"));
        assertEquals(ResponseCode.CONFLICT, pendingDup.getCode());
        assertFalse(pendingDup.getMessage().toLowerCase().contains("ahmed"), "must not reveal the address");

        // A companion email is also an active attendee email.
        long withCompanion = registerFree(eventA, "Leader Person", "01011112222", "leader@example.com",
                TestSupport.companion("Mona Hassan", "mona@example.com"));
        assertTrue(withCompanion > 0);
        assertEquals(ResponseCode.CONFLICT, assertThrows(ServiceException.class,
                () -> registerFree(eventA, "Mona Again", "01033334444", "MONA@example.com")).getCode());

        // Accepted registrations still block.
        assertTrue(decide(eventA, first, "accept").success());
        assertEquals(ResponseCode.CONFLICT, assertThrows(ServiceException.class,
                () -> registerFree(eventA, "Other Name", "01055556666", "ahmed@example.com")).getCode());

        // The same email is welcome at another event.
        long otherEvent = registerFree(eventB, "Ahmed Ali", "01012345678", "ahmed@example.com");
        assertTrue(otherEvent > 0);
        long companionOtherEvent = registerFree(eventB, "Mona Hassan", "01033334444", "mona@example.com");
        assertTrue(companionOtherEvent > 0);

        // Rejecting releases both the email and the seats for a fresh attempt.
        assertEquals(ResponseCode.CONFLICT, assertThrows(ServiceException.class,
                () -> registerFree(eventA, "Mona Again", "01033334444", "mona@example.com")).getCode());
        assertTrue(decide(eventA, withCompanion, "reject").success());
        long retry = registerFree(eventA, "Mona Retry", "01033334444", "mona@example.com");
        assertTrue(retry > 0);
        // ...and the other rejected email (leader@example.com) is free too.
        long retryLeader = registerFree(eventA, "Leader Retry", "01011112222", "leader@example.com");
        assertTrue(retryLeader > 0);
    }

    // ------------------------------------------------------------------
    // capacity accounting
    // ------------------------------------------------------------------

    @Test
    void pendingAndAcceptedReserveSeatsAndRejectedReleaseThem() throws Exception {
        long eventId = event("Capacity Event", 3, 0);

        long reg1 = registerFree(eventId, "Ahmed Ali", "01012345678", "ahmed@example.com",
                TestSupport.companion("Mona Hassan", "mona@example.com"));
        assertEquals(2, occupied(eventId));
        long reg2 = registerFree(eventId, "Sara Ali", "01098765432", "sara@example.com");
        assertEquals(3, occupied(eventId));

        // Full: another single seat does not fit.
        ServiceException full = assertThrows(ServiceException.class,
                () -> registerFree(eventId, "Omar Ali", "01111111111", "omar@example.com"));
        assertEquals(ResponseCode.CAPACITY_FULL, full.getCode());

        // Rejecting the two-seat registration releases exactly two seats.
        assertTrue(decide(eventId, reg1, "reject").success());
        assertEquals(1, occupied(eventId));
        long reg3 = registerFree(eventId, "Omar Ali", "01111111111", "omar@example.com",
                TestSupport.companion("Nour Ali", "nour@example.com"));
        assertEquals(3, occupied(eventId));
        assertEquals(ResponseCode.CAPACITY_FULL, assertThrows(ServiceException.class,
                () -> registerFree(eventId, "Extra Person", "01222222222", "extra@example.com")).getCode());

        // Accepting pending registrations never double-counts their seats.
        assertTrue(decide(eventId, reg2, "accept").success());
        assertTrue(decide(eventId, reg3, "accept").success());
        assertEquals(3, occupied(eventId));
        JsonObject stats = admin(Command.GET_EVENT_STATISTICS, TestSupport.json("eventId", eventId)).payload();
        assertEquals(3, stats.get("reservedSeats").getAsInt());
        assertEquals(0, stats.get("remainingCapacity").getAsInt());
        assertEquals(0, stats.get("pendingRegistrations").getAsInt());
        assertEquals(2, stats.get("approvedRegistrations").getAsInt());
        assertEquals(1, stats.get("rejectedRegistrations").getAsInt());
        assertEquals(3, stats.get("approvedAttendees").getAsInt());
        assertEquals(2, stats.get("rejectedAttendees").getAsInt());
    }

    @Test
    void reApprovingARejectedRegistrationCannotOverbook() throws Exception {
        long eventId = event("Reapprove Event", 2, 0);
        long regA = registerFree(eventId, "Ahmed Ali", "01012345678", "ahmed@example.com",
                TestSupport.companion("Mona Hassan", "mona@example.com"));
        assertTrue(decide(eventId, regA, "reject").success());
        assertEquals(0, occupied(eventId));

        long regB = registerFree(eventId, "Sara Ali", "01098765432", "sara@example.com");
        assertTrue(decide(eventId, regB, "accept").success());
        assertEquals(1, occupied(eventId));

        // Re-approving regA would seat 3 people in a 2-seat event.
        Message.Response conflict = decide(eventId, regA, "accept");
        assertEquals(ResponseCode.CAPACITY_FULL, conflict.code());
        try (Connection c = Database.openExisting(services.config().database)) {
            assertEquals("rejected", Repositories.Registrations.findStatusInEvent(c, eventId, regA));
        }
        assertEquals(1, occupied(eventId));
    }

    @Test
    void exactFitIsAllowedAndOneExtraSeatIsRejected() throws Exception {
        long eventId = event("Exact Fit", 2, 0);
        // 1 leader + 1 companion = exactly 2.
        long reg = registerFree(eventId, "Ahmed Ali", "01012345678", "ahmed@example.com",
                TestSupport.companion("Mona Hassan", "mona@example.com"));
        assertTrue(reg > 0);
        assertEquals(2, occupied(eventId));
        assertEquals(ResponseCode.CAPACITY_FULL, assertThrows(ServiceException.class,
                () -> registerFree(eventId, "Sara Ali", "01098765432", "sara@example.com")).getCode());
    }

    @Test
    void concurrentRegistrationsNeverOverbook() throws Exception {
        int capacity = 10;
        int attempts = 32;
        long eventId = event("Concurrency Event", capacity, 0);

        ExecutorService pool = Executors.newFixedThreadPool(attempts);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < attempts; i++) {
                final int n = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        services.registration().register(TestSupport.freeRegistrationPayloadFor(eventId,
                                "Person " + n, String.format("0101234%04d", n), "person" + n + "@example.com"),
                                "203.0.113." + (n + 1));
                        return "OK";
                    } catch (ServiceException e) {
                        return e.getCode().name();
                    }
                }));
            }
            start.countDown();
            int ok = 0;
            int capacityFull = 0;
            for (Future<String> future : futures) {
                String outcome = future.get(60, TimeUnit.SECONDS);
                if ("OK".equals(outcome)) {
                    ok++;
                } else if (ResponseCode.CAPACITY_FULL.name().equals(outcome)) {
                    capacityFull++;
                } else {
                    throw new AssertionError("Unexpected outcome: " + outcome);
                }
            }
            assertEquals(capacity, ok, "exactly the capacity must be reserved");
            assertEquals(attempts - capacity, capacityFull);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(capacity, occupied(eventId));
        try (Connection c = Database.openExisting(services.config().database)) {
            assertEquals(capacity, Repositories.Registrations.countByStatus(c, eventId).getOrDefault("pending", 0));
        }
    }

    @Test
    void concurrentDuplicateEmailsCreateOnlyOneActiveRegistration() throws Exception {
        long eventId = event("Duplicate Race", 20, 0);
        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                final int n = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        services.registration().register(TestSupport.freeRegistrationPayloadFor(eventId,
                                "Racer " + n, String.format("0101234%04d", n), "same@example.com"), "203.0.113." + (n + 1));
                        return "OK";
                    } catch (ServiceException e) {
                        return e.getCode().name();
                    }
                }));
            }
            start.countDown();
            int ok = 0;
            int conflict = 0;
            for (Future<String> future : futures) {
                String outcome = future.get(60, TimeUnit.SECONDS);
                if ("OK".equals(outcome)) {
                    ok++;
                } else if (ResponseCode.CONFLICT.name().equals(outcome)) {
                    conflict++;
                } else {
                    throw new AssertionError("Unexpected outcome: " + outcome);
                }
            }
            assertEquals(1, ok);
            assertEquals(threads - 1, conflict);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, occupied(eventId));
    }

    // ------------------------------------------------------------------
    // windows and event status
    // ------------------------------------------------------------------

    @Test
    void registrationIsBlockedOutsideThePublishingWindow() throws Exception {
        JsonObject payload = TestSupport.eventPayload("Window Event", 20, 0);
        payload.addProperty("registrationOpens", TestSupport.fmt(java.time.LocalDateTime.now().plusDays(2)));
        long upcomingId = TestSupport.createDraftEvent(services, adminToken, payload);
        assertTrue(admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", upcomingId)).success());

        ServiceException notYet = assertThrows(ServiceException.class,
                () -> registerFree(upcomingId, "Ahmed Ali", "01012345678", "ahmed@example.com"));
        assertEquals(ResponseCode.CONFLICT, notYet.getCode());
        assertEquals("Registration has not opened yet", notYet.getMessage());

        // Deadline passed.
        long deadlineId = event("Deadline Event", 20, 0);
        sql("UPDATE events SET registration_deadline = '" + TestSupport.fmt(java.time.LocalDateTime.now().minusMinutes(1))
                + "' WHERE id = " + deadlineId);
        ServiceException deadline = assertThrows(ServiceException.class,
                () -> registerFree(deadlineId, "Ahmed Ali", "01012345678", "ahmed@example.com"));
        assertEquals(ResponseCode.CONFLICT, deadline.getCode());
        assertEquals("Registration is closed", deadline.getMessage());

        // Event end passed.
        long endedId = event("Ended Event", 20, 0);
        sql("UPDATE events SET end_datetime = '" + TestSupport.fmt(java.time.LocalDateTime.now().minusMinutes(1))
                + "' WHERE id = " + endedId);
        ServiceException ended = assertThrows(ServiceException.class,
                () -> registerFree(endedId, "Ahmed Ali", "01012345678", "ahmed@example.com"));
        assertEquals(ResponseCode.CONFLICT, ended.getCode());
        assertEquals("Registration is closed", ended.getMessage());

        // Closed by admin.
        long closedId = event("Closed Event", 20, 0);
        assertTrue(admin(Command.CLOSE_EVENT_REGISTRATION, TestSupport.json("eventId", closedId)).success());
        ServiceException closed = assertThrows(ServiceException.class,
                () -> registerFree(closedId, "Ahmed Ali", "01012345678", "ahmed@example.com"));
        assertEquals(ResponseCode.CONFLICT, closed.getCode());
        assertEquals("Event is not open for registration", closed.getMessage());

        // Cancelled by admin.
        long cancelledId = event("Cancelled Event", 20, 0);
        assertTrue(admin(Command.CANCEL_EVENT, TestSupport.json("eventId", cancelledId)).success());
        ServiceException cancelled = assertThrows(ServiceException.class,
                () -> registerFree(cancelledId, "Ahmed Ali", "01012345678", "ahmed@example.com"));
        assertEquals(ResponseCode.CONFLICT, cancelled.getCode());
        assertEquals("Event is cancelled", cancelled.getMessage());

        // Draft is never open for registration.
        long draftId = TestSupport.createDraftEvent(services, adminToken, TestSupport.eventPayload("Draft Event", 20, 0));
        ServiceException draft = assertThrows(ServiceException.class,
                () -> registerFree(draftId, "Ahmed Ali", "01012345678", "ahmed@example.com"));
        assertEquals(ResponseCode.CONFLICT, draft.getCode());
        assertEquals("Event is not open for registration", draft.getMessage());

        // Failed attempts left no registrations behind.
        assertEquals(0, occupied(upcomingId));
        assertEquals(0, occupied(deadlineId));
        assertEquals(0, occupied(endedId));
        assertEquals(0, occupied(closedId));
        assertEquals(0, occupied(cancelledId));
        assertEquals(0, occupied(draftId));
    }

    @Test
    void freeEventAcceptsOptionalProofAndStoresIt() throws Exception {
        long eventId = event("Free With Proof", 10, 0);
        long id = register(eventId, "Ahmed Ali", "01012345678", "ahmed@example.com");
        try (Connection c = Database.openExisting(services.config().database)) {
            assertFalse(Repositories.Registrations.findPaymentFile(c, eventId, id).isBlank());
        }
        try (var files = Files.list(services.config().uploads)) {
            assertEquals(1, files.count());
        }
    }

    // ------------------------------------------------------------------
    // participant self-service
    // ------------------------------------------------------------------

    private Message.Response status(String registrationIdEmail, String email) {
        return TestSupport.call(services.router(), Command.GET_REGISTRATION_STATUS,
                TestSupport.json("registrationId", Long.parseLong(registrationIdEmail), "email", email), null);
    }

    @Test
    void registrationStatusRequiresTheMatchingEmailAndNeverExposesTokens() throws Exception {
        long eventId = event("Lookup Event", 10, 50);
        long regId = register(eventId, "Ahmed Ali", "01012345678", "Ahmed@Example.com",
                TestSupport.companion("Mona Hassan", "mona@example.com"));

        // Wrong email (even a companion's own email) and unknown ids look identical.
        assertEquals(ResponseCode.NOT_FOUND, status(String.valueOf(regId), "mona@example.com").code());
        assertEquals(ResponseCode.NOT_FOUND, status(String.valueOf(regId), "other@example.com").code());
        assertEquals(ResponseCode.NOT_FOUND, status("9999", "ahmed@example.com").code());

        Message.Response pending = status(String.valueOf(regId), "  AHMED@example.com ");
        assertTrue(pending.success());
        JsonObject p = pending.payload();
        assertEquals(regId, p.get("registrationId").getAsLong());
        assertEquals(eventId, p.get("eventId").getAsLong());
        assertEquals("pending", p.get("status").getAsString());
        assertEquals("Lookup Event", p.get("eventName").getAsString());
        assertEquals("PUBLISHED", p.get("eventStatus").getAsString());
        assertEquals(50.0, p.get("ticketPrice").getAsDouble());
        assertEquals("EGP", p.get("currency").getAsString());
        assertEquals(2, p.getAsJsonArray("attendees").size());
        for (var element : p.getAsJsonArray("attendees")) {
            JsonObject attendee = element.getAsJsonObject();
            assertFalse(attendee.get("ticketAvailable").getAsBoolean(), "tickets only exist after approval");
            assertFalse(attendee.has("token"));
            assertFalse(attendee.has("used"));
        }
        assertFalse(p.has("email"));
        assertFalse(p.has("phone"));

        // Approve with a note: note and ticket availability are visible.
        assertTrue(admin(Command.ADMIN_DECIDE, TestSupport.json("eventId", eventId, "registrationId", regId,
                "action", "accept", "note", "paid cash")).success());
        JsonObject accepted = status(String.valueOf(regId), "ahmed@example.com").payload();
        assertEquals("accepted", accepted.get("status").getAsString());
        assertEquals("paid cash", accepted.get("note").getAsString());
        assertFalse(accepted.get("decidedAt").isJsonNull());
        for (var element : accepted.getAsJsonArray("attendees")) {
            JsonObject attendee = element.getAsJsonObject();
            assertTrue(attendee.get("ticketAvailable").getAsBoolean());
            assertFalse(attendee.get("checkedIn").getAsBoolean());
            assertFalse(attendee.has("token"));
        }
        try (Connection c = Database.openExisting(services.config().database)) {
            String token = Repositories.Attendees.findByRegistration(c, regId).get(0).token();
            assertFalse(accepted.toString().contains(token));
        }
    }

    @Test
    void myTicketQrRequiresIdAndEmailAndReflectsApprovalAndCheckIn() throws Exception {
        long eventA = event("QR Event A", 10, 0);
        long eventB = event("QR Event B", 10, 0);
        long regA = registerFree(eventA, "Ahmed Ali", "01012345678", "ahmed@example.com");
        long regB = registerFree(eventB, "Ahmed Ali", "01012345678", "ahmed@example.com");
        long attendeeA;
        long attendeeB;
        try (Connection c = Database.openExisting(services.config().database)) {
            attendeeA = Repositories.Attendees.findByRegistration(c, regA).get(0).id();
            attendeeB = Repositories.Attendees.findByRegistration(c, regB).get(0).id();
        }

        // Pending: no ticket yet.
        Message.Response pending = TestSupport.call(services.router(), Command.GET_MY_TICKET_QR,
                TestSupport.json("registrationId", regA, "attendeeId", attendeeA, "email", "ahmed@example.com"), null);
        assertEquals(ResponseCode.CONFLICT, pending.code());
        assertEquals("Registration is not accepted", pending.message());

        assertTrue(decide(eventA, regA, "accept").success());
        assertTrue(decide(eventB, regB, "accept").success());

        // IDOR attempts: wrong email, or an attendee id from another registration/event.
        assertEquals(ResponseCode.NOT_FOUND, TestSupport.call(services.router(), Command.GET_MY_TICKET_QR,
                TestSupport.json("registrationId", regA, "attendeeId", attendeeA, "email", "other@example.com"), null).code());
        assertEquals(ResponseCode.NOT_FOUND, TestSupport.call(services.router(), Command.GET_MY_TICKET_QR,
                TestSupport.json("registrationId", regA, "attendeeId", attendeeB, "email", "ahmed@example.com"), null).code());
        assertEquals(ResponseCode.NOT_FOUND, TestSupport.call(services.router(), Command.GET_MY_TICKET_QR,
                TestSupport.json("registrationId", 9999, "attendeeId", attendeeA, "email", "ahmed@example.com"), null).code());

        // Missing or malformed fields.
        assertEquals(ResponseCode.VALIDATION_ERROR, TestSupport.call(services.router(), Command.GET_MY_TICKET_QR,
                TestSupport.json("registrationId", regA, "attendeeId", attendeeA), null).code());
        assertEquals(ResponseCode.VALIDATION_ERROR, TestSupport.call(services.router(), Command.GET_MY_TICKET_QR,
                TestSupport.json("registrationId", regA, "attendeeId", attendeeA, "email", "not-an-email"), null).code());
        assertEquals(ResponseCode.VALIDATION_ERROR, TestSupport.call(services.router(), Command.GET_MY_TICKET_QR,
                TestSupport.json("email", "ahmed@example.com"), null).code());

        Message.Response qr = TestSupport.call(services.router(), Command.GET_MY_TICKET_QR,
                TestSupport.json("registrationId", regA, "attendeeId", attendeeA, "email", "AHMED@example.com"), null);
        assertTrue(qr.success());
        assertEquals("image/png", qr.payload().get("mimeType").getAsString());
        assertEquals("VALID", qr.payload().get("ticketStatus").getAsString());
        assertEquals("QR Event A", qr.payload().get("eventName").getAsString());
        assertEquals("Ahmed Ali", qr.payload().get("attendeeName").getAsString());
        byte[] png = Base64.getDecoder().decode(qr.payload().get("data").getAsString());
        assertEquals((byte) 0x89, png[0]);
        assertEquals('P', png[1]);
        assertEquals('N', png[2]);
        assertEquals('G', png[3]);

        // After a volunteer checks the ticket in, the participant sees it as USED.
        JsonObject add = TestSupport.json("name", "QR Volunteer", "eventId", eventA);
        Message.Response volunteer = admin(Command.ADMIN_ADD_VOLUNTEER, add);
        String volunteerSession = TestSupport.call(services.router(), Command.VOLUNTEER_LOGIN,
                TestSupport.json("token", volunteer.payload().get("token").getAsString()), null)
                .payload().get("sessionToken").getAsString();
        JsonObject scan = TestSupport.json("eventId", eventA, "qrContent", "QREVENT:TICKET:" + tokenOf(regA));
        assertTrue(TestSupport.call(services.router(), Command.VOLUNTEER_CHECK_TICKET, scan, volunteerSession).success());

        Message.Response used = TestSupport.call(services.router(), Command.GET_MY_TICKET_QR,
                TestSupport.json("registrationId", regA, "attendeeId", attendeeA, "email", "ahmed@example.com"), null);
        assertTrue(used.success());
        assertEquals("USED", used.payload().get("ticketStatus").getAsString());
        JsonObject statusAfter = status(String.valueOf(regA), "ahmed@example.com").payload();
        assertTrue(statusAfter.getAsJsonArray("attendees").get(0).getAsJsonObject().get("checkedIn").getAsBoolean());
        // Event B's ticket is untouched.
        assertEquals("VALID", TestSupport.call(services.router(), Command.GET_MY_TICKET_QR,
                TestSupport.json("registrationId", regB, "attendeeId", attendeeB, "email", "ahmed@example.com"), null)
                .payload().get("ticketStatus").getAsString());
    }

    private String tokenOf(long registrationId) throws Exception {
        try (Connection c = Database.openExisting(services.config().database)) {
            return Repositories.Attendees.findByRegistration(c, registrationId).get(0).token();
        }
    }

    @Test
    void lookupAttemptsAreRateLimited() throws Exception {
        Path customDir = dir.resolve("ratelimited");
        Files.createDirectories(customDir);
        Properties overrides = new Properties();
        overrides.setProperty("security.lookup.maxAttempts", "2");
        TestSupport.Services limited = TestSupport.services(customDir, overrides);
        String token = TestSupport.adminLogin(limited.router());
        long eventId = TestSupport.createPublishedEvent(limited, token, "Limited Lookup", 5, 0);
        long regId = limited.registration().register(TestSupport.freeRegistrationPayloadFor(eventId,
                "Ahmed Ali", "01012345678", "ahmed@example.com"), "203.0.113.5");

        JsonObject wrong = TestSupport.json("registrationId", regId, "email", "wrong@example.com");
        assertEquals(ResponseCode.NOT_FOUND,
                TestSupport.call(limited.router(), Command.GET_REGISTRATION_STATUS, wrong, null).code());
        assertEquals(ResponseCode.NOT_FOUND,
                TestSupport.call(limited.router(), Command.GET_REGISTRATION_STATUS, wrong, null).code());
        Message.Response blocked = TestSupport.call(limited.router(), Command.GET_REGISTRATION_STATUS,
                TestSupport.json("registrationId", regId, "email", "ahmed@example.com"), null);
        assertEquals(ResponseCode.RATE_LIMITED, blocked.code());
        // The QR lookup shares the same limiter.
        assertEquals(ResponseCode.RATE_LIMITED, TestSupport.call(limited.router(), Command.GET_MY_TICKET_QR,
                TestSupport.json("registrationId", regId, "attendeeId", 1, "email", "ahmed@example.com"), null).code());
    }
}
