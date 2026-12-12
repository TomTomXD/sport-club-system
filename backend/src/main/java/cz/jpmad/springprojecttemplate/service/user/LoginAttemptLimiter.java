package cz.jpmad.springprojecttemplate.service.user;

import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

@Component
public final class LoginAttemptLimiter {
    private static final long WINDOW_SECONDS = 60;
    private static final int ACCOUNT_LIMIT = 8;
    private static final int SOURCE_LIMIT = 120;
    private static final int MAX_SOURCES = 4096;

    private final Clock clock;
    private final Map<String, Window> sources = new HashMap<>();
    private Window overflow;
    private Instant nextCleanup = Instant.MIN;

    public LoginAttemptLimiter(Clock clock) {
        this.clock = clock;
    }

    /** Reserves an attempt before authentication and returns seconds to wait, or zero. */
    public synchronized long reserve(String address, String username) {
        Instant now = clock.instant();
        Window window = sources.get(address);
        if (window == null || !now.isBefore(window.ends)) {
            if (!now.isBefore(nextCleanup)) {
                sources.values().removeIf(previous -> !now.isBefore(previous.ends));
                nextCleanup = now.plusSeconds(1);
            }
            if (window != null || sources.size() < MAX_SOURCES) {
                window = new Window(now.plusSeconds(WINDOW_SECONDS));
                sources.put(address, window);
            } else {
                // Keep memory bounded without giving new addresses an unlimited quota.
                if (overflow == null || !now.isBefore(overflow.ends)) {
                    overflow = new Window(now.plusSeconds(WINDOW_SECONDS));
                }
                window = overflow;
            }
        }

        String account = username.toLowerCase(Locale.ROOT);
        int attempts = window.accounts.getOrDefault(account, 0);
        if (attempts >= ACCOUNT_LIMIT || window.total >= SOURCE_LIMIT) {
            var remaining = Duration.between(now, window.ends);
            return remaining.toSeconds() + (remaining.getNano() == 0 ? 0 : 1);
        }
        window.accounts.put(account, attempts + 1);
        window.total++;
        return 0;
    }

    private static final class Window {
        private final Instant ends;
        private final Map<String, Integer> accounts = new HashMap<>();
        private int total;

        private Window(Instant ends) {
            this.ends = ends;
        }
    }
}
