package com.qrevent.event;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.qrevent.Config;
import com.qrevent.ServiceException;
import com.qrevent.db.Database;
import com.qrevent.db.Repositories;
import com.qrevent.db.Transactions;
import com.qrevent.protocol.Payload;
import com.qrevent.protocol.ResponseCode;
import com.qrevent.registration.ImageStore;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Multi-event domain logic: event CRUD, lifecycle, public catalogue,
 * availability, statistics and the legacy single-event compatibility view.
 *
 * <p>Lifecycle: DRAFT -&gt; PUBLISHED -&gt; CLOSED, and any non-cancelled status
 * can move to CANCELLED. CLOSED can be published again while it is still
 * valid. CANCELLED is terminal. Events are never hard-deleted.</p>
 */
public final class EventService {

    private static final Logger LOGGER = Logger.getLogger(EventService.class.getName());

    public static final String DRAFT = "DRAFT";
    public static final String PUBLISHED = "PUBLISHED";
    public static final String CLOSED = "CLOSED";
    public static final String CANCELLED = "CANCELLED";
    public static final Set<String> STATUSES = Set.of(DRAFT, PUBLISHED, CLOSED, CANCELLED);

    public static final String AVAILABILITY_OPEN = "REGISTRATION_OPEN";
    public static final String AVAILABILITY_UPCOMING = "UPCOMING";
    public static final String AVAILABILITY_FULL = "FULLY_BOOKED";
    public static final String AVAILABILITY_CLOSED = "REGISTRATION_CLOSED";

    public static final DateTimeFormatter STORAGE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm");
    private static final DateTimeFormatter SECONDS_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private final Config config;
    private final ImageStore images;

    public EventService(Config config, ImageStore images) {
        this.config = config;
        this.images = images;
    }

    // ------------------------------------------------------------------
    // public operations
    // ------------------------------------------------------------------

    public JsonObject publishedEvents() throws ServiceException {
        try (Connection c = Database.openExisting(config.database)) {
            LocalDateTime now = LocalDateTime.now();
            JsonArray events = new JsonArray();
            for (Repositories.EventRow row : Repositories.Events.listPublic(c)) {
                int occupied = Repositories.Events.countOccupiedSeats(c, row.id());
                events.add(publicEventJson(row, occupied, now));
            }
            JsonObject response = new JsonObject();
            response.add("events", events);
            response.addProperty("maxCompanions", config.maxCompanions);
            return response;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to load events");
        }
    }

    public JsonObject eventDetails(JsonObject payload) throws ServiceException {
        long eventId = Payload.positiveLong(payload, "eventId");
        try (Connection c = Database.openExisting(config.database)) {
            Repositories.EventRow row = Repositories.Events.findById(c, eventId);
            if (row == null || DRAFT.equals(row.status())) {
                throw new ServiceException(ResponseCode.NOT_FOUND, "Event not found");
            }
            int occupied = Repositories.Events.countOccupiedSeats(c, eventId);
            JsonObject response = new JsonObject();
            response.add("event", publicEventJson(row, occupied, LocalDateTime.now()));
            return response;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to load the event");
        }
    }

    public JsonObject eventImage(JsonObject payload) throws ServiceException {
        long eventId = Payload.positiveLong(payload, "eventId");
        final String stored;
        try (Connection c = Database.openExisting(config.database)) {
            Repositories.EventRow row = Repositories.Events.findById(c, eventId);
            if (row == null || DRAFT.equals(row.status()) || row.imagePath() == null || row.imagePath().isBlank()) {
                throw new ServiceException(ResponseCode.NOT_FOUND, "Event image not found");
            }
            stored = row.imagePath();
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to load the event image");
        }
        byte[] bytes;
        try {
            bytes = images.read(stored);
        } catch (ServiceException e) {
            // ImageStore uses payment-proof wording; never leak it for event covers.
            if (e.getCode() == ResponseCode.NOT_FOUND) {
                throw new ServiceException(ResponseCode.NOT_FOUND, "Event image not found");
            }
            throw e;
        }
        if (bytes == null || bytes.length == 0 || bytes.length > ImageStore.MAX_RAW_BYTES
                || !completeJpeg(bytes)) {
            LOGGER.warning("Stored event image is missing, oversized, or not a complete JPEG: event " + eventId);
            throw new ServiceException(ResponseCode.NOT_FOUND, "Event image not found");
        }
        JsonObject response = new JsonObject();
        response.addProperty("eventId", eventId);
        response.addProperty("mimeType", "image/jpeg");
        response.addProperty("data", java.util.Base64.getEncoder().encodeToString(bytes));
        return response;
    }

    /** A stored cover image must be bounded by the JPEG SOI/EOI markers. */
    private static boolean completeJpeg(byte[] bytes) {
        return bytes.length >= 4
                && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8
                && (bytes[bytes.length - 2] & 0xFF) == 0xFF && (bytes[bytes.length - 1] & 0xFF) == 0xD9;
    }

    /**
     * Backward-compatible single-event view used by the deprecated
     * GET_PUBLIC_CONFIG command. It describes the legacy event created by the
     * migration, or the first event when the database has events but no legacy
     * marker.
     */
    public JsonObject legacyPublicConfig() throws ServiceException {
        try (Connection c = Database.openExisting(config.database)) {
            Map<String, String> settings = Repositories.Settings.findAll(c);
            Repositories.EventRow legacy = null;
            String legacyId = settings.get("legacy_event_id");
            if (legacyId != null) {
                try {
                    legacy = Repositories.Events.findById(c, Long.parseLong(legacyId.trim()));
                } catch (NumberFormatException ignored) {
                    legacy = null;
                }
            }
            if (legacy == null) {
                for (Repositories.EventRow candidate : Repositories.Events.listAll(c)) {
                    if (!DRAFT.equals(candidate.status())) {
                        legacy = candidate;
                        break;
                    }
                }
            }
            JsonObject payload = new JsonObject();
            int remaining;
            if (legacy != null) {
                int occupied = Repositories.Events.countOccupiedSeats(c, legacy.id());
                remaining = Math.max(0, legacy.maxCapacity() - occupied);
                payload.addProperty("eventId", legacy.id());
                payload.addProperty("eventName", legacy.name());
                payload.addProperty("paymentNote", legacy.paymentInstructions());
                payload.addProperty("vodafoneCash", legacy.vodafoneCash());
                payload.addProperty("instapay", legacy.instapay());
                payload.addProperty("price", legacy.ticketPrice());
                payload.addProperty("closed",
                        !isRegistrationOpen(legacy, occupied, LocalDateTime.now()));
            } else {
                remaining = Math.max(0, config.maxSeats);
                payload.addProperty("eventName", config.eventName);
                payload.addProperty("paymentNote", config.paymentNote);
                payload.addProperty("vodafoneCash", config.vodafoneCash);
                payload.addProperty("instapay", config.instapay);
                payload.addProperty("price", config.ticketPrice);
                payload.addProperty("closed", true);
            }
            String badgeMode = settings.getOrDefault("badge_mode", "hidden");
            if ("real".equals(badgeMode)) {
                payload.addProperty("badge", remaining);
            } else if ("custom".equals(badgeMode)) {
                payload.addProperty("badge", parseInt(settings.get("badge_number")));
            } else {
                payload.add("badge", com.google.gson.JsonNull.INSTANCE);
            }
            payload.addProperty("maxCompanions", config.maxCompanions);
            return payload;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to load event configuration");
        }
    }

    // ------------------------------------------------------------------
    // admin operations
    // ------------------------------------------------------------------

    public JsonObject createEvent(JsonObject payload) throws ServiceException {
        Fields f = parseFields(payload);
        String stored = null;
        if (f.imageBase64() != null) {
            stored = images.store(f.imageBase64());
        }
        final String imagePath = stored;
        try {
            long id = Transactions.immediate(config.database, c -> {
                Repositories.EventWrite write = f.toWrite(imagePath, DRAFT);
                return Repositories.Events.insert(c, write);
            });
            JsonObject response = new JsonObject();
            response.addProperty("eventId", id);
            response.addProperty("status", DRAFT);
            response.addProperty("imageAvailable", imagePath != null);
            return response;
        } catch (SQLException e) {
            cleanupNewImage(imagePath);
            throw sqlFailure(e, "Unable to create the event");
        } catch (ServiceException | RuntimeException | Error e) {
            cleanupNewImage(imagePath);
            throw e;
        }
    }

    public JsonObject updateEvent(JsonObject payload) throws ServiceException {
        long eventId = Payload.positiveLong(payload, "eventId");
        Fields f = parseFields(payload);
        String stored = null;
        if (f.imageBase64() != null) {
            stored = images.store(f.imageBase64());
        }
        final String newImage = stored;
        final String[] oldImage = new String[1];
        try {
            Transactions.immediate(config.database, c -> {
                Repositories.EventRow existing = requireEventInTransaction(c, eventId);
                if (CANCELLED.equals(existing.status())) {
                    throw abort(ResponseCode.CONFLICT, "Cancelled events cannot be edited");
                }
                if (!DRAFT.equals(existing.status())) {
                    try {
                        validateShape(f.toWrite(existing.imagePath(), existing.status()));
                    } catch (ServiceException e) {
                        throw new Transactions.Abort(e);
                    }
                }
                int reserved = Repositories.Events.countOccupiedSeats(c, eventId);
                if (f.maxCapacity() < reserved) {
                    throw abort(ResponseCode.CONFLICT,
                            "Capacity cannot be lower than the already reserved seats (" + reserved + ")");
                }
                String imagePath;
                if (newImage != null) {
                    imagePath = newImage;
                } else if (f.removeImage()) {
                    imagePath = null;
                } else {
                    imagePath = existing.imagePath();
                }
                if (imagePath != null && imagePath.isBlank()) {
                    imagePath = null;
                }
                oldImage[0] = existing.imagePath();
                Repositories.EventWrite write = f.toWrite(imagePath, existing.status());
                if (!Repositories.Events.update(c, eventId, write)) {
                    throw abort(ResponseCode.NOT_FOUND, "Event not found");
                }
                return null;
            });
        } catch (SQLException e) {
            cleanupNewImage(newImage);
            throw sqlFailure(e, "Unable to update the event");
        } catch (ServiceException | RuntimeException | Error e) {
            cleanupNewImage(newImage);
            throw e;
        }
        if ((newImage != null || f.removeImage()) && oldImage[0] != null && !oldImage[0].isBlank()) {
            images.delete(oldImage[0]);
        }
        try (Connection c = Database.openExisting(config.database)) {
            Repositories.EventRow updated = Repositories.Events.findById(c, eventId);
            JsonObject response = new JsonObject();
            response.addProperty("eventId", eventId);
            response.addProperty("status", updated == null ? null : updated.status());
            response.addProperty("imageAvailable", updated != null && updated.imagePath() != null
                    && !updated.imagePath().isBlank());
            return response;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to load the updated event");
        }
    }

    public JsonObject publishEvent(JsonObject payload) throws ServiceException {
        long eventId = Payload.positiveLong(payload, "eventId");
        try {
            Transactions.immediate(config.database, c -> {
                Repositories.EventRow row = requireEventInTransaction(c, eventId);
                if (!DRAFT.equals(row.status()) && !CLOSED.equals(row.status())) {
                    throw abort(ResponseCode.CONFLICT,
                            "Only draft or closed events can be published (current status: " + row.status() + ")");
                }
                validateForPublish(row, LocalDateTime.now());
                if (!Repositories.Events.updateStatus(c, eventId, PUBLISHED)) {
                    throw abort(ResponseCode.NOT_FOUND, "Event not found");
                }
                return null;
            });
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to publish the event");
        }
        return statusResponse(eventId, PUBLISHED);
    }

    public JsonObject closeEventRegistration(JsonObject payload) throws ServiceException {
        long eventId = Payload.positiveLong(payload, "eventId");
        try {
            Transactions.immediate(config.database, c -> {
                Repositories.EventRow row = requireEventInTransaction(c, eventId);
                if (!PUBLISHED.equals(row.status())) {
                    throw abort(ResponseCode.CONFLICT,
                            "Only a published event can have its registration closed (current status: "
                                    + row.status() + ")");
                }
                if (!Repositories.Events.updateStatus(c, eventId, CLOSED)) {
                    throw abort(ResponseCode.NOT_FOUND, "Event not found");
                }
                return null;
            });
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to close registration");
        }
        return statusResponse(eventId, CLOSED);
    }

    public JsonObject cancelEvent(JsonObject payload) throws ServiceException {
        long eventId = Payload.positiveLong(payload, "eventId");
        try {
            Transactions.immediate(config.database, c -> {
                Repositories.EventRow row = requireEventInTransaction(c, eventId);
                if (CANCELLED.equals(row.status())) {
                    throw abort(ResponseCode.CONFLICT, "Event is already cancelled");
                }
                if (!Repositories.Events.updateStatus(c, eventId, CANCELLED)) {
                    throw abort(ResponseCode.NOT_FOUND, "Event not found");
                }
                return null;
            });
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to cancel the event");
        }
        return statusResponse(eventId, CANCELLED);
    }

    public JsonObject adminEvents(JsonObject payload) throws ServiceException {
        String status = Payload.optionalString(payload, "status", "", 20).toUpperCase(Locale.ROOT);
        if (!status.isEmpty() && !"ALL".equals(status) && !STATUSES.contains(status)) {
            throw Payload.invalid("status must be DRAFT, PUBLISHED, CLOSED, CANCELLED, or ALL");
        }
        String query = Payload.optionalString(payload, "query", "", 100).toLowerCase(Locale.ROOT);
        try (Connection c = Database.openExisting(config.database)) {
            LocalDateTime now = LocalDateTime.now();
            List<Repositories.EventRow> all = Repositories.Events.listAll(c);
            JsonArray array = new JsonArray();
            int published = 0;
            int draft = 0;
            int closed = 0;
            int cancelled = 0;
            int totalRegistrations = 0;
            int totalApprovedAttendees = 0;
            for (Repositories.EventRow row : all) {
                Stats stats = stats(c, row, now);
                totalRegistrations += stats.totalRegistrations();
                totalApprovedAttendees += stats.approvedAttendees();
                switch (row.status()) {
                    case PUBLISHED -> published++;
                    case DRAFT -> draft++;
                    case CLOSED -> closed++;
                    case CANCELLED -> cancelled++;
                    default -> { }
                }
                if (!status.isEmpty() && !"ALL".equals(status) && !status.equals(row.status())) {
                    continue;
                }
                if (!query.isEmpty() && !row.name().toLowerCase(Locale.ROOT).contains(query)
                        && !row.location().toLowerCase(Locale.ROOT).contains(query)
                        && !String.valueOf(row.id()).equals(query)) {
                    continue;
                }
                array.add(adminEventJson(row, stats));
            }
            JsonObject dashboard = new JsonObject();
            dashboard.addProperty("totalEvents", all.size());
            dashboard.addProperty("publishedEvents", published);
            dashboard.addProperty("draftEvents", draft);
            dashboard.addProperty("closedEvents", closed);
            dashboard.addProperty("cancelledEvents", cancelled);
            dashboard.addProperty("totalRegistrations", totalRegistrations);
            dashboard.addProperty("totalApprovedAttendees", totalApprovedAttendees);
            JsonObject response = new JsonObject();
            response.add("events", array);
            response.add("dashboard", dashboard);
            return response;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to load events");
        }
    }

    public JsonObject eventStatistics(JsonObject payload) throws ServiceException {
        long eventId = Payload.positiveLong(payload, "eventId");
        try (Connection c = Database.openExisting(config.database)) {
            Repositories.EventRow row = requireEvent(c, eventId);
            LocalDateTime now = LocalDateTime.now();
            Stats stats = stats(c, row, now);
            return statisticsJson(row, stats);
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to load event statistics");
        }
    }

    public JsonObject statisticsJson(Repositories.EventRow row, Stats stats) {
        JsonObject json = new JsonObject();
        json.addProperty("eventId", row.id());
        json.addProperty("name", row.name());
        json.addProperty("status", row.status());
        json.addProperty("availability", stats.availability());
        json.addProperty("startDatetime", row.startDatetime());
        json.addProperty("endDatetime", row.endDatetime());
        json.addProperty("location", row.location());
        json.addProperty("ticketPrice", row.ticketPrice());
        json.addProperty("currency", row.currency());
        json.addProperty("registrationDeadline", row.registrationDeadline());
        json.addProperty("maxCapacity", row.maxCapacity());
        json.addProperty("reservedSeats", stats.reservedSeats());
        json.addProperty("remainingCapacity", stats.remainingSeats());
        json.addProperty("totalRegistrations", stats.totalRegistrations());
        json.addProperty("pendingRegistrations", stats.pendingRegistrations());
        json.addProperty("approvedRegistrations", stats.approvedRegistrations());
        json.addProperty("rejectedRegistrations", stats.rejectedRegistrations());
        json.addProperty("totalAttendees", stats.totalAttendees());
        json.addProperty("pendingAttendees", stats.pendingAttendees());
        json.addProperty("approvedAttendees", stats.approvedAttendees());
        json.addProperty("rejectedAttendees", stats.rejectedAttendees());
        json.addProperty("checkedInAttendees", stats.checkedIn());
        json.addProperty("attendancePercentage", stats.attendancePercentage());
        return json;
    }

    // ------------------------------------------------------------------
    // shared helpers (also used by AdminService, RegistrationService, VolunteerService)
    // ------------------------------------------------------------------

    /**
     * Transaction-body variant of {@link #requireEvent}: converts NOT_FOUND into
     * an {@link Transactions.Abort} so the transaction rolls back and the
     * ServiceException surfaces from {@link Transactions#immediate}.
     */
    private static Repositories.EventRow requireEventInTransaction(Connection c, long eventId)
            throws SQLException {
        Repositories.EventRow row = Repositories.Events.findById(c, eventId);
        if (row == null) {
            throw abort(ResponseCode.NOT_FOUND, "Event not found");
        }
        return row;
    }

    /** Loads an event or throws NOT_FOUND. */
    public static Repositories.EventRow requireEvent(Connection c, long eventId) throws SQLException, ServiceException {
        Repositories.EventRow row = Repositories.Events.findById(c, eventId);
        if (row == null) {
            throw new ServiceException(ResponseCode.NOT_FOUND, "Event not found");
        }
        return row;
    }

    /**
     * Availability shown to clients:
     * REGISTRATION_OPEN, UPCOMING, FULLY_BOOKED, REGISTRATION_CLOSED, or CANCELLED.
     */
    public static String availability(Repositories.EventRow event, int occupiedSeats, LocalDateTime now) {
        if (CANCELLED.equals(event.status())) {
            return CANCELLED;
        }
        if (DRAFT.equals(event.status())) {
            return DRAFT;
        }
        if (CLOSED.equals(event.status())) {
            return AVAILABILITY_CLOSED;
        }
        if (event.registrationOpens() != null && !event.registrationOpens().isBlank()
                && now.isBefore(parseStored(event.registrationOpens()))) {
            return AVAILABILITY_UPCOMING;
        }
        if (event.registrationDeadline() != null && !event.registrationDeadline().isBlank()
                && now.isAfter(parseStored(event.registrationDeadline()))) {
            return AVAILABILITY_CLOSED;
        }
        if (event.endDatetime() != null && !event.endDatetime().isBlank()
                && now.isAfter(parseStored(event.endDatetime()))) {
            return AVAILABILITY_CLOSED;
        }
        if (occupiedSeats >= event.maxCapacity()) {
            return AVAILABILITY_FULL;
        }
        return AVAILABILITY_OPEN;
    }

    /**
     * Registration is allowed only for PUBLISHED events whose opening time has
     * passed, whose deadline and end are still in the future, and that still
     * have seats for at least the requesting party.
     */
    public static boolean isRegistrationOpen(Repositories.EventRow event, int occupiedSeats, LocalDateTime now) {
        return AVAILABILITY_OPEN.equals(availability(event, occupiedSeats, now));
    }

    /** Pending and accepted registrations (including companions) reserve seats. */
    public Stats stats(Connection c, Repositories.EventRow event, LocalDateTime now) throws SQLException {
        Map<String, Integer> regs = Repositories.Registrations.countByStatus(c, event.id());
        Map<String, Integer> atts = Repositories.Events.countAttendeesByStatus(c, event.id());
        int pendingRegs = regs.getOrDefault("pending", 0);
        int approvedRegs = regs.getOrDefault("accepted", 0);
        int rejectedRegs = regs.getOrDefault("rejected", 0);
        int pendingAtt = atts.getOrDefault("pending", 0);
        int approvedAtt = atts.getOrDefault("accepted", 0);
        int rejectedAtt = atts.getOrDefault("rejected", 0);
        int reserved = pendingAtt + approvedAtt;
        int checkedIn = Repositories.Events.countCheckedIn(c, event.id());
        double percentage = approvedAtt == 0 ? 0.0
                : Math.round(checkedIn * 1000.0 / approvedAtt) / 10.0;
        String availability = availability(event, reserved, now);
        boolean open = AVAILABILITY_OPEN.equals(availability);
        return new Stats(pendingRegs, approvedRegs, rejectedRegs, pendingRegs + approvedRegs + rejectedRegs,
                pendingAtt, approvedAtt, rejectedAtt, pendingAtt + approvedAtt + rejectedAtt,
                reserved, Math.max(0, event.maxCapacity() - reserved), checkedIn, percentage,
                availability, open);
    }

    public static LocalDateTime parseStored(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return LocalDateTime.parse(value.trim(), STORAGE_FORMAT);
    }

    // ------------------------------------------------------------------
    // internals
    // ------------------------------------------------------------------

    private JsonObject statusResponse(long eventId, String status) {
        JsonObject response = new JsonObject();
        response.addProperty("eventId", eventId);
        response.addProperty("status", status);
        return response;
    }

    private JsonObject publicEventJson(Repositories.EventRow row, int occupied, LocalDateTime now) {
        JsonObject json = new JsonObject();
        json.addProperty("id", row.id());
        json.addProperty("name", row.name());
        json.addProperty("description", row.description());
        json.addProperty("startDatetime", row.startDatetime());
        json.addProperty("endDatetime", row.endDatetime());
        json.addProperty("location", row.location());
        json.addProperty("imageAvailable", row.imagePath() != null && !row.imagePath().isBlank());
        json.addProperty("ticketPrice", row.ticketPrice());
        json.addProperty("currency", row.currency());
        json.addProperty("maxCapacity", row.maxCapacity());
        json.addProperty("remainingSeats", Math.max(0, row.maxCapacity() - occupied));
        json.addProperty("registrationDeadline", row.registrationDeadline());
        json.addProperty("registrationOpens", row.registrationOpens());
        json.addProperty("paymentRequired", row.paymentRequired());
        json.addProperty("paymentInstructions", row.paymentInstructions());
        json.addProperty("vodafoneCash", row.vodafoneCash());
        json.addProperty("instapay", row.instapay());
        json.addProperty("status", row.status());
        json.addProperty("availability", availability(row, occupied, now));
        json.addProperty("registrationOpen", isRegistrationOpen(row, occupied, now));
        json.addProperty("maxCompanions", config.maxCompanions);
        return json;
    }

    private JsonObject adminEventJson(Repositories.EventRow row, Stats stats) {
        JsonObject json = new JsonObject();
        json.addProperty("id", row.id());
        json.addProperty("name", row.name());
        json.addProperty("description", row.description());
        json.addProperty("startDatetime", row.startDatetime());
        json.addProperty("endDatetime", row.endDatetime());
        json.addProperty("location", row.location());
        json.addProperty("imageAvailable", row.imagePath() != null && !row.imagePath().isBlank());
        json.addProperty("ticketPrice", row.ticketPrice());
        json.addProperty("currency", row.currency());
        json.addProperty("maxCapacity", row.maxCapacity());
        json.addProperty("registrationDeadline", row.registrationDeadline());
        json.addProperty("registrationOpens", row.registrationOpens());
        json.addProperty("paymentRequired", row.paymentRequired());
        json.addProperty("paymentInstructions", row.paymentInstructions());
        json.addProperty("vodafoneCash", row.vodafoneCash());
        json.addProperty("instapay", row.instapay());
        json.addProperty("status", row.status());
        json.addProperty("availability", stats.availability());
        json.addProperty("registrationOpen", stats.registrationOpen());
        json.addProperty("createdAt", row.createdAt());
        json.addProperty("updatedAt", row.updatedAt());
        json.addProperty("reservedSeats", stats.reservedSeats());
        json.addProperty("remainingSeats", stats.remainingSeats());
        json.addProperty("pendingRegistrations", stats.pendingRegistrations());
        json.addProperty("approvedRegistrations", stats.approvedRegistrations());
        json.addProperty("rejectedRegistrations", stats.rejectedRegistrations());
        json.addProperty("totalRegistrations", stats.totalRegistrations());
        json.addProperty("pendingAttendees", stats.pendingAttendees());
        json.addProperty("approvedAttendees", stats.approvedAttendees());
        json.addProperty("rejectedAttendees", stats.rejectedAttendees());
        json.addProperty("totalAttendees", stats.totalAttendees());
        json.addProperty("checkedInAttendees", stats.checkedIn());
        json.addProperty("attendancePercentage", stats.attendancePercentage());
        return json;
    }

    private Fields parseFields(JsonObject payload) throws ServiceException {
        if (payload == null) {
            throw Payload.invalid("Invalid event payload");
        }
        String name = requiredText(payload, "name", 3, 150, "Event name must be between 3 and 150 characters");
        String description = optionalText(payload, "description", 5000, "description");
        String location = optionalText(payload, "location", 200, "location");
        String start = normalizeDateTime(optionalRawString(payload, "startDatetime", "startDatetime"), "startDatetime");
        String end = normalizeDateTime(optionalRawString(payload, "endDatetime", "endDatetime"), "endDatetime");
        String deadline = normalizeDateTime(optionalRawString(payload, "registrationDeadline", "registrationDeadline"),
                "registrationDeadline");
        String opens = normalizeDateTime(optionalRawString(payload, "registrationOpens", "registrationOpens"),
                "registrationOpens");
        if (start != null && end != null && !parseStored(end).isAfter(parseStored(start))) {
            throw Payload.invalid("End date and time must be after the start date and time");
        }
        if (deadline != null && end != null && parseStored(deadline).isAfter(parseStored(end))) {
            throw Payload.invalid("Registration deadline must not be after the event end");
        }
        if (opens != null && deadline != null && !parseStored(opens).isBefore(parseStored(deadline))) {
            throw Payload.invalid("Registration opening must be before the registration deadline");
        }
        double price = Payload.optionalNumber(payload, "ticketPrice", 0.0, 0.0, 10_000_000.0);
        price = Math.round(price * 100.0) / 100.0;
        String currency = Payload.optionalString(payload, "currency", config.eventCurrency, 3)
                .toUpperCase(Locale.ROOT);
        if (!currency.matches("[A-Z]{3}")) {
            throw Payload.invalid("currency must be a 3-letter code such as EGP");
        }
        double capacityValue = Payload.optionalNumber(payload, "maxCapacity", 0, 0, 1_000_000);
        if (capacityValue != Math.rint(capacityValue)) {
            throw Payload.invalid("maxCapacity must be a whole number");
        }
        int maxCapacity = (int) capacityValue;
        boolean paymentRequired = Payload.optionalBool(payload, "paymentRequired", price > 0);
        String paymentInstructions = optionalText(payload, "paymentInstructions", 2000, "paymentInstructions");
        String vodafoneCash = optionalText(payload, "vodafoneCash", 100, "vodafoneCash");
        String instapay = optionalText(payload, "instapay", 100, "instapay");
        String imageBase64 = Payload.optionalString(payload, "imageBase64", null, ImageStore.MAX_ENCODED_LENGTH);
        boolean removeImage = Payload.optionalBool(payload, "removeImage", false);
        return new Fields(name, description, start, end, location, price, currency, maxCapacity, deadline, opens,
                paymentRequired, paymentInstructions, vodafoneCash, instapay, imageBase64, removeImage);
    }

    /** Structural checks required before an event can be published or while it is public. */
    private static void validateShape(Repositories.EventWrite w) throws ServiceException {
        if (w.startDatetime() == null) {
            throw Payload.invalid("Start date and time is required");
        }
        if (w.endDatetime() == null) {
            throw Payload.invalid("End date and time is required");
        }
        if (!parseStored(w.endDatetime()).isAfter(parseStored(w.startDatetime()))) {
            throw Payload.invalid("End date and time must be after the start date and time");
        }
        if (w.location() == null || w.location().isBlank()) {
            throw Payload.invalid("Location is required");
        }
        if (w.maxCapacity() < 1) {
            throw Payload.invalid("Maximum capacity must be at least 1");
        }
        if (w.registrationDeadline() == null) {
            throw Payload.invalid("Registration deadline is required");
        }
        if (parseStored(w.registrationDeadline()).isAfter(parseStored(w.endDatetime()))) {
            throw Payload.invalid("Registration deadline must not be after the event end");
        }
        if (w.registrationOpens() != null && !parseStored(w.registrationOpens())
                .isBefore(parseStored(w.registrationDeadline()))) {
            throw Payload.invalid("Registration opening must be before the registration deadline");
        }
        if (w.paymentRequired() && w.paymentInstructions().isBlank()
                && w.vodafoneCash().isBlank() && w.instapay().isBlank()) {
            throw Payload.invalid("Payment instructions are required when payment is required");
        }
    }

    private static void validateForPublish(Repositories.EventRow row, LocalDateTime now) {
        try {
            validateShape(new Repositories.EventWrite(row.name(), row.description(), row.startDatetime(),
                    row.endDatetime(), row.location(), row.imagePath(), row.ticketPrice(), row.currency(),
                    row.maxCapacity(), row.registrationDeadline(), row.registrationOpens(),
                    row.paymentRequired(), row.paymentInstructions(), row.vodafoneCash(), row.instapay(),
                    row.status()));
        } catch (ServiceException e) {
            throw new Transactions.Abort(e);
        }
        if (!parseStored(row.endDatetime()).isAfter(now)) {
            throw abort(ResponseCode.VALIDATION_ERROR, "Cannot publish an event that has already ended");
        }
        if (!parseStored(row.registrationDeadline()).isAfter(now)) {
            throw abort(ResponseCode.VALIDATION_ERROR, "Registration deadline must be in the future");
        }
    }

    public static String normalizeDateTime(String raw, String field) throws ServiceException {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (!trimmed.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}(:\\d{2})?")) {
            throw Payload.invalid(field + " must be a valid date-time (YYYY-MM-DDTHH:MM)");
        }
        try {
            LocalDateTime value = trimmed.length() == 16
                    ? LocalDateTime.parse(trimmed, STORAGE_FORMAT)
                    : LocalDateTime.parse(trimmed, SECONDS_FORMAT);
            return value.format(STORAGE_FORMAT);
        } catch (DateTimeParseException e) {
            throw Payload.invalid(field + " must be a valid date-time (YYYY-MM-DDTHH:MM)");
        }
    }

    private static String optionalRawString(JsonObject payload, String field, String label) throws ServiceException {
        com.google.gson.JsonElement element = payload == null ? null : payload.get(field);
        if (element == null || element.isJsonNull()) {
            return null;
        }
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw Payload.invalid(label + " must be a string");
        }
        String value = element.getAsString();
        if (value.length() > 40) {
            throw Payload.invalid(label + " is too long");
        }
        return value;
    }

    private static String requiredText(JsonObject payload, String field, int min, int max, String error)
            throws ServiceException {
        com.google.gson.JsonElement element = payload.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw Payload.invalid(error);
        }
        String value = com.qrevent.registration.RegistrationValidator.strip(element.getAsString());
        int length = value.codePointCount(0, value.length());
        if (length < min || length > max) {
            throw Payload.invalid(error);
        }
        return value;
    }

    private static String optionalText(JsonObject payload, String field, int max, String label)
            throws ServiceException {
        com.google.gson.JsonElement element = payload.get(field);
        if (element == null || element.isJsonNull()) {
            return "";
        }
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw Payload.invalid(label + " must be a string");
        }
        String value = com.qrevent.registration.RegistrationValidator.strip(element.getAsString());
        if (value.length() > max) {
            throw Payload.invalid(label + " is too long (maximum " + max + " characters)");
        }
        return value;
    }

    private void cleanupNewImage(String stored) {
        if (stored != null) {
            images.delete(stored);
        }
    }

    private static Transactions.Abort abort(ResponseCode code, String message) {
        return new Transactions.Abort(new ServiceException(code, message));
    }

    private static int parseInt(String value) {
        try {
            return value == null ? 0 : Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static ServiceException sqlFailure(SQLException e, String safeMessage) {
        if (Transactions.isBusy(e)) {
            return new ServiceException(ResponseCode.SERVER_BUSY, "Server is busy, please try again");
        }
        LOGGER.log(Level.SEVERE, "Database operation failed: " + e.getClass().getSimpleName());
        return new ServiceException(ResponseCode.INTERNAL_ERROR, safeMessage);
    }

    // ------------------------------------------------------------------
    // records
    // ------------------------------------------------------------------

    public record Stats(int pendingRegistrations, int approvedRegistrations, int rejectedRegistrations,
                        int totalRegistrations, int pendingAttendees, int approvedAttendees,
                        int rejectedAttendees, int totalAttendees, int reservedSeats, int remainingSeats,
                        int checkedIn, double attendancePercentage, String availability,
                        boolean registrationOpen) {
    }

    private record Fields(String name, String description, String startDatetime, String endDatetime,
                          String location, double ticketPrice, String currency, int maxCapacity,
                          String registrationDeadline, String registrationOpens, boolean paymentRequired,
                          String paymentInstructions, String vodafoneCash, String instapay,
                          String imageBase64, boolean removeImage) {

        Repositories.EventWrite toWrite(String imagePath, String status) {
            return new Repositories.EventWrite(name, description, startDatetime, endDatetime, location,
                    imagePath, ticketPrice, currency, maxCapacity, registrationDeadline, registrationOpens,
                    paymentRequired, paymentInstructions, vodafoneCash, instapay, status);
        }
    }
}
