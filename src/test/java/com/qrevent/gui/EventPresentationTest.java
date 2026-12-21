package com.qrevent.gui;

import com.google.gson.JsonObject;
import com.qrevent.TestSupport;
import javafx.geometry.NodeOrientation;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Presentation rules behind the participant event cards and details page:
 * availability states, free vs paid behaviour, localized labels and RTL/LTR
 * direction. No JavaFX toolkit is needed.
 */
class EventPresentationTest {

    private static Function<String, String> tr(Locale locale) {
        ResourceBundle bundle = ResourceBundle.getBundle("i18n.text", locale);
        return key -> bundle.containsKey(key) ? bundle.getString(key) : key;
    }

    private static JsonObject openPaidEvent() {
        return TestSupport.json("id", 7, "name", "Tech Summit", "description", "Talks and workshops",
                "ticketPrice", 250, "currency", "EGP", "paymentRequired", true,
                "paymentInstructions", "Transfer to the account below",
                "vodafoneCash", "01000000000", "instapay", "pay@example.com",
                "availability", "REGISTRATION_OPEN", "registrationOpen", true,
                "remainingSeats", 42, "maxCapacity", 100, "maxCompanions", 2);
    }

    private static JsonObject openFreeEvent() {
        return TestSupport.json("id", 8, "name", "Community Day", "description", "Open day",
                "ticketPrice", 0, "currency", "EGP", "paymentRequired", false,
                "paymentInstructions", "stale instructions that must be ignored",
                "vodafoneCash", "01000000000", "instapay", "old@example.com",
                "availability", "REGISTRATION_OPEN", "registrationOpen", true,
                "remainingSeats", 12, "maxCapacity", 50, "maxCompanions", 2);
    }

    @Test
    void availabilityStatesMapToDistinctBadgesAndLabelKeys() {
        List<String> states = List.of("REGISTRATION_OPEN", "UPCOMING", "FULLY_BOOKED",
                "REGISTRATION_CLOSED", "CANCELLED");
        List<String> badgeClasses = List.of("badgeOpen", "badgeUpcoming", "badgeFull",
                "badgeClosed", "badgeCancelled");
        List<String> labelKeys = List.of("avail_registration_open", "avail_upcoming",
                "avail_fully_booked", "avail_registration_closed", "avail_cancelled");

        Set<String> seenBadges = new HashSet<>();
        Set<String> seenKeys = new HashSet<>();
        for (int i = 0; i < states.size(); i++) {
            JsonObject event = TestSupport.json("availability", states.get(i), "registrationOpen", false);
            assertEquals(states.get(i), EventPresentation.availability(event));
            assertEquals(badgeClasses.get(i), EventPresentation.badgeStyleClass(event));
            assertEquals(labelKeys.get(i), EventPresentation.availabilityKey(event));
            assertTrue(seenBadges.add(EventPresentation.badgeStyleClass(event)), "duplicate badge style");
            assertTrue(seenKeys.add(EventPresentation.availabilityKey(event)), "duplicate label key");
        }
        assertEquals(5, seenBadges.size());
        assertEquals(5, seenKeys.size());

        // Unknown, missing, blank, draft, or differently-cased values are treated as closed,
        // so the UI never allows registration for a state it does not understand.
        for (JsonObject unknown : List.of(
                new JsonObject(),
                TestSupport.json("availability", ""),
                TestSupport.json("availability", "DRAFT"),
                TestSupport.json("availability", "registration_open"),
                TestSupport.json("availability", "SOMETHING_NEW"),
                TestSupport.json("availability", (Object) null))) {
            assertEquals("REGISTRATION_CLOSED", EventPresentation.availability(unknown));
            assertEquals("badgeClosed", EventPresentation.badgeStyleClass(unknown));
            assertEquals("avail_registration_closed", EventPresentation.availabilityKey(unknown));
        }
    }

    @Test
    void registrationIsAllowedOnlyWhenOpenAndRegistrationOpen() {
        JsonObject open = openFreeEvent();
        assertTrue(EventPresentation.canRegister(open));

        // Defensive: open availability without registrationOpen still blocks registration.
        JsonObject inconsistent = openPaidEvent();
        inconsistent.addProperty("registrationOpen", false);
        assertFalse(EventPresentation.canRegister(inconsistent));
        assertEquals("registrationClosedNote", EventPresentation.registrationNoteKey(inconsistent));

        // Every non-open state blocks registration even if a stale registrationOpen=true arrives.
        for (String state : List.of("UPCOMING", "FULLY_BOOKED", "REGISTRATION_CLOSED", "CANCELLED", "DRAFT")) {
            JsonObject event = openPaidEvent();
            event.addProperty("availability", state);
            event.addProperty("registrationOpen", true);
            assertFalse(EventPresentation.canRegister(event), "registration allowed for " + state);
        }
        // Missing registrationOpen blocks registration.
        JsonObject missing = openFreeEvent();
        missing.remove("registrationOpen");
        assertFalse(EventPresentation.canRegister(missing));
    }

    @Test
    void eachUnavailableStateExplainsWhyInTheRegistrationNote() {
        JsonObject upcoming = openPaidEvent();
        upcoming.addProperty("availability", "UPCOMING");
        upcoming.addProperty("registrationOpen", false);
        assertEquals("registrationNotOpenYet", EventPresentation.registrationNoteKey(upcoming));

        JsonObject full = openPaidEvent();
        full.addProperty("availability", "FULLY_BOOKED");
        full.addProperty("registrationOpen", false);
        assertEquals("eventFullyBookedNote", EventPresentation.registrationNoteKey(full));

        JsonObject closed = openPaidEvent();
        closed.addProperty("availability", "REGISTRATION_CLOSED");
        closed.addProperty("registrationOpen", false);
        assertEquals("registrationClosedNote", EventPresentation.registrationNoteKey(closed));

        JsonObject cancelled = openPaidEvent();
        cancelled.addProperty("availability", "CANCELLED");
        cancelled.addProperty("registrationOpen", false);
        assertEquals("eventCancelledNote", EventPresentation.registrationNoteKey(cancelled));

        JsonObject unknown = openPaidEvent();
        unknown.addProperty("availability", "SOMETHING_NEW");
        unknown.addProperty("registrationOpen", false);
        assertEquals("registrationClosedNote", EventPresentation.registrationNoteKey(unknown));
    }

    @Test
    void freeEventsShowFreeAndNeverRequirePaymentDetails() {
        Function<String, String> en = tr(Locale.ENGLISH);
        Function<String, String> ar = tr(Locale.of("ar"));
        JsonObject free = openFreeEvent();

        assertFalse(EventPresentation.paymentRequired(free));
        assertEquals("Free", EventPresentation.priceLabel(free, en));
        assertEquals("مجاني", EventPresentation.priceLabel(free, ar));
        assertEquals("paymentOptionalNote", EventPresentation.registrationNoteKey(free));
        assertTrue(EventPresentation.paymentLines(free, en).isEmpty(),
                "free events must not show payment instructions even when stale fields exist");
        assertTrue(EventPresentation.paymentLines(free, ar).isEmpty());

        // A positive price without paymentRequired keeps the price visible but stays proof-free.
        JsonObject donation = TestSupport.json("ticketPrice", 50, "currency", "EGP",
                "paymentRequired", false, "paymentInstructions", "ignored",
                "availability", "REGISTRATION_OPEN", "registrationOpen", true);
        assertFalse(EventPresentation.paymentRequired(donation));
        assertEquals("50 EGP", EventPresentation.priceLabel(donation, en));
        assertTrue(EventPresentation.paymentLines(donation, en).isEmpty());
        assertEquals("paymentOptionalNote", EventPresentation.registrationNoteKey(donation));
    }

    @Test
    void paidEventsShowPriceInstructionsAndAvailableMethods() {
        Function<String, String> en = tr(Locale.ENGLISH);
        Function<String, String> ar = tr(Locale.of("ar"));
        JsonObject paid = openPaidEvent();

        assertTrue(EventPresentation.paymentRequired(paid));
        assertEquals("250 EGP", EventPresentation.priceLabel(paid, en));
        assertEquals("250 EGP", EventPresentation.priceLabel(paid, ar));
        assertEquals("paymentRequiredNote", EventPresentation.registrationNoteKey(paid));

        List<String> lines = EventPresentation.paymentLines(paid, en);
        assertEquals(List.of(
                "Payment instructions: Transfer to the account below",
                "Vodafone Cash: 01000000000",
                "InstaPay: pay@example.com"), lines);

        List<String> arabicLines = EventPresentation.paymentLines(paid, ar);
        assertEquals(3, arabicLines.size());
        assertTrue(arabicLines.get(0).startsWith("تعليمات الدفع: "));
        assertTrue(arabicLines.get(1).startsWith("فودافون كاش: "));
        assertTrue(arabicLines.get(2).startsWith("إنستاباي: "));
        assertNotEquals(lines, arabicLines);

        // Fractional prices keep their decimals; whole prices drop ".0".
        JsonObject decimal = openPaidEvent();
        decimal.addProperty("ticketPrice", 12.5);
        assertEquals("12.5 EGP", EventPresentation.priceLabel(decimal, en));
        decimal.addProperty("ticketPrice", 100.0);
        assertEquals("100 EGP", EventPresentation.priceLabel(decimal, en));

        // Only non-blank configured methods are listed.
        JsonObject partial = openPaidEvent();
        partial.addProperty("paymentInstructions", "  ");
        partial.addProperty("instapay", "");
        assertEquals(List.of("Vodafone Cash: 01000000000"), EventPresentation.paymentLines(partial, en));

        // A paid flag with no configured instructions yields no empty section.
        JsonObject blank = openPaidEvent();
        blank.addProperty("paymentInstructions", "");
        blank.addProperty("vodafoneCash", "   ");
        blank.addProperty("instapay", "");
        assertTrue(EventPresentation.paymentLines(blank, en).isEmpty());
    }

    @Test
    void descriptionsKeepFullTextForDetailsAndShortenForCards() {
        JsonObject event = TestSupport.json("description", "  hello\n\n  world\t again  ");
        assertEquals("hello\n\n  world\t again", EventPresentation.description(event));
        assertEquals("hello world again", EventPresentation.shortDescription(event, 80));

        String longText = "Join us for a full day of talks, hands-on workshops, and networking with builders "
                + "from across the region. Doors open early and lunch is included with every ticket.";
        JsonObject longEvent = TestSupport.json("description", longText);
        String shortened = EventPresentation.shortDescription(longEvent, 80);
        assertTrue(shortened.length() <= 80, "card description must fit: " + shortened.length());
        assertTrue(shortened.endsWith("…"));
        assertTrue(longText.startsWith(shortened.substring(0, shortened.length() - 1)),
                "shortening must not alter the text");
        assertTrue(longText.startsWith("Join us for a full day"), "word boundary should be respected");
        assertFalse(shortened.contains("  "), "whitespace should be collapsed");
        assertFalse(shortened.substring(0, shortened.length() - 1).endsWith(" "));

        assertEquals("short text", EventPresentation.shortDescription(
                TestSupport.json("description", "short text"), 120));
        assertEquals("", EventPresentation.shortDescription(new JsonObject(), 120));
        assertEquals("", EventPresentation.description(new JsonObject()));
        assertEquals("", EventPresentation.shortDescription(TestSupport.json("description", "   "), 120));
        assertEquals("…", EventPresentation.shortDescription(TestSupport.json("description", "abcdef"), 1));
    }

    @Test
    void seatsLineShowsRemainingSeatsAndClampsNegativeValues() {
        Function<String, String> en = tr(Locale.ENGLISH);
        Function<String, String> ar = tr(Locale.of("ar"));
        assertEquals("Seats left: 42", EventPresentation.seatsText(openPaidEvent(), en));
        assertEquals("المقاعد المتبقية: 42", EventPresentation.seatsText(openPaidEvent(), ar));
        assertEquals("Seats left: 0", EventPresentation.seatsText(TestSupport.json("remainingSeats", -3), en));
        assertEquals("Seats left: 0", EventPresentation.seatsText(new JsonObject(), en));
    }

    @Test
    void englishAndArabicPresentationStringsAreCompleteAndOrientationIsRtlForArabic() {
        ResourceBundle enBundle = ResourceBundle.getBundle("i18n.text", Locale.ENGLISH);
        ResourceBundle arBundle = ResourceBundle.getBundle("i18n.text", Locale.of("ar"));

        // Every availability state has a distinct label in both languages.
        List<String> availabilityKeys = List.of("avail_registration_open", "avail_upcoming",
                "avail_fully_booked", "avail_registration_closed", "avail_cancelled");
        Set<String> enLabels = new HashSet<>();
        Set<String> arLabels = new HashSet<>();
        for (String key : availabilityKeys) {
            String en = enBundle.getString(key);
            String ar = arBundle.getString(key);
            assertFalse(en.isBlank(), key);
            assertTrue(containsArabic(ar), key + " Arabic value should contain Arabic letters");
            assertNotEquals(en, ar, key);
            assertTrue(enLabels.add(en), "duplicate English label for " + key);
            assertTrue(arLabels.add(ar), "duplicate Arabic label for " + key);
        }
        assertEquals("Registration open", enBundle.getString("avail_registration_open"));
        assertEquals("التسجيل مفتوح", arBundle.getString("avail_registration_open"));
        assertEquals("Fully booked", enBundle.getString("avail_fully_booked"));
        assertEquals("مكتمل العدد", arBundle.getString("avail_fully_booked"));
        assertEquals("Cancelled", enBundle.getString("avail_cancelled"));
        assertEquals("ملغاة", arBundle.getString("avail_cancelled"));

        // New participant card/detail strings exist in both languages and Arabic is translated.
        for (String key : List.of("viewDetails", "backToEvents", "eventDateTime", "noEventImage",
                "eventsLoadError", "detailsLoadError", "registrationNotOpenYet", "eventFullyBookedNote",
                "eventCancelledNote", "paymentDetails", "registrationClosedNote", "paymentRequiredNote",
                "paymentOptionalNote", "free", "seats")) {
            String en = enBundle.getString(key);
            String ar = arBundle.getString(key);
            assertFalse(en.isBlank(), "blank English " + key);
            assertTrue(containsArabic(ar), key + " Arabic value should contain Arabic letters");
            assertNotEquals(en, ar, key);
        }
        assertEquals("View details", enBundle.getString("viewDetails"));
        assertEquals("عرض التفاصيل", arBundle.getString("viewDetails"));
        assertEquals("Back to events", enBundle.getString("backToEvents"));
        assertEquals("No image available", enBundle.getString("noEventImage"));
        assertEquals("Payment details", enBundle.getString("paymentDetails"));

        // Arabic lays the whole window out right-to-left; English left-to-right.
        assertEquals(NodeOrientation.RIGHT_TO_LEFT, Gui.orientationFor(true));
        assertEquals(NodeOrientation.LEFT_TO_RIGHT, Gui.orientationFor(false));
    }

    @Test
    void stylesheetDeclaresCardBadgeAndDetailStylesAndKeepsBaseTheme() throws IOException {
        Path cssFile = Path.of("src", "main", "resources", "i18n", "app.css");
        String css = Files.readString(cssFile, StandardCharsets.UTF_8);
        for (String selector : List.of(
                ".root", ".bar", ".button", ".card", ".stat", ".title", ".fieldLabel",
                ".cardsScroll", ".eventCard", ".eventCard:hover", ".eventImageArea",
                ".eventImagePlaceholder", ".eventSpinner", ".eventCardTitle", ".eventCardDesc",
                ".eventCardInfo", ".eventCardPrice", ".eventCardButton", ".eventsPlaceholder",
                ".eventsError", ".eventHero", ".detailTitle", ".eventDetailPanel", ".detailValue",
                ".detailText", ".registerNote", ".badge", ".badgeOpen", ".badgeUpcoming",
                ".badgeFull", ".badgeClosed", ".badgeCancelled")) {
            assertTrue(css.contains(selector + "{") || css.contains(selector + " "),
                    "stylesheet is missing " + selector);
        }
        long opens = css.chars().filter(ch -> ch == '{').count();
        long closes = css.chars().filter(ch -> ch == '}').count();
        assertEquals(opens, closes, "stylesheet braces must be balanced");
    }

    private static boolean containsArabic(String text) {
        return text.codePoints().anyMatch(cp -> cp >= 0x0600 && cp <= 0x06FF);
    }
}
