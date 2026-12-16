/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.sql.base.schema.strategy;

import com.evolveum.polygon.conndev.api.ContextLookup;
import com.evolveum.polygon.sql.base.SqlBaseContext;
import com.evolveum.polygon.sql.base.build.api.SqlAttributeBuilder;
import com.evolveum.polygon.sql.base.build.api.SqlAttributeBuilderImpl;
import com.evolveum.polygon.sql.base.build.api.SqlObjectClassSchemaBuilder;
import com.evolveum.polygon.sql.base.build.api.SqlObjectClassSchemaBuilderImpl;
import com.evolveum.polygon.sql.base.groovy.impl.SqlObjectOperationBuilderImpl;
import com.evolveum.polygon.sql.base.schema.*;
import com.evolveum.polygon.sql.base.search.SqlJoinAttributeResolver;
import com.evolveum.polygon.sql.base.search.SqlJunctionAttributeResolver;
import org.identityconnectors.framework.common.objects.AttributeInfo;
import org.identityconnectors.framework.common.objects.ObjectClass;

import static com.evolveum.polygon.conndev.concepts.DefinitionValue.detected;

/**
 * Detection rule that processes child table relationships.
 * Applies to both parent tables (add embedded/reference attributes) and child tables (mark as embedded).
 */
public class ChildTableRelationshipDetectionRule implements SqlResourceMappingRule {

    private final SqlSchemaTranslator translator;

    public ChildTableRelationshipDetectionRule(SqlSchemaTranslator translator) {
        this.translator = translator;
    }

    @Override
    public boolean checkIfApplicable(SqlTableInfo table, SqlObjectClassSchemaBuilder objectClass, SqlAttributeBuilder<SqlAttributeBuilder.Reference> attribute) {
        // Explicit flat joins replace automatic embedded/reference projections for this object only.
        if (objectClass instanceof SqlObjectClassSchemaBuilderImpl sql && sql.hasObjectJoins()) {
            return false;
        }
        var tableName = table.getName();
        var rels = translator.getTableRelationships(tableName);
        boolean hasChildRels = rels.stream().anyMatch(r -> r.type().isEmbedded());
        boolean hasSimpleAttributeRels = rels.stream().anyMatch(r -> r.type().isSimpleAttribute());
        boolean isEmbeddedChild = translator.getEmbeddedChildTables().contains(tableName.toUpperCase());
        boolean hasJunctionRels = rels.stream().anyMatch(r -> r.type().isJunction());
        return hasChildRels || hasSimpleAttributeRels || isEmbeddedChild || hasJunctionRels;
    }

    /** Child tables are only ever marked embedded; everything else applies to parent tables. */
    private boolean isEmbeddedChild(SqlTableInfo table) {
        return translator.getEmbeddedChildTables().contains(table.getName().toUpperCase());
    }

    @Override
    public SqlMappingAction createAction(SqlTableInfo table) {
        return new SqlMappingAction() {
            @Override
            public void applyToSchema(SqlObjectClassSchemaBuilder objectClass) {
                if (isEmbeddedChild(table)) {
                    objectClass.embedded(detected(true));
                    return;
                }
                for (ChildTableRelationship rel : translator.getTableRelationships(table.getName())) {
                    if (rel.type().isEmbedded()) {
                        addEmbeddedAttribute(objectClass, rel);
                    } else if (rel.type().isSimpleAttribute()) {
                        addSimpleAttribute(objectClass, rel);
                    } else {
                        var jr = (ChildTableRelationship.JunctionRelationship) rel;
                        addReferenceAttribute(objectClass, jr);
                    }
                }
            }

            @Override
            public void applyToHandler(SqlObjectOperationBuilderImpl handlerBuilder) {
                if (isEmbeddedChild(table)) {
                    // Child tables themselves have no handler-level effect — they're resolved as
                    // attributes on the parent, which is where the resolvers below get registered.
                    return;
                }
                for (ChildTableRelationship rel : translator.getTableRelationships(table.getName())) {
                    if (rel.type().isEmbedded() || rel.type().isSimpleAttribute()) {
                        registerChildAttributeResolver(handlerBuilder, rel);
                    } else {
                        var jr = (ChildTableRelationship.JunctionRelationship) rel;
                        registerJunctionResolver(handlerBuilder, jr);
                    }
                }
            }
        };
    }

    private void addSimpleAttribute(SqlObjectClassSchemaBuilder objectClass,
                                    ChildTableRelationship rel) {
        var attrName = rel.childTable();
        var sar =
                (ChildTableRelationship.SimpleAttributeRelationship) rel;
        var attr = (SqlAttributeBuilderImpl) objectClass.attribute(attrName);
        // Use value column's type mapping for the attribute type
        var valueCol = sar.valueColumn();
        if (valueCol != null && valueCol.getValueMapping() != null) {
            attr.connId().type(detected(valueCol.getValueMapping().connIdType()));
        } else {
            attr.connId().type(String.class);
        }
        attr.connId().multiValued(detected(true));
        if (valueCol != null) {
            attr.connId().description(detected(SqlMappingDocumentation.childTableValueColumn(rel.childTable(), valueCol)));
        }
        ((SqlObjectClassSchemaBuilderImpl) objectClass).addRelatedAttributeJoinConfig(
                createSimpleAttributeJoinConfig(rel));
    }

    private void registerChildAttributeResolver(SqlObjectOperationBuilderImpl hBuilder,
                                                ChildTableRelationship rel) {
        // Use the final schema name, including any ConnId rename, for both reads and writes.
        var config = hBuilder.getObjectClass().relatedAttributeJoinConfigs().stream()
                .filter(candidate -> candidate.childTable().equalsIgnoreCase(rel.childTable()))
                .findFirst().orElseThrow();
        var searchBuilder = hBuilder.search();
        var contextLookup = resolveContextLookup(hBuilder);
        var resolver = new SqlJoinAttributeResolver(
                contextLookup != null ? (SqlBaseContext) contextLookup : null,
                config, config.targetAttributeName());
        searchBuilder.registerSqlResolver(resolver);
    }

    private void addEmbeddedAttribute(SqlObjectClassSchemaBuilder objectClass,
                                      ChildTableRelationship rel) {
        var attrName = rel.childTable();
        boolean multiValued = !rel.type().isSingleValue();
        var attr = (SqlAttributeBuilderImpl) objectClass.attribute(attrName);
        // The embedded object's object class is the one mapped to the child table — the declared
        // name when the child table's object class was explicitly renamed, else the table name.
        attr.complexType(detected(new ObjectClass(translator.objectClassNameForTable(rel.childTable()))));
        attr.connId().multiValued(detected(multiValued));
        attr.connId().description(detected(SqlMappingDocumentation.embeddedChildTable(rel.childTable())));
        ((SqlObjectClassSchemaBuilderImpl) objectClass).addRelatedAttributeJoinConfig(
                createSqlJoinConfig(rel));
    }

    private void addReferenceAttribute(SqlObjectClassSchemaBuilder objectClass,
                                       ChildTableRelationship.JunctionRelationship jr) {
        var targetTable = jr.targetTable();
        var ref = (SqlAttributeBuilderImpl) ((SqlObjectClassSchemaBuilderImpl) objectClass).reference(detected(targetTable));
        // The reference attribute keeps the target table name as its attribute name, but must
        // reference the object class mapped to that table — the declared name when the object
        // class was explicitly renamed (e.g. CrewMember for crew_member), else the table name
        // (WP 13580: a stale table-name reference broke midPoint's schema processing).
        ref.objectClass(translator.objectClassNameForTable(targetTable));
        // midPoint (ConnIdSchemaParser#determineParticipantRole) rejects reference attributes
        // without a role; the referring object class is the subject side of the detected link.
        ref.role(AttributeInfo.RoleInReference.SUBJECT);
        // A rich junction exported as its own object class (WP 13777) references its own parents
        // (parentTable == junctionTable): those links are managed writes — the assignment row is
        // created, updated and deleted through the junction object itself, backed by the FK
        // column. Every other detected reference stays a read-only navigation projection:
        // built-in writes currently support owned child rows, not links.
        var managedLink = jr.parentTable().equalsIgnoreCase(jr.junctionTable());
        ref.connId().multiValued(detected(!managedLink));
        ref.connId().creatable(detected(managedLink));
        ref.connId().updatable(detected(managedLink));
        ref.connId().description(detected(managedLink
                ? SqlMappingDocumentation.junctionLink(jr.junctionTable(), targetTable,
                        jr.targetJoinKeys().stream().map(ChildTableRelationship.JoinKey::childColumn).toList())
                : SqlMappingDocumentation.junctionReference(jr.junctionTable(), targetTable)));
        ((SqlObjectClassSchemaBuilderImpl) objectClass).addJunctionJoinConfig(createJunctionConfig(jr));
    }

    private void registerJunctionResolver(SqlObjectOperationBuilderImpl hBuilder,
                                          ChildTableRelationship.JunctionRelationship jr) {
        var config = createJunctionConfig(jr);
        var searchBuilder = hBuilder.search();
        var contextLookup = resolveContextLookup(hBuilder);
        var resolver = new SqlJunctionAttributeResolver(
                contextLookup != null ? (SqlBaseContext) contextLookup : null,
                config, jr.targetTable());
        searchBuilder.registerSqlResolver(resolver);
    }

    private ContextLookup resolveContextLookup(SqlObjectOperationBuilderImpl hBuilder) {
        return hBuilder.getContext();
    }

    private SqlChildJoinConfig createSqlJoinConfig(ChildTableRelationship rel) {
        return new SqlChildJoinConfig(
                rel.parentTable(), rel.childTable(), rel.joinKeys(),
                !rel.type().isSingleValue(), rel.childTable());
    }

    private SqlChildJoinConfig createSimpleAttributeJoinConfig(ChildTableRelationship rel) {
        var sar =
                (ChildTableRelationship.SimpleAttributeRelationship) rel;
        String valueCol = sar.valueColumn() != null ? sar.valueColumn().getName() : null;
        return new SqlChildJoinConfig(
                rel.parentTable(), rel.childTable(), rel.joinKeys(),
                true, rel.childTable(), valueCol);
    }

    private SqlJunctionJoinConfig createJunctionConfig(ChildTableRelationship.JunctionRelationship jr) {
        return new SqlJunctionJoinConfig(
                jr.parentTable(),
                jr.junctionTable(),
                jr.parentJoinKeys(),
                jr.targetJoinKeys(),
                jr.targetTable()
        );
    }
}
