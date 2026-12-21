package com.qrevent;

import com.qrevent.protocol.ResponseCode;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.spec.InvalidKeySpecException;
import java.util.Base64;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Password hashing and in-memory sessions for administrators and volunteers.
 */
public final class Auth {

    private Auth() {
    }

    public enum Role {
        ADMIN,
        VOLUNTEER
    }

    public record Session(Role role, long subjectId, String name, long expiresAtMillis) {
    }

    /**
     * PBKDF2-HMAC-SHA256, encoded as
     * {@code pbkdf2-sha256$iterations$saltBase64$hashBase64}.
     */
    public static final class PasswordHasher {

        public static final String PREFIX = "pbkdf2-sha256";
        public static final int ITERATIONS = 210_000;

        private static final String ALGORITHM = "PBKDF2WithHmacSHA256";
        private static final int SALT_BYTES = 16;
        private static final int KEY_BITS = 256;
        private static final int MIN_ITERATIONS = 1_000;
        private static final int MAX_ITERATIONS = 10_000_000;
        private static final SecureRandom RANDOM = new SecureRandom();

        private PasswordHasher() {
        }

        public static String hash(char[] password) {
            byte[] salt = new byte[SALT_BYTES];
            RANDOM.nextBytes(salt);
            byte[] derived = derive(password, salt, ITERATIONS);
            Base64.Encoder encoder = Base64.getEncoder();
            return PREFIX + "$" + ITERATIONS + "$" + encoder.encodeToString(salt)
                    + "$" + encoder.encodeToString(derived);
        }

        public static boolean verify(char[] password, String encoded) {
            if (password == null || encoded == null) {
                return false;
            }
            String[] parts = encoded.split("\\$", -1);
            if (parts.length != 4 || !PREFIX.equals(parts[0])) {
                return false;
            }
            final int iterations;
            final byte[] salt;
            final byte[] expected;
            try {
                iterations = Integer.parseInt(parts[1]);
                if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
                    return false;
                }
                salt = Base64.getDecoder().decode(parts[2]);
                expected = Base64.getDecoder().decode(parts[3]);
            } catch (IllegalArgumentException e) {
                return false;
            }
            if (salt.length < 8 || expected.length != KEY_BITS / 8) {
                return false;
            }
            return MessageDigest.isEqual(expected, derive(password, salt, iterations));
        }

        private static byte[] derive(char[] password, byte[] salt, int iterations) {
            PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, KEY_BITS);
            try {
                return SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).getEncoded();
            } catch (NoSuchAlgorithmException | InvalidKeySpecException e) {
                throw new IllegalStateException("PBKDF2 is unavailable", e);
            } finally {
                spec.clearPassword();
            }
        }
    }

    /**
     * Bounded, expiring session store. Tokens are random 256-bit values kept in
     * memory only.
     */
    public static final class Sessions {

        private static final int MAX_SESSIONS = 64;
        private static final int TOKEN_BYTES = 32;

        private final long ttlMillis;
        private final LongSupplier clock;
        private final SecureRandom random = new SecureRandom();
        private final Map<String, Session> sessions = new ConcurrentHashMap<>();

        public Sessions(int ttlSeconds) {
            this(ttlSeconds, System::currentTimeMillis);
        }

        Sessions(int ttlSeconds, LongSupplier clock) {
            if (ttlSeconds < 1) {
                throw new IllegalArgumentException("Session TTL must be positive");
            }
            this.ttlMillis = ttlSeconds * 1000L;
            this.clock = clock;
        }

        public synchronized String create(Role role, long subjectId, String name) {
            purge();
            if (sessions.size() >= MAX_SESSIONS) {
                sessions.entrySet().stream()
                        .min(Comparator.comparingLong(entry -> entry.getValue().expiresAtMillis()))
                        .ifPresent(entry -> sessions.remove(entry.getKey()));
            }
            byte[] bytes = new byte[TOKEN_BYTES];
            random.nextBytes(bytes);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            sessions.put(token, new Session(role, subjectId, name, clock.getAsLong() + ttlMillis));
            return token;
        }

        public Session require(String token, Role role) throws ServiceException {
            if (token == null || token.isBlank() || token.length() > 200) {
                throw new ServiceException(ResponseCode.UNAUTHORIZED, "Authentication required");
            }
            Session session = sessions.get(token);
            if (session == null) {
                throw new ServiceException(ResponseCode.UNAUTHORIZED, "Authentication required");
            }
            if (session.expiresAtMillis() <= clock.getAsLong()) {
                sessions.remove(token);
                throw new ServiceException(ResponseCode.SESSION_EXPIRED, "Session expired, sign in again");
            }
            if (session.role() != role) {
                throw new ServiceException(ResponseCode.FORBIDDEN, "Not allowed");
            }
            return session;
        }

        public boolean invalidate(String token) {
            return token != null && sessions.remove(token) != null;
        }

        public int activeCount() {
            purge();
            return sessions.size();
        }

        private void purge() {
            long now = clock.getAsLong();
            sessions.entrySet().removeIf(entry -> entry.getValue().expiresAtMillis() <= now);
        }
    }
}
