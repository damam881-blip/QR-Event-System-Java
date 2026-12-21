package com.qrevent.protocol;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.qrevent.ServiceException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Typed payload readers: valid values pass through, bad input becomes a safe
 * VALIDATION_ERROR instead of an internal error.
 */
class PayloadTest {

    private static ServiceException invalid(Executable executable) {
        return assertThrows(ServiceException.class, executable::run);
    }

    private interface Executable {
        void run() throws Exception;
    }

    private static JsonObject json(String key, Object value) {
        JsonObject o = new JsonObject();
        switch (value) {
            case String s -> o.addProperty(key, s);
            case Number n -> o.addProperty(key, n);
            case Boolean b -> o.addProperty(key, b);
            case null -> o.add(key, com.google.gson.JsonNull.INSTANCE);
            default -> throw new IllegalArgumentException();
        }
        return o;
    }

    @Test
    void stringRequiresANonEmptyBoundedString() throws Exception {
        assertEquals("hello", Payload.string(json("f", "hello"), "f", 10));
        assertEquals("  padded  ", Payload.string(json("f", "  padded  "), "f", 20));
        for (JsonObject bad : new JsonObject[]{
                new JsonObject(), json("f", ""), json("f", "x".repeat(11)), json("f", null),
                json("f", 5), json("f", true)}) {
            ServiceException error = invalid(() -> Payload.string(bad, "f", 10));
            assertEquals(ResponseCode.VALIDATION_ERROR, error.getCode());
            assertTrue(error.getMessage().startsWith("f is "), error.getMessage());
        }
        assertEquals(ResponseCode.VALIDATION_ERROR, invalid(() -> Payload.string(null, "f", 10)).getCode());
        assertEquals("abc", Payload.string(json("f", "abc"), "f", 3), "boundary is inclusive");
    }

    @Test
    void optionalStringTrimsAndFallsBack() throws Exception {
        assertEquals("x", Payload.optionalString(json("f", "  x  "), "f", "fb", 5));
        assertEquals("fb", Payload.optionalString(new JsonObject(), "f", "fb", 5));
        assertEquals("fb", Payload.optionalString(json("f", null), "f", "fb", 5));
        assertEquals("fb", Payload.optionalString(json("f", "   "), "f", "fb", 5));
        assertEquals("fb", Payload.optionalString(null, "f", "fb", 5));
        assertEquals("xxxxx", Payload.optionalString(json("f", "  xxxxx  "), "f", "fb", 5));
        ServiceException tooLong = invalid(() -> Payload.optionalString(json("f", "x".repeat(6)), "f", "fb", 5));
        assertEquals("f is too long", tooLong.getMessage());
        ServiceException wrongType = invalid(() -> Payload.optionalString(json("f", 12), "f", "fb", 5));
        assertEquals("f must be a string", wrongType.getMessage());
    }

    @Test
    void positiveLongAcceptsOnlyPositiveIntegers() throws Exception {
        assertEquals(7L, Payload.positiveLong(json("f", 7), "f"));
        assertEquals(9007199254740993L, Payload.positiveLong(json("f", 9007199254740993L), "f"));
        for (JsonObject bad : new JsonObject[]{
                new JsonObject(), json("f", 0), json("f", -1), json("f", "7"), json("f", null),
                json("f", true), json("f", 1.5), json("f", 0.25), json("f", 1e30)}) {
            ServiceException error = invalid(() -> Payload.positiveLong(bad, "f"));
            assertEquals(ResponseCode.VALIDATION_ERROR, error.getCode());
            assertTrue(error.getMessage().startsWith("f is "), error.getMessage());
        }
        assertEquals(ResponseCode.VALIDATION_ERROR, invalid(() -> Payload.positiveLong(null, "f")).getCode());
    }

    @Test
    void booleanReadersAreStrict() throws Exception {
        assertTrue(Payload.bool(json("f", true), "f"));
        assertFalse(Payload.bool(json("f", false), "f"));
        assertEquals("f must be true or false", invalid(() -> Payload.bool(new JsonObject(), "f")).getMessage());
        assertEquals("f must be true or false", invalid(() -> Payload.bool(json("f", "true"), "f")).getMessage());
        assertEquals("f must be true or false", invalid(() -> Payload.bool(json("f", 1), "f")).getMessage());
        assertEquals("f must be true or false", invalid(() -> Payload.bool(null, "f")).getMessage());

        assertTrue(Payload.optionalBool(json("f", true), "f", false));
        assertFalse(Payload.optionalBool(json("f", false), "f", true));
        assertTrue(Payload.optionalBool(new JsonObject(), "f", true));
        assertFalse(Payload.optionalBool(json("f", null), "f", false));
        assertTrue(Payload.optionalBool(null, "f", true));
        assertEquals("f must be true or false",
                invalid(() -> Payload.optionalBool(json("f", "yes"), "f", true)).getMessage());
        assertEquals("f must be true or false",
                invalid(() -> Payload.optionalBool(json("f", 0), "f", true)).getMessage());
    }

    @Test
    void optionalLongReturnsNullWhenAbsentAndRejectsNonPositive() throws Exception {
        assertEquals(12L, Payload.optionalLong(json("f", 12), "f"));
        assertNull(Payload.optionalLong(new JsonObject(), "f"));
        assertNull(Payload.optionalLong(json("f", null), "f"));
        assertNull(Payload.optionalLong(null, "f"));
        assertEquals("f must be a number", invalid(() -> Payload.optionalLong(json("f", "12"), "f")).getMessage());
        assertEquals("f is invalid", invalid(() -> Payload.optionalLong(json("f", 0), "f")).getMessage());
        assertEquals("f is invalid", invalid(() -> Payload.optionalLong(json("f", -4), "f")).getMessage());
    }

    @Test
    void optionalNumberChecksRangeAndFiniteness() throws Exception {
        assertEquals(0.0, Payload.optionalNumber(new JsonObject(), "f", 0.0, 0, 100));
        assertEquals(2.5, Payload.optionalNumber(json("f", 2.5), "f", 0.0, 0, 100));
        assertEquals(0.0, Payload.optionalNumber(json("f", 0), "f", 5.5, 0, 100));
        assertEquals(100.0, Payload.optionalNumber(json("f", 100), "f", 5.5, 0, 100));
        assertEquals(5.5, Payload.optionalNumber(json("f", null), "f", 5.5, 0, 100));
        assertEquals(5.5, Payload.optionalNumber(null, "f", 5.5, 0, 100));

        assertEquals("f must be between 0 and 100",
                invalid(() -> Payload.optionalNumber(json("f", -1), "f", 0.0, 0, 100)).getMessage());
        assertEquals("f must be between 0 and 100",
                invalid(() -> Payload.optionalNumber(json("f", 100.5), "f", 0.0, 0, 100)).getMessage());
        assertEquals("f must be between 0.5 and 2.5",
                invalid(() -> Payload.optionalNumber(json("f", 3), "f", 0.0, 0.5, 2.5)).getMessage());
        assertEquals("f must be a number",
                invalid(() -> Payload.optionalNumber(json("f", "5"), "f", 0.0, 0, 100)).getMessage());
        // Huge values that overflow to infinity are rejected.
        assertEquals("f must be between 0 and 100",
                invalid(() -> Payload.optionalNumber(json("f", 1e308), "f", 0.0, 0, 100)).getMessage());
    }

    @Test
    void jsonArraysAreRejectedWhereScalarsAreExpected() {
        JsonObject o = new JsonObject();
        o.add("f", new JsonArray());
        assertEquals(ResponseCode.VALIDATION_ERROR, invalid(() -> Payload.string(o, "f", 10)).getCode());
        assertEquals(ResponseCode.VALIDATION_ERROR, invalid(() -> Payload.positiveLong(o, "f")).getCode());
        assertEquals(ResponseCode.VALIDATION_ERROR, invalid(() -> Payload.bool(o, "f")).getCode());
        assertEquals(ResponseCode.VALIDATION_ERROR, invalid(() -> Payload.optionalLong(o, "f")).getCode());
        assertEquals(ResponseCode.VALIDATION_ERROR, invalid(() -> Payload.optionalNumber(o, "f", 0, 0, 1)).getCode());
        assertEquals(ResponseCode.VALIDATION_ERROR, invalid(() -> Payload.optionalString(o, "f", "x", 5)).getCode());
        assertEquals(ResponseCode.VALIDATION_ERROR, invalid(() -> Payload.optionalBool(o, "f", true)).getCode());
    }

    @Test
    void invalidAlwaysCarriesValidationError() {
        ServiceException error = Payload.invalid("bad field");
        assertEquals(ResponseCode.VALIDATION_ERROR, error.getCode());
        assertEquals("bad field", error.getMessage());
    }
}
