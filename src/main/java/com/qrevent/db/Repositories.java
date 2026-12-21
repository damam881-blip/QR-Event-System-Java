package com.qrevent.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * All SQL in one place, grouped by table. Every value is bound with a
 * {@link PreparedStatement}; no user input is concatenated into SQL.
 */
public final class Repositories {

    private Repositories() {
    }

    // ------------------------------------------------------------------
    // events
    // ------------------------------------------------------------------
    public static final class Events {

        private static final String COLUMNS = "id, name, description, start_datetime, end_datetime, location, "
                + "image_path, ticket_price, currency, max_capacity, registration_deadline, registration_opens, "
                + "payment_required, payment_instructions, vodafone_cash, instapay, status, created_at, updated_at";

        private Events() {
        }

        public static long insert(Connection c, EventWrite e) throws SQLException {
            String sql = "INSERT INTO events (name, description, start_datetime, end_datetime, location, image_path, "
                    + "ticket_price, currency, max_capacity, registration_deadline, registration_opens, "
                    + "payment_required, payment_instructions, vodafone_cash, instapay, status) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement s = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                bindWrite(s, e);
                s.setString(16, e.status());
                if (s.executeUpdate() != 1) {
                    throw new SQLException("Failed to insert event");
                }
                try (ResultSet keys = s.getGeneratedKeys()) {
                    if (keys.next()) {
                        return keys.getLong(1);
                    }
                }
            }
            try (PreparedStatement s = c.prepareStatement("SELECT last_insert_rowid()");
                 ResultSet r = s.executeQuery()) {
                if (r.next()) {
                    return r.getLong(1);
                }
            }
            throw new SQLException("Failed to read event id");
        }

        public static boolean update(Connection c, long id, EventWrite e) throws SQLException {
            String sql = "UPDATE events SET name = ?, description = ?, start_datetime = ?, end_datetime = ?, "
                    + "location = ?, image_path = ?, ticket_price = ?, currency = ?, max_capacity = ?, "
                    + "registration_deadline = ?, registration_opens = ?, payment_required = ?, "
                    + "payment_instructions = ?, vodafone_cash = ?, instapay = ?, status = ?, "
                    + "updated_at = CURRENT_TIMESTAMP WHERE id = ?";
            try (PreparedStatement s = c.prepareStatement(sql)) {
                bindWrite(s, e);
                s.setString(16, e.status());
                s.setLong(17, id);
                return s.executeUpdate() == 1;
            }
        }

        public static boolean updateStatus(Connection c, long id, String status) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "UPDATE events SET status = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?")) {
                s.setString(1, status);
                s.setLong(2, id);
                return s.executeUpdate() == 1;
            }
        }

        public static EventRow findById(Connection c, long id) throws SQLException {
            try (PreparedStatement s = c.prepareStatement("SELECT " + COLUMNS + " FROM events WHERE id = ?")) {
                s.setLong(1, id);
                try (ResultSet r = s.executeQuery()) {
                    return r.next() ? readEvent(r) : null;
                }
            }
        }

        /**
         * Events visible to the public: published, closed, and cancelled.
         * Drafts are never returned.
         */
        public static List<EventRow> listPublic(Connection c) throws SQLException {
            List<EventRow> rows = new ArrayList<>();
            try (PreparedStatement s = c.prepareStatement("SELECT " + COLUMNS + " FROM events "
                    + "WHERE status IN ('PUBLISHED', 'CLOSED', 'CANCELLED') ORDER BY id");
                 ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    rows.add(readEvent(r));
                }
            }
            return rows;
        }

        public static List<EventRow> listAll(Connection c) throws SQLException {
            List<EventRow> rows = new ArrayList<>();
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT " + COLUMNS + " FROM events ORDER BY id");
                 ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    rows.add(readEvent(r));
                }
            }
            return rows;
        }

        /**
         * Pending and accepted attendees reserve seats; rejected ones release
         * them. Companions are attendees, so they are counted automatically.
         */
        public static int countOccupiedSeats(Connection c, long eventId) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT COUNT(*) FROM attendees a JOIN registrations g ON g.id = a.reg_id "
                            + "WHERE a.event_id = ? AND g.event_id = ? AND g.status != 'rejected'")) {
                s.setLong(1, eventId);
                s.setLong(2, eventId);
                try (ResultSet r = s.executeQuery()) {
                    return r.next() ? r.getInt(1) : 0;
                }
            }
        }

        /** Counts attendees in an event grouped by their registration status. */
        public static Map<String, Integer> countAttendeesByStatus(Connection c, long eventId)
                throws SQLException {
            Map<String, Integer> counts = new LinkedHashMap<>();
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT g.status, COUNT(*) FROM attendees a JOIN registrations g ON g.id = a.reg_id "
                            + "WHERE a.event_id = ? AND g.event_id = ? GROUP BY g.status")) {
                s.setLong(1, eventId);
                s.setLong(2, eventId);
                try (ResultSet r = s.executeQuery()) {
                    while (r.next()) {
                        counts.put(r.getString(1), r.getInt(2));
                    }
                }
            }
            return counts;
        }

        public static int countCheckedIn(Connection c, long eventId) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT COUNT(*) FROM attendees a JOIN registrations g ON g.id = a.reg_id "
                            + "WHERE a.event_id = ? AND g.event_id = ? AND g.status = 'accepted' AND a.used = 1")) {
                s.setLong(1, eventId);
                s.setLong(2, eventId);
                try (ResultSet r = s.executeQuery()) {
                    return r.next() ? r.getInt(1) : 0;
                }
            }
        }

        public static int countAllCheckedIn(Connection c) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT COUNT(*) FROM attendees a JOIN registrations g ON g.id = a.reg_id "
                            + "WHERE g.status = 'accepted' AND a.used = 1");
                 ResultSet r = s.executeQuery()) {
                return r.next() ? r.getInt(1) : 0;
            }
        }

        public static int countAllApprovedAttendees(Connection c) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT COUNT(*) FROM attendees a JOIN registrations g ON g.id = a.reg_id "
                            + "WHERE g.status = 'accepted'");
                 ResultSet r = s.executeQuery()) {
                return r.next() ? r.getInt(1) : 0;
            }
        }

        public static int countAll(Connection c) throws SQLException {
            try (PreparedStatement s = c.prepareStatement("SELECT COUNT(*) FROM events");
                 ResultSet r = s.executeQuery()) {
                return r.next() ? r.getInt(1) : 0;
            }
        }

        private static void bindWrite(PreparedStatement s, EventWrite e) throws SQLException {
            s.setString(1, e.name());
            s.setString(2, e.description());
            setNullableString(s, 3, e.startDatetime());
            setNullableString(s, 4, e.endDatetime());
            s.setString(5, e.location());
            setNullableString(s, 6, e.imagePath());
            s.setDouble(7, e.ticketPrice());
            s.setString(8, e.currency());
            s.setInt(9, e.maxCapacity());
            setNullableString(s, 10, e.registrationDeadline());
            setNullableString(s, 11, e.registrationOpens());
            s.setInt(12, e.paymentRequired() ? 1 : 0);
            s.setString(13, e.paymentInstructions());
            s.setString(14, e.vodafoneCash());
            s.setString(15, e.instapay());
        }

        private static void setNullableString(PreparedStatement s, int index, String value) throws SQLException {
            if (value == null) {
                s.setNull(index, Types.VARCHAR);
            } else {
                s.setString(index, value);
            }
        }

        private static EventRow readEvent(ResultSet r) throws SQLException {
            return new EventRow(r.getLong("id"), r.getString("name"), r.getString("description"),
                    r.getString("start_datetime"), r.getString("end_datetime"), r.getString("location"),
                    r.getString("image_path"), r.getDouble("ticket_price"), r.getString("currency"),
                    r.getInt("max_capacity"), r.getString("registration_deadline"),
                    r.getString("registration_opens"), r.getInt("payment_required") != 0,
                    r.getString("payment_instructions"), r.getString("vodafone_cash"),
                    r.getString("instapay"), r.getString("status"), r.getString("created_at"),
                    r.getString("updated_at"));
        }
    }

    // ------------------------------------------------------------------
    // registrations
    // ------------------------------------------------------------------
    public static final class Registrations {

        private Registrations() {
        }

        public static long insertPending(Connection c, long eventId, String name, String phone,
                                         String email, String paymentFile) throws SQLException {
            String sql = "INSERT INTO registrations (event_id, name, phone, email, status, payment_file, note) "
                    + "VALUES (?, ?, ?, ?, 'pending', ?, NULL)";
            try (PreparedStatement s = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                s.setLong(1, eventId);
                s.setString(2, name);
                s.setString(3, phone);
                s.setString(4, email);
                s.setString(5, paymentFile);
                if (s.executeUpdate() != 1) {
                    throw new SQLException("Failed to insert registration");
                }
                try (ResultSet keys = s.getGeneratedKeys()) {
                    if (keys.next()) {
                        return keys.getLong(1);
                    }
                }
            }
            try (PreparedStatement s = c.prepareStatement("SELECT last_insert_rowid()");
                 ResultSet r = s.executeQuery()) {
                if (r.next()) {
                    return r.getLong(1);
                }
            }
            throw new SQLException("Failed to read registration id");
        }

        public static String findStatusInEvent(Connection c, long eventId, long id) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT status FROM registrations WHERE id = ? AND event_id = ?")) {
                s.setLong(1, id);
                s.setLong(2, eventId);
                try (ResultSet r = s.executeQuery()) {
                    return r.next() ? r.getString(1) : null;
                }
            }
        }

        /**
         * @return the stored file name ("" when the event is free and no proof
         *         was uploaded), or null when the registration does not exist
         *         inside the given event
         */
        public static String findPaymentFile(Connection c, long eventId, long id) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT payment_file FROM registrations WHERE id = ? AND event_id = ?")) {
                s.setLong(1, id);
                s.setLong(2, eventId);
                try (ResultSet r = s.executeQuery()) {
                    return r.next() ? r.getString(1) : null;
                }
            }
        }

        public static List<RegistrationRow> findForAdmin(Connection c, long eventId, String status,
                                                         String query, int limit) throws SQLException {
            String like = "%" + (query == null ? "" : query.trim()) + "%";
            String order = "pending".equals(status) ? "ASC" : "DESC";
            String sql = "SELECT id, event_id, name, phone, email, status, note, payment_file, created_at, decided_at "
                    + "FROM registrations WHERE event_id = ? AND status = ? AND (name LIKE ? OR email LIKE ? "
                    + "OR phone LIKE ? OR id IN (SELECT reg_id FROM attendees WHERE name LIKE ? OR email LIKE ?)) "
                    + "ORDER BY id " + order + " LIMIT ?";
            List<RegistrationRow> rows = new ArrayList<>();
            try (PreparedStatement s = c.prepareStatement(sql)) {
                s.setLong(1, eventId);
                s.setString(2, status);
                for (int i = 3; i <= 7; i++) {
                    s.setString(i, like);
                }
                s.setInt(8, limit);
                try (ResultSet r = s.executeQuery()) {
                    while (r.next()) {
                        rows.add(readRegistration(r));
                    }
                }
            }
            return rows;
        }

        /** Every registration of one event, all statuses, for reports/exports. */
        public static List<RegistrationRow> findAllForEvent(Connection c, long eventId) throws SQLException {
            List<RegistrationRow> rows = new ArrayList<>();
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT id, event_id, name, phone, email, status, note, payment_file, created_at, decided_at "
                            + "FROM registrations WHERE event_id = ? ORDER BY id")) {
                s.setLong(1, eventId);
                try (ResultSet r = s.executeQuery()) {
                    while (r.next()) {
                        rows.add(readRegistration(r));
                    }
                }
            }
            return rows;
        }

        /**
         * Participant self-service lookup: requires the registration id AND
         * the email address used on the registration.
         */
        public static RegistrationRow findByParticipant(Connection c, long id, String email)
                throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT id, event_id, name, phone, email, status, note, payment_file, created_at, decided_at "
                            + "FROM registrations WHERE id = ? AND email = ?")) {
                s.setLong(1, id);
                s.setString(2, email);
                try (ResultSet r = s.executeQuery()) {
                    return r.next() ? readRegistration(r) : null;
                }
            }
        }

        public static Map<String, Integer> countByStatus(Connection c, long eventId) throws SQLException {
            Map<String, Integer> counts = new LinkedHashMap<>();
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT status, COUNT(*) FROM registrations WHERE event_id = ? GROUP BY status")) {
                s.setLong(1, eventId);
                try (ResultSet r = s.executeQuery()) {
                    while (r.next()) {
                        counts.put(r.getString(1), r.getInt(2));
                    }
                }
            }
            return counts;
        }

        public static Map<String, Integer> countByStatusAllEvents(Connection c) throws SQLException {
            Map<String, Integer> counts = new LinkedHashMap<>();
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT status, COUNT(*) FROM registrations GROUP BY status");
                 ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    counts.put(r.getString(1), r.getInt(2));
                }
            }
            return counts;
        }

        public static boolean updateDecision(Connection c, long eventId, long id, String status,
                                             String note) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "UPDATE registrations SET status = ?, note = ?, decided_at = CURRENT_TIMESTAMP "
                            + "WHERE id = ? AND event_id = ?")) {
                s.setString(1, status);
                s.setString(2, note);
                s.setLong(3, id);
                s.setLong(4, eventId);
                return s.executeUpdate() == 1;
            }
        }

        private static RegistrationRow readRegistration(ResultSet r) throws SQLException {
            return new RegistrationRow(r.getLong("id"), r.getLong("event_id"), r.getString("name"),
                    r.getString("phone"), r.getString("email"), r.getString("status"),
                    r.getString("note"), r.getString("payment_file"),
                    r.getString("created_at"), r.getString("decided_at"));
        }
    }

    // ------------------------------------------------------------------
    // attendees
    // ------------------------------------------------------------------
    public static final class Attendees {

        private static final String INFO_SELECT = "SELECT a.id, a.event_id, a.reg_id, a.name, a.email, a.token, "
                + "a.is_leader, a.used, a.used_at, g.name AS reg_name, g.phone, g.status AS reg_status, "
                + "e.name AS event_name, e.status AS event_status, e.start_datetime AS event_start, "
                + "e.location AS event_location "
                + "FROM attendees a JOIN registrations g ON g.id = a.reg_id JOIN events e ON e.id = a.event_id ";

        private Attendees() {
        }

        public static void insert(Connection c, long eventId, long registrationId, String name, String email,
                                  boolean leader, String token) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "INSERT INTO attendees (event_id, reg_id, name, email, is_leader, token) "
                            + "VALUES (?, ?, ?, ?, ?, ?)")) {
                s.setLong(1, eventId);
                s.setLong(2, registrationId);
                s.setString(3, name);
                s.setString(4, email);
                s.setInt(5, leader ? 1 : 0);
                s.setString(6, token);
                if (s.executeUpdate() != 1) {
                    throw new SQLException("Failed to insert attendee");
                }
            }
        }

        public static boolean tokenExists(Connection c, String token) throws SQLException {
            try (PreparedStatement s = c.prepareStatement("SELECT 1 FROM attendees WHERE token = ?")) {
                s.setString(1, token);
                try (ResultSet r = s.executeQuery()) {
                    return r.next();
                }
            }
        }

        /**
         * Duplicate policy: an email address may have at most one active
         * (pending or accepted) registration per event. Rejected registrations
         * do not block a new attempt. The same email may register for other
         * events freely.
         */
        public static String firstActiveEmail(Connection c, long eventId, List<String> emails)
                throws SQLException {
            if (emails.isEmpty()) {
                return null;
            }
            String marks = String.join(", ", emails.stream().map(e -> "?").toList());
            String sql = "SELECT a.email FROM attendees a JOIN registrations g ON g.id = a.reg_id "
                    + "WHERE a.event_id = ? AND g.event_id = ? AND g.status != 'rejected' "
                    + "AND a.email IN (" + marks + ") LIMIT 1";
            try (PreparedStatement s = c.prepareStatement(sql)) {
                s.setLong(1, eventId);
                s.setLong(2, eventId);
                for (int i = 0; i < emails.size(); i++) {
                    s.setString(i + 3, emails.get(i));
                }
                try (ResultSet r = s.executeQuery()) {
                    return r.next() ? r.getString(1) : null;
                }
            }
        }

        public static int countByRegistration(Connection c, long registrationId) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT COUNT(*) FROM attendees WHERE reg_id = ?")) {
                s.setLong(1, registrationId);
                try (ResultSet r = s.executeQuery()) {
                    return r.next() ? r.getInt(1) : 0;
                }
            }
        }

        public static List<AttendeeRow> findByRegistrationIds(Connection c,
                                                              List<Long> registrationIds) throws SQLException {
            if (registrationIds.isEmpty()) {
                return List.of();
            }
            String marks = String.join(", ", registrationIds.stream().map(id -> "?").toList());
            String sql = "SELECT id, event_id, reg_id, name, email, is_leader, token, email_sent, used, used_at "
                    + "FROM attendees WHERE reg_id IN (" + marks + ") ORDER BY is_leader DESC, id";
            List<AttendeeRow> rows = new ArrayList<>();
            try (PreparedStatement s = c.prepareStatement(sql)) {
                for (int i = 0; i < registrationIds.size(); i++) {
                    s.setLong(i + 1, registrationIds.get(i));
                }
                try (ResultSet r = s.executeQuery()) {
                    while (r.next()) {
                        rows.add(readAttendee(r));
                    }
                }
            }
            return rows;
        }

        public static List<AttendeeRow> findByRegistration(Connection c, long registrationId)
                throws SQLException {
            return findByRegistrationIds(c, List.of(registrationId));
        }

        public static AttendeeInfo findByToken(Connection c, String token) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(INFO_SELECT + "WHERE a.token = ?")) {
                s.setString(1, token);
                try (ResultSet r = s.executeQuery()) {
                    return r.next() ? readInfo(r) : null;
                }
            }
        }

        public static AttendeeInfo findById(Connection c, long id) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(INFO_SELECT + "WHERE a.id = ?")) {
                s.setLong(1, id);
                try (ResultSet r = s.executeQuery()) {
                    return r.next() ? readInfo(r) : null;
                }
            }
        }

        /** Event-scoped accepted-attendee search for volunteers. */
        public static List<AttendeeInfo> search(Connection c, long eventId, String query, int limit)
                throws SQLException {
            String like = "%" + (query == null ? "" : query.trim()) + "%";
            String sql = INFO_SELECT + "WHERE a.event_id = ? AND g.event_id = ? AND g.status = 'accepted' "
                    + "AND (a.name LIKE ? OR a.email LIKE ? OR g.phone LIKE ? OR a.token = ?) "
                    + "ORDER BY a.id LIMIT ?";
            List<AttendeeInfo> rows = new ArrayList<>();
            try (PreparedStatement s = c.prepareStatement(sql)) {
                s.setLong(1, eventId);
                s.setLong(2, eventId);
                s.setString(3, like);
                s.setString(4, like);
                s.setString(5, like);
                s.setString(6, query == null ? "" : query.trim());
                s.setInt(7, limit);
                try (ResultSet r = s.executeQuery()) {
                    while (r.next()) {
                        rows.add(readInfo(r));
                    }
                }
            }
            return rows;
        }

        /** All attendees of one event (any registration status) for admin lists. */
        public static List<AttendeeInfo> listForEvent(Connection c, long eventId, String query, int limit)
                throws SQLException {
            String trimmed = query == null ? "" : query.trim();
            String like = "%" + trimmed + "%";
            String sql = INFO_SELECT + "WHERE a.event_id = ? AND g.event_id = ? "
                    + "AND (? = '' OR a.name LIKE ? OR a.email LIKE ? OR CAST(a.id AS TEXT) = ?) "
                    + "ORDER BY a.id LIMIT ?";
            List<AttendeeInfo> rows = new ArrayList<>();
            try (PreparedStatement s = c.prepareStatement(sql)) {
                s.setLong(1, eventId);
                s.setLong(2, eventId);
                s.setString(3, trimmed);
                s.setString(4, like);
                s.setString(5, like);
                s.setString(6, trimmed);
                s.setInt(7, limit);
                try (ResultSet r = s.executeQuery()) {
                    while (r.next()) {
                        rows.add(readInfo(r));
                    }
                }
            }
            return rows;
        }

        /**
         * Marks a ticket used exactly once, inside the given event, and only
         * when its registration is accepted. Returns false when it was already
         * used, belongs to another event, is not approved, or does not exist.
         */
        public static boolean markUsed(Connection c, long attendeeId, long eventId, long volunteerId)
                throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "UPDATE attendees SET used = 1, used_at = CURRENT_TIMESTAMP, scanned_by = ? "
                            + "WHERE id = ? AND event_id = ? AND used = 0 AND EXISTS ("
                            + "SELECT 1 FROM registrations g WHERE g.id = attendees.reg_id "
                            + "AND g.event_id = attendees.event_id AND g.status = 'accepted')")) {
                s.setLong(1, volunteerId);
                s.setLong(2, attendeeId);
                s.setLong(3, eventId);
                return s.executeUpdate() == 1;
            }
        }

        public static void markEmailSent(Connection c, long attendeeId) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "UPDATE attendees SET email_sent = 1 WHERE id = ?")) {
                s.setLong(1, attendeeId);
                s.executeUpdate();
            }
        }

        private static AttendeeRow readAttendee(ResultSet r) throws SQLException {
            return new AttendeeRow(r.getLong("id"), r.getLong("event_id"), r.getLong("reg_id"),
                    r.getString("name"), r.getString("email"), r.getInt("is_leader") != 0,
                    r.getString("token"), r.getInt("email_sent") != 0, r.getInt("used") != 0,
                    r.getString("used_at"));
        }

        private static AttendeeInfo readInfo(ResultSet r) throws SQLException {
            return new AttendeeInfo(r.getLong("id"), r.getLong("event_id"), r.getLong("reg_id"),
                    r.getString("name"), r.getString("email"), r.getString("token"),
                    r.getInt("is_leader") != 0, r.getInt("used") != 0, r.getString("used_at"),
                    r.getString("reg_name"), r.getString("phone"), r.getString("reg_status"),
                    r.getString("event_name"), r.getString("event_status"),
                    r.getString("event_start"), r.getString("event_location"));
        }
    }

    // ------------------------------------------------------------------
    // volunteers
    // ------------------------------------------------------------------
    public static final class Volunteers {

        private Volunteers() {
        }

        public static long insert(Connection c, String name, String token) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "INSERT INTO volunteers (name, token) VALUES (?, ?)",
                    Statement.RETURN_GENERATED_KEYS)) {
                s.setString(1, name);
                s.setString(2, token);
                if (s.executeUpdate() != 1) {
                    throw new SQLException("Failed to insert volunteer");
                }
                try (ResultSet keys = s.getGeneratedKeys()) {
                    return keys.next() ? keys.getLong(1) : -1;
                }
            }
        }

        public static VolunteerRow findById(Connection c, long id) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT id, name, token, active, last_seen, created_at FROM volunteers WHERE id = ?")) {
                s.setLong(1, id);
                try (ResultSet r = s.executeQuery()) {
                    return r.next() ? read(r) : null;
                }
            }
        }

        public static VolunteerRow findByToken(Connection c, String token) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT id, name, token, active, last_seen, created_at FROM volunteers WHERE token = ?")) {
                s.setString(1, token);
                try (ResultSet r = s.executeQuery()) {
                    return r.next() ? read(r) : null;
                }
            }
        }

        public static List<Long> ids(Connection c) throws SQLException {
            List<Long> ids = new ArrayList<>();
            try (PreparedStatement s = c.prepareStatement("SELECT id FROM volunteers ORDER BY id");
                 ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    ids.add(r.getLong(1));
                }
            }
            return ids;
        }

        public static List<VolunteerRow> list(Connection c) throws SQLException {
            List<VolunteerRow> rows = new ArrayList<>();
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT id, name, token, active, last_seen, created_at FROM volunteers ORDER BY id");
                 ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    rows.add(read(r));
                }
            }
            return rows;
        }

        public static boolean setActive(Connection c, long id, boolean active) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "UPDATE volunteers SET active = ? WHERE id = ?")) {
                s.setInt(1, active ? 1 : 0);
                s.setLong(2, id);
                return s.executeUpdate() == 1;
            }
        }

        public static void touch(Connection c, long id) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "UPDATE volunteers SET last_seen = CURRENT_TIMESTAMP WHERE id = ?")) {
                s.setLong(1, id);
                s.executeUpdate();
            }
        }

        private static VolunteerRow read(ResultSet r) throws SQLException {
            return new VolunteerRow(r.getLong("id"), r.getString("name"), r.getString("token"),
                    r.getInt("active") != 0, r.getString("last_seen"), r.getString("created_at"));
        }
    }

    // ------------------------------------------------------------------
    // volunteer <-> event assignments
    // ------------------------------------------------------------------
    public static final class VolunteerEvents {

        private VolunteerEvents() {
        }

        public static void assign(Connection c, long volunteerId, long eventId) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "INSERT OR IGNORE INTO volunteer_events (volunteer_id, event_id) VALUES (?, ?)")) {
                s.setLong(1, volunteerId);
                s.setLong(2, eventId);
                s.executeUpdate();
            }
        }

        public static boolean unassign(Connection c, long volunteerId, long eventId) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "DELETE FROM volunteer_events WHERE volunteer_id = ? AND event_id = ?")) {
                s.setLong(1, volunteerId);
                s.setLong(2, eventId);
                return s.executeUpdate() == 1;
            }
        }

        public static boolean isAssigned(Connection c, long volunteerId, long eventId) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT 1 FROM volunteer_events WHERE volunteer_id = ? AND event_id = ?")) {
                s.setLong(1, volunteerId);
                s.setLong(2, eventId);
                try (ResultSet r = s.executeQuery()) {
                    return r.next();
                }
            }
        }

        public static List<AssignmentRow> listAssignments(Connection c) throws SQLException {
            List<AssignmentRow> rows = new ArrayList<>();
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT ve.volunteer_id, e.id AS event_id, e.name AS event_name, e.status AS event_status "
                            + "FROM volunteer_events ve JOIN events e ON e.id = ve.event_id "
                            + "ORDER BY ve.volunteer_id, e.id");
                 ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    rows.add(new AssignmentRow(r.getLong("volunteer_id"), r.getLong("event_id"),
                            r.getString("event_name"), r.getString("event_status")));
                }
            }
            return rows;
        }

        public static List<EventRow> listEventsForVolunteer(Connection c, long volunteerId)
                throws SQLException {
            List<EventRow> rows = new ArrayList<>();
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT e.id, e.name, e.description, e.start_datetime, e.end_datetime, e.location, "
                            + "e.image_path, e.ticket_price, e.currency, e.max_capacity, "
                            + "e.registration_deadline, e.registration_opens, e.payment_required, "
                            + "e.payment_instructions, e.vodafone_cash, e.instapay, e.status, "
                            + "e.created_at, e.updated_at FROM events e "
                            + "JOIN volunteer_events ve ON ve.event_id = e.id "
                            + "WHERE ve.volunteer_id = ? ORDER BY e.id")) {
                s.setLong(1, volunteerId);
                try (ResultSet r = s.executeQuery()) {
                    while (r.next()) {
                        rows.add(new EventRow(r.getLong("id"), r.getString("name"), r.getString("description"),
                                r.getString("start_datetime"), r.getString("end_datetime"),
                                r.getString("location"), r.getString("image_path"),
                                r.getDouble("ticket_price"), r.getString("currency"),
                                r.getInt("max_capacity"), r.getString("registration_deadline"),
                                r.getString("registration_opens"), r.getInt("payment_required") != 0,
                                r.getString("payment_instructions"), r.getString("vodafone_cash"),
                                r.getString("instapay"), r.getString("status"),
                                r.getString("created_at"), r.getString("updated_at")));
                    }
                }
            }
            return rows;
        }
    }

    // ------------------------------------------------------------------
    // settings
    // ------------------------------------------------------------------
    public static final class Settings {

        private Settings() {
        }

        public static Map<String, String> findAll(Connection c) throws SQLException {
            Map<String, String> settings = new LinkedHashMap<>();
            try (PreparedStatement s = c.prepareStatement("SELECT key, value FROM settings");
                 ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    settings.put(r.getString(1), r.getString(2));
                }
            }
            return settings;
        }

        public static String find(Connection c, String key) throws SQLException {
            try (PreparedStatement s = c.prepareStatement("SELECT value FROM settings WHERE key = ?")) {
                s.setString(1, key);
                try (ResultSet r = s.executeQuery()) {
                    return r.next() ? r.getString(1) : null;
                }
            }
        }

        public static void put(Connection c, String key, String value) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(
                    "INSERT INTO settings (key, value) VALUES (?, ?) "
                            + "ON CONFLICT(key) DO UPDATE SET value = excluded.value")) {
                s.setString(1, key);
                s.setString(2, value);
                s.executeUpdate();
            }
        }
    }

    // ------------------------------------------------------------------
    // records
    // ------------------------------------------------------------------
    public record EventWrite(String name, String description, String startDatetime, String endDatetime,
                             String location, String imagePath, double ticketPrice, String currency,
                             int maxCapacity, String registrationDeadline, String registrationOpens,
                             boolean paymentRequired, String paymentInstructions, String vodafoneCash,
                             String instapay, String status) {
    }

    public record EventRow(long id, String name, String description, String startDatetime,
                           String endDatetime, String location, String imagePath, double ticketPrice,
                           String currency, int maxCapacity, String registrationDeadline,
                           String registrationOpens, boolean paymentRequired,
                           String paymentInstructions, String vodafoneCash, String instapay,
                           String status, String createdAt, String updatedAt) {
    }

    public record RegistrationRow(long id, long eventId, String name, String phone, String email,
                                  String status, String note, String paymentFile,
                                  String createdAt, String decidedAt) {
    }

    public record AttendeeRow(long id, long eventId, long registrationId, String name, String email,
                              boolean leader, String token, boolean emailSent,
                              boolean used, String usedAt) {
    }

    public record AttendeeInfo(long id, long eventId, long registrationId, String name, String email,
                               String token, boolean leader, boolean used, String usedAt,
                               String registrationName, String phone, String registrationStatus,
                               String eventName, String eventStatus, String eventStartDatetime,
                               String eventLocation) {
    }

    public record VolunteerRow(long id, String name, String token, boolean active,
                               String lastSeen, String createdAt) {
    }

    public record AssignmentRow(long volunteerId, long eventId, String eventName, String eventStatus) {
    }
}
