package com.qrevent.event;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.qrevent.ServiceException;
import com.qrevent.TestSupport;
import com.qrevent.db.Database;
import com.qrevent.db.Repositories;
import com.qrevent.protocol.Command;
import com.qrevent.protocol.Message;
import com.qrevent.protocol.ResponseCode;
import com.qrevent.registration.ImageStore;
import com.qrevent.tickets.EmailSender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Access rules and safety limits of the public-safe GET_EVENT_IMAGE command:
 * images are addressed only by event id, never leak storage paths, are limited
 * to events visible in the public catalogue, and are size/content checked on
 * both upload and retrieval.
 */
class EventImageAccessTest {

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

    private Repositories.EventRow eventRow(long eventId) throws Exception {
        try (Connection connection = Database.openExisting(services.config().database)) {
            Repositories.EventRow row = Repositories.Events.findById(connection, eventId);
            assertNotNull(row, "event " + eventId);
            return row;
        }
    }

    private Path storedFile(long eventId) throws Exception {
        String name = eventRow(eventId).imagePath();
        assertNotNull(name, "event should have a stored image");
        assertFalse(name.isBlank());
        return services.config().uploads.resolve(name);
    }

    private void sql(String statement) throws Exception {
        try (Connection connection = Database.openExisting(services.config().database);
             Statement s = connection.createStatement()) {
            s.executeUpdate(statement);
        }
    }

    private static byte[] jpeg(Color background, Color accent) {
        try {
            BufferedImage image = new BufferedImage(160, 90, BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = image.createGraphics();
            try {
                graphics.setColor(background);
                graphics.fillRect(0, 0, 160, 90);
                graphics.setColor(accent);
                graphics.fillOval(50, 20, 60, 50);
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

    private long createEventWithImage(String name, byte[] jpeg) {
        JsonObject payload = TestSupport.eventPayload(name, 20, 0);
        payload.addProperty("imageBase64", Base64.getEncoder().encodeToString(jpeg));
        return TestSupport.createDraftEvent(services, adminToken, payload);
    }

    private static JsonObject payloadOf(Message.Response response, String field) {
        assertTrue(response.success(), "expected success but got " + response.code() + ": " + response.message());
        return response.payload().getAsJsonObject(field);
    }

    private static int dominant(byte[] jpeg, int x, int y) throws IOException {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(jpeg));
        assertNotNull(image, "served bytes should decode as an image");
        int rgb = image.getRGB(x, y);
        int red = (rgb >> 16) & 0xFF;
        int blue = rgb & 0xFF;
        return red - blue;
    }

    @Test
    void publishedImageIsServedByEventIdWithoutLeakingPaths() throws Exception {
        long eventId = createEventWithImage("Public Image Event", TestSupport.jpegBytes());
        assertTrue(admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", eventId)).success());
        String storedName = eventRow(eventId).imagePath();

        Message.Response image = publicCall(Command.GET_EVENT_IMAGE, TestSupport.json("eventId", eventId));
        assertTrue(image.success());
        JsonObject payload = image.payload();
        assertEquals(Set.of("eventId", "mimeType", "data"), payload.keySet(),
                "only the safe image fields may be returned");
        assertEquals(eventId, payload.get("eventId").getAsLong());
        assertEquals("image/jpeg", payload.get("mimeType").getAsString());

        byte[] served = Base64.getDecoder().decode(payload.get("data").getAsString());
        assertArrayEquals(Files.readAllBytes(storedFile(eventId)), served,
                "served bytes must be the stored cover of this event");
        assertTrue(served.length > 4);
        assertEquals((byte) 0xFF, served[0]);
        assertEquals((byte) 0xD8, served[1], "JPEG SOI");
        assertEquals((byte) 0xFF, served[served.length - 2]);
        assertEquals((byte) 0xD9, served[served.length - 1], "JPEG EOI");

        // Neither the image response nor the public catalogue/details reveal the
        // uploads filename or any server filesystem path.
        String wire = image.payload().toString();
        assertFalse(wire.contains(storedName), "stored filename leaked in image payload");
        assertFalse(wire.contains(dir.toAbsolutePath().toString().replace("\\", "\\\\")),
                "server directory leaked in image payload");
        assertFalse(wire.toLowerCase().contains("uploads"), "uploads folder leaked in image payload");
        assertFalse(payload.has("imagePath"));

        Message.Response catalogue = publicCall(Command.GET_PUBLISHED_EVENTS, new JsonObject());
        assertTrue(catalogue.success());
        assertEquals(1, catalogue.payload().getAsJsonArray("events").size());
        JsonObject listed = catalogue.payload().getAsJsonArray("events").get(0).getAsJsonObject();
        assertTrue(listed.get("imageAvailable").getAsBoolean());
        assertFalse(listed.has("imagePath"));
        assertFalse(catalogue.payload().toString().contains(storedName));

        Message.Response details = publicCall(Command.GET_EVENT_DETAILS, TestSupport.json("eventId", eventId));
        JsonObject detail = payloadOf(details, "event");
        assertTrue(detail.get("imageAvailable").getAsBoolean());
        assertFalse(detail.has("imagePath"));
        assertFalse(details.payload().toString().contains(storedName));
    }

    @Test
    void draftImagesAreHiddenAndVisibilityFollowsThePublicCatalogue() {
        long eventId = createEventWithImage("Lifecycle Image Event", TestSupport.jpegBytes());

        // Draft: absent from the public catalogue and its image is NOT_FOUND.
        JsonArray beforePublish = publicCall(Command.GET_PUBLISHED_EVENTS, new JsonObject())
                .payload().getAsJsonArray("events");
        assertEquals(0, beforePublish.size());
        assertEquals(ResponseCode.NOT_FOUND,
                publicCall(Command.GET_EVENT_IMAGE, TestSupport.json("eventId", eventId)).code());
        assertEquals(ResponseCode.NOT_FOUND,
                publicCall(Command.GET_EVENT_DETAILS, TestSupport.json("eventId", eventId)).code());

        // Published: listed and image served.
        assertTrue(admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", eventId)).success());
        JsonArray published = publicCall(Command.GET_PUBLISHED_EVENTS, new JsonObject())
                .payload().getAsJsonArray("events");
        assertEquals(1, published.size());
        assertEquals("PUBLISHED", published.get(0).getAsJsonObject().get("status").getAsString());
        assertTrue(publicCall(Command.GET_EVENT_IMAGE, TestSupport.json("eventId", eventId)).success());

        // Registration closed: still in the public catalogue, image still served.
        assertTrue(admin(Command.CLOSE_EVENT_REGISTRATION, TestSupport.json("eventId", eventId)).success());
        JsonArray closed = publicCall(Command.GET_PUBLISHED_EVENTS, new JsonObject())
                .payload().getAsJsonArray("events");
        assertEquals(1, closed.size());
        assertEquals("CLOSED", closed.get(0).getAsJsonObject().get("status").getAsString());
        assertEquals("REGISTRATION_CLOSED", closed.get(0).getAsJsonObject().get("availability").getAsString());
        JsonObject closedImage = publicCall(Command.GET_EVENT_IMAGE, TestSupport.json("eventId", eventId)).payload();
        assertEquals(eventId, closedImage.get("eventId").getAsLong());

        // Cancelled: still in the public catalogue (shown as Cancelled), image still served.
        assertTrue(admin(Command.CANCEL_EVENT, TestSupport.json("eventId", eventId)).success());
        JsonArray cancelled = publicCall(Command.GET_PUBLISHED_EVENTS, new JsonObject())
                .payload().getAsJsonArray("events");
        assertEquals(1, cancelled.size());
        JsonObject cancelledEvent = cancelled.get(0).getAsJsonObject();
        assertEquals("CANCELLED", cancelledEvent.get("availability").getAsString());
        assertFalse(cancelledEvent.get("registrationOpen").getAsBoolean());
        JsonObject cancelledImage = publicCall(Command.GET_EVENT_IMAGE, TestSupport.json("eventId", eventId)).payload();
        assertEquals(eventId, cancelledImage.get("eventId").getAsLong());
    }

    @Test
    void eachEventServesOnlyItsOwnUploadedImage() throws Exception {
        // Distinct colours make the mapping visually verifiable as well as byte-exact.
        byte[] blueImage = jpeg(new Color(20, 60, 220), new Color(240, 220, 40));
        byte[] redImage = jpeg(new Color(220, 40, 30), new Color(40, 220, 80));
        assertFalse(java.util.Arrays.equals(blueImage, redImage));

        long blueId = createEventWithImage("Blue Summit", blueImage);
        long redId = createEventWithImage("Red Gala", redImage);
        assertTrue(admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", blueId)).success());
        assertTrue(admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", redId)).success());

        String blueStored = eventRow(blueId).imagePath();
        String redStored = eventRow(redId).imagePath();
        assertNotEquals(blueStored, redStored, "events must not share a cover file");

        byte[] servedBlue = Base64.getDecoder().decode(publicCall(Command.GET_EVENT_IMAGE,
                TestSupport.json("eventId", blueId)).payload().get("data").getAsString());
        byte[] servedRed = Base64.getDecoder().decode(publicCall(Command.GET_EVENT_IMAGE,
                TestSupport.json("eventId", redId)).payload().get("data").getAsString());

        assertArrayEquals(Files.readAllBytes(services.config().uploads.resolve(blueStored)), servedBlue);
        assertArrayEquals(Files.readAllBytes(services.config().uploads.resolve(redStored)), servedRed);
        assertFalse(java.util.Arrays.equals(servedBlue, servedRed));

        // Pixel checks prove the response for an id really is that event's picture.
        assertTrue(dominant(servedBlue, 4, 4) < 0, "blue event corner should be blue-dominant");
        assertTrue(dominant(servedRed, 4, 4) > 0, "red event corner should be red-dominant");

        // Repeated calls for the same id are stable and never return the other image.
        byte[] againBlue = Base64.getDecoder().decode(publicCall(Command.GET_EVENT_IMAGE,
                TestSupport.json("eventId", blueId)).payload().get("data").getAsString());
        assertArrayEquals(servedBlue, againBlue);

        // Both appear in the public catalogue in id order with their own imageAvailable flag.
        JsonArray events = publicCall(Command.GET_PUBLISHED_EVENTS, new JsonObject())
                .payload().getAsJsonArray("events");
        assertEquals(2, events.size());
        assertEquals(blueId, events.get(0).getAsJsonObject().get("id").getAsLong());
        assertEquals(redId, events.get(1).getAsJsonObject().get("id").getAsLong());
        for (JsonElement element : events) {
            assertTrue(element.getAsJsonObject().get("imageAvailable").getAsBoolean());
        }
    }

    @Test
    void missingUnknownAndTamperedImagesReturnSafeNotFound() throws Exception {
        // Published event without any uploaded image.
        long noImage = TestSupport.createPublishedFreeEvent(services, adminToken, "No Image Event", 10);
        Message.Response missing = publicCall(Command.GET_EVENT_IMAGE, TestSupport.json("eventId", noImage));
        assertEquals(ResponseCode.NOT_FOUND, missing.code());
        assertEquals("Event image not found", missing.message());

        // Unknown event id.
        Message.Response unknown = publicCall(Command.GET_EVENT_IMAGE, TestSupport.json("eventId", 987654));
        assertEquals(ResponseCode.NOT_FOUND, unknown.code());
        assertEquals("Event image not found", unknown.message());

        // Event with a stored image that is then removed / corrupted / oversized.
        long eventId = createEventWithImage("Damaged Image Event", TestSupport.jpegBytes());
        assertTrue(admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", eventId)).success());
        Path stored = storedFile(eventId);
        byte[] valid = Files.readAllBytes(stored);

        // Case 1: file deleted from uploads (DB still references it).
        Files.delete(stored);
        Message.Response gone = publicCall(Command.GET_EVENT_IMAGE, TestSupport.json("eventId", eventId));
        assertEquals(ResponseCode.NOT_FOUND, gone.code());
        assertEquals("Event image not found", gone.message());
        assertFalse(gone.message().toLowerCase().contains("payment proof"),
                "event cover errors must not use payment-proof wording");

        // Case 2: non-JPEG garbage in the stored file.
        Files.write(stored, "this is not an image".getBytes(StandardCharsets.UTF_8));
        assertEquals(ResponseCode.NOT_FOUND,
                publicCall(Command.GET_EVENT_IMAGE, TestSupport.json("eventId", eventId)).code());

        // Case 3: truncated JPEG (start marker only, no end marker).
        Files.write(stored, new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0x00, 0x10});
        assertEquals(ResponseCode.NOT_FOUND,
                publicCall(Command.GET_EVENT_IMAGE, TestSupport.json("eventId", eventId)).code());

        // Case 4: stored file larger than the 6 MiB raw limit, even with JPEG markers.
        byte[] oversized = new byte[ImageStore.MAX_RAW_BYTES + 1];
        oversized[0] = (byte) 0xFF;
        oversized[1] = (byte) 0xD8;
        oversized[oversized.length - 2] = (byte) 0xFF;
        oversized[oversized.length - 1] = (byte) 0xD9;
        Files.write(stored, oversized);
        Message.Response tooBig = publicCall(Command.GET_EVENT_IMAGE, TestSupport.json("eventId", eventId));
        assertEquals(ResponseCode.NOT_FOUND, tooBig.code());
        assertEquals("Event image not found", tooBig.message());

        // Restoring a valid stored JPEG makes the image available again.
        Files.write(stored, valid);
        assertTrue(publicCall(Command.GET_EVENT_IMAGE, TestSupport.json("eventId", eventId)).success());

        // Case 5: a tampered image_path pointing outside the uploads directory is rejected.
        sql("UPDATE events SET image_path = '../event.db' WHERE id = " + eventId);
        Message.Response traversal = publicCall(Command.GET_EVENT_IMAGE, TestSupport.json("eventId", eventId));
        assertEquals(ResponseCode.NOT_FOUND, traversal.code());
        assertEquals("Event image not found", traversal.message());
    }

    @Test
    void invalidImageIdentifiersAreRejectedWithValidationErrors() {
        createEventWithImage("Validation Image Event", TestSupport.jpegBytes());

        List<JsonObject> invalid = List.of(
                new JsonObject(),
                TestSupport.json("eventId", 0),
                TestSupport.json("eventId", -1),
                TestSupport.json("eventId", -999),
                TestSupport.json("eventId", "1"),
                TestSupport.json("eventId", "abc"),
                TestSupport.json("eventId", 1.5),
                TestSupport.json("eventId", true),
                TestSupport.json("eventId", ""));
        for (JsonObject payload : invalid) {
            Message.Response response = publicCall(Command.GET_EVENT_IMAGE, payload);
            assertEquals(ResponseCode.VALIDATION_ERROR, response.code(), "payload: " + payload);
        }

        JsonObject explicitNull = new JsonObject();
        explicitNull.add("eventId", JsonNull.INSTANCE);
        assertEquals(ResponseCode.VALIDATION_ERROR,
                publicCall(Command.GET_EVENT_IMAGE, explicitNull).code());
        assertEquals(ResponseCode.VALIDATION_ERROR,
                publicCall(Command.GET_EVENT_IMAGE, null).code());

        JsonObject hugeId = new JsonObject();
        hugeId.add("eventId", new JsonPrimitive(new java.math.BigInteger("999999999999999999999999999")));
        assertEquals(ResponseCode.VALIDATION_ERROR,
                publicCall(Command.GET_EVENT_IMAGE, hugeId).code());
    }

    @Test
    void uploadSizeLimitsAndContentValidationAreEnforced() throws Exception {
        // Protocol-level: an encoded image beyond the 6 MiB limit is rejected before storage.
        String oversizedEncoded = "A".repeat(ImageStore.MAX_ENCODED_LENGTH + 4);
        JsonObject tooLargePayload = TestSupport.eventPayload("Oversized Image", 10, 0);
        tooLargePayload.addProperty("imageBase64", oversizedEncoded);
        Message.Response uploadTooLarge = admin(Command.CREATE_EVENT, tooLargePayload);
        assertTrue(uploadTooLarge.code() == ResponseCode.VALIDATION_ERROR
                        || uploadTooLarge.code() == ResponseCode.PAYLOAD_TOO_LARGE,
                "oversized upload must be rejected, got " + uploadTooLarge.code());
        assertFalse(uploadTooLarge.success());

        // ImageStore itself reports PAYLOAD_TOO_LARGE for > 6 MiB of raw data.
        byte[] rawOverLimit = new byte[ImageStore.MAX_RAW_BYTES + 1];
        rawOverLimit[0] = (byte) 0xFF;
        rawOverLimit[1] = (byte) 0xD8;
        String encodedOverLimit = Base64.getEncoder().encodeToString(rawOverLimit);
        ServiceException direct = org.junit.jupiter.api.Assertions.assertThrows(ServiceException.class,
                () -> services.images().store(encodedOverLimit));
        assertEquals(ResponseCode.PAYLOAD_TOO_LARGE, direct.getCode());

        // Invalid base64, non-image bytes, and spoofed text files are rejected.
        for (String bad : List.of("AAAA", "bm90LWFuLWltYWdl", "***not-base64***", "data:image/jpeg;base64,AAAA")) {
            JsonObject badPayload = TestSupport.eventPayload("Bad Image", 10, 0);
            badPayload.addProperty("imageBase64", bad);
            Message.Response response = admin(Command.CREATE_EVENT, badPayload);
            assertFalse(response.success(), "invalid image accepted: " + bad);
            assertEquals(ResponseCode.VALIDATION_ERROR, response.code(), "image data: " + bad);
        }

        // Nothing was created and no stray upload files remain.
        assertEquals(0, admin(Command.GET_ADMIN_EVENTS, new JsonObject())
                .payload().getAsJsonArray("events").size());
        try (var files = Files.list(services.config().uploads)) {
            assertEquals(0, files.count(), "failed uploads must not leave files behind");
        }

        // A real image just under the limit is accepted, stored, and retrievable once published.
        long okId = createEventWithImage("Valid Image", TestSupport.jpegBytes());
        assertTrue(admin(Command.PUBLISH_EVENT, TestSupport.json("eventId", okId)).success());
        Message.Response ok = publicCall(Command.GET_EVENT_IMAGE, TestSupport.json("eventId", okId));
        assertTrue(ok.success());
        assertTrue(ok.payload().get("data").getAsString().length() <= ImageStore.MAX_ENCODED_LENGTH);
    }
}
