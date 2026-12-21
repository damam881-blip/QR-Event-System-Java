package com.qrevent.protocol;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.qrevent.ServiceException;

import java.math.BigDecimal;

/**
 * Small typed readers for JSON payload fields, with safe validation errors.
 */
public final class Payload {

    private Payload() {
    }

    public static String string(JsonObject payload, String field, int maxLength)
            throws ServiceException {
        JsonElement element = payload == null ? null : payload.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw invalid(field + " is required");
        }
        String value = element.getAsString();
        if (value.isEmpty() || value.length() > maxLength) {
            throw invalid(field + " is invalid");
        }
        return value;
    }

    public static String optionalString(JsonObject payload, String field, String fallback,
                                        int maxLength) throws ServiceException {
        JsonElement element = payload == null ? null : payload.get(field);
        if (element == null || element.isJsonNull()) {
            return fallback;
        }
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw invalid(field + " must be a string");
        }
        String value = element.getAsString().trim();
        if (value.length() > maxLength) {
            throw invalid(field + " is too long");
        }
        return value.isEmpty() ? fallback : value;
    }

    public static long positiveLong(JsonObject payload, String field) throws ServiceException {
        JsonElement element = payload == null ? null : payload.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw invalid(field + " is required");
        }
        long value = exactLong(element.getAsJsonPrimitive(), field);
        if (value < 1) {
            throw invalid(field + " is invalid");
        }
        return value;
    }

    /**
     * Parses a JSON number without silently truncating fractions. Gson's
     * {@code getAsLong()} turns 1.5 into 1, which would let a malformed
     * identifier address a different record.
     */
    private static long exactLong(JsonPrimitive primitive, String field) throws ServiceException {
        try {
            BigDecimal number = new BigDecimal(primitive.getAsString());
            if (number.stripTrailingZeros().scale() > 0) {
                throw invalid(field + " is invalid");
            }
            return number.longValueExact();
        } catch (NumberFormatException | ArithmeticException e) {
            throw invalid(field + " is invalid");
        }
    }

    public static boolean bool(JsonObject payload, String field) throws ServiceException {
        JsonElement element = payload == null ? null : payload.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) {
            throw invalid(field + " must be true or false");
        }
        return element.getAsBoolean();
    }

    /** Optional boolean: missing or null returns the fallback. */
    public static boolean optionalBool(JsonObject payload, String field, boolean fallback)
            throws ServiceException {
        JsonElement element = payload == null ? null : payload.get(field);
        if (element == null || element.isJsonNull()) {
            return fallback;
        }
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) {
            throw invalid(field + " must be true or false");
        }
        return element.getAsBoolean();
    }

    /** Optional positive integer id: missing or null returns null. */
    public static Long optionalLong(JsonObject payload, String field) throws ServiceException {
        JsonElement element = payload == null ? null : payload.get(field);
        if (element == null || element.isJsonNull()) {
            return null;
        }
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw invalid(field + " must be a number");
        }
        long value = exactLong(element.getAsJsonPrimitive(), field);
        if (value < 1) {
            throw invalid(field + " is invalid");
        }
        return value;
    }

    /** Optional finite number within [min, max]: missing or null returns the fallback. */
    public static double optionalNumber(JsonObject payload, String field, double fallback,
                                        double min, double max) throws ServiceException {
        JsonElement element = payload == null ? null : payload.get(field);
        if (element == null || element.isJsonNull()) {
            return fallback;
        }
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw invalid(field + " must be a number");
        }
        double value;
        try {
            value = element.getAsDouble();
        } catch (NumberFormatException e) {
            throw invalid(field + " is invalid");
        }
        if (Double.isNaN(value) || Double.isInfinite(value) || value < min || value > max) {
            throw invalid(field + " must be between " + format(min) + " and " + format(max));
        }
        return value;
    }

    private static String format(double value) {
        return value == Math.rint(value) ? String.valueOf((long) value) : String.valueOf(value);
    }

    public static ServiceException invalid(String message) {
        return new ServiceException(ResponseCode.VALIDATION_ERROR, message);
    }
}
