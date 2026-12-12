/* SPDX-License-Identifier: EUPL-1.2 */
package com.evolveum.polygon.sql.base.catalog

import com.evolveum.polygon.sql.base.SqlBaseContext
import org.identityconnectors.framework.common.exceptions.*
import org.identityconnectors.framework.common.objects.*
import org.identityconnectors.framework.common.objects.filter.EqualsFilter
import org.identityconnectors.framework.common.objects.filter.Filter
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLTimeoutException

/** Mapping of prepared catalog reads to ConnId search results. */
final class JdbcCatalogSearch {
    private final ObjectClass objectClass
    private final Map declaration
    private final Map fields
    private final Map lookups
    private final Set defaults
    private final Set ignored

    JdbcCatalogSearch(String type, Map declaration) {
        objectClass = new ObjectClass(type)
        this.declaration = declaration
        lookups = declaration.lookups ?: [:]
        fields = declaration.columns + lookups
        defaults = fields.findAll { key, field -> field.returnedByDefault != false }.keySet()
        // Hosts may request connector-wide operational attributes for every object class.
        // Ignore only known operational attributes absent from this class; unknown names still fail.
        ignored = ([OperationalAttributes.PASSWORD_NAME, OperationalAttributes.ENABLE_NAME,
            OperationalAttributes.ENABLE_DATE_NAME, OperationalAttributes.DISABLE_DATE_NAME,
            OperationalAttributes.LOCK_OUT_NAME, PredefinedAttributes.LAST_LOGIN_DATE_NAME] +
            (declaration.ignoredAttributes ?: []) - fields.keySet()) as Set
    }

    Set<String> projection(OperationOptions options) {
        Set requested = options?.attributesToGet == null ?
            (options?.returnDefaultAttributes == false ? [] as Set : defaults) : (options.attributesToGet as Set)
        if (options?.returnDefaultAttributes == true) { requested = requested + defaults }
        requested = (requested - ignored) + [Uid.NAME, Name.NAME]
        if (requested - fields.keySet()) {
            throw new InvalidAttributeValueException('An unknown attribute was requested')
        }
        requested
    }

    void search(SqlBaseContext context, Filter filter, ResultsHandler handler, OperationOptions options) {
        Set requested = projection(options)
        if (options?.pageSize != null || options?.pagedResultsCookie != null || options?.pagedResultsOffset != null) {
            throw new UnsupportedOperationException('ConnId paging is not advertised')
        }
        Map command = select(filter)
        def configuration = context.configuration()
        int size = batchSize(configuration)
        int timeout = timeout(configuration)
        try {
            context.connection.withCloseable { lease ->
                readPages(lease.connection, command, size, timeout, requested, handler)
            }
        } catch (SQLException error) {
            String state = error.SQLState ==~ /[A-Za-z0-9]{5}/ ? error.SQLState : 'unavailable'
            String message = 'JDBC catalog search failed (code ' + error.errorCode + ', SQLState ' + state + ')'
            if (error instanceof SQLTimeoutException) { throw new OperationTimeoutException(message) }
            if (error.SQLState?.startsWith('08')) { throw new ConnectionFailedException(message) }
            if (error.errorCode in declaration.permissionDeniedCodes) { throw new PermissionDeniedException(message) }
            throw new ConnectorException(message)
        }
    }

    int batchSize(Object configuration) { positiveInteger(configuration, declaration.batchSizeProperty, 100, 10_000) }
    int timeout(Object configuration) { positiveInteger(configuration, declaration.queryTimeoutProperty, 30, Integer.MAX_VALUE) }

    /** Mutation guards use the same prepared UID query and typed projection as ConnId reads. */
    ConnectorObject byUid(Connection connection, String uid, Set<String> requested, int timeout) {
        List<ConnectorObject> results = []
        readPages(connection,uidCommand(uid),2,timeout,requested + [Uid.NAME,Name.NAME], { row ->
            results.add(row)
            results.size() < 2
        } as ResultsHandler)
        if (results.size() > 1 || results && results.first().uid.uidValue != uid) {
            throw new ConnectorException('Catalog query did not return a unique matching UID')
        }
        results ? results.first() : null
    }

    private Map select(Filter filter) {
        Map queries = declaration.queries
        if (filter == null) { return [sql:queries.list, values:[]] }
        if (!(filter instanceof EqualsFilter) || filter.attribute.value?.size() != 1 ||
            !(filter.attribute.value.first() instanceof String)) {
            throw new UnsupportedOperationException('Only exact UID and name filters are supported')
        }
        String value = filter.attribute.value.first()
        if (filter.attribute.name == Uid.NAME) {
            return uidCommand(value)
        }
        if (filter.attribute.name != Name.NAME) {
            throw new UnsupportedOperationException('Only exact UID and name filters are supported')
        }
        if (!declaration.nameQualifierColumn) { return [sql:queries.name, values:[value]] }
        def matcher = value =~ /^"((?:[^"]|"")+)"(?:\."((?:[^"]|"")+)")?$/
        if (!matcher.matches()) {
            throw new InvalidAttributeValueException('Name must be a canonical quoted identifier')
        }
        String first = matcher.group(1).replace('""', '"')
        String second = matcher.group(2)?.replace('""', '"')
        second == null ? [sql:queries.name, values:[first]] : [sql:queries.qualifiedName, values:[second, first]]
    }

    private Map uidCommand(String value) {
        [sql:declaration.queries.uid, values:[declaration.uidEncoding == 'int64' ? numericUid(value) : value]]
    }

    private void readPages(Connection connection, Map command, int size, int timeout, Set requested, ResultsHandler handler) {
        Map columnMappings = declaration.columns.subMap(requested)
        Map<String,String> columns = columnMappings.values().collectEntries { [(it.column):it.encoding] }
        requested.intersect(lookups.keySet()).each { name ->
            lookups[name].parameters.each { column -> columns[column] = null }
        }
        if (declaration.nameQualifierColumn) { columns[declaration.nameQualifierColumn] = null }
        connection.prepareStatement(command.sql as String).withCloseable { statement ->
            statement.queryTimeout = timeout
            statement.fetchSize = size
            command.values.eachWithIndex { value, index -> statement.setObject(index + 1, value) }
            int lastParameter = command.values.size() + 2
            statement.setObject(lastParameter - 1, size)
            int offset = 0
            while (true) {
                statement.setObject(lastParameter, offset)
                List<Map> batch = statement.executeQuery().withCloseable { rows ->
                    List<Map> page = []
                    while (rows.next()) {
                        page << columns.collectEntries { label, encoding ->
                            [(label):encoding == 'utc-epoch-millis' ?
                                rows.getTimestamp(label, Calendar.getInstance(TimeZone.getTimeZone('UTC'))) : rows.getObject(label)]
                        }
                    }
                    page
                }
                boolean continuing = batch.every { handler.handle(mapRow(connection, it, requested, timeout)) }
                com.evolveum.polygon.conndev.spi.BatchAwareResultHandler.batchFinished(handler)
                if (!continuing || batch.size() < size) { return }
                offset = Math.addExact(offset, batch.size())
            }
        }
    }

    ConnectorObject mapRow(Connection connection, Map row, Set requested, int timeout) {
        def object = new ConnectorObjectBuilder().setObjectClass(objectClass)
        requested.each { String name ->
            Map lookup = lookups[name]
            if (lookup != null) {
                List<String> matches = readLookup(connection, lookup, row, timeout)
                if (lookup.multiValued == true || matches) {
                    object.addAttribute(AttributeBuilder.build(name, matches))
                }
                return
            }
            Map field = declaration.columns[name]
            Object value = row[field.column]
            if (name == Uid.NAME) {
                object.setUid(value?.toString())
            } else if (name == Name.NAME) {
                if (declaration.nameQualifierColumn) {
                    Object qualifier = row[declaration.nameQualifierColumn]
                    value = (qualifier ? quote(qualifier.toString()) + '.' : '') + quote(value as String)
                }
                object.setName(value as String)
            } else if (value != null) {
                object.addAttribute(name, mappedValue(field, value))
            }
        }
        object.build()
    }

    private static List<String> readLookup(Connection connection, Map lookup, Map row, int timeout) {
        List values = lookup.parameters.collect { row[it] }
        if (values.any { it == null }) { return [] }
        connection.prepareStatement(lookup.query as String).withCloseable { statement ->
            statement.queryTimeout = timeout
            values.eachWithIndex { value, index -> statement.setObject(index + 1, value) }
            statement.executeQuery().withCloseable { rows ->
                Set<String> result = new LinkedHashSet<>()
                while (rows.next()) {
                    String value = rows.getString(lookup.column as String)
                    if (value != null) { result.add(value) }
                    if (lookup.multiValued != true && result.size() > 1) {
                        throw new ConnectorException('Scalar catalog lookup returned multiple values')
                    }
                }
                result.toList()
            }
        }
    }

    private static Object mappedValue(Map field, Object value) {
        if (field.encoding == 'int64') { return Long.parseLong(value.toString()) }
        if (field.encoding == 'utc-epoch-millis') { return value.time }
        if (field.type == 'Boolean') { return catalogBoolean(value) != (field.encoding == 'inverted-boolean') }
        value.toString()
    }

    private static long numericUid(String value) {
        if (!(value ==~ /(?:0|[1-9][0-9]*)/)) {
            throw new InvalidAttributeValueException('Invalid numeric UID')
        }
        try {
            Long.parseLong(value)
        } catch (NumberFormatException ignored) {
            throw new InvalidAttributeValueException('UID is outside the supported range')
        }
    }

    private static String quote(String value) {
        if (value == null || value.indexOf(0) >= 0) { throw new ConnectorException('Invalid catalog identifier') }
        '"' + value.replace('"', '""') + '"'
    }

    private static boolean catalogBoolean(Object value) {
        if (value in [true, 'TRUE']) { return true }
        if (value in [false, 'FALSE']) { return false }
        throw new ConnectorException('Unexpected Boolean value in JDBC catalog')
    }

    private static int positiveInteger(def configuration, String property, int defaultValue, int maximum) {
        if (!property) { return defaultValue }
        Integer value = configuration[property] as Integer
        if (value == null || value < 1 || value > maximum) {
            throw new ConfigurationException('Invalid catalog search configuration property ' + property)
        }
        value
    }
}
