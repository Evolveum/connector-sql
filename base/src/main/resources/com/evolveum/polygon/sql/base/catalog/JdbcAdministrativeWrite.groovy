/* SPDX-License-Identifier: EUPL-1.2 */
package com.evolveum.polygon.sql.base.catalog

import com.evolveum.polygon.conndev.spi.PartialOperationException
import com.evolveum.polygon.conndev.spi.UncertainOperationException
import org.identityconnectors.common.security.GuardedString
import org.identityconnectors.framework.common.exceptions.*

import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLTimeoutException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.regex.Pattern

/** Executor for fixed administrative SQL that cannot use JDBC value parameters. */
final class JdbcAdministrativeWrite {
    private static final Pattern PARAMETER = ~/\$\{([A-Za-z][A-Za-z0-9]*)\}/
    private static final DateTimeFormatter UTC_TIME =
        DateTimeFormatter.ofPattern('uuuu-MM-dd HH:mm:ss.SSS', Locale.ROOT).withZone(ZoneOffset.UTC)
    private final Map statements
    private final Connection connection
    private final int timeout
    private final Closure beforeStatement
    private final Map failureCodes
    private final Map mutations
    private int confirmed

    JdbcAdministrativeWrite(Map statements, Connection connection, int timeout, Closure beforeStatement = null,
                            Map failureCodes = [:], Map mutations = [:]) {
        this.statements = statements
        this.connection = connection
        this.timeout = timeout
        this.beforeStatement = beforeStatement
        this.failureCodes = failureCodes
        this.mutations = mutations
    }

    static RuntimeException readFailure(CatalogPlan plan, SQLException error) {
        classify(error, 'read', plan.failureCodes())
    }

    RuntimeException failure(String operation, String uid, Exception error) {
        if (confirmed == 0) {
            if (!(error instanceof SQLException)) {
                return error instanceof RuntimeException ? error :
                    new ConnectorException('JDBC write failed before any confirmed statement')
            }
            if (!(error instanceof SQLTimeoutException) && !safeState(error)?.startsWith('08')) {
                return classify(error, operation, failureCodes)
            }
        }
        String message = 'JDBC write may be partially applied; UID=' + (uid ?: 'not-yet-read') +
            ', confirmed statements=' + confirmed + ', code=' +
            (error instanceof SQLException ? error.errorCode : 'unavailable') + '. Reconcile the record before retrying.'
        return confirmed ? new PartialOperationException(message) : new UncertainOperationException(message)
    }

    private static RuntimeException classify(SQLException error, String operation, Map codes) {
        String message = 'JDBC ' + operation + ' failed (code ' + error.errorCode +
            ', SQLState ' + (safeState(error) ?: 'unavailable') + ')'
        if (error instanceof SQLTimeoutException) { return new OperationTimeoutException(message) }
        if (safeState(error)?.startsWith('08')) { return new ConnectionFailedException(message) }
        if (error.errorCode in (codes.permissionDenied ?: []) ||
            (operation == 'delete' && error.errorCode in (codes.restrictedDelete ?: []))) {
            return new PermissionDeniedException(message)
        }
        if (operation in ['create','update'] && error.errorCode in (codes.invalidCreateOrUpdate ?: [])) {
            return new InvalidAttributeValueException(message)
        }
        new ConnectorException(message)
    }

    private static String safeState(SQLException error) {
        error.SQLState ==~ /[A-Za-z0-9]{5}/ ? error.SQLState : null
    }

    int getConfirmed() { confirmed }

    String lookupCreatedUid(Map parameters) {
        Map lookup = mutations.createdUid
        if (!lookup || !parameters.containsKey(lookup.parameter)) {
            throw new ConfigurationException('A bound create identity lookup is required')
        }
        connection.prepareStatement(lookup.query as String).withCloseable { statement ->
            statement.queryTimeout = timeout
            statement.maxRows = 2
            statement.setObject(1, parameters[lookup.parameter])
            statement.executeQuery().withCloseable { rows ->
                if (!rows.next()) { return null }
                String uid = rows.getString(lookup.column as String)
                if (!uid || rows.next()) { throw new ConnectorException('Create identity lookup did not return a unique UID') }
                uid
            }
        }
    }

    def runSequence(String operation, String targetUid, Map parameters, Closure readback = null) {
        List steps = mutations.sequences?.get(operation)
        if (!steps) { throw new ConfigurationException('Missing JDBC mutation sequence for ' + operation) }
        String uid = targetUid
        try {
            steps.eachWithIndex { Map step, int index ->
                if (selected(step.get('when') ?: [:], parameters)) {
                    Map iteration = step.get('each')
                    if (iteration) {
                        Object values = parameters[iteration.collection] ?: []
                        if (!(values instanceof List)) { throw new ConfigurationException('Expected ordered JDBC mutation arguments') }
                        values.each { value -> execute(step.statement as String, parameters + [(iteration.parameter):value]) }
                    } else {
                        execute(step.statement as String, parameters)
                    }
                }
                if (operation == 'create' && index == 0) {
                    uid = lookupCreatedUid(parameters)
                    if (!uid) { throw new ConnectorException('Created JDBC record was not found') }
                }
            }
            readback?.call(uid)
        } catch (Exception error) {
            throw failure(operation, uid, error)
        }
    }

    private static boolean selected(Map condition, Map values) {
        values.keySet().containsAll(condition.present ?: []) &&
            (!condition.anyPresent || condition.anyPresent.any { values.containsKey(it) }) &&
            (condition.get('equals') ?: [:]).every { name, expected -> values.containsKey(name) && values[name] == expected }
    }

    void execute(String name, Map values) {
        Map statement = statements[name]
        if (statement == null) { throw new ConfigurationException('Missing JDBC administrative statement ' + name) }
        List<Map> fragments = [statement] + (statement.append ?: []).findAll { part ->
            if (part.whenPresent != null) { return values.containsKey(part.whenPresent) }
            values.containsKey(part.when.parameter) && values[part.when.parameter] == part.when.equals
        }
        String secret = fragments.collectMany { (it.bindings ?: [:]).findAll { key, encoding ->
            encoding == 'guarded-identifier' }.keySet().toList() }.find()
        try {
            beforeStatement?.call()
            if (secret == null) {
                send(fragments, values)
            } else {
                executeGuarded(fragments, values, secret)
            }
        } catch (SQLException error) {
            String message = 'JDBC administrative statement failed'
            String state = safeState(error)
            if (error instanceof SQLTimeoutException) {
                throw new SQLTimeoutException(message, state, error.errorCode)
            }
            throw new SQLException(message, state, error.errorCode)
        }
        confirmed++
    }

    private void executeGuarded(List<Map> fragments, Map values, String parameter) {
        Object value = values[parameter]
        if (!(value instanceof GuardedString)) { throw new InvalidAttributeValueException('A guarded value is required') }
        SQLException failure = null
        // The accessor cannot declare checked exceptions. Keep JDBC errors available for redaction by the caller.
        value.access { char[] chars ->
            validateGuarded(chars)
            try {
                send(fragments, values + [(parameter):chars])
            } catch (SQLException error) {
                failure = error
            }
        }
        if (failure != null) { throw failure }
    }

    static void validateGuarded(char[] chars) {
        if (!chars.length || chars.any { Character.isISOControl(it as char) }) {
            throw new InvalidAttributeValueException('A guarded value cannot be empty or contain control characters')
        }
    }

    private void send(List<Map> fragments, Map values) {
        String sql = fragments.collect { fragment ->
            fragment.sql.replaceAll(PARAMETER) { match, parameter ->
                encode(fragment.bindings[parameter], values[parameter])
            }
        }.join()
        connection.createStatement().withCloseable { statement ->
            statement.queryTimeout = timeout
            statement.execute(sql)
        }
    }

    private static String encode(Object binding, Object value) {
        String encoding = binding instanceof Map ? binding.encoding : binding
        switch (encoding) {
            case 'unquoted-identifier':
                if (!(value instanceof String) || !(value ==~ /[\p{L}_][\p{L}\p{M}\p{N}_]*/)) {
                    throw new InvalidAttributeValueException('Expected an unquoted identifier')
                }
                return value
            case 'quoted-identifier':
                return quoteIdentifier(value)
            case 'qualified-identifier':
                if (!(value instanceof List) || value.size() < 1 || value.size() > 3) {
                    throw new InvalidAttributeValueException('Expected up to three identifier components')
                }
                return value.collect { quoteIdentifier(it) }.join('.')
            case 'guarded-identifier':
                return quoteIdentifier(new String((char[]) value))
            case 'utc-timestamp':
                if (value == null && binding instanceof Map) { return binding.nullSql }
                if (!(value instanceof Long)) { throw new InvalidAttributeValueException('Expected epoch milliseconds') }
                return timestamp(value)
            default:
                throw new ConfigurationException('Unknown JDBC administrative statement binding')
        }
    }

    static String quoteIdentifier(Object value) {
        if (!(value instanceof String) || !value || value.indexOf(0) >= 0) {
            throw new InvalidAttributeValueException('Expected an identifier component')
        }
        '"' + value.replace('"', '""') + '"'
    }

    static String timestamp(long milliseconds) {
        Instant instant = Instant.ofEpochMilli(milliseconds)
        int year = instant.atZone(ZoneOffset.UTC).year
        if (year < 1 || year > 9999) {
            throw new InvalidAttributeValueException('Validity is outside the SQL timestamp range')
        }
        "'" + UTC_TIME.format(instant) + "'"
    }
}
