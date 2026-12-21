package com.qrevent.registration;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.qrevent.Config;
import com.qrevent.RateLimiter;
import com.qrevent.ServiceException;
import com.qrevent.db.Database;
import com.qrevent.db.Repositories;
import com.qrevent.db.Transactions;
import com.qrevent.event.EventService;
import com.qrevent.protocol.Payload;
import com.qrevent.protocol.ResponseCode;
import com.qrevent.tickets.QrTickets;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Public registration and self-service status/ticket lookups.
 *
 * <p>Capacity and duplicate checks run inside one immediate transaction
 * scoped to the selected event, so concurrent requests can never overbook.</p>
 */
public final class RegistrationService {

    private static final Logger LOGGER = Logger.getLogger(RegistrationService.class.getName());

    private final Config config;
    private final RegistrationValidator validator;
    private final ImageStore images;
    private final RateLimiter limiter;
    private final RateLimiter lookupLimiter;
    private final SecureRandom random = new SecureRandom();

    public RegistrationService(Config config, RegistrationValidator validator,
                               ImageStore images, RateLimiter limiter, RateLimiter lookupLimiter) {
        this.config = config;
        this.validator = validator;
        this.images = images;
        this.limiter = limiter;
        this.lookupLimiter = lookupLimiter;
    }

    public long register(JsonObject payload, String remoteAddress) throws ServiceException {
        if (limiter.isBlocked(remoteAddress)) {
            throw new ServiceException(ResponseCode.RATE_LIMITED,
                    "Too many registration attempts. Please try again later");
        }
        long eventId = Payload.positiveLong(payload, "eventId");
        Repositories.EventRow event = loadEvent(eventId);
        LocalDateTime now = LocalDateTime.now();
        checkWindow(event, now);
        int occupiedBefore = occupiedSeats(eventId);
        if (occupiedBefore >= event.maxCapacity()) {
            throw new ServiceException(ResponseCode.CAPACITY_FULL, "The event is full");
        }
        RegistrationValidator.Validated registration = validator.validate(payload, event.paymentRequired());
        limiter.record(remoteAddress);

        String stored = "";
        if (registration.paymentProofBase64() != null) {
            stored = images.store(registration.paymentProofBase64());
        }
        try {
            return persist(eventId, registration, stored);
        } catch (ServiceException | RuntimeException | Error e) {
            if (!stored.isEmpty()) {
                images.delete(stored);
            }
            throw e;
        }
    }

    private Repositories.EventRow loadEvent(long eventId) throws ServiceException {
        try (Connection connection = Database.openExisting(config.database)) {
            Repositories.EventRow event = Repositories.Events.findById(connection, eventId);
            if (event == null) {
                throw new ServiceException(ResponseCode.NOT_FOUND, "Event not found");
            }
            return event;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to load the event");
        }
    }

    private int occupiedSeats(long eventId) throws ServiceException {
        try (Connection connection = Database.openExisting(config.database)) {
            return Repositories.Events.countOccupiedSeats(connection, eventId);
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to load the event");
        }
    }

    private long persist(long eventId, RegistrationValidator.Validated registration, String stored)
            throws ServiceException {
        List<RegistrationValidator.Person> people = registration.people();
        List<String> emails = registration.emails();
        try {
            return Transactions.immediate(config.database, connection -> {
                Repositories.EventRow event = Repositories.Events.findById(connection, eventId);
                if (event == null) {
                    throw abort(new ServiceException(ResponseCode.NOT_FOUND, "Event not found"));
                }
                try {
                    checkWindow(event, LocalDateTime.now());
                } catch (ServiceException e) {
                    throw new Transactions.Abort(e);
                }
                String activeEmail = Repositories.Attendees.firstActiveEmail(connection, eventId, emails);
                if (activeEmail != null) {
                    // Never reveal which address is already registered.
                    throw abort(new ServiceException(ResponseCode.CONFLICT,
                            "One of the email addresses is already registered for this event"));
                }
                int occupied = Repositories.Events.countOccupiedSeats(connection, eventId);
                if ((long) occupied + people.size() > event.maxCapacity()) {
                    throw abort(new ServiceException(ResponseCode.CAPACITY_FULL, "The event is full"));
                }
                long registrationId = Repositories.Registrations.insertPending(connection,
                        eventId, registration.name(), registration.phone(), registration.email(), stored);
                Set<String> used = new HashSet<>();
                for (RegistrationValidator.Person person : people) {
                    Repositories.Attendees.insert(connection, eventId, registrationId, person.name(),
                            person.email(), person.leader(), uniqueToken(connection, used));
                }
                return registrationId;
            });
        } catch (SQLException e) {
            if (Transactions.isBusy(e)) {
                throw new ServiceException(ResponseCode.SERVER_BUSY, "Server is busy, please try again");
            }
            LOGGER.log(Level.SEVERE, "Registration transaction failed: " + e.getClass().getSimpleName());
            throw new ServiceException(ResponseCode.INTERNAL_ERROR, "Registration could not be completed");
        }
    }

    // ------------------------------------------------------------------
    // participant self-service (registration id + email proof)
    // ------------------------------------------------------------------

    public JsonObject registrationStatus(JsonObject payload, String remoteAddress) throws ServiceException {
        if (lookupLimiter.isBlocked(remoteAddress)) {
            throw new ServiceException(ResponseCode.RATE_LIMITED,
                    "Too many lookup attempts. Please try again later");
        }
        long registrationId = Payload.positiveLong(payload, "registrationId");
        String email = lookupEmail(payload);
        lookupLimiter.record(remoteAddress);
        try (Connection connection = Database.openExisting(config.database)) {
            Repositories.RegistrationRow row =
                    Repositories.Registrations.findByParticipant(connection, registrationId, email);
            if (row == null) {
                throw new ServiceException(ResponseCode.NOT_FOUND, "Registration not found");
            }
            Repositories.EventRow event = Repositories.Events.findById(connection, row.eventId());
            JsonObject response = new JsonObject();
            response.addProperty("registrationId", row.id());
            response.addProperty("eventId", row.eventId());
            response.addProperty("status", row.status());
            response.addProperty("note", row.note());
            response.addProperty("createdAt", row.createdAt());
            response.addProperty("decidedAt", row.decidedAt());
            if (event != null) {
                response.addProperty("eventName", event.name());
                response.addProperty("eventStartDatetime", event.startDatetime());
                response.addProperty("eventLocation", event.location());
                response.addProperty("ticketPrice", event.ticketPrice());
                response.addProperty("currency", event.currency());
                response.addProperty("eventStatus", event.status());
            }
            boolean approved = "accepted".equals(row.status());
            JsonArray attendees = new JsonArray();
            for (Repositories.AttendeeRow attendee
                    : Repositories.Attendees.findByRegistration(connection, registrationId)) {
                JsonObject item = new JsonObject();
                item.addProperty("attendeeId", attendee.id());
                item.addProperty("name", attendee.name());
                item.addProperty("leader", attendee.leader());
                item.addProperty("checkedIn", attendee.used());
                item.addProperty("checkedInAt", attendee.usedAt());
                item.addProperty("ticketAvailable", approved);
                attendees.add(item);
            }
            response.add("attendees", attendees);
            return response;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to load the registration");
        }
    }

    public JsonObject myTicketQr(JsonObject payload, String remoteAddress) throws ServiceException {
        if (lookupLimiter.isBlocked(remoteAddress)) {
            throw new ServiceException(ResponseCode.RATE_LIMITED,
                    "Too many lookup attempts. Please try again later");
        }
        long registrationId = Payload.positiveLong(payload, "registrationId");
        long attendeeId = Payload.positiveLong(payload, "attendeeId");
        String email = lookupEmail(payload);
        lookupLimiter.record(remoteAddress);
        final String eventName;
        final String eventDate;
        final String attendeeName;
        final String token;
        final boolean used;
        try (Connection connection = Database.openExisting(config.database)) {
            Repositories.RegistrationRow row =
                    Repositories.Registrations.findByParticipant(connection, registrationId, email);
            if (row == null) {
                throw new ServiceException(ResponseCode.NOT_FOUND, "Registration not found");
            }
            Repositories.AttendeeInfo info = Repositories.Attendees.findById(connection, attendeeId);
            if (info == null || info.registrationId() != registrationId || info.eventId() != row.eventId()) {
                throw new ServiceException(ResponseCode.NOT_FOUND, "Attendee not found");
            }
            if (!"accepted".equals(row.status())) {
                throw new ServiceException(ResponseCode.CONFLICT, "Registration is not accepted");
            }
            Repositories.EventRow event = Repositories.Events.findById(connection, row.eventId());
            eventName = event == null ? "" : event.name();
            eventDate = event == null ? null : event.startDatetime();
            attendeeName = info.name();
            token = info.token();
            used = info.used();
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to load the ticket");
        }
        byte[] png = QrTickets.ticketPng(eventName, eventDate, attendeeName, token, used ? "USED" : "VALID");
        JsonObject response = new JsonObject();
        response.addProperty("registrationId", registrationId);
        response.addProperty("attendeeId", attendeeId);
        response.addProperty("eventName", eventName);
        response.addProperty("eventDate", eventDate);
        response.addProperty("attendeeName", attendeeName);
        response.addProperty("ticketStatus", used ? "USED" : "VALID");
        response.addProperty("mimeType", "image/png");
        response.addProperty("data", Base64.getEncoder().encodeToString(png));
        return response;
    }

    private static String lookupEmail(JsonObject payload) throws ServiceException {
        String raw = Payload.string(payload, "email", 254);
        String normalized = RegistrationValidator.normalizeEmail(raw);
        if (normalized.isEmpty()) {
            throw Payload.invalid("Invalid email address");
        }
        return normalized;
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    /** Window/status checks shared by the pre-check and the transactional check. */
    private static void checkWindow(Repositories.EventRow event, LocalDateTime now) throws ServiceException {
        if (EventService.CANCELLED.equals(event.status())) {
            throw new ServiceException(ResponseCode.CONFLICT, "Event is cancelled");
        }
        if (!EventService.PUBLISHED.equals(event.status())) {
            throw new ServiceException(ResponseCode.CONFLICT, "Event is not open for registration");
        }
        if (event.registrationOpens() != null && !event.registrationOpens().isBlank()
                && now.isBefore(EventService.parseStored(event.registrationOpens()))) {
            throw new ServiceException(ResponseCode.CONFLICT, "Registration has not opened yet");
        }
        if (event.registrationDeadline() != null && !event.registrationDeadline().isBlank()
                && now.isAfter(EventService.parseStored(event.registrationDeadline()))) {
            throw new ServiceException(ResponseCode.CONFLICT, "Registration is closed");
        }
        if (event.endDatetime() != null && !event.endDatetime().isBlank()
                && now.isAfter(EventService.parseStored(event.endDatetime()))) {
            throw new ServiceException(ResponseCode.CONFLICT, "Registration is closed");
        }
    }

    private String uniqueToken(Connection connection, Set<String> used) throws SQLException {
        for (int attempt = 0; attempt < 8; attempt++) {
            byte[] bytes = new byte[16];
            random.nextBytes(bytes);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            if (used.add(token) && !Repositories.Attendees.tokenExists(connection, token)) {
                return token;
            }
            used.remove(token);
        }
        throw new SQLException("Unable to generate a unique attendee token");
    }

    private static Transactions.Abort abort(ServiceException failure) {
        return new Transactions.Abort(failure);
    }

    private static ServiceException sqlFailure(SQLException e, String safeMessage) {
        if (Transactions.isBusy(e)) {
            return new ServiceException(ResponseCode.SERVER_BUSY, "Server is busy, please try again");
        }
        LOGGER.log(Level.SEVERE, "Registration database operation failed: " + e.getClass().getSimpleName());
        return new ServiceException(ResponseCode.INTERNAL_ERROR, safeMessage);
    }
}
