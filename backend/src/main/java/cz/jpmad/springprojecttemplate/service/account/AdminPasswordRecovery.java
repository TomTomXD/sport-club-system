package cz.jpmad.springprojecttemplate.service.account;

import cz.jpmad.springprojecttemplate.repository.AccountDomainRepository;
import cz.jpmad.springprojecttemplate.repository.AuditRepository;
import cz.jpmad.springprojecttemplate.service.user.PasswordPolicy;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.Console;
import java.nio.CharBuffer;
import java.time.Clock;
import java.util.Arrays;
import java.util.Map;

/** Local, interactive maintenance command for a deployment operator. */
public final class AdminPasswordRecovery {
    public static final String COMMAND = "recover-admin-password";

    private AdminPasswordRecovery() {}

    public static int run(Console console, Map<String, String> environment) {
        if (console == null) {
            System.err.println("Obnova správce vyžaduje interaktivní terminál.");
            return 1;
        }
        String username = console.readLine("Přihlašovací jméno jediného správce: ");
        if (username == null || username.isBlank()) {
            return 1;
        }
        char[] password = console.readPassword("Nové heslo: ");
        char[] confirmation = null;
        try {
            confirmation = console.readPassword("Zopakujte nové heslo: ");
            if (!validPassword(password) || !Arrays.equals(password, confirmation)) {
                console.printf("Heslo nesplňuje požadavky nebo se hodnoty neshodují.%n");
                return 1;
            }
            if (!recover(dataSource(environment), username.strip(), password, Clock.systemUTC())) {
                console.printf("Zadaný účet není jediný aktivní správce instance.%n");
                return 1;
            }
            console.printf("Heslo správce bylo změněno. Dosavadní relace skončily.%n");
            return 0;
        } catch (DataAccessException | IllegalArgumentException e) {
            console.printf("Obnova se nezdařila. Ověřte připojení k databázi této instance.%n");
            return 1;
        } finally {
            if (password != null) Arrays.fill(password, '\0');
            if (confirmation != null) Arrays.fill(confirmation, '\0');
        }
    }

    public static boolean recover(DataSource source, String username, char[] password, Clock clock) {
        if (!validPassword(password)) {
            throw new IllegalArgumentException("Invalid recovery password");
        }
        var jdbc = new JdbcTemplate(source);
        var accounts = new AccountDomainRepository(new NamedParameterJdbcTemplate(jdbc));
        var audit = new AuditRepository(jdbc, clock);
        var transaction = new TransactionTemplate(new JdbcTransactionManager(source));
        return Boolean.TRUE.equals(transaction.execute(status -> {
            jdbc.queryForObject("SELECT id FROM club WHERE id=1 FOR UPDATE", Short.class);
            if (accounts.usableAdmins() != 1) return false;
            var admin = accounts.activeAdminId(username);
            if (admin.isEmpty()) return false;
            String hash = new BCryptPasswordEncoder().encode(CharBuffer.wrap(password));
            accounts.replacePassword(admin.get(), hash, clock.instant());
            audit.record(null, "ADMIN_PASSWORD_RECOVERED_LOCALLY", "users", admin.get());
            return true;
        }));
    }

    private static boolean validPassword(char[] password) {
        return password != null && PasswordPolicy.validNewPassword(CharBuffer.wrap(password));
    }

    private static DataSource dataSource(Map<String, String> environment) {
        String url = environment.get("SPRING_DATASOURCE_URL");
        if (url == null || url.isBlank()) {
            url = "jdbc:postgresql://" + environment.getOrDefault("DB_HOST", "db") + ":"
                    + environment.getOrDefault("DB_PORT", "5432") + "/" + required(environment, "POSTGRES_DB");
        }
        if (!url.startsWith("jdbc:postgresql://")) throw new IllegalArgumentException("Unsupported database");
        String user = environment.containsKey("SPRING_DATASOURCE_USERNAME")
                ? required(environment, "SPRING_DATASOURCE_USERNAME") : required(environment, "POSTGRES_USER");
        String password = environment.containsKey("SPRING_DATASOURCE_PASSWORD")
                ? required(environment, "SPRING_DATASOURCE_PASSWORD") : required(environment, "POSTGRES_PASSWORD");
        return new DriverManagerDataSource(url, user, password);
    }

    private static String required(Map<String, String> environment, String name) {
        String value = environment.get(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing database setting");
        return value;
    }
}
