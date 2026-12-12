package cz.jpmad.springprojecttemplate;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

final class DatabaseRace {
    private DatabaseRace() {}

    static <T> T commitFirst(
            JdbcTemplate jdbc, PlatformTransactionManager transactions, Runnable first,
            Callable<T> second) throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        try {
            var waiting = new TransactionTemplate(transactions).execute(status -> {
                int blocker = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                first.run();
                var request = executor.submit(second);
                long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                while (System.nanoTime() < deadline) {
                    jdbc.queryForList("SELECT pg_stat_clear_snapshot()");
                    if (Boolean.TRUE.equals(jdbc.queryForObject("""
                            SELECT EXISTS (
                                SELECT 1 FROM pg_stat_activity
                                WHERE datname=current_database() AND wait_event_type='Lock'
                                AND ? = ANY(pg_blocking_pids(pid))
                            )
                            """, Boolean.class, blocker))) {
                        return request;
                    }
                    if (request.isDone()) {
                        throw new AssertionError("The second operation completed without waiting for the first");
                    }
                    try {
                        TimeUnit.MILLISECONDS.sleep(20);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("Interrupted while waiting for the database lock", e);
                    }
                }
                throw new AssertionError("The second operation did not reach the database lock");
            });
            return waiting.get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }
}
