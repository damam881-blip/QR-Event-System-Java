package com.qrevent.registration;

import com.google.gson.JsonObject;
import com.qrevent.ServiceException;
import com.qrevent.TestSupport;
import com.qrevent.protocol.ResponseCode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RegistrationValidatorTest {

    private final RegistrationValidator validator = new RegistrationValidator(2);

    @Test
    void acceptsLeaderAndCompanions() throws Exception {
        RegistrationValidator.Validated validated = validator.validate(
                TestSupport.registrationPayload("Ahmed Ali", "+20 101 234 5678", "Ahmed@Example.com",
                        TestSupport.companion("Mona Hassan", "Mona@Example.com")));

        assertEquals("Ahmed Ali", validated.name());
        assertEquals("01012345678", validated.phone());
        assertEquals("ahmed@example.com", validated.email());
        assertEquals(1, validated.companions().size());
        assertEquals(2, validated.people().size());
        assertTrue(validated.people().get(0).leader());
    }

    @Test
    void rejectsShortNames() {
        ServiceException error = assertThrows(ServiceException.class, () -> validator.validate(
                TestSupport.registrationPayload("Al", "01012345678", "a@example.com")));
        assertEquals(ResponseCode.VALIDATION_ERROR, error.getCode());
    }

    @Test
    void rejectsInvalidPhoneAndEmail() {
        assertThrows(ServiceException.class, () -> validator.validate(
                TestSupport.registrationPayload("Ahmed Ali", "12345", "a@example.com")));
        assertThrows(ServiceException.class, () -> validator.validate(
                TestSupport.registrationPayload("Ahmed Ali", "01012345678", "not-an-email")));
    }

    @Test
    void rejectsTooManyCompanions() {
        JsonObject first = TestSupport.companion("Mona Hassan", "mona@example.com");
        JsonObject second = TestSupport.companion("Sara Ali", "sara@example.com");
        JsonObject third = TestSupport.companion("Omar Ali", "omar@example.com");

        assertThrows(ServiceException.class, () -> validator.validate(
                TestSupport.registrationPayload("Ahmed Ali", "01012345678", "a@example.com",
                        first, second, third)));
    }

    @Test
    void rejectsDuplicateEmails() {
        ServiceException error = assertThrows(ServiceException.class, () -> validator.validate(
                TestSupport.registrationPayload("Ahmed Ali", "01012345678", "same@example.com",
                        TestSupport.companion("Mona Hassan", "SAME@example.com"))));
        assertEquals(ResponseCode.VALIDATION_ERROR, error.getCode());
    }

    @Test
    void rejectsMissingPaymentProof() {
        JsonObject payload = TestSupport.registrationPayload("Ahmed Ali", "01012345678", "a@example.com");
        payload.remove("paymentProof");

        assertThrows(ServiceException.class, () -> validator.validate(payload));
    }

    @Test
    void paymentProofIsOptionalForFreeEventsButValidatedWhenSupplied() throws Exception {
        JsonObject withoutProof = TestSupport.registrationPayload("Ahmed Ali", "01012345678", "a@example.com");
        withoutProof.remove("paymentProof");
        RegistrationValidator.Validated free = validator.validate(withoutProof, false);
        assertEquals("Ahmed Ali", free.name());
        assertNull(free.paymentProofBase64());

        // Empty companions are optional too.
        JsonObject noCompanions = TestSupport.registrationPayload("Ahmed Ali", "01012345678", "a@example.com");
        noCompanions.remove("companions");
        noCompanions.remove("paymentProof");
        assertNull(validator.validate(noCompanions, false).paymentProofBase64());
        assertEquals(0, validator.validate(noCompanions, false).companions().size());

        // A supplied proof is still accepted for free events.
        JsonObject withProof = TestSupport.registrationPayload("Ahmed Ali", "01012345678", "a@example.com");
        assertNotNull(validator.validate(withProof, false).paymentProofBase64());

        // A malformed supplied proof is rejected even when payment is not required.
        JsonObject badProof = TestSupport.registrationPayload("Ahmed Ali", "01012345678", "a@example.com");
        JsonObject proof = new JsonObject();
        proof.addProperty("data", "");
        badProof.add("paymentProof", proof);
        ServiceException error = assertThrows(ServiceException.class, () -> validator.validate(badProof, false));
        assertEquals(ResponseCode.VALIDATION_ERROR, error.getCode());
        assertEquals("Payment proof data is required", error.getMessage());

        JsonObject nonObjectProof = TestSupport.registrationPayload("Ahmed Ali", "01012345678", "a@example.com");
        nonObjectProof.addProperty("paymentProof", "not-an-object");
        assertEquals("Invalid payment proof",
                assertThrows(ServiceException.class, () -> validator.validate(nonObjectProof, false)).getMessage());

        // Paid events keep requiring the proof.
        ServiceException missing = assertThrows(ServiceException.class, () -> validator.validate(withoutProof, true));
        assertEquals("Payment proof is required", missing.getMessage());
        assertEquals("Payment proof is required", assertThrows(ServiceException.class,
                () -> validator.validate(withoutProof)).getMessage());
    }

    @Test
    void normalizesPhoneLikeTheLegacyApp() {
        assertEquals("01012345678", RegistrationValidator.normalizePhone("+20 101 234 5678"));
        assertEquals("01012345678", RegistrationValidator.normalizePhone("0020-101-234-5678"));
        assertEquals("", RegistrationValidator.normalizePhone("0111"));
        assertEquals("", RegistrationValidator.normalizePhone("not a phone"));
    }

    @Test
    void normalizesEmails() {
        assertEquals("ahmed@example.com", RegistrationValidator.normalizeEmail("Ahmed@Example.com"));
        assertEquals("ahmed@example.com",
                RegistrationValidator.normalizeEmail("Ahmed <Ahmed@Example.com>"));
        assertEquals("", RegistrationValidator.normalizeEmail("bad"));
        assertEquals("", RegistrationValidator.normalizeEmail("\"quoted\"@example.com"));
    }
}
