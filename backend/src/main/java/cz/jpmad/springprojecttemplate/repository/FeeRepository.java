package cz.jpmad.springprojecttemplate.repository;

import cz.jpmad.springprojecttemplate.api.event.EventDtos.Page;
import cz.jpmad.springprojecttemplate.api.fee.FeeDtos.*;
import cz.jpmad.springprojecttemplate.model.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class FeeRepository {
    private final NamedParameterJdbcTemplate jdbc;

    static final String MEMBER_OR_GUARDIAN =
            """
            (u.person_id=f.person_id OR EXISTS (
                SELECT 1 FROM player_profiles pp JOIN guardian_links g ON g.player_id=pp.id
                WHERE pp.person_id=f.person_id AND g.guardian_person_id=u.person_id AND g.revoked_at IS NULL
            ))
            """;
    private static final String PAYMENT_SUMMARY =
            """
            CROSS JOIN LATERAL (
                SELECT totals.paid, totals.has_history,
                       CASE WHEN f.cancelled THEN 0.00 ELSE f.amount-totals.paid END AS balance
                FROM (
                    SELECT coalesce(sum(amount) FILTER (WHERE cancelled_at IS NULL), 0.00) AS paid,
                           count(*) > 0 AS has_history
                    FROM fee_payments WHERE fee_assessment_id=f.id
                ) totals
            ) pay
            """;
    private static final String ASSESSMENTS =
            """
            FROM fee_assessments f JOIN persons p ON p.id=f.person_id JOIN seasons s ON s.id=f.season_id
            """ + PAYMENT_SUMMARY;
    private static final String SELECT_ASSESSMENT =
            """
            SELECT f.*, p.first_name || ' ' || p.last_name AS person_name, s.name AS season_name,
                   pay.paid, pay.has_history, pay.balance,
                   CASE WHEN f.cancelled THEN 'CANCELLED' WHEN pay.paid=f.amount THEN 'PAID'
                        WHEN pay.paid>0 THEN 'PARTIALLY_PAID' ELSE 'UNPAID' END AS status
            """;
    private static final RowMapper<Assessment> ASSESSMENT =
            (r, i) ->
                    new Assessment(
                            id(r, "id"),
                            r.getString("version"),
                            id(r, "person_id"),
                            r.getString("person_name"),
                            id(r, "season_id"),
                            r.getString("season_name"),
                            r.getString("title"),
                            money(r, "amount"),
                            r.getString("currency"),
                            day(r, "due_on"),
                            money(r, "paid"),
                            money(r, "balance"),
                            Status.valueOf(r.getString("status")),
                            r.getBoolean("has_history"));

    private static UUID id(ResultSet row, String column) throws SQLException {
        return row.getObject(column, UUID.class);
    }

    private static String money(ResultSet row, String column) throws SQLException {
        return row.getBigDecimal(column).toPlainString();
    }

    private static LocalDate day(ResultSet row, String column) throws SQLException {
        return row.getObject(column, LocalDate.class);
    }

    private static OffsetDateTime time(ResultSet row, String column) throws SQLException {
        return row.getObject(column, OffsetDateTime.class);
    }

    private static MapSqlParameterSource fee(UUID id) {
        return new MapSqlParameterSource("fee", id);
    }

    public Overview overview(UUID person, int page, int size) {
        String scope = person == null ? "" : " WHERE f.person_id=:person";
        var params =
                new MapSqlParameterSource("person", person)
                        .addValue("limit", size)
                        .addValue("offset", (long) page * size);
        long count =
                jdbc.queryForObject(
                        "SELECT count(*) FROM fee_assessments f" + scope, params, Long.class);
        var items =
                jdbc.query(
                        SELECT_ASSESSMENT
                                + ASSESSMENTS
                                + scope
                                + " ORDER BY f.due_on DESC, f.id LIMIT :limit OFFSET :offset",
                        params,
                        ASSESSMENT);
        var totals =
                jdbc.query(
                        """
                        SELECT f.currency, sum(f.amount) AS amount, sum(pay.paid) AS paid, sum(pay.balance) AS balance
                        """
                                + ASSESSMENTS
                                + " WHERE NOT f.cancelled"
                                + (person == null ? "" : " AND f.person_id=:person")
                                + " GROUP BY f.currency ORDER BY f.currency",
                        params,
                        (r, i) ->
                                new CurrencyTotal(
                                        r.getString("currency"),
                                        money(r, "amount"),
                                        money(r, "paid"),
                                        money(r, "balance")));
        return new Overview(new Page<>(items, page, size, count), totals);
    }

    public UUID childPerson(UUID guardian, UUID player) {
        return jdbc
                .query(
                        """
                        SELECT pp.person_id FROM player_profiles pp JOIN guardian_links g ON g.player_id=pp.id
                        WHERE pp.id=:player AND g.guardian_person_id=:guardian AND g.revoked_at IS NULL
                        """,
                        new MapSqlParameterSource("guardian", guardian).addValue("player", player),
                        (r, i) -> id(r, "person_id"))
                .stream()
                .findFirst()
                .orElseThrow(NoSuchElementException::new);
    }

    public Assessment assessment(UUID feeId, User user) {
        return jdbc
                .query(
                        SELECT_ASSESSMENT
                                + ASSESSMENTS
                                + """
                                        JOIN users u ON u.id=:actor WHERE f.id=:fee AND (u.role='ADMIN' OR
                                        """
                                + MEMBER_OR_GUARDIAN
                                + ")",
                        fee(feeId).addValue("actor", user.getId()),
                        ASSESSMENT)
                .stream()
                .findFirst()
                .orElseThrow(NoSuchElementException::new);
    }

    public boolean validTarget(UUID person, UUID season) {
        return Boolean.TRUE.equals(
                jdbc.queryForObject(
                        """
                        SELECT EXISTS(SELECT 1 FROM persons WHERE id=:person)
                            AND EXISTS(SELECT 1 FROM seasons WHERE id=:season)
                        """,
                        new MapSqlParameterSource("person", person).addValue("season", season),
                        Boolean.class));
    }

    public void create(UUID feeId, UUID actor, AssessmentRequest request, BigDecimal amount) {
        jdbc.update(
                """
                INSERT INTO fee_assessments(id, person_id, season_id, title, amount, currency, due_on, created_by)
                VALUES (:fee, :person, :season, :title, :amount, :currency, :due, :actor)
                """,
                assessmentArgs(feeId, request, amount).addValue("actor", actor));
    }

    public void edit(UUID feeId, AssessmentRequest request, BigDecimal amount) {
        jdbc.update(
                """
                UPDATE fee_assessments SET person_id=:person, season_id=:season, title=:title, amount=:amount,
                    currency=:currency, due_on=:due, version=version+1 WHERE id=:fee
                """,
                assessmentArgs(feeId, request, amount));
    }

    private MapSqlParameterSource assessmentArgs(
            UUID feeId, AssessmentRequest r, BigDecimal amount) {
        return fee(feeId)
                .addValue("person", r.personId())
                .addValue("season", r.seasonId())
                .addValue("title", r.title().strip())
                .addValue("amount", amount)
                .addValue("currency", r.currency())
                .addValue("due", r.dueOn());
    }

    public void cancel(UUID feeId) {
        jdbc.update(
                "UPDATE fee_assessments SET cancelled=true, version=version+1 WHERE id=:fee",
                fee(feeId));
    }

    private static RowMapper<Payment> paymentMapper(boolean admin) {
        return (r, i) ->
                new Payment(
                        id(r, "id"),
                        id(r, "fee_assessment_id"),
                        money(r, "amount"),
                        day(r, "paid_on"),
                        admin ? r.getString("reference") : null,
                        time(r, "recorded_at"),
                        admin ? id(r, "recorded_by") : null,
                        time(r, "cancelled_at"),
                        admin ? id(r, "cancelled_by") : null,
                        admin ? r.getString("cancellation_reason") : null);
    }

    public List<Payment> payments(UUID feeId, boolean admin) {
        return jdbc.query(
                "SELECT * FROM fee_payments WHERE fee_assessment_id=:fee ORDER BY paid_on DESC,"
                    + " recorded_at DESC, id",
                fee(feeId),
                paymentMapper(admin));
    }

    public Optional<Payment> payment(UUID id, boolean admin) {
        return jdbc
                .query(
                        "SELECT * FROM fee_payments WHERE id=:id",
                        new MapSqlParameterSource("id", id),
                        paymentMapper(admin))
                .stream()
                .findFirst();
    }

    public void record(
            UUID feeId,
            UUID actor,
            PaymentRequest request,
            BigDecimal amount,
            String reference,
            OffsetDateTime now) {
        jdbc.update(
                """
                INSERT INTO fee_payments(id, fee_assessment_id, amount, paid_on, reference, recorded_at, recorded_by)
                VALUES (:id, :fee, :amount, :paidOn, :reference, :now, :actor)
                """,
                fee(feeId)
                        .addValue("id", request.id())
                        .addValue("amount", amount)
                        .addValue("paidOn", request.paidOn())
                        .addValue("reference", reference)
                        .addValue("now", now)
                        .addValue("actor", actor));
        bump(feeId);
    }

    public void cancelPayment(Payment payment, UUID actor, String reason, OffsetDateTime now) {
        jdbc.update(
                """
                UPDATE fee_payments SET cancelled_at=greatest(recorded_at,:now), cancelled_by=:actor, cancellation_reason=:reason
                WHERE id=:id
                """,
                new MapSqlParameterSource("id", payment.id())
                        .addValue("actor", actor)
                        .addValue("reason", reason)
                        .addValue("now", now));
        bump(payment.assessmentId());
    }

    private void bump(UUID feeId) {
        jdbc.update("UPDATE fee_assessments SET version=version+1 WHERE id=:fee", fee(feeId));
    }

    public void deliverReminders(LocalDate today, LocalDate deadline, OffsetDateTime now) {
        jdbc.update(
                """
                WITH outstanding AS (
                    SELECT f.id, f.person_id, f.due_on,
                           CASE WHEN f.due_on < :today THEN 'FEE_OVERDUE' ELSE 'FEE_DUE_SOON' END AS type
                    FROM fee_assessments f
                    %1$s
                    WHERE NOT f.cancelled AND f.due_on <= :deadline AND pay.balance > 0
                ), eligible_accounts AS (
                    SELECT u.id, u.person_id, u.role FROM users u
                    WHERE u.enabled AND u.account_type='STANDARD' AND u.person_id IS NOT NULL
                ), recipients AS (
                    SELECT f.id AS fee, u.id AS recipient, u.role, %2$s AS is_member
                    FROM outstanding f JOIN eligible_accounts u ON u.role='ADMIN' OR %2$s
                ), notices AS (
                    SELECT f.id AS fee, f.type, 'fee:' || f.id || ':' || f.due_on || ':' || f.type AS key,
                           CASE WHEN f.type='FEE_OVERDUE' THEN 'Příspěvek po splatnosti'
                                ELSE 'Blíží se splatnost příspěvku' END AS title,
                           'Splatnost příspěvku: ' || to_char(f.due_on, 'DD.MM.YYYY') || '.' AS body
                    FROM outstanding f
                    UNION ALL
                    SELECT f.id, 'FEE_UNDELIVERABLE', 'fee:' || f.id || ':' || f.due_on || ':' || f.type || ':UNDELIVERABLE',
                           'Výzva k příspěvku bez adresáta',
                           'Při kontrole předpisu se splatností ' || to_char(f.due_on, 'DD.MM.YYYY') ||
                           ' neměl člen ani jeho zástupce aktivní účet pro doručení.'
                    FROM outstanding f
                    WHERE NOT EXISTS (SELECT 1 FROM recipients r WHERE r.fee=f.id AND r.is_member)
                ), inserted AS (
                    INSERT INTO notifications(id, type, fee_assessment_id, title, body, deduplication_key, created_at)
                    SELECT gen_random_uuid(), n.type, n.fee, n.title, n.body, n.key, :now FROM notices n
                    WHERE EXISTS (SELECT 1 FROM recipients r WHERE r.fee=n.fee)
                    ON CONFLICT (deduplication_key) DO NOTHING
                    RETURNING id, deduplication_key
                ), available AS (
                    SELECT id, deduplication_key FROM inserted
                    UNION ALL
                    SELECT old.id, old.deduplication_key FROM notifications old JOIN notices n ON n.key=old.deduplication_key
                )
                INSERT INTO notification_deliveries(notification_id, recipient_id, delivered_at)
                SELECT a.id, r.recipient, :now FROM available a JOIN notices n ON n.key=a.deduplication_key
                JOIN recipients r ON r.fee=n.fee
                WHERE n.type <> 'FEE_UNDELIVERABLE' OR r.role='ADMIN'
                ON CONFLICT (notification_id, recipient_id) DO NOTHING
                """
                        .formatted(PAYMENT_SUMMARY, MEMBER_OR_GUARDIAN),
                new MapSqlParameterSource("today", today)
                        .addValue("deadline", deadline)
                        .addValue("now", now));
    }
}
