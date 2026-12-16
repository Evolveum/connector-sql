/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.sql.base.search;

import com.evolveum.polygon.conndev.api.ContextLookup;
import com.evolveum.polygon.conndev.build.api.AttributeResolverBuilder;
import com.evolveum.polygon.conndev.schema.BaseAttributeDefinition;
import com.evolveum.polygon.conndev.spi.AttributeResolver;
import com.evolveum.polygon.sql.base.SqlBaseContext;
import com.evolveum.polygon.sql.base.SqlTableAccess;
import com.evolveum.polygon.sql.base.schema.SqlJunctionJoinConfig;
import com.querydsl.core.types.Path;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.objects.AttributeBuilder;
import org.identityconnectors.framework.common.objects.ConnectorObjectBuilder;
import org.identityconnectors.framework.common.objects.ConnectorObjectReference;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.ObjectClass;

import java.util.*;

/** Resolves read-only object references stored in a junction table. */
public class SqlJunctionAttributeResolver implements AttributeResolver {

    private final SqlBaseContext sqlContext;
    private final SqlJunctionJoinConfig config;
    private final String attributeName;

    public SqlJunctionAttributeResolver(
            SqlBaseContext context, SqlJunctionJoinConfig config, String attributeName) {
        this.sqlContext = context;
        this.config = config;
        this.attributeName = attributeName;
    }

    @Override
    public Set<BaseAttributeDefinition> getSupportedAttributes() {
        return Set.of();
    }

    @Override
    public AttributeResolverBuilder.ResolutionType resolutionType() {
        return AttributeResolverBuilder.ResolutionType.BATCH;
    }

    @Override
    public void resolveSingle(ContextLookup context, ConnectorObjectBuilder builder) {
        resolve(context, Collections.singletonList(builder));
    }

    @Override
    public void resolve(ContextLookup context, Iterable<ConnectorObjectBuilder> builders) {
        if (sqlContext == null) {
            return;
        }

        var buildersByUid = SqlRelatedJoinResolverSupport.collectByUid(builders);
        if (buildersByUid.isEmpty()) {
            return;
        }

        try (var connection = sqlContext.getConnection()) {
            var parents = SqlRelatedJoinResolverSupport.indexParents(
                    sqlContext, connection, config.parentTable(),
                    config.parentJoinKeys(), buildersByUid);
            if (parents.isEmpty()) {
                return;
            }

            var junction = new SqlTableAccess(sqlContext, config.junctionTable(), "j");
            var parentCriteria = parents.keySet().stream()
                    .map(values -> SqlRelatedJoinResolverSupport.relatedCriteria(
                            config.parentJoinKeys(), values))
                    .toList();
            var selected = new LinkedHashSet<Path<?>>();
            config.parentJoinKeys().stream()
                    .map(key -> junction.columnPath(key.childColumn()))
                    .forEach(selected::add);
            config.targetJoinKeys().stream()
                    .map(key -> junction.columnPath(key.childColumn()))
                    .forEach(selected::add);

            var resolvedRows = new ArrayList<ResolvedJunctionRow>();
            var targetValues = new LinkedHashSet<SqlRelatedJoinResolverSupport.JoinValues>();
            var rows = connection.newQuery()
                    .select(selected.toArray(Path<?>[]::new))
                    .from(junction.path())
                    .where(junction.matchingAny(parentCriteria))
                    .fetch();
            for (var row : rows) {
                var parent = parents.get(SqlRelatedJoinResolverSupport.relatedValues(
                        junction, row, config.parentJoinKeys()));
                if (parent == null) {
                    continue;
                }
                var target = SqlRelatedJoinResolverSupport.relatedValues(
                        junction, row, config.targetJoinKeys());
                resolvedRows.add(new ResolvedJunctionRow(parent, target));
                targetValues.add(target);
            }

            var targetIds = SqlRelatedJoinResolverSupport.targetIdentifications(
                    sqlContext, connection, config.targetObjectClass(),
                    config.targetJoinKeys(), targetValues);
            applyResults(resolvedRows, targetIds);
        } catch (Exception e) {
            throw new ConnectorException(
                    "Failed to resolve junction attribute '" + attributeName
                            + "' from '" + config.junctionTable() + "'", e);
        }
    }

    private void applyResults(
            List<ResolvedJunctionRow> rows,
            Map<SqlRelatedJoinResolverSupport.JoinValues,
                    SqlRelatedJoinResolverSupport.TargetIdentification> targetIds) {
        // The reference's object class is the one mapped to the target table — the declared name
        // when the target table's object class was explicitly renamed, else the table name.
        var definition = SqlRelatedJoinResolverSupport.findObjectClass(
                sqlContext, config.targetObjectClass());
        var targetObjectClass = definition != null
                ? definition.name() : config.targetObjectClass();
        // The __NAME__ role of the target object class definition decides the name carried by the
        // identification: the default __NAME__ is a copy of the UID (derivedFromUid — the UID
        // value), an explicitly mapped one (schema customization, e.g. a Groovy/YAML override)
        // comes from its own column (resolved alongside the UID), and a target class without a
        // name attribute gets none.
        var nameDefinition = definition != null
                ? definition.attributeFromConnIdName(Name.NAME) : null;

        var references = new LinkedHashMap<ConnectorObjectBuilder, List<ConnectorObjectReference>>();
        for (var row : rows) {
            var target = targetIds.get(row.targetValues());
            if (target == null) {
                continue;
            }
            var targetBuilder = new ConnectorObjectBuilder();
            targetBuilder.setObjectClass(new ObjectClass(targetObjectClass));
            targetBuilder.setUid(target.uid());
            // Carry the name as well: midPoint's ConnId conversion skips the __UID__ attribute of
            // an identification fragment (it expects convertUid() to add it — but convertUid only
            // does that for full ConnectorObjects), so a reference identified by __UID__ alone
            // would arrive with no identifiers at all and fail post-processing ("No identifiers
            // in the shadow"). __NAME__ is converted as an ordinary attribute and is registered
            // as the secondary identifier.
            if (nameDefinition != null) {
                if (nameDefinition.derivedFromUid()) {
                    targetBuilder.setName(target.uid());
                } else if (target.name() != null) {
                    targetBuilder.setName(target.name());
                }
            }
            references.computeIfAbsent(row.parent(), ignored -> new ArrayList<>())
                    .add(new ConnectorObjectReference(targetBuilder.buildIdentification()));
        }
        for (var entry : references.entrySet()) {
            if (!entry.getValue().isEmpty()) {
                entry.getKey().addAttribute(AttributeBuilder.build(attributeName, entry.getValue()));
            }
        }
    }

    private record ResolvedJunctionRow(
            ConnectorObjectBuilder parent,
            SqlRelatedJoinResolverSupport.JoinValues targetValues) {
    }
}
