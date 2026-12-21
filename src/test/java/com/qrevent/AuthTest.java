package com.qrevent;

import com.qrevent.protocol.ResponseCode;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuthTest {

    @Test
    void hashesAreSaltedAndVerifiable() {
        String first = Auth.PasswordHasher.hash("secret".toCharArray());
        String second = Auth.PasswordHasher.hash("secret".toCharArray());

        assertNotEquals(first, second);
        assertTrue(Auth.PasswordHasher.verify("secret".toCharArray(), first));
        assertFalse(Auth.PasswordHasher.verify("wrong".toCharArray(), first));
        assertFalse(Auth.PasswordHasher.verify("secret".toCharArray(), "garbage"));
        assertFalse(Auth.PasswordHasher.verify("secret".toCharArray(), null));
    }

    @Test
    void sessionsEnforceRoleAndExpiry() throws Exception {
        AtomicLong clock = new AtomicLong(1_000_000);
        Auth.Sessions sessions = new Auth.Sessions(10, clock::get);
        String token = sessions.create(Auth.Role.ADMIN, 7, "admin");

        Auth.Session session = sessions.require(token, Auth.Role.ADMIN);
        assertEquals(7, session.subjectId());
        assertEquals("admin", session.name());

        assertEquals(ResponseCode.FORBIDDEN,
                assertThrows(ServiceException.class,
                        () -> sessions.require(token, Auth.Role.VOLUNTEER)).getCode());

        clock.addAndGet(10_001);
        assertEquals(ResponseCode.SESSION_EXPIRED,
                assertThrows(ServiceException.class,
                        () -> sessions.require(token, Auth.Role.ADMIN)).getCode());
    }

    @Test
    void unknownAndInvalidatedSessionsAreRejected() throws Exception {
        Auth.Sessions sessions = new Auth.Sessions(60);
        String token = sessions.create(Auth.Role.VOLUNTEER, 1, "volunteer");

        assertEquals(ResponseCode.UNAUTHORIZED,
                assertThrows(ServiceException.class,
                        () -> sessions.require("unknown", Auth.Role.VOLUNTEER)).getCode());
        assertEquals(ResponseCode.UNAUTHORIZED,
                assertThrows(ServiceException.class,
                        () -> sessions.require(null, Auth.Role.VOLUNTEER)).getCode());

        assertTrue(sessions.invalidate(token));
        assertFalse(sessions.invalidate(token));
        assertEquals(ResponseCode.UNAUTHORIZED,
                assertThrows(ServiceException.class,
                        () -> sessions.require(token, Auth.Role.VOLUNTEER)).getCode());
    }
}
