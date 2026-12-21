package com.qrevent.server;

import com.google.gson.JsonObject;
import com.qrevent.Config;
import com.qrevent.TestSupport;
import com.qrevent.db.Database;
import com.qrevent.db.Repositories;
import com.qrevent.protocol.Codec;
import com.qrevent.protocol.Command;
import com.qrevent.protocol.Message;
import com.qrevent.protocol.ResponseCode;
import com.qrevent.tickets.EmailSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Base64;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end TLS test of the multi-event workflow: two published events, the
 * same participant registering for both, admin review, payment proof, ticket
 * QR, participant self-service lookup, volunteer assignment, check-in,
 * duplicate scan, wrong-event scan, statistics, CSV export, closing and
 * cancelling events.
 */
class ServerIntegrationTest {

    @TempDir
    Path dir;

    @Test
    void fullMultiEventWorkflowOverTls() throws Exception {
        Properties overrides = new Properties();
        overrides.setProperty("server.tcp.port", "0");
        overrides.setProperty("tls.keystore.path",
                resourcePath("/tls/server-keystore.p12").toString());
        overrides.setProperty("tls.keystore.password", TestSupport.KEYSTORE_PASSWORD);
        Config config = TestSupport.config(dir, overrides);
        Database.initialize(config.database);

        TestSupport.Services services = TestSupport.services(config, new EmailSender.Disabled());
        TlsServer server = new TlsServer(config, services.router());
        int port = server.start();
        try (SSLSocket socket = connect(port)) {
            // 1. Public ping and malformed JSON keep the connection usable.
            Message.Response pong = send(socket, Command.PING, new JsonObject(), null);
            assertTrue(pong.success());
            Codec.writeFrame(socket.getOutputStream(), "not json".getBytes(StandardCharsets.UTF_8));
            assertEquals(ResponseCode.PROTOCOL_ERROR, receive(socket).code());

            // 2. Admin signs in and creates: a draft (hidden), paid event A with an image,
            //    and a free event B.
            JsonObject credentials = new JsonObject();
            credentials.addProperty("username", TestSupport.ADMIN_USER);
            credentials.addProperty("password", TestSupport.ADMIN_PASSWORD);
            Message.Response login = send(socket, Command.ADMIN_LOGIN, credentials, null);
            assertTrue(login.success());
            String adminToken = login.payload().get("sessionToken").getAsString();

            JsonObject draftPayload = TestSupport.eventPayload("Secret Draft", 10, 0);
            long draftId = send(socket, Command.CREATE_EVENT, draftPayload, adminToken)
                    .payload().get("eventId").getAsLong();

            JsonObject eventAPayload = TestSupport.eventPayload("Tech Summit", 3, 250);
            eventAPayload.addProperty("imageBase64", Base64.getEncoder().encodeToString(TestSupport.jpegBytes()));
            Message.Response createdA = send(socket, Command.CREATE_EVENT, eventAPayload, adminToken);
            assertTrue(createdA.success());
            long eventA = createdA.payload().get("eventId").getAsLong();
            assertTrue(createdA.payload().get("imageAvailable").getAsBoolean());
            assertEquals("DRAFT", createdA.payload().get("status").getAsString());
            assertTrue(send(socket, Command.PUBLISH_EVENT, TestSupport.json("eventId", eventA), adminToken).success());

            JsonObject eventBPayload = TestSupport.eventPayload("Community Day", 20, 0);
            Message.Response createdB = send(socket, Command.CREATE_EVENT, eventBPayload, adminToken);
            assertTrue(createdB.success());
            long eventB = createdB.payload().get("eventId").getAsLong();
            assertTrue(send(socket, Command.PUBLISH_EVENT, TestSupport.json("eventId", eventB), adminToken).success());

            // 3. Public catalogue: drafts are never shown; A and B are.
            Message.Response catalogue = send(socket, Command.GET_PUBLISHED_EVENTS, new JsonObject(), null);
            assertTrue(catalogue.success());
            assertEquals(2, catalogue.payload().getAsJsonArray("events").size());
            for (var element : catalogue.payload().getAsJsonArray("events")) {
                JsonObject event = element.getAsJsonObject();
                assertFalse(event.get("id").getAsLong() == draftId);
                assertFalse(event.has("imagePath"));
                assertFalse(event.has("updatedAt"));
            }

            JsonObject detailsRequest = TestSupport.json("eventId", eventA);
            Message.Response details = send(socket, Command.GET_EVENT_DETAILS, detailsRequest, null);
            assertTrue(details.success());
            assertEquals("REGISTRATION_OPEN",
                    details.payload().getAsJsonObject("event").get("availability").getAsString());
            assertEquals(3, details.payload().getAsJsonObject("event").get("remainingSeats").getAsInt());
            assertTrue(details.payload().getAsJsonObject("event").get("maxCompanions").getAsInt() >= 0);

            Message.Response image = send(socket, Command.GET_EVENT_IMAGE, TestSupport.json("eventId", eventA), null);
            assertTrue(image.success());
            assertTrue(Base64.getDecoder().decode(image.payload().get("data").getAsString()).length > 0);
            assertEquals(ResponseCode.NOT_FOUND,
                    send(socket, Command.GET_EVENT_IMAGE, TestSupport.json("eventId", eventB), null).code());
            assertEquals(ResponseCode.NOT_FOUND,
                    send(socket, Command.GET_EVENT_DETAILS, TestSupport.json("eventId", draftId), null).code());

            // 4. Same email registers for both events: A with a companion (2 seats), B alone.
            JsonObject registerA = TestSupport.registrationPayloadFor(eventA, "Ahmed Ali", "01012345678",
                    "ahmed@example.com", TestSupport.companion("Mona Hassan", "mona@example.com"));
            Message.Response registeredA = send(socket, Command.REGISTER, registerA, null);
            assertTrue(registeredA.success());
            long registrationA = registeredA.payload().get("registrationId").getAsLong();
            assertEquals(eventA, registeredA.payload().get("eventId").getAsLong());

            JsonObject registerB = TestSupport.freeRegistrationPayloadFor(eventB, "Ahmed Ali", "01012345678",
                    "ahmed@example.com");
            Message.Response registeredB = send(socket, Command.REGISTER, registerB, null);
            assertTrue(registeredB.success());
            long registrationB = registeredB.payload().get("registrationId").getAsLong();

            // Duplicate active email inside event A is rejected.
            JsonObject duplicateA = TestSupport.registrationPayloadFor(eventA, "Other Person", "01098765432",
                    "MONA@example.com");
            assertEquals(ResponseCode.CONFLICT, send(socket, Command.REGISTER, duplicateA, null).code());
            // Event A now has 1 seat left; a party of 2 no longer fits.
            JsonObject tooBig = TestSupport.registrationPayloadFor(eventA, "Omar Ali", "01234567890",
                    "omar@example.com", TestSupport.companion("Sara Ali", "sara@example.com"));
            assertEquals(ResponseCode.CAPACITY_FULL, send(socket, Command.REGISTER, tooBig, null).code());

            // 5. Admin reviews event A: list, proof, accept, attendees, QR, CSV, statistics.
            JsonObject listA = TestSupport.json("eventId", eventA, "status", "pending");
            Message.Response pendingA = send(socket, Command.ADMIN_LIST_REGISTRATIONS, listA, adminToken);
            assertEquals(1, pendingA.payload().getAsJsonArray("rows").size());
            JsonObject proofRequest = TestSupport.json("eventId", eventA, "registrationId", registrationA);
            assertTrue(send(socket, Command.ADMIN_GET_PAYMENT_PROOF, proofRequest, adminToken).success());
            Message.Response decisionA = send(socket, Command.ADMIN_DECIDE,
                    TestSupport.json("eventId", eventA, "registrationId", registrationA, "action", "accept"),
                    adminToken);
            assertTrue(decisionA.success());
            send(socket, Command.ADMIN_DECIDE,
                    TestSupport.json("eventId", eventB, "registrationId", registrationB, "action", "accept"),
                    adminToken);

            Message.Response attendeesA = send(socket, Command.ADMIN_LIST_ATTENDEES,
                    TestSupport.json("eventId", eventA), adminToken);
            assertEquals(2, attendeesA.payload().getAsJsonArray("attendees").size());

            List<Repositories.AttendeeRow> attendeesOfA;
            List<Repositories.AttendeeRow> attendeesOfB;
            try (var connection = Database.openExisting(config.database)) {
                attendeesOfA = Repositories.Attendees.findByRegistration(connection, registrationA);
                attendeesOfB = Repositories.Attendees.findByRegistration(connection, registrationB);
            }
            long leaderA = attendeesOfA.stream().filter(Repositories.AttendeeRow::leader).findFirst().orElseThrow().id();
            String tokenLeaderA = attendeesOfA.stream().filter(Repositories.AttendeeRow::leader).findFirst().orElseThrow().token();
            String tokenB = attendeesOfB.get(0).token();

            Message.Response qr = send(socket, Command.ADMIN_GET_TICKET_QR,
                    TestSupport.json("eventId", eventA, "attendeeId", leaderA), adminToken);
            assertTrue(qr.success());
            assertEquals("image/png", qr.payload().get("mimeType").getAsString());

            Message.Response csv = send(socket, Command.ADMIN_REPORT_CSV, TestSupport.json("eventId", eventA), adminToken);
            assertTrue(csv.success());
            String csvText = csv.payload().get("csv").getAsString();
            assertTrue(csvText.contains("registration_id,registration_status"));
            assertTrue(csvText.contains("Ahmed Ali"));
            assertTrue(csvText.contains("Mona Hassan"));
            assertEquals(2, csv.payload().get("rowCount").getAsInt());

            // 6. Participant self-service: wrong email does not leak; right email sees status and QR.
            JsonObject statusLookup = TestSupport.json("registrationId", registrationA, "email", "ahmed@example.com");
            JsonObject wrongLookup = TestSupport.json("registrationId", registrationA, "email", "mona@example.com");
            assertEquals(ResponseCode.NOT_FOUND,
                    send(socket, Command.GET_REGISTRATION_STATUS, wrongLookup, null).code());
            Message.Response status = send(socket, Command.GET_REGISTRATION_STATUS, statusLookup, null);
            assertTrue(status.success());
            assertEquals("accepted", status.payload().get("status").getAsString());
            assertEquals("Tech Summit", status.payload().get("eventName").getAsString());
            assertEquals(2, status.payload().getAsJsonArray("attendees").size());
            assertFalse(status.toString().contains(tokenLeaderA), "self-service status never exposes ticket tokens");

            Message.Response myQr = send(socket, Command.GET_MY_TICKET_QR,
                    TestSupport.json("registrationId", registrationA, "attendeeId", leaderA,
                            "email", "ahmed@example.com"), null);
            assertTrue(myQr.success());
            assertEquals("VALID", myQr.payload().get("ticketStatus").getAsString());
            assertEquals("image/png", myQr.payload().get("mimeType").getAsString());
            assertEquals(ResponseCode.NOT_FOUND,
                    send(socket, Command.GET_MY_TICKET_QR, TestSupport.json("registrationId", registrationA,
                            "attendeeId", leaderA, "email", "mona@example.com"), null).code());

            // 7. Volunteer assigned only to event A.
            JsonObject addVolunteer = TestSupport.json("name", "Volunteer One", "eventId", eventA);
            Message.Response volunteer = send(socket, Command.ADMIN_ADD_VOLUNTEER, addVolunteer, adminToken);
            String volunteerLink = volunteer.payload().get("token").getAsString();
            String volunteerName = volunteer.payload().get("name").getAsString();
            String volunteerToken = send(socket, Command.VOLUNTEER_LOGIN,
                    TestSupport.json("token", volunteerLink), null).payload().get("sessionToken").getAsString();
            Message.Response volunteerEvents = send(socket, Command.VOLUNTEER_EVENTS, new JsonObject(), volunteerToken);
            assertEquals(1, volunteerEvents.payload().getAsJsonArray("events").size());
            assertEquals(eventA, volunteerEvents.payload().getAsJsonArray("events").get(0)
                    .getAsJsonObject().get("id").getAsLong());

            // 8. Check-in outcomes.
            JsonObject scanA = TestSupport.json("eventId", eventA, "qrContent", "QREVENT:TICKET:" + tokenLeaderA);
            Message.Response checkedIn = send(socket, Command.VOLUNTEER_CHECK_TICKET, scanA, volunteerToken);
            assertTrue(checkedIn.success());
            assertEquals("VALID", checkedIn.payload().get("outcome").getAsString());
            assertEquals(leaderA, checkedIn.payload().get("attendeeId").getAsLong());
            assertEquals("Ahmed Ali", checkedIn.payload().get("name").getAsString());

            Message.Response secondScan = send(socket, Command.VOLUNTEER_CHECK_TICKET, scanA, volunteerToken);
            assertEquals(ResponseCode.CONFLICT, secondScan.code());
            assertEquals("Ticket already used", secondScan.message());

            JsonObject scanBAtA = TestSupport.json("eventId", eventA, "qrContent", "QREVENT:TICKET:" + tokenB);
            Message.Response wrongEvent = send(socket, Command.VOLUNTEER_CHECK_TICKET, scanBAtA, volunteerToken);
            assertEquals(ResponseCode.CONFLICT, wrongEvent.code());
            assertTrue(wrongEvent.message().startsWith("Wrong event"));

            JsonObject scanBAtB = TestSupport.json("eventId", eventB, "qrContent", "QREVENT:TICKET:" + tokenB);
            Message.Response unassigned = send(socket, Command.VOLUNTEER_CHECK_TICKET, scanBAtB, volunteerToken);
            assertEquals(ResponseCode.FORBIDDEN, unassigned.code());
            assertEquals("Volunteer is not authorized for this event", unassigned.message());

            Message.Response garbage = send(socket, Command.VOLUNTEER_CHECK_TICKET,
                    TestSupport.json("eventId", eventA, "qrContent", "not-a-ticket"), volunteerToken);
            assertEquals(ResponseCode.NOT_FOUND, garbage.code());

            Message.Response lookup = send(socket, Command.VOLUNTEER_LOOKUP,
                    TestSupport.json("eventId", eventA, "query", "Mona"), volunteerToken);
            assertTrue(lookup.success());
            assertEquals(1, lookup.payload().getAsJsonArray("results").size());
            assertEquals(ResponseCode.FORBIDDEN, send(socket, Command.VOLUNTEER_LOOKUP,
                    TestSupport.json("eventId", eventB, "query", "Ahmed"), volunteerToken).code());

            // 9. Statistics reflect the check-in.
            Message.Response stats = send(socket, Command.GET_EVENT_STATISTICS, TestSupport.json("eventId", eventA), adminToken);
            assertTrue(stats.success());
            assertEquals(2, stats.payload().get("reservedSeats").getAsInt());
            assertEquals(1, stats.payload().get("remainingCapacity").getAsInt());
            assertEquals(2, stats.payload().get("approvedAttendees").getAsInt());
            assertEquals(1, stats.payload().get("checkedInAttendees").getAsInt());
            assertEquals(50.0, stats.payload().get("attendancePercentage").getAsDouble());

            // 10. Closing event A stops registration; cancelling event B stops check-in.
            assertTrue(send(socket, Command.CLOSE_EVENT_REGISTRATION, TestSupport.json("eventId", eventA), adminToken).success());
            assertEquals(ResponseCode.CONFLICT, send(socket, Command.REGISTER,
                    TestSupport.freeRegistrationPayloadFor(eventA, "Late Person", "01111111111", "late@example.com"), null).code());
            assertTrue(send(socket, Command.CANCEL_EVENT, TestSupport.json("eventId", eventB), adminToken).success());
            assertEquals(ResponseCode.CONFLICT, send(socket, Command.REGISTER,
                    TestSupport.freeRegistrationPayloadFor(eventB, "Late Person", "01111111111", "late@example.com"), null).code());
            assertTrue(send(socket, Command.ADMIN_ASSIGN_VOLUNTEER,
                    TestSupport.json("volunteerId", volunteer.payload().get("id").getAsLong(), "eventId", eventB),
                    adminToken).success());
            Message.Response cancelledScan = send(socket, Command.VOLUNTEER_CHECK_TICKET, scanBAtB, volunteerToken);
            assertEquals(ResponseCode.CONFLICT, cancelledScan.code());
            assertEquals("Event is cancelled", cancelledScan.message());

            // 11. Admin dashboard lists all events, including the draft.
            Message.Response adminEvents = send(socket, Command.GET_ADMIN_EVENTS, new JsonObject(), adminToken);
            assertTrue(adminEvents.success());
            assertEquals(3, adminEvents.payload().getAsJsonArray("events").size());
            assertEquals(3, adminEvents.payload().getAsJsonObject("dashboard").get("totalEvents").getAsInt());
            assertEquals(volunteerName, "Volunteer One");
        } finally {
            server.shutdown();
        }
    }

    private SSLSocket connect(int port) throws Exception {
        KeyStore trustStore = KeyStore.getInstance("PKCS12");
        try (InputStream input = getClass().getResourceAsStream("/tls/client-truststore.p12")) {
            assertNotNull(input);
            trustStore.load(input, TestSupport.KEYSTORE_PASSWORD.toCharArray());
        }
        TrustManagerFactory trustManagers =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagers.init(trustStore);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trustManagers.getTrustManagers(), null);

        SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket();
        socket.setEnabledProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
        SSLParameters parameters = socket.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        socket.setSSLParameters(parameters);
        socket.setSoTimeout(5000);
        socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
        socket.startHandshake();
        return socket;
    }

    private static Message.Response send(SSLSocket socket, Command command,
                                         JsonObject payload, String token) throws Exception {
        Message.Request request = new Message.Request(1, "req-" + command,
                command, token, payload == null ? new JsonObject() : payload);
        Codec.writeFrame(socket.getOutputStream(),
                Codec.toJson(request).getBytes(StandardCharsets.UTF_8));
        return receive(socket);
    }

    private static Message.Response receive(SSLSocket socket) throws Exception {
        byte[] frame = Codec.readFrame(socket.getInputStream());
        return Codec.fromJson(new String(frame, StandardCharsets.UTF_8), Message.Response.class);
    }

    private Path resourcePath(String resource) throws Exception {
        try (InputStream input = getClass().getResourceAsStream(resource)) {
            assertNotNull(input);
            Path path = dir.resolve(resource.substring(resource.lastIndexOf('/') + 1));
            java.nio.file.Files.copy(input, path);
            return path;
        }
    }
}
