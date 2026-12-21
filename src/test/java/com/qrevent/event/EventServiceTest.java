package com.qrevent.event;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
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
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EventServiceTest {

    @TempDir
    Path dir;

    private TestSupport.Services services;
    private String adminToken;

    @BeforeEach
    void setUp() throws Exception {
        services = TestSupport.services(TestSupport.initializedConfig(dir), new EmailSender.Disabled());
        adminToken = TestSupport.adminLogin(services.router());
    }

    private Message.Response admin(Command command, JsonObject payload) {
        return TestSupport.call(services.router(), command, payload, adminToken);
    }

    private Message.Response publicCall(Command command, JsonObject payload) {
        return TestSupport.call(services.router(), command, payload, null);
    }

    private JsonObject adminEvent(long eventId) {
        Message.Response response = admin(Command.GET_ADMIN_EVENTS, new JsonObject());
        assertTrue(response.success());
        for (var element : response.payload().getAsJsonArray("events")) {
            JsonObject event = element.getAsJsonObject();
            if (event.get("id").getAsLong() == eventId) {
                return event;
            }
        }
        throw new AssertionError("Event " + eventId + " not found in admin list");
    }

    private void sql(String statement) throws Exception {
        try (Connection connection = Database.openExisting(services.config().database);
             Statement s = connection.createStatement()) {
            s.executeUpdate(statement);
        }
    }

    // ------------------------------------------------------------------
    // public catalogue and visibility
    // ------------------------------------------------------------------

    @Test
    void draftEventsAreHiddenFromThePublicCatalogueButVisibleToAdmin() {
        JsonObject payload = TestSupport.eventPayload("Hidden Draft", 40, 0);
        payload.addProperty("imageBase64", Base64.getEncoder().encodeToString(TestSupport.jpegBytes()));
        long draftId = TestSupport.createDraftEvent(services, adminToken, payload);

        Message.Response catalogue = publicCall(Command.GET_PUBLISHED_EVENTS, new JsonObject());
        assertTrue(catalogue.success());
        assertEquals(0, catalogue.payload().getAsJsonArray("events").size());
        assertEquals(2, catalogue.payload().get("maxCompanions").getAsInt());

        assertEquals(ResponseCode.NOT_FOUND,
                publicCall(Command.GET_EVENT_DETAILS, TestSupport.json("eventId", draftId)).code());
        assertEquals(ResponseCode.NOT_FOUND,
                publicCall(Command.GET_EVENT_IMAGE, TestSupport.json("eventId", draftId)).code());

        Message.Response adminList = admin(Command.GET_ADMIN_EVENTS, new JsonObject());
        JsonArray events = adminList.payload().getAsJsonArray("events");
        assertEquals(1, events.size());
        JsonObject draft = events.get(0).getAsJsonObject();
        assertEquals("DRAFT", draft.get("status").getAsString());
        assertEquals("DRAFT", draft.get("availability").getAsString());
        assertFalse(draft.get("registrationOpen").getAsBoolean());
        assertTrue(draft.get("imageAvailable").getAsBoolean());
        JsonObject dashboard = adminList.payload().getAsJsonObject("dashboard");
        assertEquals(1, dashboard.get("totalEvents").getAsInt());
        assertEquals(1, dashboard.get("draftEvents").getAsInt());
        assertEquals(0, dashboard.get("publishedEvents").getAsInt());

        assertTrue(admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", draftId)).success());
        JsonObject published = publicCall(Command.GET_PUBLISHED_EVENTS, new JsonObject())
                .payload().getAsJsonArray("events").get(0).getAsJsonObject();
        assertEquals("Hidden Draft", published.get("name").getAsString());
        assertEquals("PUBLISHED", published.get("status").getAsString());
        assertEquals("REGISTRATION_OPEN", published.get("availability").getAsString());
        assertTrue(published.get("registrationOpen").getAsBoolean());
        assertEquals(40, published.get("remainingSeats").getAsInt());
        assertEquals(40, published.get("maxCapacity").getAsInt());
    }

    @Test
    void publicEventJsonExposesOnlyPublicFields() {
        long eventId = TestSupport.createPublishedEvent(services, adminToken, "Public View", 25, 75);
        JsonObject event = publicCall(Command.GET_EVENT_DETAILS, TestSupport.json("eventId", eventId))
                .payload().getAsJsonObject("event");

        for (String expected : List.of("id", "name", "description", "startDatetime", "endDatetime", "location",
                "imageAvailable", "ticketPrice", "currency", "maxCapacity", "remainingSeats",
                "registrationDeadline", "registrationOpens", "paymentRequired", "paymentInstructions",
                "vodafoneCash", "instapay", "status", "availability", "registrationOpen", "maxCompanions")) {
            assertTrue(event.has(expected), "missing public field " + expected);
        }
        assertEquals(75.0, event.get("ticketPrice").getAsDouble());
        assertEquals("EGP", event.get("currency").getAsString());
        assertTrue(event.get("paymentRequired").getAsBoolean());
        for (String hidden : List.of("imagePath", "createdAt", "updatedAt", "reservedSeats", "pendingRegistrations")) {
            assertFalse(event.has(hidden), "admin-only field leaked: " + hidden);
        }
        assertEquals(ResponseCode.VALIDATION_ERROR,
                publicCall(Command.GET_EVENT_DETAILS, TestSupport.json("eventId", "abc")).code());
        assertEquals(ResponseCode.VALIDATION_ERROR,
                publicCall(Command.GET_EVENT_DETAILS, new JsonObject()).code());
        assertEquals(ResponseCode.NOT_FOUND,
                publicCall(Command.GET_EVENT_DETAILS, TestSupport.json("eventId", 4242)).code());
    }

    @Test
    void publicAvailabilityReflectsWindowStatusAndSeats() throws Exception {
        // A future opening becomes UPCOMING and blocks registration until it opens.
        JsonObject upcoming = TestSupport.eventPayload("Upcoming Expo", 50, 0);
        LocalDateTime now = LocalDateTime.now();
        upcoming.addProperty("registrationOpens",
                TestSupport.fmt(now.plusDays(2).withHour(9).withMinute(0)));
        long upcomingId = TestSupport.createDraftEvent(services, adminToken, upcoming);
        assertTrue(admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", upcomingId)).success());

        JsonObject upcomingJson = publicCall(Command.GET_EVENT_DETAILS, TestSupport.json("eventId", upcomingId))
                .payload().getAsJsonObject("event");
        assertEquals("UPCOMING", upcomingJson.get("availability").getAsString());
        assertFalse(upcomingJson.get("registrationOpen").getAsBoolean());
        assertEquals(50, upcomingJson.get("remainingSeats").getAsInt());
        Message.Response early = TestSupport.call(services.router(), Command.REGISTER,
                TestSupport.freeRegistrationPayloadFor(upcomingId, "Early Bird", "01012345678", "early@example.com"), null);
        assertEquals(ResponseCode.CONFLICT, early.code());
        assertEquals("Registration has not opened yet", early.message());

        // Moving the opening into the past makes it open.
        sql("UPDATE events SET registration_opens = '" + TestSupport.fmt(now.minusHours(1)) + "' WHERE id = " + upcomingId);
        assertEquals("REGISTRATION_OPEN", publicCall(Command.GET_EVENT_DETAILS, TestSupport.json("eventId", upcomingId))
                .payload().getAsJsonObject("event").get("availability").getAsString());

        // A passed deadline closes registration but keeps the event listed.
        sql("UPDATE events SET registration_deadline = '" + TestSupport.fmt(now.minusMinutes(5).minusDays(1))
                + "' WHERE id = " + upcomingId);
        JsonObject closedJson = publicCall(Command.GET_EVENT_DETAILS, TestSupport.json("eventId", upcomingId))
                .payload().getAsJsonObject("event");
        assertEquals("REGISTRATION_CLOSED", closedJson.get("availability").getAsString());
        assertFalse(closedJson.get("registrationOpen").getAsBoolean());
        Message.Response late = TestSupport.call(services.router(), Command.REGISTER,
                TestSupport.freeRegistrationPayloadFor(upcomingId, "Late Bird", "01012345678", "late@example.com"), null);
        assertEquals(ResponseCode.CONFLICT, late.code());
        assertEquals("Registration is closed", late.message());

        // A passed end date also closes availability.
        sql("UPDATE events SET registration_deadline = '" + TestSupport.fmt(now.plusDays(1))
                + "', end_datetime = '" + TestSupport.fmt(now.minusMinutes(1)) + "' WHERE id = " + upcomingId);
        assertEquals("REGISTRATION_CLOSED", publicCall(Command.GET_EVENT_DETAILS, TestSupport.json("eventId", upcomingId))
                .payload().getAsJsonObject("event").get("availability").getAsString());

        // A full event is listed as FULLY_BOOKED.
        long fullId = TestSupport.createPublishedFreeEvent(services, adminToken, "Tiny Hall", 1);
        assertTrue(TestSupport.call(services.router(), Command.REGISTER,
                TestSupport.freeRegistrationPayloadFor(fullId, "Seat Taker", "01012345678", "seat@example.com"),
                null).success());
        Message.Response fullDetails = publicCall(Command.GET_EVENT_DETAILS, TestSupport.json("eventId", fullId));
        assertEquals("FULLY_BOOKED", fullDetails.payload().getAsJsonObject("event").get("availability").getAsString());
        assertFalse(fullDetails.payload().getAsJsonObject("event").get("registrationOpen").getAsBoolean());
        assertEquals(0, fullDetails.payload().getAsJsonObject("event").get("remainingSeats").getAsInt());
        Message.Response fullRegister = TestSupport.call(services.router(), Command.REGISTER,
                TestSupport.freeRegistrationPayloadFor(fullId, "Another Person", "01111111111", "another@example.com"), null);
        assertEquals(ResponseCode.CAPACITY_FULL, fullRegister.code());
    }

    @Test
    void availabilityRulesAsPureFunction() {
        LocalDateTime now = LocalDateTime.of(2026, 6, 1, 12, 0);
        String later = "2026-06-02T12:00";
        String earlier = "2026-05-31T12:00";

        assertEquals("REGISTRATION_OPEN", EventService.availability(
                eventRow("PUBLISHED", null, later, later), 0, now));
        assertTrue(EventService.isRegistrationOpen(eventRow("PUBLISHED", null, later, later), 9, now));
        assertEquals("UPCOMING", EventService.availability(
                eventRow("PUBLISHED", later, later, later), 0, now));
        assertFalse(EventService.isRegistrationOpen(eventRow("PUBLISHED", later, later, later), 0, now));
        assertEquals("UPCOMING", EventService.availability(
                eventRow("PUBLISHED", later, null, null), 10, now), "upcoming is checked before capacity");
        assertEquals("FULLY_BOOKED", EventService.availability(
                eventRow("PUBLISHED", earlier, later, later), 10, now));
        assertEquals("FULLY_BOOKED", EventService.availability(
                eventRow("PUBLISHED", null, null, null), 11, now));
        assertEquals("REGISTRATION_CLOSED", EventService.availability(
                eventRow("PUBLISHED", null, earlier, later), 0, now));
        assertEquals("REGISTRATION_CLOSED", EventService.availability(
                eventRow("PUBLISHED", null, null, earlier), 0, now));
        assertEquals("REGISTRATION_CLOSED", EventService.availability(
                eventRow("CLOSED", null, later, later), 0, now));
        assertEquals("REGISTRATION_CLOSED", EventService.availability(
                eventRow("CLOSED", null, later, later), 10, now));
        assertEquals("CANCELLED", EventService.availability(
                eventRow("CANCELLED", later, later, later), 0, now));
        assertEquals("DRAFT", EventService.availability(
                eventRow("DRAFT", null, later, later), 0, now));
        assertFalse(EventService.isRegistrationOpen(eventRow("CANCELLED", null, later, later), 0, now));
    }

    private static Repositories.EventRow eventRow(String status, String opens, String deadline, String end) {
        return new Repositories.EventRow(1, "Event", "", "2026-05-30T10:00", end, "Hall", null, 0, "EGP",
                10, deadline, opens, false, "", "", "", status, "2026-01-01 00:00:00", "2026-01-01 00:00:00");
    }

    // ------------------------------------------------------------------
    // validation
    // ------------------------------------------------------------------

    @Test
    void createEventValidatesEveryField() {
        List<JsonObject> invalid = List.of(
                TestSupport.json(),
                TestSupport.eventPayload("Al", 10, 0),
                TestSupport.eventPayload("Valid Name", -1, 0),
                with(TestSupport.eventPayload("Valid Name", 10, 0), "maxCapacity", 2.5),
                with(TestSupport.eventPayload("Valid Name", 10, 0), "startDatetime", "not-a-date"),
                with(TestSupport.eventPayload("Valid Name", 10, 0), "endDatetime", "2026-13-40T99:99"),
                with(TestSupport.eventPayload("Valid Name", 10, 0), "ticketPrice", -5),
                with(TestSupport.eventPayload("Valid Name", 10, 0), "currency", "US"),
                with(TestSupport.eventPayload("Valid Name", 10, 0), "currency", "123"),
                with(TestSupport.eventPayload("Valid Name", 10, 0), "paymentRequired", "yes"),
                with(TestSupport.eventPayload("Valid Name", 10, 0), "maxCapacity", "ten"),
                with(TestSupport.eventPayload("Valid Name", 10, 0), "name", 12345),
                with(TestSupport.eventPayload("Valid Name", 10, 0), "imageBase64", "bm90LWFuLWltYWdl"));
        for (JsonObject payload : invalid) {
            Message.Response response = admin(Command.CREATE_EVENT, payload);
            assertEquals(ResponseCode.VALIDATION_ERROR, response.code(), "payload: " + payload);
        }

        // End before start.
        JsonObject reversed = TestSupport.eventPayload("Reversed Times", 10, 0);
        reversed.addProperty("endDatetime", reversed.get("startDatetime").getAsString());
        assertEquals(ResponseCode.VALIDATION_ERROR, admin(Command.CREATE_EVENT, reversed).code());

        // Deadline after the event end.
        JsonObject lateDeadline = TestSupport.eventPayload("Late Deadline", 10, 0);
        LocalDateTime start = LocalDateTime.parse(lateDeadline.get("startDatetime").getAsString(), EventService.STORAGE_FORMAT);
        lateDeadline.addProperty("registrationDeadline", TestSupport.fmt(start.plusDays(1)));
        assertEquals(ResponseCode.VALIDATION_ERROR, admin(Command.CREATE_EVENT, lateDeadline).code());

        // Opening not before the deadline.
        JsonObject lateOpening = TestSupport.eventPayload("Late Opening", 10, 0);
        lateOpening.addProperty("registrationOpens", lateOpening.get("registrationDeadline").getAsString());
        assertEquals(ResponseCode.VALIDATION_ERROR, admin(Command.CREATE_EVENT, lateOpening).code());

        // Nothing was created and no stray image was left behind.
        assertEquals(0, admin(Command.GET_ADMIN_EVENTS, new JsonObject())
                .payload().getAsJsonArray("events").size());
    }

    @Test
    void createEventNormalizesCurrencyPriceAndPaymentDefault() {
        JsonObject payload = TestSupport.eventPayload("Normalized Event", 100, 12.345);
        payload.addProperty("currency", "usd");
        Message.Response created = admin(Command.CREATE_EVENT, payload);
        assertTrue(created.success());
        long eventId = created.payload().get("eventId").getAsLong();

        JsonObject stored = adminEvent(eventId);
        assertEquals("USD", stored.get("currency").getAsString());
        assertEquals(12.35, stored.get("ticketPrice").getAsDouble(), 0.0001);
        assertTrue(stored.get("paymentRequired").getAsBoolean(), "defaults to true when price > 0");
        assertEquals("DRAFT", stored.get("status").getAsString());
        assertFalse(stored.get("imageAvailable").getAsBoolean());

        // Explicit paymentRequired=false is honoured even with a price.
        JsonObject freePayload = TestSupport.eventPayload("Donation Event", 100, 50);
        freePayload.addProperty("paymentRequired", false);
        long freeId = TestSupport.createDraftEvent(services, adminToken, freePayload);
        assertFalse(adminEvent(freeId).get("paymentRequired").getAsBoolean());

        // Minimal draft: only a name is mandatory for a draft.
        JsonObject minimal = TestSupport.json("name", "Minimal Draft");
        Message.Response minimalCreated = admin(Command.CREATE_EVENT, minimal);
        assertTrue(minimalCreated.success());
        JsonObject minimalStored = adminEvent(minimalCreated.payload().get("eventId").getAsLong());
        assertEquals("EGP", minimalStored.get("currency").getAsString());
        assertEquals(0, minimalStored.get("maxCapacity").getAsInt());
        assertFalse(minimalStored.get("paymentRequired").getAsBoolean());
    }

    // ------------------------------------------------------------------
    // lifecycle
    // ------------------------------------------------------------------

    @Test
    void lifecycleTransitionsAreEnforced() throws Exception {
        long eventId = TestSupport.createDraftEvent(services, adminToken,
                TestSupport.eventPayload("Lifecycle Event", 20, 0));

        // Draft cannot be closed or cancelled-and-republished.
        assertEquals(ResponseCode.CONFLICT, admin(Command.CLOSE_EVENT_REGISTRATION,
                TestSupport.json("eventId", eventId)).code());

        assertTrue(admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", eventId)).success());
        assertEquals("PUBLISHED", adminEvent(eventId).get("status").getAsString());
        assertEquals(ResponseCode.CONFLICT, admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", eventId)).code());

        Message.Response closed = admin(Command.CLOSE_EVENT_REGISTRATION, TestSupport.json("eventId", eventId));
        assertTrue(closed.success());
        assertEquals("CLOSED", closed.payload().get("status").getAsString());
        assertEquals("CLOSED", adminEvent(eventId).get("status").getAsString());
        assertEquals(ResponseCode.CONFLICT, admin(Command.CLOSE_EVENT_REGISTRATION,
                TestSupport.json("eventId", eventId)).code());

        // Closed events can be published again while their window is valid.
        assertTrue(admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", eventId)).success());
        assertEquals("PUBLISHED", adminEvent(eventId).get("status").getAsString());

        Message.Response cancelled = admin(Command.CANCEL_EVENT, TestSupport.json("eventId", eventId));
        assertTrue(cancelled.success());
        assertEquals("CANCELLED", cancelled.payload().get("status").getAsString());
        assertEquals("CANCELLED", adminEvent(eventId).get("status").getAsString());
        assertEquals("CANCELLED", adminEvent(eventId).get("availability").getAsString());

        // Cancelled is terminal: no publish, close, cancel, or edit.
        assertEquals(ResponseCode.CONFLICT, admin(Command.CANCEL_EVENT, TestSupport.json("eventId", eventId)).code());
        assertEquals(ResponseCode.CONFLICT, admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", eventId)).code());
        assertEquals(ResponseCode.CONFLICT, admin(Command.CLOSE_EVENT_REGISTRATION,
                TestSupport.json("eventId", eventId)).code());
        JsonObject cancelledEdit = TestSupport.eventPayload("Renamed", 20, 0);
        cancelledEdit.addProperty("eventId", eventId);
        assertEquals(ResponseCode.CONFLICT, admin(Command.UPDATE_EVENT, cancelledEdit).code());
        assertEquals("CANCELLED", adminEvent(eventId).get("status").getAsString());

        // Unknown events give NOT_FOUND for every lifecycle command.
        for (Command command : List.of(Command.PUBLISH_EVENT, Command.CLOSE_EVENT_REGISTRATION,
                Command.CANCEL_EVENT, Command.GET_EVENT_STATISTICS)) {
            assertEquals(ResponseCode.NOT_FOUND,
                    admin(command, TestSupport.json("eventId", 9999)).code(), command.name());
        }
        JsonObject ghost = TestSupport.eventPayload("Ghost", 20, 0);
        ghost.addProperty("eventId", 9999);
        assertEquals(ResponseCode.NOT_FOUND, admin(Command.UPDATE_EVENT, ghost).code());
    }

    @Test
    void publishRequiresCompleteValidShapeAndFutureDates() {
        // Incomplete draft: no dates, location, deadline, or capacity.
        long incomplete = TestSupport.createDraftEvent(services, adminToken,
                TestSupport.json("name", "Incomplete Draft"));
        Message.Response publishIncomplete = admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", incomplete));
        assertEquals(ResponseCode.VALIDATION_ERROR, publishIncomplete.code());
        assertEquals("DRAFT", adminEvent(incomplete).get("status").getAsString());

        // Paid event without any payment instructions can be drafted but not published.
        JsonObject noInstructions = TestSupport.eventPayload("No Instructions", 10, 100);
        noInstructions.addProperty("paymentInstructions", "");
        noInstructions.addProperty("vodafoneCash", "");
        noInstructions.addProperty("instapay", "");
        long noPay = TestSupport.createDraftEvent(services, adminToken, noInstructions);
        Message.Response publishNoPay = admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", noPay));
        assertEquals(ResponseCode.VALIDATION_ERROR, publishNoPay.code());
        assertTrue(publishNoPay.message().contains("Payment instructions"));

        // Missing location.
        JsonObject noLocation = TestSupport.eventPayload("No Location", 10, 0);
        noLocation.addProperty("location", "   ");
        long noLoc = TestSupport.createDraftEvent(services, adminToken, noLocation);
        assertEquals(ResponseCode.VALIDATION_ERROR,
                admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", noLoc)).code());

        // Zero capacity.
        JsonObject noSeats = TestSupport.eventPayload("No Seats", 10, 0);
        noSeats.addProperty("maxCapacity", 0);
        long noSeatsId = TestSupport.createDraftEvent(services, adminToken, noSeats);
        assertEquals(ResponseCode.VALIDATION_ERROR,
                admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", noSeatsId)).code());

        // Already ended.
        LocalDateTime now = LocalDateTime.now();
        JsonObject ended = TestSupport.eventPayload("Already Ended", 10, 0);
        ended.addProperty("startDatetime", TestSupport.fmt(now.minusHours(4)));
        ended.addProperty("endDatetime", TestSupport.fmt(now.minusHours(1)));
        ended.addProperty("registrationDeadline", TestSupport.fmt(now.minusHours(2)));
        long endedId = TestSupport.createDraftEvent(services, adminToken, ended);
        Message.Response publishEnded = admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", endedId));
        assertEquals(ResponseCode.VALIDATION_ERROR, publishEnded.code());
        assertTrue(publishEnded.message().contains("already ended"));

        // Registration deadline already passed although the event itself is in the future.
        JsonObject deadlinePassed = TestSupport.eventPayload("Deadline Passed", 10, 0);
        deadlinePassed.addProperty("registrationDeadline", TestSupport.fmt(now.minusHours(1)));
        long deadlineId = TestSupport.createDraftEvent(services, adminToken, deadlinePassed);
        Message.Response publishDeadline = admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", deadlineId));
        assertEquals(ResponseCode.VALIDATION_ERROR, publishDeadline.code());
        assertTrue(publishDeadline.message().contains("deadline"));
    }

    @Test
    void editingEventsValidatesCapacityAgainstReservedSeatsAndKeepsStatus() throws Exception {
        long eventId = TestSupport.createPublishedEvent(services, adminToken, "Editable Event", 5, 100);
        long registrationId = services.registration().register(
                TestSupport.registrationPayloadFor(eventId, "Ahmed Ali", "01012345678", "ahmed@example.com",
                        TestSupport.companion("Mona Hassan", "mona@example.com")), "203.0.113.5");
        assertTrue(registrationId > 0);

        // Cannot shrink capacity below reserved seats (2).
        JsonObject tooSmall = TestSupport.eventPayload("Editable Event", 1, 100);
        tooSmall.addProperty("eventId", eventId);
        Message.Response shrink = admin(Command.UPDATE_EVENT, tooSmall);
        assertEquals(ResponseCode.CONFLICT, shrink.code());
        assertTrue(shrink.message().contains("2"));
        assertEquals(5, adminEvent(eventId).get("maxCapacity").getAsInt());

        // Invalid published shape is rejected and leaves the event unchanged.
        JsonObject invalid = TestSupport.eventPayload("Editable Event", 5, 100);
        invalid.addProperty("eventId", eventId);
        invalid.addProperty("location", "");
        assertEquals(ResponseCode.VALIDATION_ERROR, admin(Command.UPDATE_EVENT, invalid).code());

        JsonObject badDeadline = TestSupport.eventPayload("Editable Event", 5, 100);
        badDeadline.addProperty("eventId", eventId);
        LocalDateTime end = LocalDateTime.parse(badDeadline.get("endDatetime").getAsString(), EventService.STORAGE_FORMAT);
        badDeadline.addProperty("registrationDeadline", TestSupport.fmt(end.plusHours(1)));
        assertEquals(ResponseCode.VALIDATION_ERROR, admin(Command.UPDATE_EVENT, badDeadline).code());
        assertEquals("Editable Event", adminEvent(eventId).get("name").getAsString());
        assertEquals(100.0, adminEvent(eventId).get("ticketPrice").getAsDouble());

        // Valid update: exact reserved seats allowed; status stays PUBLISHED; now FULLY_BOOKED.
        JsonObject valid = TestSupport.eventPayload("Renamed Event", 2, 0);
        valid.addProperty("eventId", eventId);
        valid.addProperty("paymentRequired", false);
        Message.Response updated = admin(Command.UPDATE_EVENT, valid);
        assertTrue(updated.success());
        assertEquals("PUBLISHED", updated.payload().get("status").getAsString());
        JsonObject stored = adminEvent(eventId);
        assertEquals("Renamed Event", stored.get("name").getAsString());
        assertEquals(2, stored.get("maxCapacity").getAsInt());
        assertEquals(2, stored.get("reservedSeats").getAsInt());
        assertEquals("FULLY_BOOKED", stored.get("availability").getAsString());
        assertFalse(stored.get("paymentRequired").getAsBoolean());

        // A third person can no longer register.
        Message.Response full = TestSupport.call(services.router(), Command.REGISTER,
                TestSupport.freeRegistrationPayloadFor(eventId, "Third Person", "01111111111", "third@example.com"), null);
        assertEquals(ResponseCode.CAPACITY_FULL, full.code());

        // Drafts can be partially edited (incomplete shape allowed while draft).
        long draftId = TestSupport.createDraftEvent(services, adminToken, TestSupport.json("name", "Draft To Edit"));
        Message.Response draftUpdate = admin(Command.UPDATE_EVENT,
                TestSupport.json("eventId", draftId, "name", "Edited Draft", "maxCapacity", 7));
        assertTrue(draftUpdate.success());
        JsonObject draft = adminEvent(draftId);
        assertEquals("Edited Draft", draft.get("name").getAsString());
        assertEquals(7, draft.get("maxCapacity").getAsInt());
        assertEquals("DRAFT", draft.get("status").getAsString());
    }

    @Test
    void eventImagesAreValidatedStoredServedAndCleanedUp() throws Exception {
        byte[] jpeg = TestSupport.jpegBytes();
        String base64 = Base64.getEncoder().encodeToString(jpeg);
        JsonObject payload = TestSupport.eventPayload("Image Event", 10, 0);
        payload.addProperty("imageBase64", base64);
        long eventId = TestSupport.createDraftEvent(services, adminToken, payload);

        // Cover image is not served while the event is a draft.
        assertEquals(ResponseCode.NOT_FOUND,
                publicCall(Command.GET_EVENT_IMAGE, TestSupport.json("eventId", eventId)).code());
        assertTrue(admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", eventId)).success());

        Message.Response image = publicCall(Command.GET_EVENT_IMAGE, TestSupport.json("eventId", eventId));
        assertTrue(image.success());
        assertEquals("image/jpeg", image.payload().get("mimeType").getAsString());
        byte[] served = Base64.getDecoder().decode(image.payload().get("data").getAsString());
        assertTrue(served.length > 0);
        assertEquals((byte) 0xFF, served[0]);
        assertEquals((byte) 0xD8, served[1]);

        // Replace the image: still exactly one file in uploads.
        JsonObject replace = TestSupport.eventPayload("Image Event", 10, 0);
        replace.addProperty("eventId", eventId);
        replace.addProperty("imageBase64", base64);
        Message.Response replaced = admin(Command.UPDATE_EVENT, replace);
        assertTrue(replaced.success());
        assertTrue(replaced.payload().get("imageAvailable").getAsBoolean());
        try (var files = Files.list(services.config().uploads)) {
            assertEquals(1, files.count());
        }

        // Remove the image.
        JsonObject remove = TestSupport.eventPayload("Image Event", 10, 0);
        remove.addProperty("eventId", eventId);
        remove.addProperty("removeImage", true);
        Message.Response removed = admin(Command.UPDATE_EVENT, remove);
        assertTrue(removed.success());
        assertFalse(removed.payload().get("imageAvailable").getAsBoolean());
        assertEquals(ResponseCode.NOT_FOUND,
                publicCall(Command.GET_EVENT_IMAGE, TestSupport.json("eventId", eventId)).code());
        try (var files = Files.list(services.config().uploads)) {
            assertEquals(0, files.count(), "replaced/removed images are deleted from uploads");
        }

        // Events without an image report NOT_FOUND; invalid image data never gets stored.
        long noImage = TestSupport.createPublishedFreeEvent(services, adminToken, "No Image", 10);
        assertEquals(ResponseCode.NOT_FOUND,
                publicCall(Command.GET_EVENT_IMAGE, TestSupport.json("eventId", noImage)).code());

        JsonObject badUpdate = TestSupport.eventPayload("Bad Image", 10, 0);
        badUpdate.addProperty("eventId", noImage);
        badUpdate.addProperty("imageBase64", "AAAA");
        assertEquals(ResponseCode.VALIDATION_ERROR, admin(Command.UPDATE_EVENT, badUpdate).code());
        assertFalse(adminEvent(noImage).get("imageAvailable").getAsBoolean());
        try (var files = Files.list(services.config().uploads)) {
            assertEquals(0, files.count());
        }
    }

    // ------------------------------------------------------------------
    // dashboard and statistics
    // ------------------------------------------------------------------

    @Test
    void adminDashboardFiltersAndSummarisesAllEvents() {
        TestSupport.createPublishedEvent(services, adminToken, "Spring Conference", 20, 0);
        long closedId = TestSupport.createPublishedEvent(services, adminToken, "Closed Workshop", 20, 0);
        assertTrue(admin(Command.CLOSE_EVENT_REGISTRATION, TestSupport.json("eventId", closedId)).success());
        long cancelledId = TestSupport.createPublishedEvent(services, adminToken, "Cancelled Concert", 20, 0);
        assertTrue(admin(Command.CANCEL_EVENT, TestSupport.json("eventId", cancelledId)).success());
        TestSupport.createDraftEvent(services, adminToken, TestSupport.eventPayload("Music Night", 15, 0));
        TestSupport.createDraftEvent(services, adminToken, TestSupport.eventPayload("Art Expo", 15, 0));

        Message.Response all = admin(Command.GET_ADMIN_EVENTS, new JsonObject());
        assertTrue(all.success());
        assertEquals(5, all.payload().getAsJsonArray("events").size());
        JsonObject dashboard = all.payload().getAsJsonObject("dashboard");
        assertEquals(5, dashboard.get("totalEvents").getAsInt());
        assertEquals(1, dashboard.get("publishedEvents").getAsInt());
        assertEquals(2, dashboard.get("draftEvents").getAsInt());
        assertEquals(1, dashboard.get("closedEvents").getAsInt());
        assertEquals(1, dashboard.get("cancelledEvents").getAsInt());
        assertEquals(0, dashboard.get("totalRegistrations").getAsInt());
        assertEquals(0, dashboard.get("totalApprovedAttendees").getAsInt());

        for (String field : List.of("id", "name", "status", "availability", "reservedSeats", "remainingSeats",
                "pendingRegistrations", "approvedRegistrations", "rejectedRegistrations", "totalRegistrations",
                "pendingAttendees", "approvedAttendees", "rejectedAttendees", "totalAttendees",
                "checkedInAttendees", "attendancePercentage", "createdAt", "updatedAt")) {
            assertTrue(all.payload().getAsJsonArray("events").get(0).getAsJsonObject().has(field),
                    "missing admin field " + field);
        }

        assertEquals(2, admin(Command.GET_ADMIN_EVENTS, TestSupport.json("status", "DRAFT"))
                .payload().getAsJsonArray("events").size());
        assertEquals(1, admin(Command.GET_ADMIN_EVENTS, TestSupport.json("status", "published"))
                .payload().getAsJsonArray("events").size());
        assertEquals(5, admin(Command.GET_ADMIN_EVENTS, TestSupport.json("status", "ALL"))
                .payload().getAsJsonArray("events").size());
        // Filters combine with the text query; the dashboard totals still cover every event.
        Message.Response filtered = admin(Command.GET_ADMIN_EVENTS, TestSupport.json("status", "DRAFT", "query", "music"));
        assertEquals(1, filtered.payload().getAsJsonArray("events").size());
        assertEquals("Music Night", filtered.payload().getAsJsonArray("events").get(0).getAsJsonObject().get("name").getAsString());
        assertEquals(5, filtered.payload().getAsJsonObject("dashboard").get("totalEvents").getAsInt());
        assertEquals(0, admin(Command.GET_ADMIN_EVENTS, TestSupport.json("status", "DRAFT", "query", "zzz"))
                .payload().getAsJsonArray("events").size());
        assertEquals(1, admin(Command.GET_ADMIN_EVENTS, TestSupport.json("query", "Spring"))
                .payload().getAsJsonArray("events").size());
        assertEquals(ResponseCode.VALIDATION_ERROR,
                admin(Command.GET_ADMIN_EVENTS, TestSupport.json("status", "OPEN")).code());
    }

    @Test
    void statisticsAreAccuratePerEventAndIsolated() throws Exception {
        long eventA = TestSupport.createPublishedEvent(services, adminToken, "Stats Event A", 5, 100);
        long eventB = TestSupport.createPublishedEvent(services, adminToken, "Stats Event B", 5, 0);

        long reg1 = services.registration().register(TestSupport.registrationPayloadFor(eventA, "Ahmed Ali",
                "01012345678", "ahmed@example.com", TestSupport.companion("Mona Hassan", "mona@example.com")),
                "203.0.113.5");
        long reg2 = services.registration().register(TestSupport.registrationPayloadFor(eventA, "Sara Ali",
                "01098765432", "sara@example.com"), "203.0.113.6");
        long regB = services.registration().register(TestSupport.freeRegistrationPayloadFor(eventB, "Omar Ali",
                "01111111111", "omar@example.com"), "203.0.113.7");

        // Accept reg1 (2 approved attendees), reject reg2 (1 rejected attendee, seat released).
        assertTrue(admin(Command.ADMIN_DECIDE, TestSupport.json("eventId", eventA, "registrationId", reg1,
                "action", "accept", "note", "paid")).success());
        assertTrue(admin(Command.ADMIN_DECIDE, TestSupport.json("eventId", eventA, "registrationId", reg2,
                "action", "reject", "note", "unpaid")).success());

        JsonObject statsA = admin(Command.GET_EVENT_STATISTICS, TestSupport.json("eventId", eventA)).payload();
        assertEquals(eventA, statsA.get("eventId").getAsLong());
        assertEquals("Stats Event A", statsA.get("name").getAsString());
        assertEquals("PUBLISHED", statsA.get("status").getAsString());
        assertEquals("REGISTRATION_OPEN", statsA.get("availability").getAsString());
        assertEquals(5, statsA.get("maxCapacity").getAsInt());
        assertEquals(2, statsA.get("reservedSeats").getAsInt());
        assertEquals(3, statsA.get("remainingCapacity").getAsInt());
        assertEquals(0, statsA.get("pendingRegistrations").getAsInt());
        assertEquals(1, statsA.get("approvedRegistrations").getAsInt());
        assertEquals(1, statsA.get("rejectedRegistrations").getAsInt());
        assertEquals(2, statsA.get("totalRegistrations").getAsInt());
        assertEquals(0, statsA.get("pendingAttendees").getAsInt());
        assertEquals(2, statsA.get("approvedAttendees").getAsInt());
        assertEquals(1, statsA.get("rejectedAttendees").getAsInt());
        assertEquals(3, statsA.get("totalAttendees").getAsInt());
        assertEquals(0, statsA.get("checkedInAttendees").getAsInt());
        assertEquals(0.0, statsA.get("attendancePercentage").getAsDouble());

        JsonObject statsB = admin(Command.GET_EVENT_STATISTICS, TestSupport.json("eventId", eventB)).payload();
        assertEquals(1, statsB.get("pendingRegistrations").getAsInt());
        assertEquals(1, statsB.get("totalRegistrations").getAsInt());
        assertEquals(1, statsB.get("pendingAttendees").getAsInt());
        assertEquals(1, statsB.get("reservedSeats").getAsInt());
        assertEquals(4, statsB.get("remainingCapacity").getAsInt());
        assertEquals(0, statsB.get("approvedAttendees").getAsInt());

        // Check in one approved attendee of event A via a volunteer assigned to A.
        long volunteerId = addVolunteer("Stats Volunteer", eventA).get("id").getAsLong();
        String volunteerToken = volunteerLogin(volunteerId);
        String attendeeToken;
        try (Connection c = Database.openExisting(services.config().database)) {
            attendeeToken = Repositories.Attendees.findByRegistration(c, reg1).get(0).token();
        }
        Message.Response checkIn = TestSupport.call(services.router(), Command.VOLUNTEER_CHECK_TICKET,
                TestSupport.json("eventId", eventA, "qrContent", "QREVENT:TICKET:" + attendeeToken), volunteerToken);
        assertTrue(checkIn.success());

        JsonObject afterA = admin(Command.GET_EVENT_STATISTICS, TestSupport.json("eventId", eventA)).payload();
        assertEquals(1, afterA.get("checkedInAttendees").getAsInt());
        assertEquals(50.0, afterA.get("attendancePercentage").getAsDouble());
        assertEquals(0, admin(Command.GET_EVENT_STATISTICS, TestSupport.json("eventId", eventB))
                .payload().get("checkedInAttendees").getAsInt());

        // Dashboard sums across events: A has 2 registrations, B has 1.
        JsonObject dashboard = admin(Command.GET_ADMIN_EVENTS, new JsonObject())
                .payload().getAsJsonObject("dashboard");
        assertEquals(2, dashboard.get("totalApprovedAttendees").getAsInt());
        assertTrue(regB > 0);
    }

    private static JsonObject with(JsonObject base, String key, Object value) {
        JsonObject copy = base.deepCopy();
        if (value instanceof Number number) {
            copy.addProperty(key, number);
        } else if (value instanceof Boolean bool) {
            copy.addProperty(key, bool);
        } else {
            copy.addProperty(key, String.valueOf(value));
        }
        return copy;
    }

    private JsonObject addVolunteer(String name, long eventId) {
        Message.Response added = admin(Command.ADMIN_ADD_VOLUNTEER,
                TestSupport.json("name", name, "eventId", eventId));
        assertTrue(added.success());
        return added.payload();
    }

    private String volunteerLogin(long volunteerId) {
        try (Connection c = Database.openExisting(services.config().database)) {
            Repositories.VolunteerRow volunteer = Repositories.Volunteers.findById(c, volunteerId);
            assertNotNull(volunteer);
            Message.Response session = TestSupport.call(services.router(), Command.VOLUNTEER_LOGIN,
                    TestSupport.json("token", volunteer.token()), null);
            assertTrue(session.success());
            return session.payload().get("sessionToken").getAsString();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------
    // deprecated single-event compatibility view
    // ------------------------------------------------------------------

    @Test
    void legacyPublicConfigFallsBackToConfigThenTracksTheLegacyMarker() throws Exception {
        // No events at all: fallback to config values, registration closed.
        Message.Response empty = publicCall(Command.GET_PUBLIC_CONFIG, new JsonObject());
        assertTrue(empty.success());
        assertTrue(empty.payload().get("closed").getAsBoolean());
        assertFalse(empty.payload().has("eventId"));
        assertEquals("Event", empty.payload().get("eventName").getAsString());
        assertEquals(2, empty.payload().get("maxCompanions").getAsInt());
        assertTrue(empty.payload().get("badge").isJsonNull());

        // Only a draft exists: it is not leaked through the legacy view.
        long draftId = TestSupport.createDraftEvent(services, adminToken, TestSupport.eventPayload("Draft Only", 10, 0));
        Message.Response stillHidden = publicCall(Command.GET_PUBLIC_CONFIG, new JsonObject());
        assertFalse(stillHidden.payload().has("eventId"));
        assertEquals("Event", stillHidden.payload().get("eventName").getAsString());
        assertTrue(draftId > 0);

        long first = TestSupport.createPublishedEvent(services, adminToken, "First Public", 10, 25);
        long second = TestSupport.createPublishedEvent(services, adminToken, "Second Public", 7, 50);
        Message.Response firstView = publicCall(Command.GET_PUBLIC_CONFIG, new JsonObject());
        assertEquals(first, firstView.payload().get("eventId").getAsLong());
        assertEquals("First Public", firstView.payload().get("eventName").getAsString());
        assertEquals(25.0, firstView.payload().get("price").getAsDouble());
        assertFalse(firstView.payload().get("closed").getAsBoolean());

        // legacy_event_id setting pins a specific event (as the migration does).
        try (Connection c = Database.openExisting(services.config().database)) {
            Repositories.Settings.put(c, "legacy_event_id", String.valueOf(second));
            Repositories.Settings.put(c, "badge_mode", "custom");
            Repositories.Settings.put(c, "badge_number", "12");
        }
        Message.Response pinned = publicCall(Command.GET_PUBLIC_CONFIG, new JsonObject());
        assertEquals(second, pinned.payload().get("eventId").getAsLong());
        assertEquals("Second Public", pinned.payload().get("eventName").getAsString());
        assertEquals(12, pinned.payload().get("badge").getAsInt());

        try (Connection c = Database.openExisting(services.config().database)) {
            Repositories.Settings.put(c, "badge_mode", "real");
        }
        Message.Response realBadge = publicCall(Command.GET_PUBLIC_CONFIG, new JsonObject());
        assertEquals(7, realBadge.payload().get("badge").getAsInt());

        // Cancelling the pinned event marks the legacy view closed.
        assertTrue(admin(Command.CANCEL_EVENT, TestSupport.json("eventId", second)).success());
        Message.Response cancelled = publicCall(Command.GET_PUBLIC_CONFIG, new JsonObject());
        assertTrue(cancelled.payload().get("closed").getAsBoolean());
    }

    @Test
    void legacyConfigCurrencyDefaultsAreAppliedToNewEvents() throws Exception {
        Properties overrides = new Properties();
        overrides.setProperty("event.currency", "usd");
        Path customDir = dir.resolve("custom");
        Files.createDirectories(customDir);
        TestSupport.Services custom = TestSupport.services(customDir, overrides);
        String token = TestSupport.adminLogin(custom.router());
        JsonObject payload = TestSupport.eventPayload("Currency Event", 10, 0);
        payload.remove("currency");
        long eventId = TestSupport.createDraftEvent(custom, token, payload);
        Message.Response stats = TestSupport.call(custom.router(), Command.GET_EVENT_STATISTICS,
                TestSupport.json("eventId", eventId), token);
        assertEquals("USD", stats.payload().get("currency").getAsString());
    }
}
