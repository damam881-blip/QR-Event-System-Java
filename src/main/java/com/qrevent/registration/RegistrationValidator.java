package com.qrevent.registration;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.qrevent.ServiceException;
import com.qrevent.protocol.ResponseCode;
import com.sanctionco.jmail.Email;
import com.sanctionco.jmail.EmailValidator;
import com.sanctionco.jmail.JMail;

import java.net.IDN;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validates and normalizes a public REGISTER payload. Text, phone, and email
 * helpers live here too so all input rules are in one file.
 */
public final class RegistrationValidator {

    public static final int MIN_NAME = 3;
    public static final int MAX_NAME = 100;

    private static final Pattern PHONE =
            Pattern.compile("01[0125]\\d{8}", Pattern.UNICODE_CHARACTER_CLASS);
    private static final EmailValidator EMAIL_VALIDATOR = JMail.strictValidator()
            .withRule(email -> email.comments().isEmpty(), "NO_COMMENTS")
            .withRule(email -> !quotedLocalPart(email.localPart()), "NO_QUOTED_LOCAL")
            .withRule(email -> domain(email.domain()) != null, "INVALID_DOMAIN");

    private final int maxCompanions;

    public RegistrationValidator(int maxCompanions) {
        if (maxCompanions < 0) {
            throw new IllegalArgumentException("maxCompanions must not be negative");
        }
        this.maxCompanions = maxCompanions;
    }

    public Validated validate(JsonObject payload) throws ServiceException {
        return validate(payload, true);
    }

    /**
     * @param paymentProofRequired true for paid events; when false the proof is
     *                             optional, but if supplied it must still be valid
     */
    public Validated validate(JsonObject payload, boolean paymentProofRequired) throws ServiceException {
        if (payload == null) {
            throw invalid("Invalid registration payload");
        }
        String name = name(payload, "name", "Name must be between 3 and 100 characters");
        String phone = phone(payload);
        String email = email(payload, "email", "Invalid email address");
        List<Companion> companions = companions(payload);

        Set<String> seen = new HashSet<>();
        if (!seen.add(email)) {
            throw invalid("Duplicate email addresses in registration");
        }
        for (Companion companion : companions) {
            if (!seen.add(companion.email())) {
                throw invalid("Duplicate email addresses in registration");
            }
        }
        return new Validated(name, phone, email, companions, paymentProof(payload, paymentProofRequired));
    }

    private List<Companion> companions(JsonObject payload) throws ServiceException {
        if (!payload.has("companions")) {
            return List.of();
        }
        JsonElement element = payload.get("companions");
        if (element == null || !element.isJsonArray()) {
            throw invalid("Invalid companions list");
        }
        JsonArray array = element.getAsJsonArray();
        if (array.size() > maxCompanions) {
            throw invalid("Too many companions (maximum " + maxCompanions + ")");
        }
        List<Companion> companions = new ArrayList<>(array.size());
        for (JsonElement item : array) {
            if (item == null || !item.isJsonObject()) {
                throw invalid("Invalid companion information");
            }
            JsonObject object = item.getAsJsonObject();
            companions.add(new Companion(
                    name(object, "name", "Companion name must be between 3 and 100 characters"),
                    email(object, "email", "Companion email address is invalid")));
        }
        return companions;
    }

    private static String paymentProof(JsonObject payload, boolean required) throws ServiceException {
        JsonElement element = payload.get("paymentProof");
        if (element == null || element.isJsonNull()) {
            if (required) {
                throw invalid("Payment proof is required");
            }
            return null;
        }
        if (!element.isJsonObject()) {
            throw invalid(required ? "Payment proof is required" : "Invalid payment proof");
        }
        JsonObject proof = element.getAsJsonObject();
        JsonElement data = proof.get("data");
        if (data == null || !data.isJsonPrimitive() || !data.getAsJsonPrimitive().isString()
                || data.getAsString().isEmpty()) {
            throw invalid("Payment proof data is required");
        }
        optionalString(proof, "fileName");
        optionalString(proof, "mimeType");
        return data.getAsString();
    }

    private static void optionalString(JsonObject object, String field) throws ServiceException {
        if (!object.has(field)) {
            return;
        }
        JsonElement element = object.get(field);
        if (element == null || element.isJsonNull()) {
            return;
        }
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw invalid("Invalid paymentProof " + field);
        }
    }

    private static String name(JsonObject object, String field, String error) throws ServiceException {
        JsonElement element = object.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw invalid("Invalid " + field);
        }
        String trimmed = strip(element.getAsString());
        int length = trimmed.codePointCount(0, trimmed.length());
        if (length < MIN_NAME || length > MAX_NAME) {
            throw invalid(error);
        }
        return trimmed;
    }

    private static String phone(JsonObject payload) throws ServiceException {
        JsonElement element = payload.get("phone");
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw invalid("Phone number must be a string");
        }
        String normalized = normalizePhone(element.getAsString());
        if (normalized.isEmpty()) {
            throw invalid("Invalid phone number");
        }
        return normalized;
    }

    private static String email(JsonObject object, String field, String error) throws ServiceException {
        JsonElement element = object.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw invalid(error);
        }
        String normalized = normalizeEmail(element.getAsString());
        if (normalized.isEmpty()) {
            throw invalid(error);
        }
        return normalized;
    }

    // ---------- text / phone / email rules ----------

    /**
     * Python-compatible whitespace: includes U+0085 (NEL), which Java omits.
     */
    public static boolean isWhitespace(int codePoint) {
        return codePoint == 0x0085 || Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint);
    }

    public static String strip(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        int start = 0;
        int end = value.length();
        while (start < end) {
            int codePoint = value.codePointAt(start);
            if (!isWhitespace(codePoint)) {
                break;
            }
            start += Character.charCount(codePoint);
        }
        while (end > start) {
            int codePoint = value.codePointBefore(end);
            if (!isWhitespace(codePoint)) {
                break;
            }
            end -= Character.charCount(codePoint);
        }
        return value.substring(start, end);
    }

    /**
     * @return the normalized Egyptian mobile number, or "" when invalid
     */
    public static String normalizePhone(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder cleaned = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); ) {
            int codePoint = input.codePointAt(i);
            i += Character.charCount(codePoint);
            if (codePoint == '-' || codePoint == '(' || codePoint == ')' || isWhitespace(codePoint)) {
                continue;
            }
            cleaned.appendCodePoint(codePoint);
        }
        String value = cleaned.toString();
        if (value.startsWith("+20")) {
            value = "0" + value.substring(3);
        } else if (value.startsWith("0020")) {
            value = "0" + value.substring(4);
        }
        return PHONE.matcher(value).matches() ? value : "";
    }

    /**
     * @return lower-case address without display name, or "" when invalid
     */
    public static String normalizeEmail(String input) {
        if (input == null) {
            return "";
        }
        String stripped = strip(input);
        if (stripped.isEmpty()) {
            return "";
        }
        Optional<Email> parsed = EMAIL_VALIDATOR.tryParse(stripped);
        if (parsed.isEmpty()) {
            return "";
        }
        Email email = parsed.get();
        String domain = domain(email.domain());
        if (domain == null || quotedLocalPart(email.localPart())) {
            return "";
        }
        return (email.localPart() + "@" + domain).toLowerCase(Locale.ROOT);
    }

    private static boolean quotedLocalPart(String localPart) {
        return localPart != null && (localPart.startsWith("\"") || localPart.endsWith("\""));
    }

    private static String domain(String rawDomain) {
        if (rawDomain == null || rawDomain.isEmpty() || rawDomain.startsWith("[")) {
            return null;
        }
        String unicode;
        try {
            unicode = IDN.toUnicode(rawDomain, IDN.ALLOW_UNASSIGNED);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (unicode.isEmpty() || unicode.startsWith(".") || unicode.endsWith(".")) {
            return null;
        }
        for (String label : unicode.split("\\.", -1)) {
            if (label.isEmpty() || label.startsWith("-") || label.endsWith("-")) {
                return null;
            }
            for (int i = 0; i < label.length(); ) {
                int codePoint = label.codePointAt(i);
                i += Character.charCount(codePoint);
                int type = Character.getType(codePoint);
                boolean allowed = codePoint == '-' || Character.isLetterOrDigit(codePoint)
                        || type == Character.NON_SPACING_MARK
                        || type == Character.COMBINING_SPACING_MARK
                        || type == Character.ENCLOSING_MARK;
                if (!allowed) {
                    return null;
                }
            }
        }
        return unicode;
    }

    private static ServiceException invalid(String message) {
        return new ServiceException(ResponseCode.VALIDATION_ERROR, message);
    }

    // ---------- validated value ----------

    public record Companion(String name, String email) {
    }

    public record Person(String name, String email, boolean leader) {
    }

    public record Validated(String name, String phone, String email,
                            List<Companion> companions, String paymentProofBase64) {

        public List<Person> people() {
            List<Person> people = new ArrayList<>(1 + companions.size());
            people.add(new Person(name, email, true));
            for (Companion companion : companions) {
                people.add(new Person(companion.name(), companion.email(), false));
            }
            return people;
        }

        public List<String> emails() {
            return people().stream().map(Person::email).toList();
        }
    }
}
