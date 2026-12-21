package com.qrevent.volunteer;

import com.google.gson.JsonObject;
import com.qrevent.TestSupport;
import com.qrevent.db.Database;
import com.qrevent.db.Repositories;
import com.qrevent.protocol.Command;
import com.qrevent.protocol.Message;
import com.qrevent.protocol.ResponseCode;
import com.qrevent.tickets.EmailSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Event-scoped volunteer check-in: authorization, outcome codes, single-use
 * enforcement under concurrency, and account deactivation.
 */
class VolunteerCheckInTest {

    @TempDir
    Path dir;

    private record Env(TestSupport.Services services, String adminToken, long eventA, long eventB,
                       String volunteerSession, long volunteerId, String volunteerLink,
                       long regA, long regB, String tokenA, long attendeeA, String tokenB, long attendeeB) {

        Message.Response admin(Command command, Object... kv) {
            return TestSupport.call(services.router(), command, TestSupport.json(kv), adminToken);
        }

        Message.Response volunteer(Command command, Object... kv) {
            return TestSupport.call(services.router(), command, TestSupport.json(kv), volunteerSession);
        }

        Message.Response scan(String qrContent) {
            return volunteer(Command.VOLUNTEER_CHECK_TICKET, "eventId", eventA, "qrContent", qrContent);
        }

        Message.Response scan(long eventId, String qrContent) {
            return volunteer(Command.VOLUNTEER_CHECK_TICKET, "eventId", eventId, "qrContent", qrContent);
        }
    }

    private Env env() throws Exception {
        TestSupport.Services services = TestSupport.services(TestSupport.initializedConfig(dir),
                new EmailSender.Disabled());
        String adminToken = TestSupport.adminLogin(services.router());
        long eventA = TestSupport.createPublishedEvent(services, adminToken, "Event A", 50, 100);
        long eventB = TestSupport.createPublishedEvent(services, adminToken, "Event B", 50, 100);
        long regA = services.registration().register(TestSupport.registrationPayloadFor(eventA, "Ahmed Ali",
                "01012345678", "ahmed@example.com", TestSupport.companion("Mona Hassan", "mona@example.com")),
                "203.0.113.5");
        long regB = services.registration().register(TestSupport.registrationPayloadFor(eventB, "Sara Ali",
                "01098765432", "sara@example.com"), "203.0.113.6");
        assertTrue(TestSupport.call(services.router(), Command.ADMIN_DECIDE,
                TestSupport.json("eventId", eventA, "registrationId", regA, "action", "accept"), adminToken).success());
        assertTrue(TestSupport.call(services.router(), Command.ADMIN_DECIDE,
                TestSupport.json("eventId", eventB, "registrationId", regB, "action", "accept"), adminToken).success());

        Message.Response added = TestSupport.call(services.router(), Command.ADMIN_ADD_VOLUNTEER,
                TestSupport.json("name", "Gate Volunteer", "eventId", eventA), adminToken);
        long volunteerId = added.payload().get("id").getAsLong();
        String link = added.payload().get("token").getAsString();
        Message.Response login = TestSupport.call(services.router(), Command.VOLUNTEER_LOGIN,
                TestSupport.json("token", link), null);
        String session = login.payload().get("sessionToken").getAsString();

        try (Connection c = Database.openExisting(services.config().database)) {
            List<Repositories.AttendeeRow> a = Repositories.Attendees.findByRegistration(c, regA);
            List<Repositories.AttendeeRow> b = Repositories.Attendees.findByRegistration(c, regB);
            return new Env(services, adminToken, eventA, eventB, session, volunteerId, link,
                    regA, regB, a.get(0).token(), a.get(0).id(), b.get(0).token(), b.get(0).id());
        }
    }

    private static void assertOutcome(Message.Response response, ResponseCode code, String message) {
        assertEquals(code, response.code());
        if (code == ResponseCode.OK) {
            assertEquals("VALID", response.payload().get("outcome").getAsString());
            assertTrue(response.payload().get("checkedIn").getAsBoolean());
        } else {
            assertEquals(message, response.message());
        }
    }

    private static boolean used(Path database, long attendeeId) throws Exception {
        try (Connection c = Database.openExisting(database)) {
            Repositories.AttendeeInfo info = Repositories.Attendees.findById(c, attendeeId);
            return info.used();
        }
    }

    // ------------------------------------------------------------------
    // authorization and wrong event
    // ------------------------------------------------------------------

    @Test
    void unassignedVolunteerIsForbiddenAndTicketRemainsUnused() throws Exception {
        Env env = env();

        // Assigned to A only: checking event B's own ticket at event B is forbidden.
        Message.Response forbidden = env.scan(env.eventB(), "QREVENT:TICKET:" + env.tokenB());
        assertOutcome(forbidden, ResponseCode.FORBIDDEN, "Volunteer is not authorized for this event");
        assertFalse(used(env.services().config().database, env.attendeeB()));

        Message.Response lookup = env.volunteer(Command.VOLUNTEER_LOOKUP, "eventId", env.eventB(), "query", "Sara");
        assertOutcome(lookup, ResponseCode.FORBIDDEN, "Volunteer is not authorized for this event");

        // At event A, event B's ticket is a WRONG EVENT and stays unused.
        Message.Response wrong = env.scan("QREVENT:TICKET:" + env.tokenB());
        assertOutcome(wrong, ResponseCode.CONFLICT, "Wrong event: this ticket belongs to another event");
        assertFalse(used(env.services().config().database, env.attendeeB()));
        Message.Response wrongRaw = env.scan(env.tokenB());
        assertOutcome(wrongRaw, ResponseCode.CONFLICT, "Wrong event: this ticket belongs to another event");
        assertFalse(used(env.services().config().database, env.attendeeB()));
        // Manual check-in by attendee id is scoped the same way.
        Message.Response wrongManual = env.volunteer(Command.VOLUNTEER_CHECK_ATTENDEE,
                "eventId", env.eventA(), "attendeeId", env.attendeeB());
        assertOutcome(wrongManual, ResponseCode.CONFLICT, "Wrong event: this ticket belongs to another event");
        assertFalse(used(env.services().config().database, env.attendeeB()));

        // A volunteer assigned to B can still use B's ticket: the refusals did not consume it.
        Message.Response added = env.admin(Command.ADMIN_ASSIGN_VOLUNTEER,
                "volunteerId", env.volunteerId(), "eventId", env.eventB());
        assertTrue(added.success());
        Message.Response ok = env.scan(env.eventB(), "QREVENT:TICKET:" + env.tokenB());
        assertOutcome(ok, ResponseCode.OK, null);
        assertEquals(env.eventB(), ok.payload().get("eventId").getAsLong());
        assertEquals("Event B", ok.payload().get("eventName").getAsString());
        assertEquals("Sara Ali", ok.payload().get("name").getAsString());
        assertEquals(env.attendeeB(), ok.payload().get("attendeeId").getAsLong());
        assertTrue(used(env.services().config().database, env.attendeeB()));
    }

    @Test
    void unassigningAVolunteerRevokesAccessImmediately() throws Exception {
        Env env = env();
        Message.Response unassign = env.admin(Command.ADMIN_UNASSIGN_VOLUNTEER,
                "volunteerId", env.volunteerId(), "eventId", env.eventA());
        assertTrue(unassign.success());
        assertTrue(unassign.payload().get("removed").getAsBoolean());

        assertOutcome(env.scan("QREVENT:TICKET:" + env.tokenA()), ResponseCode.FORBIDDEN,
                "Volunteer is not authorized for this event");
        assertOutcome(env.volunteer(Command.VOLUNTEER_CHECK_ATTENDEE, "eventId", env.eventA(),
                "attendeeId", env.attendeeA()), ResponseCode.FORBIDDEN, "Volunteer is not authorized for this event");
        assertOutcome(env.volunteer(Command.VOLUNTEER_LOOKUP, "eventId", env.eventA(), "query", "Ahmed"),
                ResponseCode.FORBIDDEN, "Volunteer is not authorized for this event");
        assertEquals(0, env.volunteer(Command.VOLUNTEER_EVENTS).payload().getAsJsonArray("events").size());
        assertFalse(used(env.services().config().database, env.attendeeA()));

        // Re-assigning restores access and the session still works.
        assertTrue(env.admin(Command.ADMIN_ASSIGN_VOLUNTEER, "volunteerId", env.volunteerId(),
                "eventId", env.eventA()).success());
        assertEquals(1, env.volunteer(Command.VOLUNTEER_EVENTS).payload().getAsJsonArray("events").size());
        assertOutcome(env.scan("QREVENT:TICKET:" + env.tokenA()), ResponseCode.OK, null);
    }

    // ------------------------------------------------------------------
    // invalid tickets
    // ------------------------------------------------------------------

    @Test
    void unknownMalformedAndUnacceptedTicketsAreRejectedWithoutSideEffects() throws Exception {
        Env env = env();
        Path database = env.services().config().database;

        // Unknown token (with or without the QR prefix) is an invalid ticket.
        assertOutcome(env.scan("QREVENT:TICKET:does-not-exist"), ResponseCode.NOT_FOUND, "Ticket not found");
        assertOutcome(env.scan("does-not-exist"), ResponseCode.NOT_FOUND, "Ticket not found");
        // Malformed prefixed QR payloads never leak parser details.
        assertOutcome(env.scan("QREVENT:TICKET:"), ResponseCode.NOT_FOUND, "Ticket not found");
        assertOutcome(env.scan("QREVENT:TICKET:bad token with spaces"), ResponseCode.NOT_FOUND, "Ticket not found");
        assertOutcome(env.scan("QREVENT:TICKET:abc/def=="), ResponseCode.NOT_FOUND, "Ticket not found");
        // Blank is treated as no ticket; empty and oversized input are validation errors.
        assertOutcome(env.scan("   "), ResponseCode.NOT_FOUND, "Ticket not found");
        assertEquals(ResponseCode.VALIDATION_ERROR, env.scan("").code());
        assertEquals(ResponseCode.VALIDATION_ERROR, env.scan("x".repeat(501)).code());
        // Missing/invalid event id.
        assertEquals(ResponseCode.VALIDATION_ERROR,
                env.volunteer(Command.VOLUNTEER_CHECK_TICKET, "qrContent", "QREVENT:TICKET:" + env.tokenA()).code());
        assertEquals(ResponseCode.VALIDATION_ERROR, env.volunteer(Command.VOLUNTEER_CHECK_TICKET,
                "eventId", "not-a-number", "qrContent", "QREVENT:TICKET:" + env.tokenA()).code());
        // Unknown event.
        assertOutcome(env.scan(999_999L, "QREVENT:TICKET:" + env.tokenA()), ResponseCode.NOT_FOUND, "Event not found");
        assertOutcome(env.volunteer(Command.VOLUNTEER_CHECK_ATTENDEE, "eventId", env.eventA(),
                "attendeeId", 999_999L), ResponseCode.NOT_FOUND, "Ticket not found");

        // Pending registration: ticket exists but is not accepted.
        long pendingReg = env.services().registration().register(TestSupport.registrationPayloadFor(env.eventA(),
                "Pending Person", "01055555555", "pending@example.com"), "203.0.113.7");
        String pendingToken;
        long pendingAttendee;
        try (Connection c = Database.openExisting(database)) {
            Repositories.AttendeeRow row = Repositories.Attendees.findByRegistration(c, pendingReg).get(0);
            pendingToken = row.token();
            pendingAttendee = row.id();
        }
        assertOutcome(env.scan("QREVENT:TICKET:" + pendingToken), ResponseCode.CONFLICT,
                "Registration is not accepted");
        assertOutcome(env.volunteer(Command.VOLUNTEER_CHECK_ATTENDEE, "eventId", env.eventA(),
                "attendeeId", pendingAttendee), ResponseCode.CONFLICT, "Registration is not accepted");

        // Rejected registration: same refusal.
        long rejectedReg = env.services().registration().register(TestSupport.registrationPayloadFor(env.eventA(),
                "Rejected Person", "01066666666", "rejected@example.com"), "203.0.113.8");
        assertTrue(env.admin(Command.ADMIN_DECIDE, "eventId", env.eventA(), "registrationId", rejectedReg,
                "action", "reject").success());
        String rejectedToken;
        try (Connection c = Database.openExisting(database)) {
            rejectedToken = Repositories.Attendees.findByRegistration(c, rejectedReg).get(0).token();
        }
        assertOutcome(env.scan("QREVENT:TICKET:" + rejectedToken), ResponseCode.CONFLICT,
                "Registration is not accepted");

        // No refusal above consumed any valid ticket.
        assertFalse(used(database, env.attendeeA()));
        assertFalse(used(database, env.attendeeB()));

        // A raw token (no prefix) is accepted for a valid ticket.
        Message.Response raw = env.scan(env.tokenA());
        assertOutcome(raw, ResponseCode.OK, null);
        assertEquals("Ahmed Ali", raw.payload().get("name").getAsString());
        assertEquals(env.regA(), raw.payload().get("registrationId").getAsLong());
        assertTrue(raw.payload().get("leader").getAsBoolean());
        assertTrue(used(database, env.attendeeA()));
    }

    // ------------------------------------------------------------------
    // event lifecycle
    // ------------------------------------------------------------------

    @Test
    void cancelledClosedAndDraftEventsAreHandledPerPolicy() throws Exception {
        Env env = env();
        Path database = env.services().config().database;

        // Closed event: registration is over, but check-in of accepted tickets still works.
        assertTrue(env.admin(Command.CLOSE_EVENT_REGISTRATION, "eventId", env.eventA()).success());
        assertOutcome(env.scan(env.tokenA()), ResponseCode.OK, null);
        assertTrue(used(database, env.attendeeA()));

        // Cancelled event: refused, and the companion's ticket remains unused.
        assertTrue(env.admin(Command.CANCEL_EVENT, "eventId", env.eventA()).success());
        Message.Response cancelled = env.scan("QREVENT:TICKET:" + env.tokenA());
        assertOutcome(cancelled, ResponseCode.CONFLICT, "Event is cancelled");
        long companionId;
        try (Connection c = Database.openExisting(database)) {
            companionId = Repositories.Attendees.findByRegistration(c, env.regA()).get(1).id();
        }
        Message.Response cancelledCompanion = env.volunteer(Command.VOLUNTEER_CHECK_ATTENDEE,
                "eventId", env.eventA(), "attendeeId", companionId);
        assertOutcome(cancelledCompanion, ResponseCode.CONFLICT, "Event is cancelled");
        assertFalse(used(database, companionId));

        // Draft event: even an assigned volunteer cannot check anyone in.
        long draftId = TestSupport.createDraftEvent(env.services(), env.adminToken(),
                TestSupport.eventPayload("Draft Event", 10, 0));
        assertTrue(env.admin(Command.ADMIN_ASSIGN_VOLUNTEER, "volunteerId", env.volunteerId(),
                "eventId", draftId).success());
        Message.Response draft = env.scan(draftId, "QREVENT:TICKET:" + env.tokenA());
        assertOutcome(draft, ResponseCode.CONFLICT, "Event is not open for check-in");
        // The volunteer's event list marks the draft as such.
        JsonObject draftEntry = null;
        for (com.google.gson.JsonElement element
                : env.volunteer(Command.VOLUNTEER_EVENTS).payload().getAsJsonArray("events")) {
            if (element.getAsJsonObject().get("id").getAsLong() == draftId) {
                draftEntry = element.getAsJsonObject();
            }
        }
        assertTrue(draftEntry != null);
        assertEquals("DRAFT", draftEntry.get("status").getAsString());
        assertEquals("DRAFT", draftEntry.get("availability").getAsString());
    }

    // ------------------------------------------------------------------
    // single use and concurrency
    // ------------------------------------------------------------------

    @Test
    void companionTicketsAreIndependentAndStatsTrackCheckIns() throws Exception {
        Env env = env();
        Path database = env.services().config().database;
        try (Connection c = Database.openExisting(database)) {
            List<Repositories.AttendeeRow> attendees = Repositories.Attendees.findByRegistration(c, env.regA());
            assertEquals(2, attendees.size());
            String leaderToken = attendees.get(0).token();
            String companionToken = attendees.get(1).token();
            long companionId = attendees.get(1).id();
            assertTrue(attendees.get(0).leader());
            assertFalse(attendees.get(1).leader());

            Message.Response first = env.scan("QREVENT:TICKET:" + leaderToken);
            assertOutcome(first, ResponseCode.OK, null);
            // Companion is a separate ticket and can be checked in afterwards.
            assertFalse(Repositories.Attendees.findById(c, companionId).used());
            assertOutcome(env.scan("QREVENT:TICKET:" + leaderToken), ResponseCode.CONFLICT, "Ticket already used");

            Message.Response second = env.scan("QREVENT:TICKET:" + companionToken);
            assertOutcome(second, ResponseCode.OK, null);
            assertEquals("Mona Hassan", second.payload().get("name").getAsString());
            assertFalse(second.payload().get("leader").getAsBoolean());
            assertTrue(Repositories.Attendees.findById(c, companionId).used());
        }

        JsonObject stats = env.admin(Command.GET_EVENT_STATISTICS, "eventId", env.eventA()).payload();
        assertEquals(2, stats.get("approvedAttendees").getAsInt());
        assertEquals(2, stats.get("checkedInAttendees").getAsInt());
        assertEquals(100.0, stats.get("attendancePercentage").getAsDouble());
        assertEquals(0, env.admin(Command.GET_EVENT_STATISTICS, "eventId", env.eventB())
                .payload().get("checkedInAttendees").getAsInt());

        // The volunteer event list reports the same counters.
        JsonObject eventEntry = env.volunteer(Command.VOLUNTEER_EVENTS).payload()
                .getAsJsonArray("events").get(0).getAsJsonObject();
        assertEquals(2, eventEntry.get("checkedInAttendees").getAsInt());
        assertEquals(2, eventEntry.get("reservedSeats").getAsInt());
    }

    @Test
    void onceUsedTheTicketIsRejectedForEveryVolunteerAndMethod() throws Exception {
        Env env = env();
        // A second volunteer for the same event.
        Message.Response added = env.admin(Command.ADMIN_ADD_VOLUNTEER, "name", "Second Volunteer",
                "eventId", env.eventA());
        Message.Response login = TestSupport.call(env.services().router(), Command.VOLUNTEER_LOGIN,
                TestSupport.json("token", added.payload().get("token").getAsString()), null);
        String secondSession = login.payload().get("sessionToken").getAsString();

        Message.Response first = env.scan("QREVENT:TICKET:" + env.tokenA());
        assertOutcome(first, ResponseCode.OK, null);
        assertEquals("Ahmed Ali", first.payload().get("name").getAsString());

        assertOutcome(env.scan("QREVENT:TICKET:" + env.tokenA()), ResponseCode.CONFLICT, "Ticket already used");
        assertOutcome(env.scan(env.tokenA()), ResponseCode.CONFLICT, "Ticket already used");
        Message.Response manual = env.volunteer(Command.VOLUNTEER_CHECK_ATTENDEE,
                "eventId", env.eventA(), "attendeeId", env.attendeeA());
        assertOutcome(manual, ResponseCode.CONFLICT, "Ticket already used");

        // Another volunteer of the same event gets the same ALREADY USED refusal.
        Message.Response other = TestSupport.call(env.services().router(), Command.VOLUNTEER_CHECK_TICKET,
                TestSupport.json("eventId", env.eventA(), "qrContent", "QREVENT:TICKET:" + env.tokenA()), secondSession);
        assertOutcome(other, ResponseCode.CONFLICT, "Ticket already used");
        Message.Response otherManual = TestSupport.call(env.services().router(), Command.VOLUNTEER_CHECK_ATTENDEE,
                TestSupport.json("eventId", env.eventA(), "attendeeId", env.attendeeA()), secondSession);
        assertOutcome(otherManual, ResponseCode.CONFLICT, "Ticket already used");

        try (Connection c = Database.openExisting(env.services().config().database)) {
            Repositories.AttendeeInfo info = Repositories.Attendees.findById(c, env.attendeeA());
            assertTrue(info.used());
            assertTrue(info.usedAt() != null && !info.usedAt().isBlank());
            // The manual lookup reports the attendee as already used.
            Message.Response lookup = env.volunteer(Command.VOLUNTEER_LOOKUP, "eventId", env.eventA(), "query", "Ahmed");
            assertTrue(lookup.success());
            assertTrue(lookup.payload().getAsJsonArray("results").get(0).getAsJsonObject().get("used").getAsBoolean());
        }
    }

    @Test
    void concurrentCheckInsOfTheSameTicketYieldExactlyOneSuccess() throws Exception {
        Env env = env();
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Message.Response>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return env.scan("QREVENT:TICKET:" + env.tokenA());
                }));
            }
            start.countDown();
            int valid = 0;
            int alreadyUsed = 0;
            for (Future<Message.Response> future : futures) {
                Message.Response response = future.get(60, TimeUnit.SECONDS);
                if (response.success()) {
                    valid++;
                    assertEquals("VALID", response.payload().get("outcome").getAsString());
                } else {
                    assertEquals(ResponseCode.CONFLICT, response.code());
                    assertEquals("Ticket already used", response.message());
                    alreadyUsed++;
                }
            }
            assertEquals(1, valid, "exactly one concurrent check-in may succeed");
            assertEquals(threads - 1, alreadyUsed);
        } finally {
            pool.shutdownNow();
        }
        assertTrue(used(env.services().config().database, env.attendeeA()));
        assertEquals(1, env.admin(Command.GET_EVENT_STATISTICS, "eventId", env.eventA())
                .payload().get("checkedInAttendees").getAsInt());
    }

    // ------------------------------------------------------------------
    // volunteer account lifecycle
    // ------------------------------------------------------------------

    @Test
    void deactivatedVolunteerLosesAccessImmediatelyEvenWithALiveSession() throws Exception {
        Env env = env();
        Path database = env.services().config().database;

        assertTrue(env.volunteer(Command.VOLUNTEER_PING).success());
        Message.Response deactivate = env.admin(Command.ADMIN_TOGGLE_VOLUNTEER,
                "volunteerId", env.volunteerId(), "active", false);
        assertTrue(deactivate.success());

        for (Message.Response response : List.of(
                env.volunteer(Command.VOLUNTEER_PING),
                env.volunteer(Command.VOLUNTEER_EVENTS),
                env.volunteer(Command.VOLUNTEER_LOOKUP, "eventId", env.eventA(), "query", "Ahmed"),
                env.scan("QREVENT:TICKET:" + env.tokenA()),
                env.volunteer(Command.VOLUNTEER_CHECK_ATTENDEE, "eventId", env.eventA(),
                        "attendeeId", env.attendeeA()))) {
            assertEquals(ResponseCode.UNAUTHORIZED, response.code());
            assertEquals("Volunteer account is inactive", response.message());
        }
        assertFalse(used(database, env.attendeeA()), "a refused check-in must not consume the ticket");

        // The link cannot be used to sign in again while inactive.
        Message.Response relogin = TestSupport.call(env.services().router(), Command.VOLUNTEER_LOGIN,
                TestSupport.json("token", env.volunteerLink()), null);
        assertEquals(ResponseCode.UNAUTHORIZED, relogin.code());

        // Re-activation restores the existing session and check-in works.
        assertTrue(env.admin(Command.ADMIN_TOGGLE_VOLUNTEER, "volunteerId", env.volunteerId(),
                "active", true).success());
        assertTrue(env.volunteer(Command.VOLUNTEER_PING).success());
        assertOutcome(env.scan("QREVENT:TICKET:" + env.tokenA()), ResponseCode.OK, null);
    }

    @Test
    void checkInRequiresAVolunteerSession() throws Exception {
        Env env = env();
        Path database = env.services().config().database;
        // Admin sessions are signed in but not volunteers: forbidden, never accepted.
        JsonObject scan = TestSupport.json("eventId", env.eventA(), "qrContent", "QREVENT:TICKET:" + env.tokenA());
        assertEquals(ResponseCode.UNAUTHORIZED,
                TestSupport.call(env.services().router(), Command.VOLUNTEER_CHECK_TICKET, scan, null).code());
        assertEquals(ResponseCode.FORBIDDEN,
                TestSupport.call(env.services().router(), Command.VOLUNTEER_CHECK_TICKET, scan, env.adminToken()).code());
        assertEquals(ResponseCode.UNAUTHORIZED,
                TestSupport.call(env.services().router(), Command.VOLUNTEER_CHECK_TICKET, scan, "bogus").code());
        assertFalse(used(database, env.attendeeA()));
    }
}
