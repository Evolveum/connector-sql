/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.sql.base.write;

import com.evolveum.polygon.sql.base.SqlBaseContext;
import com.evolveum.polygon.sql.base.SqlObjectMapper;
import com.evolveum.polygon.sql.base.SqlTableAccess;
import com.evolveum.polygon.sql.base.build.api.SqlAttributeDefinition;
import com.evolveum.polygon.sql.base.build.api.SqlAttributeMapping;
import com.evolveum.polygon.sql.base.build.api.SqlObjectClassDefinition;
import com.evolveum.polygon.sql.base.build.api.SqlSchemaBuilderImpl;
import com.evolveum.polygon.sql.base.connection.SqlConnection;
import com.querydsl.core.types.Path;
import com.querydsl.core.types.dsl.BooleanExpression;
import com.querydsl.sql.OracleTemplates;
import com.querydsl.sql.RelationalPathBase;
import com.querydsl.sql.dml.SQLInsertClause;
import com.querydsl.sql.dml.SQLUpdateClause;
import org.identityconnectors.framework.common.exceptions.*;
import org.identityconnectors.framework.common.objects.*;

import java.sql.SQLException;
import java.util.*;

/**
 * Shared mapping, lookup, and exception support for SQL write handlers.
 */
final class SqlWriteOperationSupport {

    private final SqlBaseContext context;
    private final SqlObjectClassDefinition objectClass;
    private final SqlObjectMapper objectMapper;
    private final Set<String> relatedAttributes = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    /**
     * Writable junction-link attributes of a rich junction object class (WP 13777):
     * attribute name → the junction's own FK column carrying the link value.
     */
    private final Map<String, String> junctionLinkColumns = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    SqlWriteOperationSupport(SqlBaseContext context, SqlObjectClassDefinition objectClass) {
        this.context = context;
        this.objectClass = objectClass;
        this.objectMapper = new SqlObjectMapper(objectClass);
        for (var config : objectClass.relatedAttributeJoinConfigs()) {
            if (!relatedAttributes.add(config.targetAttributeName())) {
                throw new IllegalArgumentException(
                        "Multiple child-table handlers target attribute " + config.targetAttributeName());
            }
        }
        // A rich junction object class references its own parents through self-targeted
        // junction-join configs. Those reference attributes have no SQL mapping of their own —
        // their writable values are stored in the junction's FK column.
        var sqlMapping = objectClass.sql();
        var ownTable = sqlMapping != null ? sqlMapping.getTableName() : null;
        if (ownTable != null) {
            for (var config : objectClass.junctionJoinConfigs()) {
                if (!ownTable.equalsIgnoreCase(config.parentTable())
                        || !ownTable.equalsIgnoreCase(config.junctionTable())) {
                    continue;
                }
                if (config.targetJoinKeys().size() != 1) {
                    continue;
                }
                var linkColumn = config.targetJoinKeys().getFirst().childColumn();
                if (junctionLinkColumns.putIfAbsent(config.targetObjectClass(), linkColumn) != null) {
                    throw new IllegalArgumentException(
                            "Multiple junction links target attribute " + config.targetObjectClass());
                }
            }
        }
    }

    boolean isRelatedAttribute(String name) {
        return relatedAttributes.contains(name);
    }

    void requireRelatedAttributeWritable(String name, boolean create) {
        var definition = requireAttribute(name);
        if (create ? !definition.connId().isCreateable()
                : definition.emulated() || !definition.connId().isUpdateable()) {
            throw invalid("Attribute " + name + (create ? " is not creatable" : " is not updatable"));
        }
    }

    void requireWritable() {
        if (Boolean.TRUE.equals(objectClass.getReadOnly())) {
            throw new UnsupportedOperationException(
                    "Object class " + objectClass.name() + " is read-only");
        }
    }

    RelationalPathBase<?> tablePath() {
        return objectMapper.tablePath();
    }

    SqlAttributeDefinition uidDefinition() {
        var definition = objectClass.attributeFromConnIdName(Uid.NAME);
        if (definition == null || definition.sql() == null) {
            throw new ConnectorException(
                    "Object class " + objectClass.name() + " does not define a SQL UID mapping");
        }
        return definition;
    }

    Uid suppliedUid(Collection<Attribute> attributes) {
        if (attributes == null) {
            return null;
        }
        for (var attribute : attributes) {
            if (Uid.NAME.equals(attribute.getName())) {
                var value = singleValue(attribute.getName(), attribute.getValue());
                if (value == null) {
                    throw invalid("UID must not be null");
                }
                return new Uid(value.toString());
            }
        }

        var uidDefinition = uidDefinition();
        var nameDefinition = objectClass.attributeFromConnIdName(Name.NAME);
        if (uidDefinition.connId().isCreateable()
                && nameDefinition != null
                && nameDefinition.derivedFromUid()) {
            for (var attribute : attributes) {
                if (Name.NAME.equals(attribute.getName())) {
                    var value = singleValue(attribute.getName(), attribute.getValue());
                    if (value == null) {
                        throw invalid("Name used as UID must not be null");
                    }
                    return new Uid(value.toString());
                }
            }
        }
        return null;
    }

    Map<Path<?>, Object> createColumnValues(
            RelationalPathBase<?> table, Collection<Attribute> attributes) {
        var columnValues = new LinkedHashMap<Path<?>, Object>();

        if (attributes != null) {
            for (var attribute : attributes) {
                var definition = requireAttribute(attribute.getName());
                var uidDefinition = uidDefinition();

                if (definition.sql() == null) {
                    var linkColumn = junctionLinkColumns.get(attribute.getName());
                    if (linkColumn != null) {
                        if (!definition.connId().isCreateable()) {
                            throw invalid("Attribute " + attribute.getName() + " is not creatable");
                        }
                        addJunctionLinkColumnValue(columnValues, table, attribute.getName(), linkColumn,
                                singleValue(attribute.getName(), attribute.getValue()));
                        continue;
                    }
                    if (!isRelatedAttribute(attribute.getName())) {
                        throw invalid("Attribute " + attribute.getName()
                                + " does not have a writable SQL mapping");
                    }
                    if (!definition.connId().isCreateable()) {
                        throw invalid("Attribute " + attribute.getName() + " is not creatable");
                    }
                    continue;
                }

                // The schema builder auto-creates __NAME__ as a copy of the UID mapping when no
                // separate name mapping exists (marked derivedFromUid). For generated keys it is
                // only a ConnId identifier placeholder and must not be inserted into the key
                // column. For natural/composite keys it carries the caller-supplied UID value.
                if (Name.NAME.equals(attribute.getName())
                        && definition.derivedFromUid()) {
                    if (uidDefinition.connId().isCreateable()) {
                        addColumnValues(columnValues, uidDefinition,
                                singleValue(attribute.getName(), attribute.getValue()), table);
                    }
                    continue;
                }

                if (definition.emulated()) {
                    // ConnId does not permit __UID__ in facade create requests. For a natural
                    // (non-generated) SQL key, the auto-emulated __NAME__ carries that key value.
                    if (Name.NAME.equals(attribute.getName())
                            && uidDefinition.connId().isCreateable()
                            && definition.derivedFromUid()) {
                        addColumnValues(columnValues, uidDefinition,
                                singleValue(attribute.getName(), attribute.getValue()), table);
                    }
                    continue;
                }
                if (!definition.connId().isCreateable()) {
                    throw invalid("Attribute " + attribute.getName() + " is not creatable");
                }
                addColumnValues(columnValues, definition,
                        singleValue(attribute.getName(), attribute.getValue()), table);
            }
        }

        return columnValues;
    }

    Map<Path<?>, Object> updateColumnValues(
            RelationalPathBase<?> table, ConnectorObject current,
            Collection<AttributeDelta> modifications) {
        var columnValues = new LinkedHashMap<Path<?>, Object>();
        if (modifications == null) {
            return columnValues;
        }

        for (var modification : modifications) {
            var definition = requireAttribute(modification.getName());
            if (definition.emulated() || !definition.connId().isUpdateable()) {
                throw invalid("Attribute " + modification.getName() + " is not updatable");
            }
            if (definition.sql() == null) {
                var linkColumn = junctionLinkColumns.get(modification.getName());
                if (linkColumn != null) {
                    var before = current.getAttributeByName(modification.getName());
                    if (before == null) {
                        before = AttributeBuilder.build(modification.getName());
                    }
                    var after = modification.applyTo(before);
                    addJunctionLinkColumnValue(columnValues, table, modification.getName(), linkColumn,
                            singleValue(modification.getName(), after.getValue()));
                    continue;
                }
                if (!isRelatedAttribute(modification.getName())) {
                    throw invalid("Attribute " + modification.getName()
                            + " does not have a writable SQL mapping");
                }
                continue;
            }

            var before = current.getAttributeByName(modification.getName());
            if (before == null) {
                before = AttributeBuilder.build(modification.getName());
            }
            var after = modification.applyTo(before);
            addColumnValues(columnValues, definition,
                    singleValue(modification.getName(), after.getValue()), table);
        }
        return columnValues;
    }

    Map<String, Object> parentColumnValues(
            SqlConnection connection, Uid uid, Collection<String> columnNames) {
        var table = tablePath();
        var access = new SqlTableAccess(context, objectClass.sql().getTableName(), table);
        var columns = columnNames.stream()
                .distinct()
                .map(access::columnPath)
                .toArray(Path<?>[]::new);
        if (columns.length == 0) {
            return Map.of();
        }
        var row = connection.newQuery()
                .select(columns)
                .from(table)
                .where(uidPredicate(table, uid))
                .fetchOne();
        if (row == null) {
            throw new UnknownUidException(uid, objectClass.objectClass());
        }
        var result = new LinkedHashMap<String, Object>();
        for (var column : columnNames) {
            result.put(column, access.value(row, column));
        }
        return result;
    }

    BooleanExpression uidPredicate(RelationalPathBase<?> table, Uid uid) {
        if (uid == null || uid.getUidValue() == null) {
            throw invalid("UID must not be null");
        }
        var filter = uidDefinition().sql().sqlFilter();
        if (filter == null) {
            throw new ConnectorException(
                    "UID mapping for " + objectClass.name() + " does not support equality");
        }
        return filter.eq(table, uid.getUidValue());
    }

    ConnectorObject findByUid(
            SqlConnection connection, Uid uid, boolean includeAllAttributes) {
        var table = tablePath();
        Map<SqlAttributeDefinition, Collection<Path<?>>> selectedAttributes;
        if (includeAllAttributes) {
            selectedAttributes = new LinkedHashMap<>();
            for (var definition : objectClass.attributes()) {
                if (definition.sql() != null) {
                    selectedAttributes.put(definition, definition.sql().selectPaths(table));
                }
            }
        } else {
            selectedAttributes = objectMapper.selectColumns(table);
        }

        var columns = selectedAttributes.values().stream()
                .flatMap(Collection::stream)
                .distinct()
                .toArray(Path<?>[]::new);
        if (columns.length == 0) {
            throw new ConnectorException("No SQL columns are mapped for " + objectClass.name());
        }

        var row = connection.newQuery()
                .select(columns)
                .from(table)
                .where(uidPredicate(table, uid))
                .fetchOne();
        return row != null
                ? objectMapper.buildConnectorObject(table, row, selectedAttributes)
                : null;
    }

    ConnectorObject requireByUid(
            SqlConnection connection, Uid uid, boolean includeAllAttributes) {
        var object = findByUid(connection, uid, includeAllAttributes);
        if (object == null) {
            throw new UnknownUidException(uid, objectClass.objectClass());
        }
        return object;
    }

    Uid generatedUid(SqlAttributeMapping mapping, Object generatedKey,
                               Path<?> table, Map<Path<?>, Object> columnValues) {
        if (generatedKey == null) {
            throw new ConnectorException("Database did not return a generated UID");
        }
        if (mapping instanceof SqlAttributeMapping.SingleColumn singleColumn) {
            var connIdValue = singleColumn.singleValueFromAttribute(generatedKey);
            if (connIdValue == null) {
                throw new ConnectorException("Database returned a null generated UID");
            }
            return new Uid(connIdValue.toString());
        }
        if (mapping instanceof SqlAttributeMapping.MultiColumn multiColumn) {
            var uid = new StringBuilder(connIdPart(multiColumn.mainColumn(), generatedKey));
            for (var additionalColumn : multiColumn.additionalColumns()) {
                var path = additionalColumn.dslPath(table);
                if (!columnValues.containsKey(path)) {
                    throw new ConnectorException(
                            "Generated composite UID requires a value for column " + path);
                }
                uid.append(multiColumn.delimiter())
                        .append(connIdPart(additionalColumn, columnValues.get(path)));
            }
            return new Uid(uid.toString());
        }
        throw new ConnectorException("Unsupported UID mapping " + mapping.getClass().getName());
    }

    Object generatedKey(SQLInsertClause insert, RelationalPathBase<?> table, Path<?> path) {
        if (context.getSqlTemplates() instanceof OracleTemplates
                && table instanceof SqlSchemaBuilderImpl.DynamicRelationalPath dynamicPath) {
            // Oracle otherwise returns ROWID from RETURN_GENERATED_KEYS. Supplying the detected
            // primary-key column makes the driver return the generated identity value instead.
            dynamicPath.registerPrimaryKey(path);
        }
        return executeWithKey(insert, path);
    }

    void applyColumnValues(SQLInsertClause insert, Map<Path<?>, Object> columnValues) {
        columnValues.forEach((path, value) -> set(insert, path, value));
    }

    void applyColumnValues(SQLUpdateClause update, Map<Path<?>, Object> columnValues) {
        columnValues.forEach((path, value) -> set(update, path, value));
    }

    InvalidAttributeValueException invalid(String message) {
        return new InvalidAttributeValueException(message);
    }

    private String connIdPart(SqlAttributeMapping.SingleColumn column, Object sqlValue) {
        var value = column.singleValueFromAttribute(sqlValue);
        if (value == null) {
            throw new ConnectorException("Database returned a null UID component");
        }
        return value.toString();
    }

    private SqlAttributeDefinition requireAttribute(String name) {
        var definition = objectClass.attributeFromConnIdName(name);
        if (definition == null) {
            definition = objectClass.attributes().stream()
                    .filter(candidate -> candidate.connId().getName().equalsIgnoreCase(name))
                    .findFirst()
                    .orElse(null);
        }
        if (definition == null) {
            throw invalid("Unknown attribute " + name);
        }
        return definition;
    }

    private void addColumnValues(Map<Path<?>, Object> columnValues, SqlAttributeDefinition definition,
                                 Object value, RelationalPathBase<?> table) {
        for (var columnValue : definition.sql().columnValues(table, value)) {
            var path = columnValue.path();
            if (columnValues.containsKey(path)
                    && !Objects.deepEquals(columnValues.get(path), columnValue.value())) {
                throw invalid("Conflicting values for SQL column " + path);
            }
            columnValues.put(path, columnValue.value());
        }
    }

    /**
     * Maps a writable junction-link attribute value (WP 13777) onto the junction's FK column. The
     * value may be a reference identification (uid, else name), a plain scalar, or {@code null}.
     * The FK column of a detected junction is part of its PK, hence covered by the object class
     * UID mapping; a column outside the UID mapping falls back to its own column attribute.
     */
    private void addJunctionLinkColumnValue(Map<Path<?>, Object> columnValues,
            RelationalPathBase<?> table, String attributeName, String linkColumn, Object value) {
        var connIdValue = toReferenceValue(attributeName, value);
        if (connIdValue == null) {
            return;
        }
        var linkMapping = findColumnMapping(uidDefinition().sql(), linkColumn);
        if (linkMapping != null) {
            putColumnValue(columnValues, linkMapping.dslPath(table), linkMapping.toSqlValue(connIdValue),
                    linkColumn);
            return;
        }
        var fkDefinition = objectClass.attributeFromConnIdName(linkColumn);
        if (fkDefinition == null || fkDefinition.sql() == null) {
            throw invalid("Attribute " + attributeName
                    + " cannot be written: no SQL mapping for column " + linkColumn);
        }
        addColumnValues(columnValues, fkDefinition, connIdValue, table);
    }

    /** Finds the single-column mapping of {@code columnName} inside a (possibly composite) mapping. */
    private SqlAttributeMapping.SingleColumn findColumnMapping(SqlAttributeMapping mapping, String columnName) {
        if (mapping instanceof SqlAttributeMapping.MultiColumn multi) {
            if (multi.mainColumn().column().value().equalsIgnoreCase(columnName)) {
                return multi.mainColumn();
            }
            for (var additional : multi.additionalColumns()) {
                if (additional.column().value().equalsIgnoreCase(columnName)) {
                    return additional;
                }
            }
            return null;
        }
        if (mapping instanceof SqlAttributeMapping.SingleColumn single
                && single.column().value().equalsIgnoreCase(columnName)) {
            return single;
        }
        return null;
    }

    /** Extracts the identifying value (uid, else name) of a reference write value. */
    private Object toReferenceValue(String attributeName, Object value) {
        if (value instanceof ConnectorObjectReference reference) {
            var identification = reference.getValue();
            if (identification != null) {
                var uidAttribute = AttributeUtil.getUidAttribute(identification.getAttributes());
                if (uidAttribute != null && !uidAttribute.getValue().isEmpty()) {
                    return uidAttribute.getValue().getFirst();
                }
                for (var attribute : identification.getAttributes()) {
                    if (Name.NAME.equals(attribute.getName()) && !attribute.getValue().isEmpty()) {
                        return attribute.getValue().getFirst();
                    }
                }
            }
            throw invalid("Attribute " + attributeName
                    + " requires an identified reference (uid or name)");
        }
        return value;
    }

    /**
     * Puts a column value, reusing an existing entry for the same column (the UID/name mappings
     * share key columns with plain column attributes) and rejecting conflicting values exactly
     * like {@link #addColumnValues} does.
     */
    private void putColumnValue(Map<Path<?>, Object> columnValues, Path<?> path, Object value,
            String columnName) {
        var key = columnValues.keySet().stream()
                .filter(existing -> existing.getMetadata().getName().equalsIgnoreCase(
                        path.getMetadata().getName()))
                .findFirst()
                .orElse(path);
        if (columnValues.containsKey(key)
                && !Objects.deepEquals(columnValues.get(key), value)) {
            throw invalid("Conflicting values for SQL column " + columnName);
        }
        columnValues.put(key, value);
    }

    /**
     * Composes the UID string of a composite natural key (e.g. a detected rich junction table,
     * WP 13777) from individually supplied key-column values — the inverse of
     * {@link SqlAttributeMapping.MultiColumn#columnValues}. Returns {@code null} when any key
     * column lacks a value.
     */
    Uid synthesizedCompositeUid(SqlAttributeMapping.MultiColumn mapping,
            RelationalPathBase<?> table, Map<Path<?>, Object> columnValues) {
        var valuesByColumn = new TreeMap<String, Object>(String.CASE_INSENSITIVE_ORDER);
        columnValues.forEach((path, value) -> valuesByColumn.put(path.getMetadata().getName(), value));
        var uid = new StringBuilder();
        var main = mapping.mainColumn();
        var mainValue = valuesByColumn.get(main.column().value());
        if (mainValue == null) {
            return null;
        }
        uid.append(connIdPart(main, mainValue));
        for (var additional : mapping.additionalColumns()) {
            var value = valuesByColumn.get(additional.column().value());
            if (value == null) {
                return null;
            }
            uid.append(mapping.delimiter()).append(connIdPart(additional, value));
        }
        return new Uid(uid.toString());
    }

    private Object singleValue(String attributeName, List<Object> values) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        if (values.size() > 1) {
            throw invalid("SQL attribute " + attributeName + " must have at most one value");
        }
        return values.getFirst();
    }

    RuntimeException translate(String action, Throwable failure) {
        // The shared executor wraps checked JDBC failures in a plain ConnectorException.
        // Inspect those causes, but retain already classified ConnId exceptions.
        if (failure instanceof ConnectorException connectorException
                && failure.getClass() != ConnectorException.class) {
            return connectorException;
        }
        if (failure instanceof IllegalArgumentException illegalArgumentException) {
            return new InvalidAttributeValueException(
                    action + " failed: " + illegalArgumentException.getMessage(), illegalArgumentException);
        }

        var sqlException = findSqlException(failure);
        if (sqlException != null) {
            var sqlState = sqlException.getSQLState();
            var message = action + " failed: " + sqlException.getMessage();
            if (isDuplicate(sqlException)) {
                return new AlreadyExistsException(message, failure);
            }
            if (sqlState != null && (sqlState.startsWith("22") || sqlState.startsWith("23"))) {
                return new InvalidAttributeValueException(message, failure);
            }
            if (sqlState != null && sqlState.startsWith("08")) {
                return new ConnectionFailedException(message, failure);
            }
        }
        return failure instanceof ConnectorException connectorException ? connectorException
                : new ConnectorException(action + " failed: " + failure.getMessage(), failure);
    }

    private SQLException findSqlException(Throwable failure) {
        for (var current = failure; current != null; current = current.getCause()) {
            if (current instanceof SQLException sqlException) {
                return sqlException;
            }
        }
        return null;
    }

    static boolean isDuplicate(SQLException exception) {
        var sqlState = exception.getSQLState();
        var errorCode = exception.getErrorCode();

        if ("23505".equals(sqlState)) {
            return true;
        }
        if (errorCode == 1) {
            // Oracle ORA-00001 uses code 1 with the integrity-constraint SQL state.
            // SQLite also uses code 1, but for ordinary SQL errors and without this state.
            return "23000".equals(sqlState);
        }
        if (errorCode == 1062 || errorCode == 2601 || errorCode == 2627) {
            return true;
        }
        var sqliteException = exception.getClass().getName().startsWith("org.sqlite.");
        if (sqliteException && (errorCode == 1555 || errorCode == 2067)) {
            return true;
        }
        if (sqliteException && errorCode == 19) {
            // Xerial exposes SQLite's base constraint code, so distinguish duplicate
            // constraints from NOT NULL, CHECK, and foreign-key failures by subtype text.
            var message = Objects.toString(exception.getMessage(), "")
                    .toUpperCase(Locale.ROOT);
            return message.contains("SQLITE_CONSTRAINT_UNIQUE")
                    || message.contains("SQLITE_CONSTRAINT_PRIMARYKEY")
                    || message.contains("UNIQUE CONSTRAINT FAILED")
                    || message.contains("PRIMARY KEY CONSTRAINT FAILED");
        }
        return false;
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private static void set(SQLInsertClause insert, Path<?> path, Object value) {
        if (value == null) {
            insert.setNull((Path) path);
        } else {
            insert.set((Path) path, value);
        }
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private static void set(SQLUpdateClause update, Path<?> path, Object value) {
        if (value == null) {
            update.setNull((Path) path);
        } else {
            update.set((Path) path, value);
        }
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private static Object executeWithKey(SQLInsertClause insert, Path<?> path) {
        return insert.executeWithKey((Path) path);
    }
}
