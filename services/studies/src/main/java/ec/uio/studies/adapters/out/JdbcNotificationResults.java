package ec.uio.studies.adapters.out;

import ec.uio.studies.application.NotificationResult;
import ec.uio.studies.application.NotificationResults;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class JdbcNotificationResults implements NotificationResults {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final String environment;
    private final JsonMapper json = new JsonMapper();
    public JdbcNotificationResults(JdbcTemplate jdbc, TransactionTemplate transaction,
                                   @Value("${uio.environment:local}") String environment) {
        this.jdbc = jdbc; this.transaction = transaction; this.environment = environment;
    }
    @Override public boolean record(NotificationResult result) {
        result.validate(environment);
        String body = json.writeValueAsString(result);
        int decision = transaction.execute(ignored -> {
            jdbc.execute("SET LOCAL lock_timeout = '3s'");
            var commands = jdbc.queryForList("""
                    SELECT body::text FROM studies.notification_command
                    WHERE environment = ? AND command_id = ? FOR UPDATE
                    """, environment, UUID.fromString(result.commandId()));
            if (commands.isEmpty()) return -1;
            var command = json.readTree((String) commands.getFirst().get("body"));
            if (!command.get("eventId").asString().equals(result.eventId())
                    || !command.get("correlationId").asString().equals(result.correlationId())) return conflict(result);
            var outcomes = jdbc.queryForList("""
                    SELECT body = ?::jsonb AS identical FROM studies.notification_outcome
                    WHERE environment = ? AND command_id = ?
                    """, body, environment, UUID.fromString(result.commandId()));
            if (!outcomes.isEmpty()) return Boolean.TRUE.equals(outcomes.getFirst().get("identical")) ? 1 : conflict(result);
            jdbc.update("INSERT INTO studies.notification_outcome(environment, command_id, body) VALUES (?, ?, ?::jsonb)",
                    environment, UUID.fromString(result.commandId()), body);
            return 0;
        });
        if (decision < 0) throw new IllegalArgumentException(decision == -1 ? "UNKNOWN_COMMAND" : "OUTCOME_CONFLICT");
        return decision == 1;
    }
    private int conflict(NotificationResult result) {
        jdbc.update("INSERT INTO studies.notification_outcome_conflict(environment, command_id, reason) VALUES (?, ?, ?)",
                environment, UUID.fromString(result.commandId()), "OUTCOME_CONFLICT");
        return -2;
    }
}
