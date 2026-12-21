package com.qrevent.admin;

import com.google.gson.JsonArray;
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
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Event scoping of the admin API: cross-event access must be refused, CSV
 * reports must be event-scoped and safe, and tickets/volunteers behave as
 * specified.
 */
class AdminEventScopeTest {

    @TempDir
    Path dir;

    private static final String HEADER = "registration_id,registration_status,leader_name,leader_phone,"
            + "leader_email,registration_created_at,decided_at,note,attendee_id,attendee_name,"
            + "attendee_email,is_leader,checked_in,checked_in_at";

    private static final class RecordingEmail implements EmailSender {
        final List<String> recipients = new ArrayList<>();
        final List<String> events = new ArrayList<>();

        @Override
        public void sendTicket(String eventName, String to, String attendeeName, byte[] ticketPng) {
            events.add(eventName);
            recipients.add(to);
        }
    }

    private record Env(TestSupport.Services services, String token) {
        Message.Response admin(Command command, Object... kv) {
            return TestSupport.call(services.router(), command, TestSupport.json(kv), token);
        }

        long register(long eventId, String name, String email, JsonObject... companions) throws Exception {
            return services.registration().register(
                    TestSupport.registrationPayloadFor(eventId, name, "01012345678", email, companions),
                    "203.0.113.5");
        }
    }

    private Env env(EmailSender email) throws Exception {
        TestSupport.Services services = TestSupport.services(TestSupport.initializedConfig(dir), email);
        return new Env(services, TestSupport.adminLogin(services.router()));
    }

    private static long attendeeId(Path database, long registrationId, int index) throws Exception {
        try (Connection c = Database.openExisting(database)) {
            return Repositories.Attendees.findByRegistration(c, registrationId).get(index).id();
        }
    }

    private static String attendeeToken(Path database, long registrationId, int index) throws Exception {
        try (Connection c = Database.openExisting(database)) {
            return Repositories.Attendees.findByRegistration(c, registrationId).get(index).token();
        }
    }

    private static String regStatus(Path database, long eventId, long registrationId) throws Exception {
        try (Connection c = Database.openExisting(database)) {
            return Repositories.Registrations.findStatusInEvent(c, eventId, registrationId);
        }
    }

    // ------------------------------------------------------------------
    // cross-event isolation
    // ------------------------------------------------------------------

    @Test
    void crossEventOperationsAreRejected() throws Exception {
        RecordingEmail email = new RecordingEmail();
        Env env = env(email);
        long eventA = TestSupport.createPublishedEvent(env.services(), env.token(), "Event A", 20, 100);
        long eventB = TestSupport.createPublishedEvent(env.services(), env.token(), "Event B", 20, 100);
        long regA = env.register(eventA, "Ahmed Ali", "ahmed@example.com");
        long regB = env.register(eventB, "Mona Hassan", "mona@example.com");
        long attendeeA = attendeeId(env.services().config().database, regA, 0);
        long attendeeB = attendeeId(env.services().config().database, regB, 0);

        // Payment proof: a registration from event A is invisible through event B.
        assertEquals(ResponseCode.OK, env.admin(Command.ADMIN_GET_PAYMENT_PROOF,
                "eventId", eventA, "registrationId", regA).code());
        assertEquals(ResponseCode.NOT_FOUND, env.admin(Command.ADMIN_GET_PAYMENT_PROOF,
                "eventId", eventB, "registrationId", regA).code());
        assertEquals(ResponseCode.NOT_FOUND, env.admin(Command.ADMIN_GET_PAYMENT_PROOF,
                "eventId", eventA, "registrationId", regB).code());
        assertEquals(ResponseCode.VALIDATION_ERROR, env.admin(Command.ADMIN_GET_PAYMENT_PROOF,
                "registrationId", regA).code());

        // Decision: the wrong event cannot accept or reject a foreign registration.
        Message.Response wrongDecide = env.admin(Command.ADMIN_DECIDE,
                "eventId", eventB, "registrationId", regA, "action", "accept");
        assertEquals(ResponseCode.NOT_FOUND, wrongDecide.code());
        assertEquals("Registration not found", wrongDecide.message());
        assertEquals("pending", regStatus(env.services().config().database, eventA, regA));
        assertEquals("pending", regStatus(env.services().config().database, eventB, regB));
        assertEquals(0, email.recipients.size());

        // Ticket QR and resend are tied to the event that owns the attendee.
        assertEquals(ResponseCode.NOT_FOUND, env.admin(Command.ADMIN_GET_TICKET_QR,
                "eventId", eventB, "attendeeId", attendeeA).code());
        assertEquals(ResponseCode.NOT_FOUND, env.admin(Command.ADMIN_GET_TICKET_QR,
                "eventId", eventA, "attendeeId", attendeeB).code());
        assertEquals(ResponseCode.NOT_FOUND, env.admin(Command.ADMIN_RESEND_TICKET,
                "eventId", eventB, "attendeeId", attendeeA).code());
        assertEquals(ResponseCode.VALIDATION_ERROR, env.admin(Command.ADMIN_GET_TICKET_QR,
                "attendeeId", attendeeA).code());

        // Decide both correctly, then verify listing/attendees/report scoping.
        assertTrue(env.admin(Command.ADMIN_DECIDE, "eventId", eventA, "registrationId", regA,
                "action", "accept").success());
        assertTrue(env.admin(Command.ADMIN_DECIDE, "eventId", eventB, "registrationId", regB,
                "action", "accept").success());
        assertEquals(ResponseCode.NOT_FOUND, env.admin(Command.ADMIN_GET_TICKET_QR,
                "eventId", eventB, "attendeeId", attendeeA).code());
        assertTrue(env.admin(Command.ADMIN_GET_TICKET_QR, "eventId", eventA, "attendeeId", attendeeA).success());

        JsonObject listA = env.admin(Command.ADMIN_LIST_REGISTRATIONS, "eventId", eventA, "status", "accepted").payload();
        assertEquals(1, listA.getAsJsonArray("rows").size());
        assertEquals(regA, listA.getAsJsonArray("rows").get(0).getAsJsonObject().get("id").getAsLong());
        assertEquals("Event A", listA.get("eventName").getAsString());
        assertEquals(1, listA.getAsJsonObject("counts").get("accepted").getAsInt());
        assertEquals(0, listA.getAsJsonObject("counts").get("pending").getAsInt());

        JsonObject attendeesA = env.admin(Command.ADMIN_LIST_ATTENDEES, "eventId", eventA).payload();
        assertEquals("Event A", attendeesA.get("eventName").getAsString());
        assertEquals(1, attendeesA.getAsJsonArray("attendees").size());
        assertEquals("Ahmed Ali", attendeesA.getAsJsonArray("attendees").get(0)
                .getAsJsonObject().get("name").getAsString());

        JsonObject csvA = env.admin(Command.ADMIN_REPORT_CSV, "eventId", eventA).payload();
        String csv = csvA.get("csv").getAsString();
        assertTrue(csv.contains("Ahmed Ali"));
        assertFalse(csv.contains("Mona Hassan"), "foreign event rows must not leak into the report");
        assertFalse(csv.contains("mona@example.com"));
        assertEquals("event-" + eventA + "-registrations.csv", csvA.get("filename").getAsString());
        assertEquals(1, csvA.get("rowCount").getAsInt());

        // Unknown event ids are NOT_FOUND rather than empty success.
        assertEquals(ResponseCode.NOT_FOUND, env.admin(Command.ADMIN_LIST_REGISTRATIONS,
                "eventId", 999_999L).code());
        assertEquals(ResponseCode.NOT_FOUND, env.admin(Command.ADMIN_LIST_ATTENDEES,
                "eventId", 999_999L).code());
        assertEquals(ResponseCode.NOT_FOUND, env.admin(Command.ADMIN_REPORT_CSV,
                "eventId", 999_999L).code());
    }

    @Test
    void eventScopedListingsRequireAnEventId() throws Exception {
        Env env = env(new EmailSender.Disabled());
        for (Command command : List.of(Command.ADMIN_LIST_REGISTRATIONS, Command.ADMIN_GET_PAYMENT_PROOF,
                Command.ADMIN_DECIDE, Command.ADMIN_GET_TICKET_QR, Command.ADMIN_RESEND_TICKET,
                Command.ADMIN_LIST_ATTENDEES, Command.ADMIN_REPORT_CSV)) {
            Message.Response missing = env.admin(command, "registrationId", 1, "attendeeId", 1);
            assertEquals(ResponseCode.VALIDATION_ERROR, missing.code(), command.name());
            Message.Response bogus = env.admin(command, "eventId", "abc");
            assertEquals(ResponseCode.VALIDATION_ERROR, bogus.code(), command.name());
        }
    }

    // ------------------------------------------------------------------
    // decisions and ticket state
    // ------------------------------------------------------------------

    @Test
    void decisionsCheckEventLifecycleAndPersistNotes() throws Exception {
        RecordingEmail email = new RecordingEmail();
        Env env = env(email);
        long cancelled = TestSupport.createPublishedEvent(env.services(), env.token(), "Cancelled", 20, 0);
        long regCancelled = env.register(cancelled, "Ahmed Ali", "ahmed@example.com");
        assertTrue(env.admin(Command.CANCEL_EVENT, "eventId", cancelled).success());

        Message.Response refused = env.admin(Command.ADMIN_DECIDE, "eventId", cancelled,
                "registrationId", regCancelled, "action", "accept", "note", "too late");
        assertEquals(ResponseCode.CONFLICT, refused.code());
        assertEquals("Event is cancelled", refused.message());
        assertEquals("pending", regStatus(env.services().config().database, cancelled, regCancelled));
        assertEquals(0, email.recipients.size());

        long eventId = TestSupport.createPublishedEvent(env.services(), env.token(), "Open Event", 20, 0);
        long registration = env.register(eventId, "Mona Hassan", "mona@example.com");

        assertEquals(ResponseCode.VALIDATION_ERROR, env.admin(Command.ADMIN_DECIDE, "eventId", eventId,
                "registrationId", registration, "action", "maybe").code());
        assertEquals(ResponseCode.NOT_FOUND, env.admin(Command.ADMIN_DECIDE, "eventId", 999_999L,
                "registrationId", registration, "action", "accept").code());
        Message.Response missingRegistration = env.admin(Command.ADMIN_DECIDE, "eventId", eventId,
                "registrationId", 999_999L, "action", "accept");
        assertEquals(ResponseCode.NOT_FOUND, missingRegistration.code());
        assertEquals("Registration not found", missingRegistration.message());
        assertEquals(ResponseCode.VALIDATION_ERROR, env.admin(Command.ADMIN_DECIDE, "eventId", eventId,
                "registrationId", registration, "action", "accept", "note", "x".repeat(301)).code());

        Message.Response accepted = env.admin(Command.ADMIN_DECIDE, "eventId", eventId,
                "registrationId", registration, "action", "accept", "note", "  paid cash  ");
        assertTrue(accepted.success());
        assertEquals("accepted", accepted.payload().get("status").getAsString());
        assertEquals(eventId, accepted.payload().get("eventId").getAsLong());

        try (Connection c = Database.openExisting(env.services().config().database)) {
            Repositories.RegistrationRow row =
                    Repositories.Registrations.findForAdmin(c, eventId, "accepted", "", 10).get(0);
            assertEquals("paid cash", row.note());
            assertNotNull(row.decidedAt());
            assertFalse(row.decidedAt().isBlank());
        }

        // A rejection replaces the decision and keeps the new note.
        assertTrue(env.admin(Command.ADMIN_DECIDE, "eventId", eventId, "registrationId", registration,
                "action", "reject", "note", "changed mind").success());
        try (Connection c = Database.openExisting(env.services().config().database)) {
            Repositories.RegistrationRow row =
                    Repositories.Registrations.findForAdmin(c, eventId, "rejected", "", 10).get(0);
            assertEquals("changed mind", row.note());
            assertNotNull(row.decidedAt());
        }
        assertEquals(1, email.recipients.size(), "only the acceptance triggers ticket email");
    }

    @Test
    void ticketQrAndResendReflectApprovalAndUsage() throws Exception {
        RecordingEmail email = new RecordingEmail();
        Env env = env(email);
        long eventId = TestSupport.createPublishedEvent(env.services(), env.token(), "Ticket Event", 20, 100);
        long registration = env.register(eventId, "Ahmed Ali", "ahmed@example.com");
        Path database = env.services().config().database;
        long attendee = attendeeId(database, registration, 0);
        String token = attendeeToken(database, registration, 0);

        // Pending: QR renders as NOT APPROVED, resend is refused.
        Message.Response pendingQr = env.admin(Command.ADMIN_GET_TICKET_QR, "eventId", eventId, "attendeeId", attendee);
        assertTrue(pendingQr.success());
        assertEquals("NOT APPROVED", pendingQr.payload().get("ticketStatus").getAsString());
        assertEquals("Ahmed Ali", pendingQr.payload().get("name").getAsString());
        byte[] png = Base64.getDecoder().decode(pendingQr.payload().get("data").getAsString());
        assertEquals((byte) 0x89, png[0]);
        assertEquals((byte) 'P', png[1]);
        Message.Response refused = env.admin(Command.ADMIN_RESEND_TICKET, "eventId", eventId, "attendeeId", attendee);
        assertEquals(ResponseCode.CONFLICT, refused.code());
        assertEquals("Registration is not accepted", refused.message());
        assertEquals(0, email.recipients.size());

        // Accepted: VALID, resend delivers to the attendee email.
        assertTrue(env.admin(Command.ADMIN_DECIDE, "eventId", eventId, "registrationId", registration,
                "action", "accept").success());
        assertEquals(1, email.recipients.size());
        assertEquals("VALID", env.admin(Command.ADMIN_GET_TICKET_QR, "eventId", eventId, "attendeeId", attendee)
                .payload().get("ticketStatus").getAsString());
        Message.Response resent = env.admin(Command.ADMIN_RESEND_TICKET, "eventId", eventId, "attendeeId", attendee);
        assertTrue(resent.success());
        assertTrue(resent.payload().get("sent").getAsBoolean());
        assertEquals(2, email.recipients.size());
        assertEquals("ahmed@example.com", email.recipients.get(1));

        // Used: QR flips to USED, resend still works and marks the ticket USED.
        Message.Response added = env.admin(Command.ADMIN_ADD_VOLUNTEER, "name", "Gate Volunteer", "eventId", eventId);
        long volunteerId = added.payload().get("id").getAsLong();
        Message.Response login = TestSupport.call(env.services().router(), Command.VOLUNTEER_LOGIN,
                TestSupport.json("token", added.payload().get("token").getAsString()), null);
        assertTrue(TestSupport.call(env.services().router(), Command.VOLUNTEER_CHECK_TICKET,
                TestSupport.json("eventId", eventId, "qrContent", "QREVENT:TICKET:" + token),
                login.payload().get("sessionToken").getAsString()).success());
        assertEquals("USED", env.admin(Command.ADMIN_GET_TICKET_QR, "eventId", eventId, "attendeeId", attendee)
                .payload().get("ticketStatus").getAsString());
        assertTrue(env.admin(Command.ADMIN_RESEND_TICKET, "eventId", eventId, "attendeeId", attendee)
                .payload().get("sent").getAsBoolean());
        assertEquals(3, email.recipients.size());
        assertTrue(volunteerId > 0);

        // Unknown ids are NOT_FOUND, not empty success.
        assertEquals(ResponseCode.NOT_FOUND, env.admin(Command.ADMIN_GET_TICKET_QR,
                "eventId", eventId, "attendeeId", 999_999L).code());
        assertEquals(ResponseCode.NOT_FOUND, env.admin(Command.ADMIN_GET_TICKET_QR,
                "eventId", 999_999L, "attendeeId", attendee).code());
        assertEquals(ResponseCode.NOT_FOUND, env.admin(Command.ADMIN_RESEND_TICKET,
                "eventId", eventId, "attendeeId", 999_999L).code());
    }

    // ------------------------------------------------------------------
    // CSV
    // ------------------------------------------------------------------

    @Test
    void csvReportIsWellFormedEscapedAndComplete() throws Exception {
        Env env = env(new EmailSender.Disabled());
        long eventId = TestSupport.createPublishedEvent(env.services(), env.token(), "Report Event", 20, 100);
        long registration = env.register(eventId, "Ahmed Ali", "ahmed@example.com",
                TestSupport.companion("Mona Hassan", "mona@example.com"));
        Path database = env.services().config().database;
        String leaderToken = attendeeToken(database, registration, 0);

        // A note that looks like a spreadsheet formula must be neutralized.
        assertTrue(env.admin(Command.ADMIN_DECIDE, "eventId", eventId, "registrationId", registration,
                "action", "accept", "note", "=SUM(A1:A2)").success());

        Message.Response added = env.admin(Command.ADMIN_ADD_VOLUNTEER, "name", "Scanner", "eventId", eventId);
        Message.Response login = TestSupport.call(env.services().router(), Command.VOLUNTEER_LOGIN,
                TestSupport.json("token", added.payload().get("token").getAsString()), null);
        assertTrue(TestSupport.call(env.services().router(), Command.VOLUNTEER_CHECK_TICKET,
                TestSupport.json("eventId", eventId, "qrContent", leaderToken),
                login.payload().get("sessionToken").getAsString()).success());

        Message.Response report = env.admin(Command.ADMIN_REPORT_CSV, "eventId", eventId);
        assertTrue(report.success());
        assertEquals(eventId, report.payload().get("eventId").getAsLong());
        assertEquals("Report Event", report.payload().get("eventName").getAsString());
        assertEquals(2, report.payload().get("rowCount").getAsInt());
        String csv = report.payload().get("csv").getAsString();

        // CRLF line endings, no bare LF or CR outside the CRLF pairs.
        assertTrue(csv.endsWith("\r\n"));
        assertFalse(csv.replace("\r\n", "").contains("\n"));
        assertFalse(csv.replace("\r\n", "").contains("\r"));

        String[] lines = csv.split("\r\n", -1);
        assertEquals(4, lines.length, "header + 2 attendee rows + trailing empty element");
        assertEquals("", lines[3]);
        assertEquals(HEADER, lines[0]);

        String[] leader = lines[1].split(",", -1);
        assertEquals(14, leader.length);
        assertEquals(String.valueOf(registration), leader[0]);
        assertEquals("accepted", leader[1]);
        assertEquals("Ahmed Ali", leader[2]);
        assertEquals("01012345678", leader[3]);
        assertEquals("ahmed@example.com", leader[4]);
        assertFalse(leader[5].isBlank());
        assertFalse(leader[6].isBlank());
        assertEquals("'=SUM(A1:A2)", leader[7], "formula note must be prefixed with a quote");
        assertFalse(leader[8].isBlank());
        assertEquals("Ahmed Ali", leader[9]);
        assertEquals("ahmed@example.com", leader[10]);
        assertEquals("yes", leader[11]);
        assertEquals("yes", leader[12]);
        assertFalse(leader[13].isBlank());

        String[] companion = lines[2].split(",", -1);
        assertEquals(14, companion.length);
        assertEquals(String.valueOf(registration), companion[0]);
        assertEquals("accepted", companion[1]);
        assertEquals("Mona Hassan", companion[9]);
        assertEquals("mona@example.com", companion[10]);
        assertEquals("no", companion[11]);
        assertEquals("no", companion[12]);
        assertEquals("", companion[13]);
    }

    @Test
    void csvCellNeutralizesFormulasAndEscapesDelimiters() {
        assertEquals("", AdminService.csvCell(null));
        assertEquals("", AdminService.csvCell(""));
        assertEquals("plain", AdminService.csvCell("plain"));
        assertEquals("'=1+1", AdminService.csvCell("=1+1"));
        assertEquals("'+cmd|' /C calc'!A0", AdminService.csvCell("+cmd|' /C calc'!A0"));
        assertEquals("'-2", AdminService.csvCell("-2"));
        assertEquals("'@SUM(A1)", AdminService.csvCell("@SUM(A1)"));
        assertEquals("'\tX", AdminService.csvCell("\tX"));
        assertEquals("\"'\rX\"", AdminService.csvCell("\rX"));
        assertEquals(" =x", AdminService.csvCell(" =x"), "only leading formula characters are neutralized");
        assertEquals("\"a,b\"", AdminService.csvCell("a,b"));
        assertEquals("\"he said \"\"hi\"\"\"", AdminService.csvCell("he said \"hi\""));
        assertEquals("\"line\nbreak\"", AdminService.csvCell("line\nbreak"));
        assertEquals("\"'=a,b\"", AdminService.csvCell("=a,b"));
    }

    @Test
    void csvReportListsRegistrationsWithoutAttendeesAndFreeEvents() throws Exception {
        Env env = env(new EmailSender.Disabled());
        long eventId = TestSupport.createPublishedFreeEvent(env.services(), env.token(), "Free Event", 20);
        long registration = env.services().registration().register(
                TestSupport.freeRegistrationPayloadFor(eventId, "Omar Ali", "01111111111", "omar@example.com"),
                "203.0.113.8");
        String csv = env.admin(Command.ADMIN_REPORT_CSV, "eventId", eventId).payload().get("csv").getAsString();
        assertTrue(csv.contains("Omar Ali"));
        assertTrue(csv.contains(",pending,"));
        // Free registration without proof: proof endpoint reports it as unavailable.
        Message.Response proof = env.admin(Command.ADMIN_GET_PAYMENT_PROOF, "eventId", eventId,
                "registrationId", registration);
        assertEquals(ResponseCode.NOT_FOUND, proof.code());
        assertEquals("Payment proof not available", proof.message());
    }

    // ------------------------------------------------------------------
    // attendees, registrations, volunteers
    // ------------------------------------------------------------------

    @Test
    void attendeeDirectoryIsSearchableAndReportsTicketAvailability() throws Exception {
        Env env = env(new EmailSender.Disabled());
        long eventId = TestSupport.createPublishedEvent(env.services(), env.token(), "Directory Event", 20, 100);
        long accepted = env.register(eventId, "Ahmed Ali", "ahmed@example.com",
                TestSupport.companion("Mona Hassan", "mona@example.com"));
        long pending = env.register(eventId, "Sara Ali", "sara@example.com");
        Path database = env.services().config().database;

        JsonObject all = env.admin(Command.ADMIN_LIST_ATTENDEES, "eventId", eventId).payload();
        assertEquals(eventId, all.get("eventId").getAsLong());
        assertEquals(3, all.getAsJsonArray("attendees").size());
        JsonObject first = all.getAsJsonArray("attendees").get(0).getAsJsonObject();
        for (String field : List.of("attendeeId", "registrationId", "name", "email", "leader",
                "registrationStatus", "used", "usedAt", "ticketAvailable")) {
            assertTrue(first.has(field), "missing attendee field " + field);
        }

        JsonObject mona = env.admin(Command.ADMIN_LIST_ATTENDEES, "eventId", eventId, "query", "mona").payload();
        assertEquals(1, mona.getAsJsonArray("attendees").size());
        JsonObject monaRow = mona.getAsJsonArray("attendees").get(0).getAsJsonObject();
        assertEquals("Mona Hassan", monaRow.get("name").getAsString());
        assertEquals("mona@example.com", monaRow.get("email").getAsString());
        assertFalse(monaRow.get("leader").getAsBoolean());
        assertEquals("pending", monaRow.get("registrationStatus").getAsString());
        assertFalse(monaRow.get("ticketAvailable").getAsBoolean(), "pending registrations have no ticket");
        assertFalse(monaRow.get("used").getAsBoolean());
        assertTrue(monaRow.get("usedAt").isJsonNull());

        JsonObject sarah = env.admin(Command.ADMIN_LIST_ATTENDEES, "eventId", eventId, "query", "sara").payload();
        assertEquals(1, sarah.getAsJsonArray("attendees").size());
        assertEquals(pending, sarah.getAsJsonArray("attendees").get(0).getAsJsonObject().get("registrationId").getAsLong());
        assertFalse(sarah.getAsJsonArray("attendees").get(0).getAsJsonObject().get("ticketAvailable").getAsBoolean());

        assertTrue(env.admin(Command.ADMIN_DECIDE, "eventId", eventId, "registrationId", accepted,
                "action", "accept").success());
        JsonObject afterAccept = env.admin(Command.ADMIN_LIST_ATTENDEES, "eventId", eventId, "query", "ahmed").payload();
        JsonObject ahmed = afterAccept.getAsJsonArray("attendees").get(0).getAsJsonObject();
        assertEquals("accepted", ahmed.get("registrationStatus").getAsString());
        assertTrue(ahmed.get("leader").getAsBoolean());
        assertTrue(ahmed.get("ticketAvailable").getAsBoolean());

        // Check in the leader; the attendee list reflects usage.
        String token = attendeeToken(database, accepted, 0);
        Message.Response added = env.admin(Command.ADMIN_ADD_VOLUNTEER, "name", "Directory Volunteer",
                "eventId", eventId);
        Message.Response login = TestSupport.call(env.services().router(), Command.VOLUNTEER_LOGIN,
                TestSupport.json("token", added.payload().get("token").getAsString()), null);
        assertTrue(TestSupport.call(env.services().router(), Command.VOLUNTEER_CHECK_TICKET,
                TestSupport.json("eventId", eventId, "qrContent", token),
                login.payload().get("sessionToken").getAsString()).success());
        JsonObject used = env.admin(Command.ADMIN_LIST_ATTENDEES, "eventId", eventId, "query", "ahmed").payload()
                .getAsJsonArray("attendees").get(0).getAsJsonObject();
        assertTrue(used.get("used").getAsBoolean());
        assertFalse(used.get("usedAt").isJsonNull());
        assertFalse(used.get("usedAt").getAsString().isBlank());

        // Companion stays unused and a different event is not searched.
        JsonObject companion = env.admin(Command.ADMIN_LIST_ATTENDEES, "eventId", eventId, "query", "mona").payload()
                .getAsJsonArray("attendees").get(0).getAsJsonObject();
        assertFalse(companion.get("used").getAsBoolean());
        long otherEvent = TestSupport.createPublishedEvent(env.services(), env.token(), "Other Event", 20, 0);
        env.register(otherEvent, "Khaled Other", "khaled@example.com");
        assertEquals(0, env.admin(Command.ADMIN_LIST_ATTENDEES, "eventId", eventId, "query", "khaled")
                .payload().getAsJsonArray("attendees").size());
    }

    @Test
    void registrationListFiltersByStatusAndQuery() throws Exception {
        Env env = env(new EmailSender.Disabled());
        long eventId = TestSupport.createPublishedEvent(env.services(), env.token(), "Filter Event", 20, 100);
        long accepted = env.register(eventId, "Mona Accepted", "mona@example.com");
        long rejected = env.register(eventId, "Sara Rejected", "sara@example.com");
        long pending = env.register(eventId, "Ahmed Pending", "ahmed@example.com",
                TestSupport.companion("Omar Companion", "omar@example.com"));
        assertTrue(env.admin(Command.ADMIN_DECIDE, "eventId", eventId, "registrationId", accepted,
                "action", "accept", "note", "ok").success());
        assertTrue(env.admin(Command.ADMIN_DECIDE, "eventId", eventId, "registrationId", rejected,
                "action", "reject", "note", "no proof").success());

        JsonObject pendingList = env.admin(Command.ADMIN_LIST_REGISTRATIONS, "eventId", eventId).payload();
        assertEquals(100.0, pendingList.get("price").getAsDouble());
        assertEquals("EGP", pendingList.get("currency").getAsString());
        JsonObject counts = pendingList.getAsJsonObject("counts");
        assertEquals(1, counts.get("pending").getAsInt());
        assertEquals(1, counts.get("accepted").getAsInt());
        assertEquals(1, counts.get("rejected").getAsInt());
        assertEquals(1, pendingList.getAsJsonArray("rows").size());
        JsonObject pendingRow = pendingList.getAsJsonArray("rows").get(0).getAsJsonObject();
        assertEquals(pending, pendingRow.get("id").getAsLong());
        assertEquals("Ahmed Pending", pendingRow.get("name").getAsString());
        assertTrue(pendingRow.get("paymentProofAvailable").getAsBoolean());
        assertEquals(2, pendingRow.getAsJsonArray("attendees").size());
        JsonObject leader = pendingRow.getAsJsonArray("attendees").get(0).getAsJsonObject();
        assertTrue(leader.get("leader").getAsBoolean());
        assertTrue(leader.has("emailSent"));
        assertFalse(leader.get("used").getAsBoolean());

        JsonObject acceptedList = env.admin(Command.ADMIN_LIST_REGISTRATIONS, "eventId", eventId,
                "status", "accepted").payload();
        assertEquals(1, acceptedList.getAsJsonArray("rows").size());
        assertEquals(accepted, acceptedList.getAsJsonArray("rows").get(0).getAsJsonObject().get("id").getAsLong());
        assertEquals("ok", acceptedList.getAsJsonArray("rows").get(0).getAsJsonObject().get("note").getAsString());

        JsonObject rejectedList = env.admin(Command.ADMIN_LIST_REGISTRATIONS, "eventId", eventId,
                "status", "rejected").payload();
        assertEquals(1, rejectedList.getAsJsonArray("rows").size());
        assertEquals(rejected, rejectedList.getAsJsonArray("rows").get(0).getAsJsonObject().get("id").getAsLong());

        JsonObject searched = env.admin(Command.ADMIN_LIST_REGISTRATIONS, "eventId", eventId,
                "status", "pending", "query", "omar").payload();
        assertEquals(1, searched.getAsJsonArray("rows").size(), "query matches companion names too");
        assertEquals(0, env.admin(Command.ADMIN_LIST_REGISTRATIONS, "eventId", eventId,
                "status", "accepted", "query", "ahmed").payload().getAsJsonArray("rows").size());
        assertEquals(0, env.admin(Command.ADMIN_LIST_REGISTRATIONS, "eventId", eventId,
                "query", "zzz").payload().getAsJsonArray("rows").size());

        Message.Response badStatus = env.admin(Command.ADMIN_LIST_REGISTRATIONS, "eventId", eventId, "status", "ALL");
        assertEquals(ResponseCode.VALIDATION_ERROR, badStatus.code());
    }

    @Test
    void volunteerAssignmentLifecycleIsIdempotentAndValidated() throws Exception {
        Env env = env(new EmailSender.Disabled());
        long eventA = TestSupport.createPublishedEvent(env.services(), env.token(), "Assignment A", 20, 0);
        long eventB = TestSupport.createPublishedEvent(env.services(), env.token(), "Assignment B", 20, 0);

        Message.Response added = env.admin(Command.ADMIN_ADD_VOLUNTEER, "name", "Floating Volunteer");
        assertTrue(added.success());
        long volunteerId = added.payload().get("id").getAsLong();
        assertTrue(added.payload().get("active").getAsBoolean());
        assertEquals(0, added.payload().getAsJsonArray("events").size());

        Message.Response assignA = env.admin(Command.ADMIN_ASSIGN_VOLUNTEER,
                "volunteerId", volunteerId, "eventId", eventA);
        assertTrue(assignA.success());
        assertTrue(assignA.payload().get("assigned").getAsBoolean());
        assertTrue(env.admin(Command.ADMIN_ASSIGN_VOLUNTEER, "volunteerId", volunteerId, "eventId", eventA).success());
        assertTrue(env.admin(Command.ADMIN_ASSIGN_VOLUNTEER, "volunteerId", volunteerId, "eventId", eventB).success());

        JsonObject volunteer = findVolunteer(env, volunteerId);
        JsonArray events = volunteer.getAsJsonArray("events");
        assertEquals(2, events.size(), "duplicate assignment must be idempotent");
        assertEquals(eventA, events.get(0).getAsJsonObject().get("id").getAsLong());
        assertEquals("Assignment A", events.get(0).getAsJsonObject().get("name").getAsString());
        assertEquals("PUBLISHED", events.get(0).getAsJsonObject().get("status").getAsString());

        Message.Response unassignA = env.admin(Command.ADMIN_UNASSIGN_VOLUNTEER,
                "volunteerId", volunteerId, "eventId", eventA);
        assertTrue(unassignA.success());
        assertFalse(unassignA.payload().get("assigned").getAsBoolean());
        assertTrue(unassignA.payload().get("removed").getAsBoolean());
        Message.Response unassignAgain = env.admin(Command.ADMIN_UNASSIGN_VOLUNTEER,
                "volunteerId", volunteerId, "eventId", eventA);
        assertTrue(unassignAgain.success());
        assertFalse(unassignAgain.payload().get("removed").getAsBoolean());
        JsonArray remaining = findVolunteer(env, volunteerId).getAsJsonArray("events");
        assertEquals(1, remaining.size());
        assertEquals(eventB, remaining.get(0).getAsJsonObject().get("id").getAsLong());

        // Toggle active.
        Message.Response deactivated = env.admin(Command.ADMIN_TOGGLE_VOLUNTEER, "volunteerId", volunteerId, "active", false);
        assertTrue(deactivated.success());
        assertFalse(deactivated.payload().get("active").getAsBoolean());
        assertFalse(findVolunteer(env, volunteerId).get("active").getAsBoolean());
        assertEquals(ResponseCode.NOT_FOUND, env.admin(Command.ADMIN_TOGGLE_VOLUNTEER,
                "volunteerId", 999_999L, "active", false).code());
        assertEquals(ResponseCode.VALIDATION_ERROR, env.admin(Command.ADMIN_TOGGLE_VOLUNTEER,
                "volunteerId", volunteerId).code());

        // References are validated.
        Message.Response unknownEvent = env.admin(Command.ADMIN_ASSIGN_VOLUNTEER,
                "volunteerId", volunteerId, "eventId", 999_999L);
        assertEquals(ResponseCode.NOT_FOUND, unknownEvent.code());
        assertEquals("Event not found", unknownEvent.message());
        Message.Response unknownVolunteer = env.admin(Command.ADMIN_ASSIGN_VOLUNTEER,
                "volunteerId", 999_999L, "eventId", eventA);
        assertEquals(ResponseCode.NOT_FOUND, unknownVolunteer.code());
        assertEquals("Volunteer not found", unknownVolunteer.message());
        assertEquals(ResponseCode.NOT_FOUND, env.admin(Command.ADMIN_UNASSIGN_VOLUNTEER,
                "volunteerId", 999_999L, "eventId", eventA).code());
        assertEquals(ResponseCode.NOT_FOUND, env.admin(Command.ADMIN_UNASSIGN_VOLUNTEER,
                "volunteerId", volunteerId, "eventId", 999_999L).code());
        assertEquals(ResponseCode.VALIDATION_ERROR, env.admin(Command.ADMIN_ASSIGN_VOLUNTEER,
                "eventId", eventA).code());

        // Adding a volunteer with an event assigns immediately; failure creates nothing.
        Message.Response before = env.admin(Command.ADMIN_LIST_VOLUNTEERS);
        int countBefore = before.payload().getAsJsonArray("volunteers").size();
        Message.Response withEvent = env.admin(Command.ADMIN_ADD_VOLUNTEER, "name", "Assigned Volunteer",
                "eventId", eventB);
        assertTrue(withEvent.success());
        assertEquals(1, withEvent.payload().getAsJsonArray("events").size());
        assertEquals(eventB, withEvent.payload().getAsJsonArray("events").get(0).getAsJsonObject().get("id").getAsLong());
        Message.Response badAdd = env.admin(Command.ADMIN_ADD_VOLUNTEER, "name", "Ghost Volunteer",
                "eventId", 999_999L);
        assertEquals(ResponseCode.NOT_FOUND, badAdd.code());
        assertEquals("Event not found", badAdd.message());
        Message.Response after = env.admin(Command.ADMIN_LIST_VOLUNTEERS);
        assertEquals(countBefore + 1, after.payload().getAsJsonArray("volunteers").size(),
                "a failed add must not leave an unassigned volunteer behind");
    }

    private static JsonObject findVolunteer(Env env, long volunteerId) {
        for (com.google.gson.JsonElement element
                : env.admin(Command.ADMIN_LIST_VOLUNTEERS).payload().getAsJsonArray("volunteers")) {
            JsonObject volunteer = element.getAsJsonObject();
            if (volunteer.get("id").getAsLong() == volunteerId) {
                return volunteer;
            }
        }
        throw new AssertionError("Volunteer " + volunteerId + " not listed");
    }
}
