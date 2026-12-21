package com.qrevent.admin;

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
import com.qrevent.registration.ImageStore;
import com.qrevent.tickets.EmailSender;
import com.qrevent.tickets.QrTickets;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Administrator operations: sign-in, event-scoped registration review, ticket
 * delivery, CSV export, and volunteer management/assignment.
 *
 * <p>Every event-scoped operation takes an {@code eventId} and verifies that
 * the target registration/attendee belongs to that event, preventing
 * cross-event access.</p>
 */
public final class AdminService {

    private static final Logger LOGGER = Logger.getLogger(AdminService.class.getName());
    private static final int LIST_LIMIT = 200;
    private static final int ATTENDEE_LIMIT = 1000;
    private static final Set<String> STATUSES = Set.of("pending", "accepted", "rejected");

    private final Config config;
    private final Auth.Sessions sessions;
    private final RateLimiter loginLimiter;
    private final ImageStore images;
    private final EmailSender email;
    private final String verificationHash;
    private final SecureRandom random = new SecureRandom();

    public AdminService(Config config, Auth.Sessions sessions, RateLimiter loginLimiter,
                        ImageStore images, EmailSender email) {
        this.config = config;
        this.sessions = sessions;
        this.loginLimiter = loginLimiter;
        this.images = images;
        this.email = email;
        this.verificationHash = config.adminPasswordHash.isEmpty()
                ? Auth.PasswordHasher.hash("unconfigured-admin".toCharArray())
                : config.adminPasswordHash;
    }

    // ---------- authentication ----------

    public JsonObject login(JsonObject payload, String remoteAddress) throws ServiceException {
        if (loginLimiter.isBlocked(remoteAddress)) {
            throw new ServiceException(ResponseCode.RATE_LIMITED,
                    "Too many sign-in attempts. Please try again later");
        }
        String username = Payload.string(payload, "username", 100);
        String password = Payload.string(payload, "password", 256);

        boolean usernameOk = MessageDigest.isEqual(username.getBytes(StandardCharsets.UTF_8),
                config.adminUsername.getBytes(StandardCharsets.UTF_8));
        boolean passwordOk = Auth.PasswordHasher.verify(password.toCharArray(), verificationHash);

        if (!usernameOk || !passwordOk || config.adminUsername.isEmpty()
                || config.adminPasswordHash.isEmpty()) {
            loginLimiter.record(remoteAddress);
            throw new ServiceException(ResponseCode.UNAUTHORIZED, "Invalid username or password");
        }
        String token = sessions.create(Auth.Role.ADMIN, 0, config.adminUsername);
        JsonObject response = new JsonObject();
        response.addProperty("sessionToken", token);
        response.addProperty("role", "ADMIN");
        response.addProperty("username", config.adminUsername);
        response.addProperty("expiresAt", Instant.now()
                .plusSeconds(config.sessionTtlSeconds).toString());
        return response;
    }

    public JsonObject logout(String sessionToken) throws ServiceException {
        if (sessionToken == null || sessionToken.isBlank()) {
            throw new ServiceException(ResponseCode.UNAUTHORIZED, "Authentication required");
        }
        sessions.invalidate(sessionToken);
        JsonObject response = new JsonObject();
        response.addProperty("loggedOut", true);
        return response;
    }

    // ---------- registrations (event-scoped) ----------

    public JsonObject listRegistrations(JsonObject payload) throws ServiceException {
        long eventId = Payload.positiveLong(payload, "eventId");
        String status = Payload.optionalString(payload, "status", "pending", 20);
        if (!STATUSES.contains(status)) {
            throw Payload.invalid("status must be pending, accepted, or rejected");
        }
        String query = Payload.optionalString(payload, "query", "", 100);

        try (Connection connection = Database.openExisting(config.database)) {
            Repositories.EventRow event = EventService.requireEvent(connection, eventId);
            List<Repositories.RegistrationRow> rows =
                    Repositories.Registrations.findForAdmin(connection, eventId, status, query, LIST_LIMIT);
            List<Long> ids = new ArrayList<>(rows.size());
            for (Repositories.RegistrationRow row : rows) {
                ids.add(row.id());
            }
            Map<Long, List<Repositories.AttendeeRow>> attendees = new HashMap<>();
            for (Repositories.AttendeeRow attendee
                    : Repositories.Attendees.findByRegistrationIds(connection, ids)) {
                attendees.computeIfAbsent(attendee.registrationId(), key -> new ArrayList<>())
                        .add(attendee);
            }
            Map<String, Integer> counts = Repositories.Registrations.countByStatus(connection, eventId);

            JsonArray rowArray = new JsonArray();
            for (Repositories.RegistrationRow row : rows) {
                JsonObject item = new JsonObject();
                item.addProperty("id", row.id());
                item.addProperty("eventId", eventId);
                item.addProperty("name", row.name());
                item.addProperty("phone", row.phone());
                item.addProperty("email", row.email());
                item.addProperty("status", row.status());
                item.addProperty("note", row.note());
                item.addProperty("createdAt", row.createdAt());
                item.addProperty("decidedAt", row.decidedAt());
                item.addProperty("paymentProofAvailable", row.paymentFile() != null && !row.paymentFile().isBlank());
                JsonArray attendeeArray = new JsonArray();
                for (Repositories.AttendeeRow attendee : attendees.getOrDefault(row.id(), List.of())) {
                    attendeeArray.add(attendeeJson(attendee));
                }
                item.add("attendees", attendeeArray);
                rowArray.add(item);
            }

            JsonObject countObject = new JsonObject();
            countObject.addProperty("pending", counts.getOrDefault("pending", 0));
            countObject.addProperty("accepted", counts.getOrDefault("accepted", 0));
            countObject.addProperty("rejected", counts.getOrDefault("rejected", 0));

            JsonObject response = new JsonObject();
            response.addProperty("eventId", eventId);
            response.addProperty("eventName", event.name());
            response.addProperty("price", event.ticketPrice());
            response.addProperty("currency", event.currency());
            response.add("rows", rowArray);
            response.add("counts", countObject);
            return response;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to load registrations");
        }
    }

    public JsonObject paymentProof(JsonObject payload) throws ServiceException {
        long eventId = Payload.positiveLong(payload, "eventId");
        long id = Payload.positiveLong(payload, "registrationId");
        final String stored;
        try (Connection connection = Database.openExisting(config.database)) {
            stored = Repositories.Registrations.findPaymentFile(connection, eventId, id);
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to load payment proof");
        }
        if (stored == null) {
            throw new ServiceException(ResponseCode.NOT_FOUND, "Registration not found");
        }
        if (stored.isBlank()) {
            throw new ServiceException(ResponseCode.NOT_FOUND, "Payment proof not available");
        }
        byte[] bytes = images.read(stored);
        JsonObject response = new JsonObject();
        response.addProperty("eventId", eventId);
        response.addProperty("registrationId", id);
        response.addProperty("mimeType", "image/jpeg");
        response.addProperty("data", Base64.getEncoder().encodeToString(bytes));
        return response;
    }

    public JsonObject decide(JsonObject payload) throws ServiceException {
        long eventId = Payload.positiveLong(payload, "eventId");
        long id = Payload.positiveLong(payload, "registrationId");
        String action = Payload.string(payload, "action", 20);
        String status = switch (action) {
            case "accept" -> "accepted";
            case "reject" -> "rejected";
            default -> throw Payload.invalid("action must be accept or reject");
        };
        String note = Payload.optionalString(payload, "note", "", 300);

        try {
            Transactions.immediate(config.database, connection -> {
                Repositories.EventRow event = Repositories.Events.findById(connection, eventId);
                if (event == null) {
                    throw abort(ResponseCode.NOT_FOUND, "Event not found");
                }
                if (EventService.CANCELLED.equals(event.status())) {
                    throw abort(ResponseCode.CONFLICT, "Event is cancelled");
                }
                String previous = Repositories.Registrations.findStatusInEvent(connection, eventId, id);
                if (previous == null) {
                    throw abort(ResponseCode.NOT_FOUND, "Registration not found");
                }
                if ("accepted".equals(status) && "rejected".equals(previous)) {
                    // Rejected registrations released their seats; re-approving must not overbook.
                    int attendeeCount = Repositories.Attendees.countByRegistration(connection, id);
                    int occupied = Repositories.Events.countOccupiedSeats(connection, eventId);
                    if ((long) occupied + attendeeCount > event.maxCapacity()) {
                        throw abort(ResponseCode.CAPACITY_FULL,
                                "Not enough seats remain to approve this registration");
                    }
                }
                if (!Repositories.Registrations.updateDecision(connection, eventId, id, status, note)) {
                    throw abort(ResponseCode.NOT_FOUND, "Registration not found");
                }
                return status;
            });
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to save the decision");
        }

        if ("accepted".equals(status)) {
            sendTickets(eventId, id);
        }
        JsonObject response = new JsonObject();
        response.addProperty("eventId", eventId);
        response.addProperty("registrationId", id);
        response.addProperty("status", status);
        return response;
    }

    // ---------- attendees (event-scoped) ----------

    public JsonObject listAttendees(JsonObject payload) throws ServiceException {
        long eventId = Payload.positiveLong(payload, "eventId");
        String query = Payload.optionalString(payload, "query", "", 100);
        try (Connection connection = Database.openExisting(config.database)) {
            Repositories.EventRow event = EventService.requireEvent(connection, eventId);
            JsonArray array = new JsonArray();
            for (Repositories.AttendeeInfo info
                    : Repositories.Attendees.listForEvent(connection, eventId, query, ATTENDEE_LIMIT)) {
                JsonObject item = new JsonObject();
                item.addProperty("attendeeId", info.id());
                item.addProperty("registrationId", info.registrationId());
                item.addProperty("name", info.name());
                item.addProperty("email", info.email());
                item.addProperty("leader", info.leader());
                item.addProperty("registrationStatus", info.registrationStatus());
                item.addProperty("used", info.used());
                item.addProperty("usedAt", info.usedAt());
                item.addProperty("ticketAvailable", "accepted".equals(info.registrationStatus()));
                array.add(item);
            }
            JsonObject response = new JsonObject();
            response.addProperty("eventId", eventId);
            response.addProperty("eventName", event.name());
            response.add("attendees", array);
            return response;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to load attendees");
        }
    }

    // ---------- tickets ----------

    public JsonObject ticketQr(JsonObject payload) throws ServiceException {
        long eventId = Payload.positiveLong(payload, "eventId");
        long attendeeId = Payload.positiveLong(payload, "attendeeId");
        try (Connection connection = Database.openExisting(config.database)) {
            Repositories.EventRow event = EventsForTicket.require(connection, eventId);
            Repositories.AttendeeInfo info = Repositories.Attendees.findById(connection, attendeeId);
            if (info == null || info.eventId() != eventId) {
                throw new ServiceException(ResponseCode.NOT_FOUND, "Attendee not found");
            }
            byte[] png = QrTickets.ticketPng(event.name(), event.startDatetime(), info.name(),
                    info.token(), ticketStatus(info));
            JsonObject response = new JsonObject();
            response.addProperty("eventId", eventId);
            response.addProperty("attendeeId", attendeeId);
            response.addProperty("name", info.name());
            response.addProperty("ticketStatus", ticketStatus(info));
            response.addProperty("mimeType", "image/png");
            response.addProperty("data", Base64.getEncoder().encodeToString(png));
            return response;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to load the ticket");
        }
    }

    public JsonObject resendTicket(JsonObject payload) throws ServiceException {
        long eventId = Payload.positiveLong(payload, "eventId");
        long attendeeId = Payload.positiveLong(payload, "attendeeId");
        final boolean sent;
        try (Connection connection = Database.openExisting(config.database)) {
            Repositories.EventRow event = EventsForTicket.require(connection, eventId);
            Repositories.AttendeeInfo info = Repositories.Attendees.findById(connection, attendeeId);
            if (info == null || info.eventId() != eventId) {
                throw new ServiceException(ResponseCode.NOT_FOUND, "Attendee not found");
            }
            if (!"accepted".equals(info.registrationStatus())) {
                throw new ServiceException(ResponseCode.CONFLICT, "Registration is not accepted");
            }
            sent = sendTicket(event, info.name(), info.email(), info.token(), ticketStatus(info));
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to resend the ticket");
        }
        JsonObject response = new JsonObject();
        response.addProperty("eventId", eventId);
        response.addProperty("attendeeId", attendeeId);
        response.addProperty("sent", sent);
        return response;
    }

    private void sendTickets(long eventId, long registrationId) {
        try (Connection connection = Database.openExisting(config.database)) {
            Repositories.EventRow event = Repositories.Events.findById(connection, eventId);
            if (event == null) {
                return;
            }
            for (Repositories.AttendeeRow attendee
                    : Repositories.Attendees.findByRegistration(connection, registrationId)) {
                if (attendee.eventId() != eventId) {
                    continue;
                }
                if (sendTicket(event, attendee.name(), attendee.email(), attendee.token(),
                        attendee.used() ? "USED" : "VALID")) {
                    Repositories.Attendees.markEmailSent(connection, attendee.id());
                }
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Ticket delivery failed: " + e.getClass().getSimpleName());
        }
    }

    private boolean sendTicket(Repositories.EventRow event, String name, String emailAddress,
                               String token, String status) {
        try {
            byte[] png = QrTickets.ticketPng(event.name(), event.startDatetime(), name, token, status);
            email.sendTicket(event.name(), emailAddress, name, png);
            return true;
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Ticket email failed: " + e.getClass().getSimpleName());
            return false;
        }
    }

    private static String ticketStatus(Repositories.AttendeeInfo info) {
        if (!"accepted".equals(info.registrationStatus())) {
            return "NOT APPROVED";
        }
        return info.used() ? "USED" : "VALID";
    }

    // ---------- reports ----------

    public JsonObject reportCsv(JsonObject payload) throws ServiceException {
        long eventId = Payload.positiveLong(payload, "eventId");
        try (Connection connection = Database.openExisting(config.database)) {
            Repositories.EventRow event = EventService.requireEvent(connection, eventId);
            List<Repositories.RegistrationRow> registrations =
                    Repositories.Registrations.findAllForEvent(connection, eventId);
            List<Long> ids = new ArrayList<>(registrations.size());
            for (Repositories.RegistrationRow row : registrations) {
                ids.add(row.id());
            }
            Map<Long, List<Repositories.AttendeeRow>> attendees = new LinkedHashMap<>();
            for (Repositories.AttendeeRow attendee
                    : Repositories.Attendees.findByRegistrationIds(connection, ids)) {
                attendees.computeIfAbsent(attendee.registrationId(), key -> new ArrayList<>()).add(attendee);
            }
            StringBuilder csv = new StringBuilder();
            csv.append("registration_id,registration_status,leader_name,leader_phone,leader_email,")
                    .append("registration_created_at,decided_at,note,attendee_id,attendee_name,")
                    .append("attendee_email,is_leader,checked_in,checked_in_at\r\n");
            int rowCount = 0;
            for (Repositories.RegistrationRow row : registrations) {
                List<Repositories.AttendeeRow> list = attendees.getOrDefault(row.id(), List.of());
                if (list.isEmpty()) {
                    appendCsvRow(csv, row, null);
                    rowCount++;
                } else {
                    for (Repositories.AttendeeRow attendee : list) {
                        appendCsvRow(csv, row, attendee);
                        rowCount++;
                    }
                }
            }
            JsonObject response = new JsonObject();
            response.addProperty("eventId", eventId);
            response.addProperty("eventName", event.name());
            response.addProperty("filename", "event-" + eventId + "-registrations.csv");
            response.addProperty("rowCount", rowCount);
            response.addProperty("csv", csv.toString());
            return response;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to build the report");
        }
    }

    private static void appendCsvRow(StringBuilder csv, Repositories.RegistrationRow row,
                                     Repositories.AttendeeRow attendee) {
        csv.append(row.id()).append(',');
        csv.append(csvCell(row.status())).append(',');
        csv.append(csvCell(row.name())).append(',');
        csv.append(csvCell(row.phone())).append(',');
        csv.append(csvCell(row.email())).append(',');
        csv.append(csvCell(row.createdAt())).append(',');
        csv.append(csvCell(row.decidedAt())).append(',');
        csv.append(csvCell(row.note())).append(',');
        if (attendee == null) {
            csv.append(",,,,,");
        } else {
            csv.append(attendee.id()).append(',');
            csv.append(csvCell(attendee.name())).append(',');
            csv.append(csvCell(attendee.email())).append(',');
            csv.append(attendee.leader() ? "yes" : "no").append(',');
            csv.append(attendee.used() ? "yes" : "no").append(',');
            csv.append(csvCell(attendee.usedAt()));
        }
        csv.append("\r\n");
    }

    /**
     * Escapes one CSV cell and neutralizes spreadsheet formula injection by
     * prefixing a single quote when a cell starts with = + - @ or a tab.
     */
    static String csvCell(String value) {
        if (value == null) {
            return "";
        }
        String safe = value;
        if (!safe.isEmpty()) {
            char first = safe.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
                safe = "'" + safe;
            }
        }
        if (safe.contains(",") || safe.contains("\"") || safe.contains("\n") || safe.contains("\r")) {
            return "\"" + safe.replace("\"", "\"\"") + "\"";
        }
        return safe;
    }

    // ---------- volunteers ----------

    public JsonObject listVolunteers() throws ServiceException {
        try (Connection connection = Database.openExisting(config.database)) {
            Map<Long, JsonArray> eventsByVolunteer = new HashMap<>();
            for (Repositories.AssignmentRow assignment
                    : Repositories.VolunteerEvents.listAssignments(connection)) {
                JsonObject event = new JsonObject();
                event.addProperty("id", assignment.eventId());
                event.addProperty("name", assignment.eventName());
                event.addProperty("status", assignment.eventStatus());
                eventsByVolunteer.computeIfAbsent(assignment.volunteerId(), key -> new JsonArray()).add(event);
            }
            JsonArray array = new JsonArray();
            for (Repositories.VolunteerRow volunteer : Repositories.Volunteers.list(connection)) {
                JsonObject item = new JsonObject();
                item.addProperty("id", volunteer.id());
                item.addProperty("name", volunteer.name());
                item.addProperty("token", volunteer.token());
                item.addProperty("active", volunteer.active());
                item.addProperty("lastSeen", volunteer.lastSeen());
                item.addProperty("createdAt", volunteer.createdAt());
                item.add("events", eventsByVolunteer.getOrDefault(volunteer.id(), new JsonArray()));
                array.add(item);
            }
            JsonObject response = new JsonObject();
            response.add("volunteers", array);
            return response;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to load volunteers");
        }
    }

    public JsonObject addVolunteer(JsonObject payload) throws ServiceException {
        String name = Payload.string(payload, "name", 100).trim();
        if (name.length() < 2) {
            throw Payload.invalid("Volunteer name is too short");
        }
        Long eventId = Payload.optionalLong(payload, "eventId");
        String token = randomToken();
        try {
            long id;
            JsonArray events = new JsonArray();
            try (Connection connection = Database.openExisting(config.database)) {
                connection.setAutoCommit(false);
                try {
                    if (eventId != null) {
                        Repositories.EventRow event = Repositories.Events.findById(connection, eventId);
                        if (event == null) {
                            throw new ServiceException(ResponseCode.NOT_FOUND, "Event not found");
                        }
                        JsonObject eventJson = new JsonObject();
                        eventJson.addProperty("id", event.id());
                        eventJson.addProperty("name", event.name());
                        eventJson.addProperty("status", event.status());
                        events.add(eventJson);
                    }
                    id = Repositories.Volunteers.insert(connection, name, token);
                    if (eventId != null) {
                        Repositories.VolunteerEvents.assign(connection, id, eventId);
                    }
                    connection.commit();
                } catch (SQLException | ServiceException | RuntimeException e) {
                    connection.rollback();
                    throw e;
                } finally {
                    connection.setAutoCommit(true);
                }
            }
            JsonObject response = new JsonObject();
            response.addProperty("id", id);
            response.addProperty("name", name);
            response.addProperty("token", token);
            response.addProperty("active", true);
            response.add("events", events);
            return response;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to add the volunteer");
        }
    }

    public JsonObject toggleVolunteer(JsonObject payload) throws ServiceException {
        long id = Payload.positiveLong(payload, "volunteerId");
        boolean active = Payload.bool(payload, "active");
        try (Connection connection = Database.openExisting(config.database)) {
            if (!Repositories.Volunteers.setActive(connection, id, active)) {
                throw new ServiceException(ResponseCode.NOT_FOUND, "Volunteer not found");
            }
            JsonObject response = new JsonObject();
            response.addProperty("volunteerId", id);
            response.addProperty("active", active);
            return response;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to update the volunteer");
        }
    }

    public JsonObject assignVolunteer(JsonObject payload) throws ServiceException {
        long volunteerId = Payload.positiveLong(payload, "volunteerId");
        long eventId = Payload.positiveLong(payload, "eventId");
        try (Connection connection = Database.openExisting(config.database)) {
            if (Repositories.Volunteers.findById(connection, volunteerId) == null) {
                throw new ServiceException(ResponseCode.NOT_FOUND, "Volunteer not found");
            }
            if (Repositories.Events.findById(connection, eventId) == null) {
                throw new ServiceException(ResponseCode.NOT_FOUND, "Event not found");
            }
            Repositories.VolunteerEvents.assign(connection, volunteerId, eventId);
            JsonObject response = new JsonObject();
            response.addProperty("volunteerId", volunteerId);
            response.addProperty("eventId", eventId);
            response.addProperty("assigned", true);
            return response;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to assign the volunteer");
        }
    }

    public JsonObject unassignVolunteer(JsonObject payload) throws ServiceException {
        long volunteerId = Payload.positiveLong(payload, "volunteerId");
        long eventId = Payload.positiveLong(payload, "eventId");
        try (Connection connection = Database.openExisting(config.database)) {
            if (Repositories.Volunteers.findById(connection, volunteerId) == null) {
                throw new ServiceException(ResponseCode.NOT_FOUND, "Volunteer not found");
            }
            if (Repositories.Events.findById(connection, eventId) == null) {
                throw new ServiceException(ResponseCode.NOT_FOUND, "Event not found");
            }
            boolean removed = Repositories.VolunteerEvents.unassign(connection, volunteerId, eventId);
            JsonObject response = new JsonObject();
            response.addProperty("volunteerId", volunteerId);
            response.addProperty("eventId", eventId);
            response.addProperty("assigned", false);
            response.addProperty("removed", removed);
            return response;
        } catch (SQLException e) {
            throw sqlFailure(e, "Unable to unassign the volunteer");
        }
    }

    // ---------- helpers ----------

    private String randomToken() {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static JsonObject attendeeJson(Repositories.AttendeeRow attendee) {
        JsonObject json = new JsonObject();
        json.addProperty("id", attendee.id());
        json.addProperty("name", attendee.name());
        json.addProperty("email", attendee.email());
        json.addProperty("leader", attendee.leader());
        json.addProperty("emailSent", attendee.emailSent());
        json.addProperty("used", attendee.used());
        json.addProperty("usedAt", attendee.usedAt());
        return json;
    }

    private static Transactions.Abort abort(ResponseCode code, String message) {
        return new Transactions.Abort(new ServiceException(code, message));
    }

    private static ServiceException sqlFailure(SQLException e, String safeMessage) {
        if (Transactions.isBusy(e)) {
            return new ServiceException(ResponseCode.SERVER_BUSY, "Server is busy, please try again");
        }
        LOGGER.log(Level.SEVERE, "Database operation failed: " + e.getClass().getSimpleName());
        return new ServiceException(ResponseCode.INTERNAL_ERROR, safeMessage);
    }

    /** Helper that loads an event or throws NOT_FOUND for ticket operations. */
    private static final class EventsForTicket {
        private EventsForTicket() {
        }

        static Repositories.EventRow require(Connection connection, long eventId)
                throws SQLException, ServiceException {
            return EventService.requireEvent(connection, eventId);
        }
    }
}
