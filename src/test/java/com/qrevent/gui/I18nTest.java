package com.qrevent.gui;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Localization checks: English/Arabic key parity, preserved original keys,
 * UTF-8 Arabic values, and every literal key referenced by the JavaFX views.
 */
class I18nTest {

    private static final Path RESOURCES = Path.of("src", "main", "resources", "i18n");
    private static final Path GUI_SOURCES = Path.of("src", "main", "java", "com", "qrevent", "gui");

    private static final List<String> ORIGINAL_KEYS = List.of(
            "language", "logout", "offline", "username", "password", "login", "registrations", "volunteers",
            "id", "name", "phone", "email", "status", "search", "pending", "accepted", "rejected", "accept",
            "reject", "proof", "tickets", "token", "active", "lastSeen", "add", "toggle", "volunteerToken",
            "ticket", "used", "checkin", "valid", "used_already", "invalid", "register", "missing", "tooLarge",
            "success", "companion", "price", "seats");

    private static final List<String> REQUIRED_NEW_KEYS = List.of(
            "appTitle", "loading", "events", "event", "refresh", "close", "cancel", "save", "edit", "details",
            "yes", "no", "none", "confirmTitle", "errorTitle", "infoTitle", "saved", "failed", "selectEvent",
            "noEventSelected", "selectRow", "all", "eventsDashboard", "totalEvents", "draftEvents",
            "publishedEvents", "closedEvents", "cancelledEvents", "totalRegistrations", "totalApprovedAttendees",
            "createEvent", "editEvent", "eventName", "eventDescription", "eventLocation", "startDatetime",
            "endDatetime", "registrationDeadline", "registrationOpens", "ticketPrice", "currency", "maxCapacity",
            "paymentRequired", "paymentInstructions", "vodafoneCash", "instapay", "eventImage", "chooseImage",
            "removeImage", "imageTooLarge", "publish", "closeRegistration", "cancelEvent", "confirmPublish",
            "confirmClose", "confirmCancel", "eventSaved", "eventDetails", "statistics", "reservedSeats",
            "remainingSeats", "pendingRegistrations", "approvedRegistrations", "rejectedRegistrations",
            "approvedAttendees", "rejectedAttendees", "checkedInAttendees", "attendance", "seatsUsed",
            "datePrompt", "invalidNumber", "registrationId", "attendeesCount", "attendees", "note", "notePrompt",
            "decideAccept", "decideReject", "confirmDecide", "leader", "paymentProofAvailable", "ticketsFor",
            "ticketQr", "ticketStatus", "ticketAvailable", "checkedInAt", "resendTicket", "resendSent",
            "resendFailed", "reports", "generateReport", "saveCsv", "csvSaved", "reportRows", "addVolunteer",
            "assignedEvents", "confirmToggleVolunteer", "volunteerAdded", "volunteerLink", "noAssignedEvents",
            "assignTo", "removeFrom", "availableEvents", "noEvents", "registerTitle", "fullName", "companions",
            "remove", "paymentProof", "noFile", "noPaymentProof", "paymentRequiredNote", "paymentOptionalNote",
            "registrationSuccess", "registrationClosedNote", "myRegistrations", "myRegistrationsTitle",
            "lookupHint", "lookup", "registrationReference", "registrationFound", "registrationNotFound",
            "ticketButton", "noTicketYet", "eventStarts", "eventLocationLabel", "eventPrice", "free", "checkedIn",
            "notCheckedIn", "ticketStatusLabel", "decisionNote", "registerForEvent", "selectVolunteerEvent",
            "noVolunteerEvents", "changeEvent", "scanOrType", "checkInButton", "manualCheckIn", "lookupByName",
            "continueToCheckIn", "currentEvent", "checkInTitle", "cameraNote", "ticketCode", "volunteer", "copy",
            "statusPending", "statusAccepted", "statusRejected",
            "status_draft", "status_published", "status_closed", "status_cancelled", "status_pending",
            "status_accepted", "status_rejected",
            "avail_registration_open", "avail_upcoming", "avail_fully_booked", "avail_registration_closed",
            "avail_cancelled", "avail_draft",
            "outcome_valid", "outcome_used", "outcome_invalid", "outcome_wrong_event", "outcome_unauthorized",
            "outcome_cancelled", "outcome_not_accepted", "outcome_not_open",
            "viewDetails", "backToEvents", "eventDateTime", "noEventImage", "eventsLoadError",
            "detailsLoadError", "registrationNotOpenYet", "eventFullyBookedNote", "eventCancelledNote",
            "paymentDetails");

    private static Properties load(String name) throws IOException {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(RESOURCES.resolve(name), StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        return properties;
    }

    @Test
    void englishAndArabicBundlesHaveIdenticalNonBlankKeys() throws IOException {
        Properties en = load("text.properties");
        Properties ar = load("text_ar.properties");
        assertEquals(new TreeSet<>(en.stringPropertyNames()), new TreeSet<>(ar.stringPropertyNames()),
                "English and Arabic bundles must contain the same keys");
        for (String key : en.stringPropertyNames()) {
            assertFalse(en.getProperty(key).isBlank(), "Blank English value for " + key);
            assertFalse(ar.getProperty(key).isBlank(), "Blank Arabic value for " + key);
        }
    }

    @Test
    void originalKeysArePreserved() throws IOException {
        Properties en = load("text.properties");
        Properties ar = load("text_ar.properties");
        for (String key : ORIGINAL_KEYS) {
            assertTrue(en.containsKey(key), "Missing original English key: " + key);
            assertTrue(ar.containsKey(key), "Missing original Arabic key: " + key);
        }
    }

    @Test
    void requiredGuiAndOutcomeKeysExistInBothLanguages() throws IOException {
        Properties en = load("text.properties");
        Properties ar = load("text_ar.properties");
        for (String key : REQUIRED_NEW_KEYS) {
            assertTrue(en.containsKey(key), "Missing English key: " + key);
            assertTrue(ar.containsKey(key), "Missing Arabic key: " + key);
        }
    }

    @Test
    void resourceBundlesLoadAsUtf8AndArabicDiffersFromEnglish() {
        ResourceBundle en = ResourceBundle.getBundle("i18n.text", Locale.ENGLISH);
        ResourceBundle ar = ResourceBundle.getBundle("i18n.text", Locale.of("ar"));
        assertEquals("Events", en.getString("events"));
        assertEquals("الفعاليات", ar.getString("events"));
        assertEquals("المقاعد المتبقية", ar.getString("seats"));
        assertEquals("Seats left", en.getString("seats"));
        assertEquals("العربية", en.getString("language"));
        assertEquals("English", ar.getString("language"));
        // No replacement characters or literal unicode escapes may leak into the Arabic bundle.
        for (String key : ar.keySet()) {
            String value = ar.getString(key);
            assertFalse(value.contains("\uFFFD"), "Mojibake in Arabic value for " + key);
            assertFalse(value.contains("\\u"), "Escaped unicode in Arabic value for " + key);
        }
    }

    @Test
    void everyLiteralKeyReferencedByGuiSourcesExistsInBothBundles() throws IOException {
        assertTrue(Files.isDirectory(GUI_SOURCES), "GUI source directory not found: " + GUI_SOURCES.toAbsolutePath());
        Pattern literalKey = Pattern.compile(
                "(?:\\bt|button|field|textField|passwordField|area|label|statCard|col|tab|fieldBox)\\(\\s*\"([A-Za-z0-9_]+)\"");
        Pattern confirmKey = Pattern.compile("\"(confirm[A-Z][A-Za-z]*)\"");
        Set<String> keys = new TreeSet<>();
        try (Stream<Path> files = Files.list(GUI_SOURCES)) {
            for (Path file : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".java"))::iterator) {
                String source = Files.readString(file, StandardCharsets.UTF_8);
                Matcher literals = literalKey.matcher(source);
                while (literals.find()) {
                    String key = literals.group(1);
                    if (!key.endsWith("_")) {
                        keys.add(key);
                    }
                }
                Matcher confirms = confirmKey.matcher(source);
                while (confirms.find()) {
                    keys.add(confirms.group(1));
                }
            }
        }
        assertFalse(keys.isEmpty(), "No GUI localization keys were found");
        Properties en = load("text.properties");
        Properties ar = load("text_ar.properties");
        for (String key : keys) {
            assertTrue(en.containsKey(key), "GUI uses missing English key: " + key);
            assertTrue(ar.containsKey(key), "GUI uses missing Arabic key: " + key);
        }
    }

    @Test
    void guiTranslationFallsBackToTheKeyWhenMissing() {
        Gui gui = new Gui() {
            @Override
            protected javafx.scene.Node view() {
                return null;
            }
        };
        assertEquals("Events", gui.t("events"));
        assertEquals("key_that_does_not_exist", gui.t("key_that_does_not_exist"));
        assertEquals("", gui.t(null));
    }
}
