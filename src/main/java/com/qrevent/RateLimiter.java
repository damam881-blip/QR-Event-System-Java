package com.qrevent;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Per-address sliding-window rate limiter, shared by registration and sign-in.
 */
public final class RateLimiter {

    private final int maxAttempts;
    private final long windowMillis;
    private final boolean exemptLocalhost;
    private final int maxTracked;
    private final LongSupplier clock;
    private final LinkedHashMap<String, Deque<Long>> attempts = new LinkedHashMap<>();

    public RateLimiter(int maxAttempts, int windowSeconds, boolean exemptLocalhost, int maxTracked) {
        this(maxAttempts, windowSeconds, exemptLocalhost, maxTracked, System::currentTimeMillis);
    }

    RateLimiter(int maxAttempts, int windowSeconds, boolean exemptLocalhost,
                int maxTracked, LongSupplier clock) {
        if (maxAttempts < 1 || windowSeconds < 1 || maxTracked < 1) {
            throw new IllegalArgumentException("Rate-limit values must be positive");
        }
        this.maxAttempts = maxAttempts;
        this.windowMillis = windowSeconds * 1000L;
        this.exemptLocalhost = exemptLocalhost;
        this.maxTracked = maxTracked;
        this.clock = clock;
    }

    public synchronized boolean isBlocked(String address) {
        String key = key(address);
        if (key == null) {
            return false;
        }
        Deque<Long> hits = attempts.get(key);
        if (hits == null) {
            return false;
        }
        prune(hits);
        if (hits.isEmpty()) {
            attempts.remove(key);
            return false;
        }
        return hits.size() >= maxAttempts;
    }

    public synchronized void record(String address) {
        String key = key(address);
        if (key == null) {
            return;
        }
        long now = clock.getAsLong();
        Deque<Long> hits = attempts.get(key);
        if (hits == null) {
            while (attempts.size() >= maxTracked) {
                Iterator<Map.Entry<String, Deque<Long>>> iterator = attempts.entrySet().iterator();
                if (!iterator.hasNext()) {
                    break;
                }
                iterator.next();
                iterator.remove();
            }
            hits = new ArrayDeque<>();
            attempts.put(key, hits);
        } else {
            prune(hits);
        }
        hits.addLast(now);
    }

    public synchronized int trackedAddresses() {
        return attempts.size();
    }

    private void prune(Deque<Long> hits) {
        long now = clock.getAsLong();
        while (!hits.isEmpty() && now - hits.peekFirst() > windowMillis) {
            hits.removeFirst();
        }
    }

    private String key(String address) {
        if (address == null || address.isBlank()) {
            return null;
        }
        String trimmed = address.trim();
        return exemptLocalhost && isLoopback(trimmed) ? null : trimmed;
    }

    static boolean isLoopback(String address) {
        String candidate = address;
        if (candidate.startsWith("[") && candidate.endsWith("]")) {
            candidate = candidate.substring(1, candidate.length() - 1);
        }
        int zone = candidate.indexOf('%');
        if (zone > 0) {
            candidate = candidate.substring(0, zone);
        }
        if (candidate.equalsIgnoreCase("localhost")) {
            return true;
        }
        if (!candidate.matches("[0-9a-fA-F:.]+")) {
            return false; // Never trigger DNS for client-provided names.
        }
        try {
            return InetAddress.getByName(candidate).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
