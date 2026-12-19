package ir.vigoapp.user.logging;

import ir.vigoapp.user.api.ApiException;
import org.slf4j.Logger;
import org.slf4j.event.Level;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Per-operation diagnostic context. Only add known-safe scalar metadata, never request DTOs. */
public final class OperationLog {
    private final Logger logger;
    private final Map<String, Object> fields = new LinkedHashMap<>();
    private final long startedAt = System.nanoTime();

    public OperationLog(Logger logger, String operation) {
        this.logger = logger;
        put("operation", operation);
    }

    public OperationLog put(String key, Object value) {
        if (value != null) fields.put(key, value);
        return this;
    }

    public LoggingEventBuilder event(String name, Level level) {
        return event(name, level, fields);
    }

    private LoggingEventBuilder event(String name, Level level, Map<String, Object> snapshot) {
        var event = logger.atLevel(level).addKeyValue("event", name)
                .addKeyValue("duration_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
        snapshot.forEach(event::addKeyValue);
        return event;
    }

    /** Failure of a coach-facing operation; preserve public API error codes. */
    public void apiFailure(String name, RuntimeException failure) {
        if (failure instanceof ApiException api) {
            fields.putIfAbsent("reason", api.code);
            event(name, Level.WARN).addKeyValue("result", "REJECTED")
                    .addKeyValue("error_code", api.code).addKeyValue("status", api.status)
                    .log("Coach dashboard operation rejected.");
        } else if (failure instanceof IllegalArgumentException) {
            fields.putIfAbsent("reason", "INVALID_REQUEST_ARGUMENT");
            event(name, Level.WARN).addKeyValue("result", "REJECTED")
                    .addKeyValue("error_code", "VALIDATION_FAILED").addKeyValue("status", 400)
                    .log("Coach dashboard operation rejected.");
        } else {
            var event = event(name, Level.ERROR).addKeyValue("result", "FAILURE")
                    .addKeyValue("reason", failure.getClass().getSimpleName());
            SafeFailureDiagnostics.add(event, failure);
            event.log("Coach dashboard operation failed.");
        }
    }

    /** Do not claim success until the surrounding transaction has actually committed. */
    public void afterTransaction(String name, String message) {
        var snapshot = new LinkedHashMap<>(fields);
        var outcome = new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) {
                    event(name, Level.INFO, snapshot).addKeyValue("result", "SUCCESS")
                            .addKeyValue("transaction_status", "COMMITTED").log(message);
                } else {
                    boolean rolledBack = status == STATUS_ROLLED_BACK;
                    event(name, Level.ERROR, snapshot).addKeyValue("result", rolledBack ? "FAILURE" : "UNKNOWN")
                            .addKeyValue("transaction_status", rolledBack ? "ROLLED_BACK" : "UNKNOWN")
                            .addKeyValue("reason", rolledBack ? "TRANSACTION_ROLLED_BACK" : "TRANSACTION_OUTCOME_UNKNOWN")
                            .log("Operation commit could not be confirmed.");
                }
            }
        };
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(outcome);
        } else {
            outcome.afterCompletion(TransactionSynchronization.STATUS_UNKNOWN);
        }
    }
}
