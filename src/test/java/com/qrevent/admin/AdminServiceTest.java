package com.qrevent.admin;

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
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdminServiceTest {

    @TempDir
    Path dir;

    private static final class RecordingEmail implements EmailSender {
        final List<String> recipients = new ArrayList<>();
        final List<String> events = new ArrayList<>();

        @Override
        public void sendTicket(String eventName, String to, String attendeeName, byte[] ticketPng) {
            events.add(eventName);
            recipients.add(to);
        }
    }

    @Test
    void reviewsRegistrationsAndSendsTicketsOnAcceptance() throws Exception {
        RecordingEmail email = new RecordingEmail();
        TestSupport.Services services = TestSupport.services(TestSupport.initializedConfig(dir), email);
        String token = TestSupport.adminLogin(services.router());
        long eventId = TestSupport.createPublishedEvent(services, token, "Tech Summit", 50, 150);
        services.registration().register(
                TestSupport.registrationPayloadFor(eventId, "Ahmed Ali", "01012345678", "ahmed@example.com"),
                "203.0.113.5");

        JsonObject listPayload = new JsonObject();
        listPayload.addProperty("eventId", eventId);
        listPayload.addProperty("status", "pending");
        Message.Response list = TestSupport.call(services.router(), Command.ADMIN_LIST_REGISTRATIONS,
                listPayload, token);
        assertTrue(list.success());
        assertEquals(1, list.payload().getAsJsonArray("rows").size());
        assertEquals(1, list.payload().getAsJsonObject("counts").get("pending").getAsInt());
        assertEquals("Tech Summit", list.payload().get("eventName").getAsString());
        long registrationId = list.payload().getAsJsonArray("rows").get(0)
                .getAsJsonObject().get("id").getAsLong();

        JsonObject proofPayload = new JsonObject();
        proofPayload.addProperty("eventId", eventId);
        proofPayload.addProperty("registrationId", registrationId);
        Message.Response proof = TestSupport.call(services.router(), Command.ADMIN_GET_PAYMENT_PROOF,
                proofPayload, token);
        assertTrue(proof.success());
        assertTrue(Base64.getDecoder().decode(proof.payload().get("data").getAsString()).length > 0);

        JsonObject decision = new JsonObject();
        decision.addProperty("eventId", eventId);
        decision.addProperty("registrationId", registrationId);
        decision.addProperty("action", "accept");
        decision.addProperty("note", "paid");
        Message.Response decided = TestSupport.call(services.router(), Command.ADMIN_DECIDE,
                decision, token);
        assertTrue(decided.success());
        assertEquals("accepted", decided.payload().get("status").getAsString());
        assertEquals(List.of("ahmed@example.com"), email.recipients);
        assertEquals(List.of("Tech Summit"), email.events);

        try (Connection connection = Database.openExisting(services.config().database)) {
            Repositories.AttendeeRow attendee =
                    Repositories.Attendees.findByRegistration(connection, registrationId).get(0);
            assertTrue(attendee.emailSent());

            JsonObject qrPayload = new JsonObject();
            qrPayload.addProperty("eventId", eventId);
            qrPayload.addProperty("attendeeId", attendee.id());
            Message.Response qr = TestSupport.call(services.router(), Command.ADMIN_GET_TICKET_QR,
                    qrPayload, token);
            assertTrue(qr.success());
            assertEquals("image/png", qr.payload().get("mimeType").getAsString());
            assertEquals("VALID", qr.payload().get("ticketStatus").getAsString());

            Message.Response resent = TestSupport.call(services.router(), Command.ADMIN_RESEND_TICKET,
                    qrPayload, token);
            assertTrue(resent.success());
            assertTrue(resent.payload().get("sent").getAsBoolean());
        }
        assertEquals(2, email.recipients.size());
    }

    @Test
    void requiresASessionAndValidCredentials() throws Exception {
        TestSupport.Services services = TestSupport.services(TestSupport.initializedConfig(dir),
                new EmailSender.Disabled());

        Message.Response unauthorized = TestSupport.call(services.router(),
                Command.ADMIN_LIST_REGISTRATIONS, new JsonObject(), null);
        assertEquals(ResponseCode.UNAUTHORIZED, unauthorized.code());

        JsonObject badCredentials = new JsonObject();
        badCredentials.addProperty("username", TestSupport.ADMIN_USER);
        badCredentials.addProperty("password", "wrong");
        assertEquals(ResponseCode.UNAUTHORIZED,
                TestSupport.call(services.router(), Command.ADMIN_LOGIN, badCredentials, null).code());

        String token = TestSupport.adminLogin(services.router());
        JsonObject logout = TestSupport.call(services.router(), Command.LOGOUT, new JsonObject(), token).payload();
        assertTrue(logout.get("loggedOut").getAsBoolean());
        assertEquals(ResponseCode.UNAUTHORIZED,
                TestSupport.call(services.router(), Command.ADMIN_LIST_REGISTRATIONS,
                        new JsonObject(), token).code());
    }

    @Test
    void adminEventCommandsRequireAnAdminSession() throws Exception {
        TestSupport.Services services = TestSupport.services(TestSupport.initializedConfig(dir),
                new EmailSender.Disabled());
        for (Command command : List.of(Command.CREATE_EVENT, Command.UPDATE_EVENT, Command.PUBLISH_EVENT,
                Command.CLOSE_EVENT_REGISTRATION, Command.CANCEL_EVENT, Command.GET_ADMIN_EVENTS,
                Command.GET_EVENT_STATISTICS, Command.ADMIN_LIST_ATTENDEES, Command.ADMIN_REPORT_CSV,
                Command.ADMIN_ASSIGN_VOLUNTEER, Command.ADMIN_UNASSIGN_VOLUNTEER)) {
            Message.Response response = TestSupport.call(services.router(), command, new JsonObject(), null);
            assertEquals(ResponseCode.UNAUTHORIZED, response.code(), command.name());
            Message.Response bogus = TestSupport.call(services.router(), command, new JsonObject(), "bogus-token");
            assertEquals(ResponseCode.UNAUTHORIZED, bogus.code(), command.name());
        }
    }

    @Test
    void managesVolunteersAndAssignments() throws Exception {
        TestSupport.Services services = TestSupport.services(TestSupport.initializedConfig(dir),
                new EmailSender.Disabled());
        String token = TestSupport.adminLogin(services.router());
        long eventId = TestSupport.createPublishedEvent(services, token, "Opening Night", 30, 0);

        JsonObject add = new JsonObject();
        add.addProperty("name", "Volunteer One");
        add.addProperty("eventId", eventId);
        Message.Response added = TestSupport.call(services.router(), Command.ADMIN_ADD_VOLUNTEER,
                add, token);
        assertTrue(added.success());
        long volunteerId = added.payload().get("id").getAsLong();
        String volunteerToken = added.payload().get("token").getAsString();
        assertFalse(volunteerToken.isBlank());
        assertEquals(1, added.payload().getAsJsonArray("events").size());

        Message.Response listed = TestSupport.call(services.router(), Command.ADMIN_LIST_VOLUNTEERS,
                new JsonObject(), token);
        assertEquals(1, listed.payload().getAsJsonArray("volunteers").size());
        JsonObject volunteer = listed.payload().getAsJsonArray("volunteers").get(0).getAsJsonObject();
        assertEquals(1, volunteer.getAsJsonArray("events").size());
        assertEquals("Opening Night",
                volunteer.getAsJsonArray("events").get(0).getAsJsonObject().get("name").getAsString());

        JsonObject unassign = new JsonObject();
        unassign.addProperty("volunteerId", volunteerId);
        unassign.addProperty("eventId", eventId);
        Message.Response removed = TestSupport.call(services.router(), Command.ADMIN_UNASSIGN_VOLUNTEER,
                unassign, token);
        assertTrue(removed.success());
        assertFalse(removed.payload().get("assigned").getAsBoolean());
        assertTrue(removed.payload().get("removed").getAsBoolean());

        JsonObject assign = new JsonObject();
        assign.addProperty("volunteerId", volunteerId);
        assign.addProperty("eventId", eventId);
        assertTrue(TestSupport.call(services.router(), Command.ADMIN_ASSIGN_VOLUNTEER, assign, token).success());

        // Assigning to an unknown event or unknown volunteer fails cleanly.
        JsonObject badEvent = new JsonObject();
        badEvent.addProperty("volunteerId", volunteerId);
        badEvent.addProperty("eventId", 9999);
        assertEquals(ResponseCode.NOT_FOUND,
                TestSupport.call(services.router(), Command.ADMIN_ASSIGN_VOLUNTEER, badEvent, token).code());

        JsonObject toggle = new JsonObject();
        toggle.addProperty("volunteerId", volunteerId);
        toggle.addProperty("active", false);
        Message.Response toggled = TestSupport.call(services.router(), Command.ADMIN_TOGGLE_VOLUNTEER,
                toggle, token);
        assertTrue(toggled.success());
        assertFalse(toggled.payload().get("active").getAsBoolean());
    }
}
