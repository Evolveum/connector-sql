/* SPDX-License-Identifier: EUPL-1.2 */
package com.evolveum.polygon.sql.base.catalog;

import com.evolveum.polygon.conndev.concepts.SourceLocation;
import com.evolveum.polygon.conndev.spi.ObjectCreateOperation;
import com.evolveum.polygon.conndev.spi.ObjectDeleteOperation;
import com.evolveum.polygon.conndev.spi.ObjectSearchOperation;
import com.evolveum.polygon.conndev.spi.ObjectUpdateOperation;
import com.evolveum.polygon.conndev.yaml.decl.DeclYamlValueParser;
import com.evolveum.polygon.conndev.yaml.decl.LocatedNode;
import com.evolveum.polygon.sql.base.groovy.impl.SqlObjectOperationBuilderImpl;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.Uid;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * An explicitly bound catalog uses one pooled connection per operation. In particular,
 * preflight and readback use the same lease as the write, even with pool size one.
 * Unspecified write operations are disabled, never inferred from a table mapping.
 */
public record CatalogPlan(Map<String, Object> search, Map<String, Object> statements,
                          Map<String, Object> mutations, Map<String, Object> failureCodes) {

    public interface Mutations extends ObjectCreateOperation, ObjectUpdateOperation, ObjectDeleteOperation {}

    public CatalogPlan {
        var columns = block(search, "columns");
        var queries = block(search, "queries");
        if (queries.containsKey("select")) {
            queries = prepareQueries(queries);
            search = new LinkedHashMap<>(search);
            search.put("queries", queries);
        }
        if (!columns.keySet().containsAll(Set.of(Uid.NAME, Name.NAME))) {
            throw new IllegalArgumentException("Catalog columns must map UID and NAME");
        }
        for (String key : List.of("list", "uid", "name")) {
            if (!(queries.get(key) instanceof String sql) || sql.isBlank()) {
                throw new IllegalArgumentException("Missing catalog query " + key);
            }
        }
        if (search.containsKey("nameQualifierColumn") != queries.containsKey("qualifiedName")) {
            throw new IllegalArgumentException("Declare nameQualifierColumn and the qualifiedName query together");
        }
        var sequences = block(mutations, "sequences");
        if (!Set.of("create", "update", "delete").containsAll(sequences.keySet())
                || statements.isEmpty() != sequences.isEmpty() || mutations.isEmpty() != sequences.isEmpty()) {
            throw new IllegalArgumentException("Declare statements and matching create, update or delete sequences");
        }
        if (sequences.containsKey("create") && block(mutations, "createdUid").isEmpty()) {
            throw new IllegalArgumentException("Catalog create requires a UID lookup");
        }
        sequences.forEach((operation, steps) -> {
            if (!(steps instanceof List<?> list) || list.isEmpty()) {
                throw new IllegalArgumentException("Missing sequence steps for " + operation);
            }
            for (var step : list) {
                if (!(step instanceof Map<?, ?> entry) || !(entry.get("statement") instanceof String name)
                        || !(statements.get(name) instanceof Map<?, ?> statement)
                        || !(statement.get("sql") instanceof String sql) || sql.isBlank()) {
                    throw new IllegalArgumentException("Invalid statement reference for " + operation);
                }
            }
        });
    }

    /** Assemble static SQL once. The search engine binds all request values on a PreparedStatement. */
    private static Map<String, Object> prepareQueries(Map<String, Object> queries) {
        var where = block(queries, "where");
        if (!queries.keySet().equals(Set.of("select", "where", "page"))
                || !where.keySet().containsAll(Set.of("uid", "name"))
                || !Set.of("uid", "name", "qualifiedName").containsAll(where.keySet())) {
            throw new IllegalArgumentException("Use one shared select, where predicates and page clause");
        }
        String select = fragment(queries, "select", 0);
        String page = fragment(queries, "page", 2);
        if (!select.matches("(?is)SELECT\\b.*") || !page.matches("(?is)ORDER\\s+BY\\b.*")) {
            throw new IllegalArgumentException("Shared catalog queries require a SELECT and an ordered page");
        }
        Map<String, Object> prepared = new LinkedHashMap<>();
        prepared.put("list", select + " " + page);
        for (String key : where.keySet()) {
            String predicate = fragment(where, key, key.equals("qualifiedName") ? 2 : 1);
            prepared.put(key, select + " WHERE " + predicate + " " + page);
        }
        return Map.copyOf(prepared);
    }

    private static String fragment(Map<String, Object> fields, String key, int parameters) {
        if (!(fields.get(key) instanceof String sql) || sql.isBlank() || sql.contains("${")
                || sql.contains(";") || sql.contains("--") || sql.contains("/*")
                || sql.chars().filter(c -> c == '?').count() != parameters) {
            throw new IllegalArgumentException("Invalid SQL fragment or parameter count for catalog " + key);
        }
        return sql.strip();
    }

    public void bind(SqlObjectOperationBuilderImpl builder) {
        var context = builder.getContext();
        var definition = builder.getObjectClass();
        CatalogEngine engine = CatalogEngine.load(context.configuration().groovyContext());
        var handlers = engine.prepare(context, definition.name(), this);
        builder.disableCreate().disableUpdate().disableDelete();
        builder.register(ObjectSearchOperation.class, handlers.search());
        if (mutations.isEmpty()) {
            return;
        }
        if (Boolean.TRUE.equals(definition.getReadOnly())) {
            throw new IllegalArgumentException("Read-only catalog must not declare mutations");
        }
        Mutations writes = handlers.writes();
        var sequences = block(mutations, "sequences");
        if (sequences.containsKey("create")) {
            builder.register(ObjectCreateOperation.class, writes);
        }
        if (sequences.containsKey("update")) {
            builder.register(ObjectUpdateOperation.class, writes);
        }
        if (sequences.containsKey("delete")) {
            builder.register(ObjectDeleteOperation.class, writes);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> block(Map<?, ?> source, String name) {
        if (!source.containsKey(name)) {
            return Map.of();
        }
        if (!(source.get(name) instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Expected mapping for " + name);
        }
        return (Map<String, Object>) map;
    }

    public static final class Parser implements DeclYamlValueParser {
        @Override
        public CatalogPlan coerce(LocatedNode value, SourceLocation location, Class<?> targetType) {
            if (!(value.toJavaValue() instanceof Map<?, ?> fields)
                    || !Set.of("search", "statements", "mutations", "failureCodes").containsAll(fields.keySet())) {
                throw new IllegalArgumentException("Invalid catalog declaration at " + location);
            }
            return new CatalogPlan(block(fields, "search"), block(fields, "statements"),
                    block(fields, "mutations"), block(fields, "failureCodes"));
        }
    }
}
