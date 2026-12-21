package com.qrevent.volunteer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.qrevent.Auth;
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

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Volunteer sign-in and event-scoped check-in.
 *
 * <p>A volunteer may only check tickets for events they are assigned to. Every
 * check-in runs in one {@code BEGIN IMMEDIATE} transaction that re-verifies the
 * volunteer, the assignment, the event status, the ticket's event, the
 * registration status, and finally marks the ticket used with a conditional
 * UPDATE ({@code used = 0}). The second scan of a ticket always fails with
 * CONFLICT, even under concurrent requests.</p>
 *
 * <p>Check-in outcomes: VALID, ALREADY USED, INVALID TICKET, WRONG EVENT,
 * UNAUTHORIZED VOLUNTEER, CANCELLED EVENT.</p>
 */
public final class VolunteerService {

    private static final Logger LOGGER = Logger.getLogger(VolunteerService.class.getName());

    private final Config config;
    private final Auth.Sessions sessions;
    private final RateLimiter loginLimiter;

    public VolunteerService(Config config, Auth.Sessions sessions, RateLimiter loginLimiter) {
        this.config = config;
        this.sessions = sessions;
        this.loginLimiter = loginLimiter;
    }

    public JsonObject login(JsonObject payload, String remoteAddress) throws ServiceException {
        if (loginLimiter.isBlocked(remoteAddress)) {
            throw new ServiceException(ResponseCode.RATE_LIMITED,
                    "Too many sign-in attempts. Please try again later");
        }
        String token = Payload.string(payload, "token", 200);
        try (Connection connection = Database.openExisting(config.database)) {
            Repositories.VolunteerRow volunteer = Repositories.Volunteers.findByToken(connection, token);
            if (volunteer == null || !volunteer.active()) {
                loginLimiter.record(remoteAddress);
                throw new ServiceException(ResponseCode.UNAUTHORIZED, "Invalid or inactive volunteer link");
            }
            Repositories.Volunteers.touch(connection, volunteer.id());
            String sessionToken = sessions.create(Auth.Role.VOLUNTEER, volunteer.id(), volunteer.name());
            JsonObject response = new JsonObject();
            response.addProperty("sessionToken", sessionToken);
            response.addProperty("role", "VOLUNTEER");
            response.addProperty("name", volunteer.name());
            response.addProperty("expiresAt", Instant.now()
                    .plusSeconds(config.sessionTtlSeconds).toString());
            return response;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to sign in");
        }
    }

    /**
     * Heartbeat: also confirms that the volunteer account is still active, so
     * deactivating a volunteer takes effect immediately even with a live
     * session.
     */
    public JsonObject ping(Auth.Session session) throws ServiceException {
        try (Connection connection = Database.openExisting(config.database)) {
            Repositories.VolunteerRow volunteer = activeVolunteer(connection, session.subjectId());
            Repositories.Volunteers.touch(connection, volunteer.id());
            JsonObject response = new JsonObject();
            response.addProperty("pong", true);
            response.addProperty("volunteer", volunteer.name());
            response.addProperty("volunteerId", volunteer.id());
            return response;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to update volunteer status");
        }
    }

    /**
     * Events the signed-in volunteer is assigned to, with availability, so the
     * client can offer an explicit event selection before any check-in.
     */
    public JsonObject events(Auth.Session session) throws ServiceException {
        try (Connection connection = Database.openExisting(config.database)) {
            Repositories.VolunteerRow volunteer = activeVolunteer(connection, session.subjectId());
            Repositories.Volunteers.touch(connection, volunteer.id());
            LocalDateTime now = LocalDateTime.now();
            JsonArray array = new JsonArray();
            for (Repositories.EventRow row
                    : Repositories.VolunteerEvents.listEventsForVolunteer(connection, volunteer.id())) {
                JsonObject item = new JsonObject();
                item.addProperty("id", row.id());
                item.addProperty("name", row.name());
                item.addProperty("description", row.description());
                item.addProperty("startDatetime", row.startDatetime());
                item.addProperty("endDatetime", row.endDatetime());
                item.addProperty("location", row.location());
                item.addProperty("status", row.status());
                int occupied = Repositories.Events.countOccupiedSeats(connection, row.id());
                item.addProperty("availability", EventService.availability(row, occupied, now));
                item.addProperty("maxCapacity", row.maxCapacity());
                item.addProperty("reservedSeats", occupied);
                item.addProperty("checkedInAttendees", Repositories.Events.countCheckedIn(connection, row.id()));
                array.add(item);
            }
            JsonObject response = new JsonObject();
            response.addProperty("volunteerId", volunteer.id());
            response.addProperty("volunteer", volunteer.name());
            response.add("events", array);
            return response;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to load your events");
        }
    }

    /**
     * Checks a scanned QR payload ({@code QREVENT:TICKET:<token>}) or a raw
     * attendee token against the selected, assigned event.
     */
    public JsonObject checkTicket(JsonObject payload, Auth.Session session) throws ServiceException {
        long eventId = Payload.positiveLong(payload, "eventId");
        String content = Payload.string(payload, "qrContent", 500).trim();
        final String token;
        if (content.startsWith(QrTickets.PREFIX)) {
            try {
                token = QrTickets.parse(content);
            } catch (ServiceException e) {
                throw new ServiceException(ResponseCode.NOT_FOUND, "Ticket not found");
            }
        } else {
            token = content;
        }
        if (token.isBlank()) {
            throw new ServiceException(ResponseCode.NOT_FOUND, "Ticket not found");
        }
        return check(eventId, token, null, session);
    }

    /**
     * Manual check-in by attendee id, scoped to the selected event.
     */
    public JsonObject checkAttendee(JsonObject payload, Auth.Session session) throws ServiceException {
        long eventId = Payload.positiveLong(payload, "eventId");
        long attendeeId = Payload.positiveLong(payload, "attendeeId");
        return check(eventId, null, attendeeId, session);
    }

    private JsonObject check(long eventId, String token, Long attendeeId, Auth.Session session)
            throws ServiceException {
        try {
            return Transactions.immediate(config.database, connection -> {
                Repositories.VolunteerRow volunteer = Repositories.Volunteers.findById(connection, session.subjectId());
                if (volunteer == null || !volunteer.active()) {
                    LOGGER.info("Check-in refused: volunteer account is inactive");
                    throw abort(ResponseCode.UNAUTHORIZED, "Volunteer account is inactive");
                }
                Repositories.EventRow event = Repositories.Events.findById(connection, eventId);
                if (event == null) {
                    throw abort(ResponseCode.NOT_FOUND, "Event not found");
                }
                if (!Repositories.VolunteerEvents.isAssigned(connection, volunteer.id(), eventId)) {
                    LOGGER.info("Check-in refused: volunteer " + volunteer.id() + " is not assigned to event " + eventId);
                    throw abort(ResponseCode.FORBIDDEN, "Volunteer is not authorized for this event");
                }
                if (EventService.CANCELLED.equals(event.status())) {
                    throw abort(ResponseCode.CONFLICT, "Event is cancelled");
                }
                if (EventService.DRAFT.equals(event.status())) {
                    throw abort(ResponseCode.CONFLICT, "Event is not open for check-in");
                }
                Repositories.AttendeeInfo info = attendeeId != null
                        ? Repositories.Attendees.findById(connection, attendeeId)
                        : Repositories.Attendees.findByToken(connection, token);
                if (info == null) {
                    throw abort(ResponseCode.NOT_FOUND, "Ticket not found");
                }
                if (info.eventId() != eventId) {
                    LOGGER.info("Check-in refused: ticket for event " + info.eventId()
                            + " presented at event " + eventId);
                    throw abort(ResponseCode.CONFLICT, "Wrong event: this ticket belongs to another event");
                }
                if (!"accepted".equals(info.registrationStatus())) {
                    throw abort(ResponseCode.CONFLICT, "Registration is not accepted");
                }
                if (info.used()) {
                    throw abort(ResponseCode.CONFLICT, "Ticket already used");
                }
                if (!Repositories.Attendees.markUsed(connection, info.id(), eventId, volunteer.id())) {
                    // A concurrent request won the race between the read and the conditional UPDATE.
                    throw abort(ResponseCode.CONFLICT, "Ticket already used");
                }
                Repositories.Volunteers.touch(connection, volunteer.id());
                JsonObject response = new JsonObject();
                response.addProperty("outcome", "VALID");
                response.addProperty("checkedIn", true);
                response.addProperty("eventId", eventId);
                response.addProperty("eventName", event.name());
                response.addProperty("attendeeId", info.id());
                response.addProperty("registrationId", info.registrationId());
                response.addProperty("name", info.name());
                response.addProperty("email", info.email());
                response.addProperty("registrationName", info.registrationName());
                response.addProperty("leader", info.leader());
                response.addProperty("checkedInAt", Instant.now().toString());
                return response;
            });
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to check in");
        }
    }

    /**
     * Accepted-attendee search scoped to the selected event, for manual
     * check-in when a QR code cannot be scanned.
     */
    public JsonObject lookup(JsonObject payload, Auth.Session session) throws ServiceException {
        long eventId = Payload.positiveLong(payload, "eventId");
        String query = Payload.string(payload, "query", 100).trim();
        try (Connection connection = Database.openExisting(config.database)) {
            Repositories.VolunteerRow volunteer = activeVolunteer(connection, session.subjectId());
            Repositories.EventRow event = Repositories.Events.findById(connection, eventId);
            if (event == null) {
                throw new ServiceException(ResponseCode.NOT_FOUND, "Event not found");
            }
            if (!Repositories.VolunteerEvents.isAssigned(connection, volunteer.id(), eventId)) {
                throw new ServiceException(ResponseCode.FORBIDDEN, "Volunteer is not authorized for this event");
            }
            JsonArray array = new JsonArray();
            for (Repositories.AttendeeInfo info : Repositories.Attendees.search(connection, eventId, query, 50)) {
                JsonObject item = new JsonObject();
                item.addProperty("attendeeId", info.id());
                item.addProperty("registrationId", info.registrationId());
                item.addProperty("name", info.name());
                item.addProperty("email", info.email());
                item.addProperty("phone", info.phone());
                item.addProperty("leader", info.leader());
                item.addProperty("used", info.used());
                item.addProperty("usedAt", info.usedAt());
                array.add(item);
            }
            JsonObject response = new JsonObject();
            response.addProperty("eventId", eventId);
            response.addProperty("eventName", event.name());
            response.add("results", array);
            return response;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to search attendees");
        }
    }

    private static Repositories.VolunteerRow activeVolunteer(Connection connection, long volunteerId)
            throws SQLException, ServiceException {
        Repositories.VolunteerRow volunteer = Repositories.Volunteers.findById(connection, volunteerId);
        if (volunteer == null || !volunteer.active()) {
            throw new ServiceException(ResponseCode.UNAUTHORIZED, "Volunteer account is inactive");
        }
        return volunteer;
    }

    private static Transactions.Abort abort(ResponseCode code, String message) {
        return new Transactions.Abort(new ServiceException(code, message));
    }

    private static ServiceException sqlFailure(SQLException e, String safeMessage) {
        if (Transactions.isBusy(e)) {
            return new ServiceException(ResponseCode.SERVER_BUSY, "Server is busy, please try again");
        }
        LOGGER.log(Level.SEVERE, "Volunteer database operation failed: " + e.getClass().getSimpleName());
        return new ServiceException(ResponseCode.INTERNAL_ERROR, safeMessage);
    }
}
