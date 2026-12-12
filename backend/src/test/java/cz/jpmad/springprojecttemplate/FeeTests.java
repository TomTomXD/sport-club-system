package cz.jpmad.springprojecttemplate;

import cz.jpmad.springprojecttemplate.service.fee.FeeReminderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "server.servlet.session.cookie.secure=false")
@Testcontainers
class FeeTests {
    @Container static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @TestConfiguration
    static class TestTime {
        @Bean
        @Primary
        FeeClock feeClock() {
            return new FeeClock();
        }
    }

    static final class FeeClock extends Clock {
        private volatile Instant now = Instant.parse("2026-11-30T12:00:00Z");

        void at(String value) {
            now = Instant.parse(value);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @Autowired PasswordEncoder encoder;
    @Autowired FeeClock clock;
    @Autowired FeeReminderService reminders;
    private Browser admin;
    private UUID season;
    private static final String PASSWORD = "fee-test-password";

    @BeforeEach
    void setup() throws Exception {
        clock.at("2026-11-30T12:00:00Z");
        jdbc.execute("TRUNCATE users, persons, club, audit_log, seasons, sports CASCADE");
        jdbc.update("INSERT INTO club(id,name) VALUES (1,'Test club')");
        admin = account(person("Správce"), "ADMIN", "STANDARD");
        season =
                id(
                        "INSERT INTO seasons(id,name,starts_on,ends_on) VALUES (?,'Test',DATE"
                            + " '2026-09-01',DATE '2027-07-01')");
    }

    @Test
    void recordsAndCancelsPaymentsWithExactAmountsAndAnImmutableHistory() throws Exception {
        UUID member = person("Člen bez účtu");
        new Browser(null, null).get("/me/fees", 401);
        admin.send("POST", "/fees", assessment(member, "1000", "CZK", "2026-12-08"), false, 403);
        var withNumber = new java.util.HashMap<>(assessment(member, "1000", "CZK", "2026-12-08"));
        withNumber.put("amount", 1000.25);
        admin.post("/fees", withNumber, 400);
        String path = create(member, "1000", "CZK", "2026-12-08");
        String feeId = path.substring("/fees/".length());
        UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        assertThat(
                        admin.post(path + "/payments", payment(first, "1000.01", "0"), 409)
                                .path("code")
                                .asText())
                .isEqualTo("FEE_OVERPAYMENT");
        admin.post(path + "/payments", payment(first, "400", "0"), 201);
        assertThat(
                        admin.post(path + "/payments", payment(first, "400.00", "0"), 200)
                                .path("id")
                                .asText())
                .isEqualTo(first.toString());
        assertThat(
                        admin.post(path + "/payments", payment(first, "401", "0"), 409)
                                .path("code")
                                .asText())
                .isEqualTo("PAYMENT_ID_CONFLICT");
        assertThat(
                        admin.put(path, edit(member, "399.99", "CZK", "2026-12-08", "1"), 409)
                                .path("code")
                                .asText())
                .isEqualTo("FEE_BELOW_PAID_AMOUNT");
        assertThat(
                        admin.put(path, edit(member, "1000", "EUR", "2026-12-08", "1"), 409)
                                .path("code")
                                .asText())
                .isEqualTo("FEE_IDENTITY_LOCKED");
        assertThat(
                        admin.post(path + "/cancel", Map.of("assessmentVersion", "1"), 409)
                                .path("code")
                                .asText())
                .isEqualTo("FEE_HAS_ACTIVE_PAYMENTS");
        assertThat(admin.get(path, 200).path("assessment").path("status").asText())
                .isEqualTo("PARTIALLY_PAID");

        jdbc.update("UPDATE seasons SET archived=true WHERE id=?", season);
        admin.post(path + "/payments", payment(second, "600", "1"), 201);
        assertThat(admin.get(path, 200).path("assessment").path("status").asText())
                .isEqualTo("PAID");
        String paymentPath = "/payments/" + second;
        var cancelled =
                admin.post(
                        paymentPath + "/cancel",
                        Map.of("assessmentVersion", "2", "cancellationReason", "Chybná evidence"),
                        200);
        assertThat(cancelled.path("cancelledBy").asText()).isEqualTo(admin.id.toString());
        assertThat(cancelled.path("cancelledAt").asText()).isNotBlank();
        assertThat(admin.get(paymentPath, 200).path("cancellationReason").asText())
                .isEqualTo("Chybná evidence");
        assertThat(
                        admin.post(path + "/payments", payment(second, "600.0", "1"), 200)
                                .path("cancelledAt")
                                .asText())
                .isNotBlank();
        var detail = admin.get(path, 200);
        assertThat(detail.path("assessment").path("balance").asText()).isEqualTo("600.00");
        assertThat(detail.path("payments").size()).isEqualTo(2);
        admin.post(path + "/payments", payment(UUID.randomUUID(), "600.00", "3"), 201);
        assertThat(admin.get(path, 200).path("assessment").path("balance").asText())
                .isEqualTo("0.00");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM audit_log WHERE"
                                    + " action='FEE_PAYMENT_RECORDED'",
                                Integer.class))
                .isEqualTo(3);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM audit_log WHERE"
                                    + " action='FEE_PAYMENT_CANCELLED'",
                                Integer.class))
                .isEqualTo(1);
        assertThatThrownBy(
                        () -> jdbc.update("UPDATE fee_payments SET amount=599 WHERE id=?", second))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(
                        () ->
                                jdbc.update(
                                        "UPDATE fee_assessments SET currency='EUR' WHERE id=?",
                                        UUID.fromString(feeId)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void assessmentLocksOnlyTheDatesOfItsSeason() throws Exception {
        String path = "/seasons/" + season;
        var dates = Map.of("startsOn", "2026-09-02");
        admin.send("PATCH", path, dates, true, 200);
        create(person("Člen"), "100", "CZK", "2026-12-05");

        var rejected = admin.send("PATCH", path, Map.of("endsOn", "2027-07-02"), true, 409);
        assertThat(rejected.path("code").asText()).isEqualTo("CONFIGURATION_LOCKED");
        assertThatThrownBy(
                        () ->
                                jdbc.update(
                                        "UPDATE seasons SET starts_on=DATE '2026-09-03' WHERE id=?",
                                        season))
                .isInstanceOf(DataIntegrityViolationException.class);
        admin.send("PATCH", path, Map.of("name", "Přejmenovaná sezóna"), true, 200);
    }

    @Test
    void concurrentPaymentsAndRetriesCommitExactlyOnce() throws Exception {
        String path = create(person("Souběh"), "100", "CZK", "2026-12-05") + "/payments";
        Browser secondAdmin = account(person("Druhý správce"), "ADMIN", "STANDARD");
        var pool = Executors.newFixedThreadPool(2);
        try {
            UUID payment = UUID.randomUUID();
            var one =
                    pool.submit(
                            () ->
                                    admin.send(
                                            "POST",
                                            path,
                                            payment(payment, "60", "0"),
                                            true,
                                            200,
                                            201));
            var two =
                    pool.submit(
                            () ->
                                    secondAdmin.send(
                                            "POST",
                                            path,
                                            payment(payment, "60.00", "0"),
                                            true,
                                            200,
                                            201));
            assertThat(one.get(15, TimeUnit.SECONDS).path("id").asText())
                    .isEqualTo(payment.toString());
            assertThat(two.get(15, TimeUnit.SECONDS).path("id").asText())
                    .isEqualTo(payment.toString());
            var three =
                    pool.submit(
                            () ->
                                    admin.send(
                                            "POST",
                                            path,
                                            payment(UUID.randomUUID(), "30", "1"),
                                            true,
                                            201,
                                            409));
            var four =
                    pool.submit(
                            () ->
                                    secondAdmin.send(
                                            "POST",
                                            path,
                                            payment(UUID.randomUUID(), "30", "1"),
                                            true,
                                            201,
                                            409));
            assertThat(
                            java.util.List.of(
                                    three.get(15, TimeUnit.SECONDS).path("code").asText(),
                                    four.get(15, TimeUnit.SECONDS).path("code").asText()))
                    .containsExactlyInAnyOrder("", "STALE_VERSION");
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT sum(amount)::text FROM fee_payments", String.class))
                    .isEqualTo("90.00");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void scopesItemsTotalsDetailsAndPaymentHistoryToOwnOrApprovedChild() throws Exception {
        Browser parent = account(person("Rodič"), "USER", "STANDARD");
        UUID childPerson = childPerson("Dítě");
        UUID childPlayer =
                id("INSERT INTO player_profiles(id,person_id) VALUES (?,?)", childPerson);
        UUID foreignPerson = childPerson("Cizí dítě");
        UUID otherChild =
                id("INSERT INTO player_profiles(id,person_id) VALUES (?,?)", foreignPerson);
        admin.put(
                "/players/" + childPlayer + "/guardians/" + parent.person,
                Map.of("reason", "Testovací schválení"),
                200);
        Browser child = account(childPerson, "USER", "CHILD");
        Browser coach = account(person("Trenér"), "USER", "STANDARD");
        UUID sport = id("INSERT INTO sports(id,code,name) VALUES (?,'TEST','Test')");
        UUID team =
                id(
                        "INSERT INTO teams(id,sport_id,name,is_club_team) VALUES (?,?,'Test',true)",
                        sport);
        UUID teamSeason =
                id(
                        "INSERT INTO team_seasons(id,team_id,season_id,display_name) VALUES"
                            + " (?,?,?,'Test')",
                        team,
                        season);
        id(
                "INSERT INTO coach_team_memberships(id,team_season_id,coach_user_id,valid_from)"
                    + " VALUES (?,?,?,DATE '2026-09-01')",
                teamSeason,
                coach.id);
        id(
                "INSERT INTO player_team_memberships(id,team_season_id,player_id,valid_from) VALUES"
                    + " (?,?,?,DATE '2026-09-01')",
                teamSeason,
                childPlayer);
        String own = create(parent.person, "10.10", "CZK", "2026-12-05");
        create(parent.person, "2.20", "EUR", "2026-12-05");
        String fee = create(childPerson, "8.55", "CZK", "2026-12-05");
        String foreign = create(foreignPerson, "42", "CZK", "2026-12-05");
        UUID payment = UUID.randomUUID();
        admin.post(fee + "/payments", payment(payment, "1.15", "0"), 201);
        var overview = parent.get("/me/fees?size=1", 200);
        assertThat(overview.path("assessments").path("totalElements").asText()).isEqualTo("2");
        assertThat(overview.path("assessments").path("items").size()).isEqualTo(1);
        assertThat(overview.path("totals").get(0).path("balance").asText()).isEqualTo("10.10");
        assertThat(overview.path("totals").get(1).path("currency").asText()).isEqualTo("EUR");
        parent.get(own, 200);
        parent.get("/me/children/" + otherChild + "/fees", 404);
        var childOverview = parent.get("/me/children/" + childPlayer + "/fees", 200);
        assertThat(childOverview.path("totals").get(0).path("balance").asText()).isEqualTo("7.40");
        assertThat(parent.get("/payments/" + payment, 200).path("recordedBy").isNull()).isTrue();
        parent.get(foreign, 404);
        coach.get(fee, 404);
        coach.get("/payments/" + payment, 404);
        coach.get("/fees", 403);
        parent.post("/fees", assessment(childPerson, "99", "CZK", "2026-12-05"), 403);
        child.get("/me/fees", 403);
        child.get(fee, 403);
        child.get("/payments/" + payment, 403);
        admin.post(
                "/players/" + childPlayer + "/guardians/" + parent.person + "/revoke",
                Map.of("reason", "Testovací odebrání"),
                200);
        parent.get(fee, 404);
        parent.get("/payments/" + payment, 404);
    }

    @Test
    void administrativeFeePagesPreserveCancelledHistoryWithoutCountingItInCurrencyTotals()
            throws Exception {
        UUID member = person("Člen");
        String partlyPaid = create(member, "10.10", "CZK", "2026-12-05");
        String euro = create(person("Druhý člen"), "2.20", "EUR", "2026-12-01");
        String cancelled = create(member, "50", "CZK", "2026-12-10");
        admin.post(partlyPaid + "/payments", payment(UUID.randomUUID(), "1.15", "0"), 201);
        admin.post(cancelled + "/cancel", Map.of("assessmentVersion", "0"), 200);

        var first = admin.get("/fees?size=1", 200);
        var second = admin.get("/fees?page=1&size=1", 200);
        var third = admin.get("/fees?page=2&size=1", 200);
        assertThat(first.path("assessments").path("totalElements").asText()).isEqualTo("3");
        assertThat(first.path("assessments").path("items").size()).isEqualTo(1);
        var cancelledRow = first.path("assessments").path("items").get(0);
        assertThat("/fees/" + cancelledRow.path("id").asText()).isEqualTo(cancelled);
        assertThat(cancelledRow.path("status").asText()).isEqualTo("CANCELLED");
        assertThat("/fees/" + second.path("assessments").path("items").get(0).path("id").asText())
                .isEqualTo(partlyPaid);
        assertThat("/fees/" + third.path("assessments").path("items").get(0).path("id").asText())
                .isEqualTo(euro);

        var totals = first.path("totals");
        assertThat(totals.size()).isEqualTo(2);
        assertThat(totals.get(0).path("currency").asText()).isEqualTo("CZK");
        assertThat(totals.get(0).path("balance").asText()).isEqualTo("8.95");
        assertThat(totals.get(1).path("currency").asText()).isEqualTo("EUR");
        assertThat(totals.get(1).path("balance").asText()).isEqualTo("2.20");
        assertThat(third.path("totals")).isEqualTo(totals);
    }

    @Test
    void feeValidationRejectsInvalidAmountsCurrenciesTargetsAndPageBounds() throws Exception {
        UUID member = person("Člen");
        String due = "2026-12-05";
        assertFeeField(admin.post("/fees", assessment(member, "0.00", "CZK", due), 400), "amount");
        assertFeeField(admin.post("/fees", assessment(member, "10.10", "ZZZ", due), 400), "currency");
        assertFeeField(admin.post("/fees", assessment(member, "10.10", "XXX", due), 400), "currency");
        admin.post("/fees", assessment(UUID.randomUUID(), "10.10", "CZK", due), 404);
        assertFeeField(admin.get("/fees?page=-1", 400), "page");
        assertFeeField(admin.get("/fees?size=0", 400), "size");
        assertFeeField(admin.get("/fees?size=101", 400), "size");
        assertFeeField(admin.get("/me/fees?page=-1", 400), "page");
        assertFeeField(admin.get("/fees?size=abc", 400), "size");
        assertThat(admin.get("/fees", 200).path("assessments").path("totalElements").asText())
                .isEqualTo("0");

        String fee = create(member, "10.10", "CZK", due);
        var changed = admin.put(fee, edit(member, "20.20", "EUR", due, "0"), 200);
        assertThat(changed.path("currency").asText()).isEqualTo("EUR");
        assertThat(changed.path("balance").asText()).isEqualTo("20.20");
        admin.post(fee + "/cancel", Map.of("assessmentVersion", "1"), 200);
        assertThat(admin.put(fee, edit(member, "20.20", "EUR", due, "2"), 409).path("code").asText())
                .isEqualTo("FEE_CANCELLED");
        assertThat(admin.post(fee + "/payments", payment(UUID.randomUUID(), "1", "2"), 409)
                        .path("code").asText()).isEqualTo("FEE_CANCELLED");
        assertThat(admin.get(fee, 200).path("payments").size()).isZero();
    }

    @Test
    void paymentRetriesPreserveReceiptIdentityAndRejectFutureOrZeroPayments() throws Exception {
        UUID member = person("Člen");
        UUID other = person("Jiný člen");
        String due = "2026-12-05";
        String fee = create(member, "100", "CZK", due);
        String otherFee = create(other, "100", "CZK", due);
        String payments = fee + "/payments";
        UUID payment = UUID.randomUUID();
        var receipt = new java.util.HashMap<>(payment(payment, "40", "0"));
        receipt.put("paidOn", "2026-12-01");
        assertFeeField(admin.post(payments, receipt, 400), "paidOn");
        assertFeeField(admin.post(payments, payment(payment, "0", "0"), 400), "amount");
        receipt.put("paidOn", "2026-11-29");
        receipt.put("reference", "   ");
        var recorded = admin.post(payments, receipt, 201);
        assertThat(recorded.path("reference").isNull()).isTrue();
        receipt.remove("reference");
        assertThat(admin.post(payments, receipt, 200)).isEqualTo(recorded);
        assertThat(admin.post(otherFee + "/payments", receipt, 409).path("code").asText())
                .isEqualTo("PAYMENT_ID_CONFLICT");
        receipt.put("paidOn", "2026-11-28");
        assertThat(admin.post(payments, receipt, 409).path("code").asText())
                .isEqualTo("PAYMENT_ID_CONFLICT");
        receipt.put("paidOn", "2026-11-29");
        receipt.put("reference", "Jiný doklad");
        assertThat(admin.post(payments, receipt, 409).path("code").asText())
                .isEqualTo("PAYMENT_ID_CONFLICT");
        assertThat(admin.put(fee, edit(other, "100", "CZK", due, "1"), 409).path("code").asText())
                .isEqualTo("FEE_IDENTITY_LOCKED");

        String cancellation = "/payments/" + payment + "/cancel";
        admin.post(cancellation, Map.of("assessmentVersion", "1", "cancellationReason", "Omyl"), 200);
        assertThat(admin.post(cancellation, Map.of("assessmentVersion", "2", "cancellationReason", "Omyl"), 409)
                        .path("code").asText()).isEqualTo("PAYMENT_CANCELLED");
        var detail = admin.get(fee, 200);
        assertThat(detail.path("payments").size()).isEqualTo(1);
        assertThat(detail.path("assessment").path("balance").asText()).isEqualTo("100.00");
    }

    private static void assertFeeField(JsonNode error, String field) {
        assertThat(error.path("code").asText()).isEqualTo("VALIDATION_ERROR");
        assertThat(error.path("fieldErrors").valueStream().map(item -> item.path("field").asText()))
                .containsExactly(field);
    }

    @Test
    void remindsAtPragueDateDeduplicatesAndCatchesUpAfterDowntime() throws Exception {
        Browser parent = account(person("Příjemce"), "USER", "STANDARD");
        Browser otherParent = account(person("Druhý zástupce"), "USER", "STANDARD");
        UUID childPerson = childPerson("Dítě");
        UUID childPlayer =
                id("INSERT INTO player_profiles(id,person_id) VALUES (?,?)", childPerson);
        for (var guardian : java.util.List.of(parent, otherParent)) {
            admin.put(
                    "/players/" + childPlayer + "/guardians/" + guardian.person,
                    Map.of("reason", "Testovací schválení"),
                    200);
        }
        Browser child = account(childPerson, "USER", "CHILD");
        String fee = create(childPerson, "100", "CZK", "2026-12-08");
        String offline = create(person("Člen bez účtu"), "10", "CZK", "2026-12-08");
        String paid = create(parent.person, "5", "CZK", "2026-12-08");
        admin.post(paid + "/payments", payment(UUID.randomUUID(), "5", "0"), 201);
        String cancelled = create(parent.person, "5", "CZK", "2026-12-08");
        admin.post(cancelled + "/cancel", Map.of("assessmentVersion", "0"), 200);
        reminders.deliver();
        assertThat(unread(parent)).isZero();
        clock.at("2026-11-30T23:15:00Z");
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(reminders::deliver);
            var second = pool.submit(reminders::deliver);
            first.get(15, TimeUnit.SECONDS);
            second.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(unread(parent)).isEqualTo(1);
        assertThat(unread(otherParent)).isEqualTo(1);
        assertThat(unread(admin)).isEqualTo(3);
        assertThat(
                        admin.get("/notifications", 200)
                                .path("items")
                                .valueStream()
                                .filter(
                                        row ->
                                                row.path("type")
                                                        .asText()
                                                        .equals("FEE_UNDELIVERABLE"))
                                .map(row -> "/fees/" + row.path("feeAssessmentId").asText())
                                .toList())
                .containsExactly(offline);
        var notice = parent.get("/notifications?size=1", 200).path("items").get(0);
        assertThat(notice.path("type").asText()).isEqualTo("FEE_DUE_SOON");
        assertThat(notice.path("eventId").isNull()).isTrue();
        assertThat("/fees/" + notice.path("feeAssessmentId").asText()).isEqualTo(fee);
        String noticePath = "/notifications/" + notice.path("id").asText();
        assertThat(unread(child)).isZero();
        jdbc.update(
                """
                INSERT INTO notification_deliveries(notification_id,recipient_id,delivered_at)
                VALUES (?,?,CURRENT_TIMESTAMP)
                """,
                UUID.fromString(notice.path("id").asText()),
                child.id);
        assertThat(unread(child)).isZero();
        assertThat(child.get("/notifications", 200).path("totalElements").asText()).isEqualTo("0");
        child.get(noticePath, 404);
        child.post(noticePath + "/read", Map.of(), 404);
        parent.post(noticePath + "/read", Map.of(), 204);
        assertThat(unread(parent)).isZero();
        admin.post(
                "/players/" + childPlayer + "/guardians/" + parent.person + "/revoke",
                Map.of("reason", "Testovací odebrání"),
                200);
        parent.get(noticePath, 404);
        parent.post(noticePath + "/read", Map.of(), 404);
        assertThat(parent.get("/notifications", 200).path("totalElements").asText()).isEqualTo("0");
        admin.put(fee, edit(childPerson, "100", "CZK", "2026-12-09", "0"), 200);
        clock.at("2026-12-02T08:00:00Z");
        reminders.deliver();
        assertThat(unread(otherParent)).isEqualTo(2);
        String missed = create(otherParent.person, "123", "CZK", "2026-12-13");
        clock.at("2026-12-15T08:00:00Z");
        reminders.deliver();
        reminders.deliver();
        assertThat(unread(otherParent)).isEqualTo(4);
        assertThat(unread(parent)).isZero();
        assertThat(unread(child)).isZero();
        assertThat(
                        otherParent
                                .get("/notifications", 200)
                                .path("items")
                                .valueStream()
                                .map(row -> row.path("type").asText())
                                .toList())
                .containsExactly("FEE_OVERDUE", "FEE_OVERDUE", "FEE_DUE_SOON", "FEE_DUE_SOON");
        assertThat(
                        otherParent
                                .get("/notifications", 200)
                                .path("items")
                                .valueStream()
                                .filter(
                                        row ->
                                                ("/fees/" + row.path("feeAssessmentId").asText())
                                                        .equals(missed))
                                .map(row -> row.path("type").asText())
                                .toList())
                .containsExactly("FEE_OVERDUE");
    }

    @Test
    void manuallyRecordedPaymentsAndCancellationDriveBothBalancesAndReminderEligibility()
            throws Exception {
        Browser member = account(person("Člen"), "USER", "STANDARD");
        String partial = create(member.person, "10.10", "CZK", "2026-12-08");
        String settled = create(member.person, "20.20", "CZK", "2026-12-08");
        UUID lastPayment = UUID.randomUUID();
        admin.post(partial + "/payments", payment(UUID.randomUUID(), "1.15", "0"), 201);
        admin.post(settled + "/payments", payment(UUID.randomUUID(), "8.08", "0"), 201);
        admin.post(settled + "/payments", payment(lastPayment, "12.12", "1"), 201);

        clock.at("2026-12-01T10:00:00Z");
        reminders.deliver();
        assertFeeBalance(member, partial, "PARTIALLY_PAID", "8.95");
        assertFeeBalance(member, settled, "PAID", "0.00");
        assertThat(member.get("/me/fees", 200).path("totals").get(0).path("balance").asText())
                .isEqualTo("8.95");
        assertThat(remindedFees(member, "FEE_DUE_SOON")).containsExactly(partial);

        admin.post("/payments/" + lastPayment + "/cancel",
                Map.of("assessmentVersion", "2", "cancellationReason", "Chybně zaevidovaná úhrada"), 200);
        admin.post(partial + "/payments", payment(UUID.randomUUID(), "8.95", "1"), 201);
        clock.at("2026-12-09T10:00:00Z");
        reminders.deliver();
        reminders.deliver();

        assertFeeBalance(member, partial, "PAID", "0.00");
        assertFeeBalance(member, settled, "PARTIALLY_PAID", "12.12");
        assertThat(member.get("/me/fees", 200).path("totals").get(0).path("balance").asText())
                .isEqualTo("12.12");
        assertThat(remindedFees(member, "FEE_OVERDUE")).containsExactly(settled);
        assertThat(remindedFees(member, "FEE_DUE_SOON")).containsExactly(partial);
    }

    private void assertFeeBalance(Browser member, String path, String status, String balance) throws Exception {
        var detail = member.get(path, 200).path("assessment");
        var listed = member.get("/me/fees", 200).path("assessments").path("items").valueStream()
                .filter(row -> path.equals("/fees/" + row.path("id").asText()))
                .findFirst().orElseThrow();
        assertThat(detail.path("status").asText()).isEqualTo(status);
        assertThat(detail.path("balance").asText()).isEqualTo(balance);
        assertThat(listed.path("status")).isEqualTo(detail.path("status"));
        assertThat(listed.path("balance")).isEqualTo(detail.path("balance"));
    }

    private java.util.List<String> remindedFees(Browser member, String type) throws Exception {
        return member.get("/notifications", 200).path("items").valueStream()
                .filter(notice -> notice.path("type").asText().equals(type))
                .map(notice -> "/fees/" + notice.path("feeAssessmentId").asText())
                .toList();
    }

    private long unread(Browser browser) throws Exception {
        return browser.get("/notifications/unread-count", 200).path("count").asLong();
    }

    private String create(UUID person, String amount, String currency, String dueOn)
            throws Exception {
        return "/fees/"
                + admin.post("/fees", assessment(person, amount, currency, dueOn), 201)
                        .path("id")
                        .asText();
    }

    private Map<String, Object> assessment(
            UUID person, String amount, String currency, String dueOn) {
        return Map.of(
                "personId",
                person,
                "seasonId",
                season,
                "title",
                "Členský předpis",
                "amount",
                amount,
                "currency",
                currency,
                "dueOn",
                dueOn);
    }

    private Map<String, Object> edit(
            UUID person, String amount, String currency, String dueOn, String version) {
        return Map.of(
                "assessment",
                assessment(person, amount, currency, dueOn),
                "assessmentVersion",
                version);
    }

    private Map<String, Object> payment(UUID id, String amount, String version) {
        return Map.of(
                "id",
                id,
                "amount",
                amount,
                "paidOn",
                "2026-11-29",
                "reference",
                "Doklad",
                "assessmentVersion",
                version);
    }

    private UUID person(String name) {
        return id("INSERT INTO persons(id,first_name,last_name) VALUES (?,'Testovací',?)", name);
    }

    private UUID childPerson(String name) {
        return id(
                "INSERT INTO persons(id,first_name,last_name,birth_date) VALUES"
                    + " (?,'Testovací',?,DATE '2010-01-01')",
                name);
    }

    private UUID id(String statement, Object... rest) {
        UUID id = UUID.randomUUID();
        Object[] args = new Object[rest.length + 1];
        args[0] = id;
        System.arraycopy(rest, 0, args, 1, rest.length);
        jdbc.update(statement, args);
        return id;
    }

    private Browser account(UUID person, String role, String type) throws Exception {
        String username = "fee-" + UUID.randomUUID();
        UUID id =
                id(
                        """
                        INSERT INTO users(id,person_id,username,password_hash,role,account_type,created_at,updated_at)
                        VALUES (?,?,?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                        """,
                        person,
                        username,
                        encoder.encode(PASSWORD),
                        role,
                        type);
        var browser = new Browser(person, id);
        browser.post("/auth/login", Map.of("username", username, "password", PASSWORD), 200);
        return browser;
    }

    private final class Browser {
        private final UUID person;
        private final UUID id;
        private final HttpClient client =
                HttpClient.newBuilder()
                        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                        .build();

        Browser(UUID person, UUID id) {
            this.person = person;
            this.id = id;
        }

        JsonNode get(String path, int status) throws Exception {
            return send("GET", path, null, false, status);
        }

        JsonNode post(String path, Object body, int status) throws Exception {
            return send("POST", path, body, true, status);
        }

        JsonNode put(String path, Object body, int status) throws Exception {
            return send("PUT", path, body, true, status);
        }

        JsonNode send(String method, String path, Object body, boolean csrf, int... statuses)
                throws Exception {
            var request =
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api" + path))
                            .timeout(Duration.ofSeconds(12));
            if (csrf) {
                var token = get("/auth/csrf", 200);
                request.header(token.path("headerName").asText(), token.path("token").asText());
            }
            if (body != null) {
                request.header("Content-Type", "application/json")
                        .method(
                                method,
                                HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            }
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            assertThat(statuses)
                    .as("%s %s: %s", method, path, response.body())
                    .contains(response.statusCode());
            return response.body().isEmpty() ? null : json.readTree(response.body());
        }
    }
}
