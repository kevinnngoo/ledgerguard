package com.ledgerguard.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

class CachingAuthenticationProviderTest {

    /** Stands in for BCrypt: counts how often a real password check happens. */
    static class CountingProvider implements AuthenticationProvider {
        final AtomicInteger checks = new AtomicInteger();

        @Override
        public Authentication authenticate(Authentication a) {
            checks.incrementAndGet();
            if (!"right-password".equals(a.getCredentials())) {
                throw new BadCredentialsException("bad");
            }
            return UsernamePasswordAuthenticationToken.authenticated(a.getName(), null,
                    List.of(new SimpleGrantedAuthority("ROLE_VIEWER")));
        }

        @Override
        public boolean supports(Class<?> type) {
            return UsernamePasswordAuthenticationToken.class.isAssignableFrom(type);
        }
    }

    private static Authentication login(String user, String password) {
        return UsernamePasswordAuthenticationToken.unauthenticated(user, password);
    }

    @Test
    void repeatedCorrectCredentialsAreCheckedOnceWithinTtl() {
        CountingProvider delegate = new CountingProvider();
        CachingAuthenticationProvider cache = new CachingAuthenticationProvider(delegate, Duration.ofMinutes(5), 100);

        for (int i = 0; i < 10; i++) {
            assertThat(cache.authenticate(login("viewer", "right-password")).isAuthenticated()).isTrue();
        }
        assertThat(delegate.checks.get()).isEqualTo(1);
    }

    @Test
    void wrongPasswordIsAlwaysCheckedAndNeverCached() {
        CountingProvider delegate = new CountingProvider();
        CachingAuthenticationProvider cache = new CachingAuthenticationProvider(delegate, Duration.ofMinutes(5), 100);
        cache.authenticate(login("viewer", "right-password"));

        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> cache.authenticate(login("viewer", "wrong-password")))
                    .isInstanceOf(BadCredentialsException.class);
        }
        assertThat(delegate.checks.get()).isEqualTo(4);
        assertThat(cache.size()).isEqualTo(1);
    }

    @Test
    void sameUsernameDifferentPasswordIsNotServedFromCache() {
        CountingProvider delegate = new CountingProvider();
        CachingAuthenticationProvider cache = new CachingAuthenticationProvider(delegate, Duration.ofMinutes(5), 100);
        cache.authenticate(login("viewer", "right-password"));

        assertThatThrownBy(() -> cache.authenticate(login("viewer", "right-password2")))
                .isInstanceOf(BadCredentialsException.class);
    }

    @Test
    void entriesExpireAfterTtl() {
        CountingProvider delegate = new CountingProvider();
        AtomicLong now = new AtomicLong(0);
        CachingAuthenticationProvider cache =
                new CachingAuthenticationProvider(delegate, Duration.ofSeconds(60), 100, now::get);

        cache.authenticate(login("viewer", "right-password"));
        now.addAndGet(Duration.ofSeconds(59).toNanos());
        cache.authenticate(login("viewer", "right-password"));
        assertThat(delegate.checks.get()).isEqualTo(1);

        now.addAndGet(Duration.ofSeconds(2).toNanos());
        cache.authenticate(login("viewer", "right-password"));
        assertThat(delegate.checks.get()).isEqualTo(2);
    }

    @Test
    void cacheIsBounded() {
        CountingProvider delegate = new CountingProvider() {
            @Override
            public Authentication authenticate(Authentication a) {
                checks.incrementAndGet();
                return UsernamePasswordAuthenticationToken.authenticated(a.getName(), null, List.of());
            }
        };
        CachingAuthenticationProvider cache = new CachingAuthenticationProvider(delegate, Duration.ofMinutes(5), 3);
        for (int i = 0; i < 10; i++) {
            cache.authenticate(login("user" + i, "pw"));
        }
        assertThat(cache.size()).isLessThanOrEqualTo(3);
    }
}
