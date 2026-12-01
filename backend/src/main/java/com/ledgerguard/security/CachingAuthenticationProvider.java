package com.ledgerguard.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;

/**
 * Caches SUCCESSFUL credential checks for a short time.
 *
 * <p>Why: the API is stateless HTTP Basic, so every request carries the password, and BCrypt is
 * deliberately slow (tens of milliseconds of CPU per check). The k6 load test showed every scenario,
 * even lock-free reads, capped at roughly 40-50 requests/s on a 4-vCPU runner, spent almost entirely
 * re-hashing the same password. See docs/performance.md.
 *
 * <p>How: the cache key is SHA-256(username, NUL, password). The plaintext password is never stored.
 * Only successful authentications are cached; a wrong password is always checked by the delegate
 * (BCrypt), so failed attempts stay slow. Entries expire after {@code ttl}. The cache is bounded and
 * simply cleared when full.
 *
 * <p>Trade-offs: a password change or user removal takes effect only after the TTL (acceptable for the
 * five static demo users). A fast hash of the password sits in memory, a weaker at-rest guarantee than
 * BCrypt alone. The production-grade alternative is token-based auth (OIDC/JWT), which removes per-request
 * password checks entirely.
 */
public class CachingAuthenticationProvider implements AuthenticationProvider {

    private final AuthenticationProvider delegate;
    private final long ttlNanos;
    private final int maxEntries;
    private final LongSupplier clock;
    private final Map<String, Entry> cache = new ConcurrentHashMap<>();

    private record Entry(Authentication authentication, long expiresAtNanos) {}

    public CachingAuthenticationProvider(AuthenticationProvider delegate, Duration ttl, int maxEntries) {
        this(delegate, ttl, maxEntries, System::nanoTime);
    }

    CachingAuthenticationProvider(AuthenticationProvider delegate, Duration ttl, int maxEntries, LongSupplier clock) {
        this.delegate = delegate;
        this.ttlNanos = ttl.toNanos();
        this.maxEntries = maxEntries;
        this.clock = clock;
    }

    @Override
    public Authentication authenticate(Authentication request) throws AuthenticationException {
        Object credentials = request.getCredentials();
        if (!(request instanceof UsernamePasswordAuthenticationToken) || credentials == null) {
            return delegate.authenticate(request);
        }
        String key = fingerprint(request.getName(), credentials.toString());
        long now = clock.getAsLong();
        Entry cached = cache.get(key);
        if (cached != null && now - cached.expiresAtNanos() < 0) {
            return cached.authentication();
        }
        Authentication result = delegate.authenticate(request); // throws on bad credentials: nothing cached
        if (result != null && result.isAuthenticated()) {
            if (cache.size() >= maxEntries) {
                cache.clear();
            }
            cache.put(key, new Entry(result, now + ttlNanos));
        }
        return result;
    }

    @Override
    public boolean supports(Class<?> authentication) {
        return delegate.supports(authentication);
    }

    int size() {
        return cache.size();
    }

    private static String fingerprint(String username, String password) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest((username + '\u0000' + password).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
