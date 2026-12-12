package cz.jpmad.springprojecttemplate.service.user;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class LoginAttemptLimiterTests {
    private final MutableClock clock = new MutableClock();
    private final LoginAttemptLimiter limiter = new LoginAttemptLimiter(clock);

    @Test
    void scopesQuotaByAddressAndAccountAndRoundsUpRetryAtExpiry() {
        for (int i = 0; i < 8; i++) {
            assertThat(limiter.reserve("source-a", "Member")).isZero();
        }
        assertThat(limiter.reserve("source-a", "MEMBER")).isEqualTo(60);
        assertThat(limiter.reserve("source-b", "Member")).isZero();
        assertThat(limiter.reserve("source-a", "SomeoneElse")).isZero();

        clock.now = clock.now.plusSeconds(59).plusMillis(1);
        assertThat(limiter.reserve("source-a", "Member")).isEqualTo(1);
        clock.now = clock.now.plusMillis(999);
        assertThat(limiter.reserve("source-a", "Member")).isZero();
    }

    @Test
    void sourceQuotaAlsoAppliesAcrossDifferentAccountNames() {
        for (int i = 0; i < 120; i++) {
            assertThat(limiter.reserve("source-a", "account-" + i)).isZero();
        }
        assertThat(limiter.reserve("source-a", "fresh-account")).isEqualTo(60);
        assertThat(limiter.reserve("source-b", "fresh-account")).isZero();
    }

    @Test
    void concurrentRequestsCannotOverspendTheQuota() throws Exception {
        var pool = Executors.newFixedThreadPool(16);
        var start = new CountDownLatch(1);
        try {
            var requests = new ArrayList<Future<Long>>();
            for (int i = 0; i < 16; i++) {
                requests.add(pool.submit(() -> {
                    start.await();
                    return limiter.reserve("source-a", "account");
                }));
            }
            start.countDown();
            var results = new ArrayList<Long>();
            for (var request : requests) {
                results.add(request.get(5, TimeUnit.SECONDS));
            }
            assertThat(results).hasSize(16).containsOnly(0L, 60L);
            assertThat(results.stream().filter(seconds -> seconds == 0).count()).isEqualTo(8);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void limitsNewSourcesWhenStorageIsFullAndRecoversAfterExpiration() {
        IntStream.range(0, 4096).forEach(i ->
                assertThat(limiter.reserve("source-" + i, "account")).isZero());
        IntStream.range(0, 8).forEach(i ->
                assertThat(limiter.reserve("overflow-" + i, "account")).isZero());
        assertThat(limiter.reserve("another-address", "account")).isEqualTo(60);
        assertThat(limiter.reserve("source-0", "account")).isZero();
        clock.now = clock.now.plusSeconds(60);
        assertThat(limiter.reserve("another-address", "account")).isZero();
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
