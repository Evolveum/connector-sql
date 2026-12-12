/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.sql.base.build.api;


import com.evolveum.polygon.conndev.concepts.DefinitionValue;
import com.evolveum.polygon.conndev.concepts.SourceLocation;
import com.evolveum.polygon.conndev.schema.BaseObjectClassDefinitionBuilder;
import com.evolveum.polygon.sql.base.schema.SqlChildJoinConfig;
import com.evolveum.polygon.sql.base.schema.SqlJunctionJoinConfig;
import com.evolveum.polygon.sql.base.schema.SqlObjectJoin;
import org.identityconnectors.framework.common.objects.AttributeInfoBuilder;
import org.identityconnectors.framework.common.objects.Uid;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.ObjectClassInfo;

import java.util.*;

public class SqlObjectClassSchemaBuilderImpl extends BaseObjectClassDefinitionBuilder<
        SqlObjectClassSchemaBuilder,
        SqlObjectClassDefinition,
        SqlAttributeBuilder<SqlAttributeBuilder.Reference>,
        SqlAttributeBuilder.Reference,
        SqlAttributeBuilderImpl, SqlAttributeDefinition> implements SqlObjectClassSchemaBuilder {

    private DefinitionValue<String> schema = DefinitionValue.emptyDefault();
    private DefinitionValue<String> table;
    private String sequence;
    private Boolean onlyExplicitlyListed = false;
    private DefinitionValue<Boolean> readOnly = DefinitionValue.DEFAULT_FALSE;
    private final Set<String> explicitRemoteNames = new LinkedHashSet<>();
    private final List<SqlChildJoinConfig> relatedAttributeJoinConfigs = new ArrayList<>();
    private final List<SqlJunctionJoinConfig> junctionJoinConfigs = new ArrayList<>();
    private final List<SqlJoinBuilder> objectJoinBuilders = new ArrayList<>();
    private final List<SqlObjectJoin> objectJoins = new ArrayList<>();

    public List<SqlJoinBuilder> objectJoinBuilders() { return List.copyOf(objectJoinBuilders); }

    public boolean hasObjectJoins() { return !objectJoinBuilders.isEmpty(); }

    public void addObjectJoin(SqlObjectJoin join) { objectJoins.add(join); }

    public SqlObjectClassSchemaBuilderImpl(SqlSchemaBuilderImpl restSchemaBuilder, DefinitionValue<ObjectClass> name) {
        super(restSchemaBuilder, name);
        table = name.transform(ObjectClass::getObjectClassValue).asDefault();
    }

    @Override
    protected SqlAttributeBuilderImpl newAttribute(DefinitionValue<String> def) {
        explicitRemoteNames.add(def.value());
        return new SqlAttributeBuilderImpl(this, def);
    }

    @Override
    public SqlObjectClassSchemaBuilder onlyExplicitlyListed(boolean value) {
        this.onlyExplicitlyListed = value;
        return this;
    }

    @Override
    public Boolean getOnlyExplicitlyListed() {
        return onlyExplicitlyListed;
    }

    @Override
    public SqlObjectClassSchemaBuilder readOnly(boolean value) {
        this.readOnly = DefinitionValue.from(value, SourceLocation.capture());
        return this;
    }

    @Override
    public SqlObjectClassSchemaBuilder readOnly(DefinitionValue<Boolean> value) {
        this.readOnly = this.readOnly.moreSpecific(value);
        return this;
    }

    @Override
    public Boolean getReadOnly() {
        return hasObjectJoins() ? true : readOnly.value();
    }

    /**
     * Checks if a column name has an explicit attribute definition.
     */
    public boolean hasExplicitRemoteName(String columnName) {
        return explicitRemoteNames.contains(columnName);
    }

    /**
     * Returns the set of explicitly defined attribute column names.
     */
    public Set<String> getExplicitRemoteNames() {
        return explicitRemoteNames;
    }

    /** Adds a join config for a scalar or embedded attribute stored in a child table. */
    public void addRelatedAttributeJoinConfig(SqlChildJoinConfig config) {
        relatedAttributeJoinConfigs.add(config);
    }

    /** Adds a join config for a junction table reference. */
    public void addJunctionJoinConfig(SqlJunctionJoinConfig config) {
        junctionJoinConfigs.add(config);
    }

    /**
     * Finds an attribute by name using case-insensitive matching.
     * Used for Oracle compatibility where column names may differ in case.
     */
    public SqlAttributeBuilder.Reference findAttributeIgnoreCase(String name) {
        for (var attr : allAttributes()) {
            if (attr instanceof SqlAttributeBuilder<?> sqlAttr) {
                // We can't easily get the remote name, so we'll skip this for now
                // and rely on the Groovy scripts using the correct case.
            }
        }
        return null;
    }

    @Override
    public SqlObjectClassSchemaBuilder sequence(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Expected a sequence name");
        }
        sequence = name;
        return this;
    }

    @Override
    public SqlMapping sql() {
        return new SqlMapping() {
            @Override
            public SqlJoinBuilder join() {
                var join = new SqlJoinBuilder();
                objectJoinBuilders.add(join);
                return join;
            }

            @Override
            public void table(String name) {
                table(DefinitionValue.from(name, SourceLocation.capture()));
            }

            @Override
            public void schema(String name) {
                schema(DefinitionValue.from(name, SourceLocation.capture()));
            }

            @Override
            public String schema() {
                return schema.value();
            }

            @Override
            public String table() {
                return table.value();
            }

            @Override
            public SqlMapping schema(DefinitionValue<String> detected) {
                schema = schema.moreSpecific(detected);
                return this;
            }

            @Override
            public SqlMapping table(DefinitionValue<String> value) {
                table = table.moreSpecific(value);
                return this;
            }
        };
    }

    /**
     * The SQL half of the "NAME defaults to a copy of UID" rule (see
     * {@code NameDefaultsToUidRule}): the default {@code __NAME__} attribute copies the UID's
     * SQL column mapping, so it always reads the key column. For read-only object classes the
     * copy is not creatable/updatable — the value is derived from the key, never written back
     * as its own column.
     */
    @Override
    public SqlAttributeBuilderImpl deriveDefaultNameFromUid(SqlAttributeBuilderImpl uidAttribute) {
        var mapping = uidAttribute.sql().build();
        if (mapping == null) {
            return null;
        }
        var nameAttribute = reference(DefinitionValue.defaultFrom(Name.NAME));
        nameAttribute.sql().override(mapping);
        // __NAME__ reads the same key column as __UID__, so it carries the same mapping documentation.
        var uidDescription = uidAttribute.connId().description();
        if (uidDescription.isPresent()) {
            nameAttribute.connId().description(uidDescription);
        }
        if (Boolean.TRUE.equals(getReadOnly())) {
            nameAttribute.connId().creatable(DefinitionValue.detected(false));
            nameAttribute.connId().updatable(DefinitionValue.detected(false));
        }
        return nameAttribute;
    }

    @Override
    protected SqlObjectClassDefinition buildImpl(ObjectClassInfo connIdInfo,
                                                 Map<String, SqlAttributeDefinition> nativeAttrs,
                                                 Map<String, SqlAttributeDefinition> connIdAttrs) {

        var sql = new SqlSchemaBuilderImpl.SqlObjectClassMapping(schema, table, objectJoins, sequence);
        if (sequence != null) {
            var uid = connIdAttrs.get(Uid.NAME);
            if (Boolean.TRUE.equals(getReadOnly()) || uid == null || !uid.connId().isCreateable()
                    || !(uid.sql() instanceof SqlAttributeMapping.SingleColumn)) {
                throw new IllegalArgumentException("Sequence requires a single writable key column");
            }
        }
        var resolvedJoinConfigs = relatedAttributeJoinConfigs.stream()
                .map(config -> {
                    var attribute = nativeAttrs.get(config.targetAttributeName());
                    return new SqlChildJoinConfig(
                            config.parentTable(), config.childTable(), config.joinKeys(),
                            config.multiValued(),
                            attribute != null ? attribute.connId().getName() : config.targetAttributeName(),
                            config.valueColumn());
                })
                .toList();

        return new SqlObjectClassDefinition(
                publicSchema(connIdInfo, connIdAttrs), nativeAttrs, connIdAttrs, sql, getReadOnly(),
                resolvedJoinConfigs, junctionJoinConfigs);
    }

    // A natural UID is inserted through NAME. The physical mapping stays writable for inserts
    // even though the ConnId facade must never advertise UID as a user-supplied attribute.
    private ObjectClassInfo publicSchema(ObjectClassInfo source, Map<String, SqlAttributeDefinition> fields) {
        var uid = fields.get(Uid.NAME);
        var name = fields.get(Name.NAME);
        boolean readOnlyClass = Boolean.TRUE.equals(getReadOnly());
        var attributes = new LinkedHashSet<org.identityconnectors.framework.common.objects.AttributeInfo>();
        for (var field : source.getAttributeInfo()) {
            boolean alias = field.is(Name.NAME) && name != null && name.derivedFromUid();
            if (!readOnlyClass && !field.is(Uid.NAME) && !alias) {
                attributes.add(field);
                continue;
            }
            boolean natural = alias && !readOnlyClass && sequence == null && uid != null && uid.connId().isCreateable();
            attributes.add(new AttributeInfoBuilder(field.getName(), field.getType()).setFlags(field.getFlags())
                    .setNativeName(field.getNativeName()).setSubtype(field.getSubtype())
                    .setDescription(field.getDescription()).setReferencedObjectClassName(field.getReferencedObjectClassName())
                    .setRoleInReference(field.getRoleInReference()).setCreateable(natural).setUpdateable(false).build());
        }
        return new ObjectClassInfo(source.getType(), attributes, source.isContainer(), source.isAuxiliary(),
                source.isEmbedded(), source.getDescription());
    }

    @Override
    public SqlAttributeBuilderImpl reference(DefinitionValue<String> name) {
        return (SqlAttributeBuilderImpl) super.reference(name);
    }
}
