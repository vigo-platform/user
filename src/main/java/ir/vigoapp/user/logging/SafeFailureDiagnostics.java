package ir.vigoapp.user.logging;

import org.hibernate.exception.ConstraintViolationException;
import org.slf4j.spi.LoggingEventBuilder;

import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;

/** Log metadata, never exception messages, SQL statements, bind values or stack traces. */
public final class SafeFailureDiagnostics {
    private SafeFailureDiagnostics() {}

    public static void add(LoggingEventBuilder event, Throwable failure) {
        event.addKeyValue("exception_type", failure.getClass().getSimpleName());
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        String sqlState = null;
        String constraint = null;
        for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (sqlState == null && cause instanceof SQLException sql && sql.getSQLState() != null
                    && sql.getSQLState().matches("[A-Z0-9]{5}")) sqlState = sql.getSQLState();
            if (constraint == null && cause instanceof ConstraintViolationException violation) {
                String name = violation.getConstraintName();
                // Some drivers return a description with SQL/data instead of a bare identifier.
                if (name != null && name.matches("[A-Za-z_][A-Za-z0-9_]{0,62}")) constraint = name;
            }
        }
        if (sqlState != null) event.addKeyValue("sql_state", sqlState);
        if (constraint != null) event.addKeyValue("constraint_name", constraint);
    }
}
