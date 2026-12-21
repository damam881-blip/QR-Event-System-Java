package com.qrevent.gui;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * Pure presentation rules for the participant event cards and details view.
 * Nothing here touches JavaFX nodes, so free/paid rules, availability states
 * and localized labels can be tested without starting a window.
 *
 * <p>The server stays authoritative: {@link #canRegister(JsonObject)} only
 * mirrors the public {@code availability}/{@code registrationOpen} fields and
 * every registration is still validated by {@code REGISTER} on the server.</p>
 */
final class EventPresentation {

    static final String OPEN = "REGISTRATION_OPEN";
    static final String UPCOMING = "UPCOMING";
    static final String FULL = "FULLY_BOOKED";
    static final String CLOSED = "REGISTRATION_CLOSED";
    static final String CANCELLED = "CANCELLED";

    private EventPresentation() {
    }

    /**
     * Normalized availability shown to participants. Unknown or missing values
     * are treated as closed so the UI never allows registration it does not
     * understand.
     */
    static String availability(JsonObject event) {
        String value = Gui.str(event, "availability");
        return switch (value) {
            case OPEN, UPCOMING, FULL, CLOSED, CANCELLED -> value;
            default -> CLOSED;
        };
    }

    /** Localization key for the availability label/badge. */
    static String availabilityKey(JsonObject event) {
        return "avail_" + availability(event).toLowerCase(Locale.ROOT);
    }

    /** CSS modifier class for the status badge of this event. */
    static String badgeStyleClass(JsonObject event) {
        return switch (availability(event)) {
            case OPEN -> "badgeOpen";
            case UPCOMING -> "badgeUpcoming";
            case FULL -> "badgeFull";
            case CANCELLED -> "badgeCancelled";
            default -> "badgeClosed";
        };
    }

    /**
     * Whether the event can be registered for from the GUI right now. Requires
     * both the server's availability state and {@code registrationOpen}.
     */
    static boolean canRegister(JsonObject event) {
        return OPEN.equals(availability(event)) && Gui.boolv(event, "registrationOpen");
    }

    /** Payment proof and payment details are only required when the event says so. */
    static boolean paymentRequired(JsonObject event) {
        return Gui.boolv(event, "paymentRequired");
    }

    /** "Free" for zero-priced events, otherwise the amount with its currency (e.g. "250 EGP"). */
    static String priceLabel(JsonObject event, Function<String, String> tr) {
        double price = Gui.dbl(event, "ticketPrice");
        if (price <= 0) {
            return tr.apply("free");
        }
        String amount = price == Math.rint(price) ? String.valueOf((long) price) : String.valueOf(price);
        String currency = Gui.str(event, "currency");
        return (amount + " " + currency).trim();
    }

    /** Full trimmed description (empty string when the admin left it blank). */
    static String description(JsonObject event) {
        return Gui.str(event, "description").trim();
    }

    /** Collapses whitespace and shortens a description for the fixed-height card. */
    static String shortDescription(JsonObject event, int maxChars) {
        String text = description(event).replaceAll("\\s+", " ");
        if (text.length() <= maxChars) {
            return text;
        }
        if (maxChars <= 1) {
            return "…";
        }
        int cut = maxChars - 1;
        int space = text.lastIndexOf(' ', cut);
        if (space >= cut / 2) {
            cut = space;
        }
        return text.substring(0, cut).stripTrailing() + "…";
    }

    /** Available-seat line for a card, e.g. "Seats left: 42". */
    static String seatsText(JsonObject event, Function<String, String> tr) {
        return tr.apply("seats") + ": " + Math.max(0, Gui.lng(event, "remainingSeats"));
    }

    /**
     * Note shown in the registration section: why registration is or is not
     * possible, and whether payment proof is required for this event.
     */
    static String registrationNoteKey(JsonObject event) {
        return switch (availability(event)) {
            case OPEN -> !Gui.boolv(event, "registrationOpen") ? "registrationClosedNote"
                    : paymentRequired(event) ? "paymentRequiredNote" : "paymentOptionalNote";
            case UPCOMING -> "registrationNotOpenYet";
            case FULL -> "eventFullyBookedNote";
            case CANCELLED -> "eventCancelledNote";
            default -> "registrationClosedNote";
        };
    }

    /**
     * Payment instructions and available payment methods for paid events.
     * Free events never show a payment section, even if stale values exist.
     */
    static List<String> paymentLines(JsonObject event, Function<String, String> tr) {
        List<String> lines = new ArrayList<>();
        if (!paymentRequired(event)) {
            return lines;
        }
        String instructions = Gui.str(event, "paymentInstructions").trim();
        if (!instructions.isEmpty()) {
            lines.add(tr.apply("paymentInstructions") + ": " + instructions);
        }
        String vodafone = Gui.str(event, "vodafoneCash").trim();
        if (!vodafone.isEmpty()) {
            lines.add(tr.apply("vodafoneCash") + ": " + vodafone);
        }
        String instapay = Gui.str(event, "instapay").trim();
        if (!instapay.isEmpty()) {
            lines.add(tr.apply("instapay") + ": " + instapay);
        }
        return lines;
    }
}
