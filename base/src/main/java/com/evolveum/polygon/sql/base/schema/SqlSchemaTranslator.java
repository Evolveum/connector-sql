/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.sql.base.schema;

import com.evolveum.polygon.conndev.api.ContextLookup;
import com.evolveum.polygon.conndev.concepts.DefinitionValue;
import com.evolveum.polygon.conndev.schema.BaseSchema;
import com.evolveum.polygon.sql.base.build.api.*;
import com.evolveum.polygon.sql.base.groovy.impl.SqlObjectOperationBuilderImpl;
import com.evolveum.polygon.sql.base.schema.ChildTableRelationship.*;
import com.evolveum.polygon.sql.base.schema.strategy.*;
import com.evolveum.polygon.sql.base.schema.strategy.ChildTableRelationshipDetectionRule;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.ObjectClassInfo;
import org.identityconnectors.framework.common.objects.Uid;
import org.identityconnectors.framework.spi.Connector;

import java.util.*;
import java.util.stream.Collectors;

import static com.evolveum.polygon.conndev.concepts.DefinitionValue.detected;

/**
 * Translates JDBC-detected tables into the conndev {@link BaseSchema} using a unified
 * strategy-based approach. Detection strategies examine table and column metadata and produce a
 * {@code MappingAction} — see {@link SqlResourceMappingRule}/{@link SqlAttributeMappingRule}. A
 * rule whose action also affects operation handlers is re-evaluated later by
 * {@link #applyHandlerRulesFor}.
 *
 * <p>{@link #translate} only populates the builder and returns it unbuilt. The caller must call
 * {@link #applyRules()} and then {@code build()} itself, in that order.
 *
 * @see SqlResourceMappingRule
 * @see SqlAttributeMappingRule
 * @see SqlSchemaBuilderImpl
 */
public class SqlSchemaTranslator {

    private final SqlSchemaBuilderImpl builder;
    private final List<SqlTableInfo> tables;
    private final List<SqlResourceMappingRule> resourceRules = new ArrayList<>();
    private final List<SqlAttributeMappingRule> attributeRules = new ArrayList<>();

    private final Map<String, List<ChildTableRelationship>> relationshipMap = new LinkedHashMap<>();
    private final Set<String> embeddedChildTableNames = new LinkedHashSet<>();
    private final Set<String> simpleAttributeChildTableNames = new LinkedHashSet<>();
    private final Set<String> junctionTableNames = new LinkedHashSet<>();

    /** Object classes this translator correlated to a table (see {@link #translateTable}), kept
     * here rather than on the builder itself, since the correlation is this translator's concern. */
    private final Map<SqlObjectClassSchemaBuilderImpl, SqlTableInfo> correlatedTables = new LinkedHashMap<>();
    private final Map<SqlObjectClassSchemaBuilderImpl, Set<String>> explicitJoinedAttributes = new HashMap<>();

    private Class<? extends Connector> connectorClass;
    private ContextLookup contextLookup;

    public SqlSchemaTranslator(List<SqlTableInfo> tables) {
        this(null, tables);
    }

    public SqlSchemaTranslator(SqlSchemaBuilderImpl builder, List<SqlTableInfo> tables) {
        this.builder = builder == null
                ? new SqlSchemaBuilderImpl(placeholderConnectorClass(), null)
                : builder;
        this.tables = tables == null || tables.isEmpty() ? Collections.emptyList() : new ArrayList<>(tables);
        registerDefaultStrategies();
    }

    @SuppressWarnings("unchecked")
    private static Class<? extends Connector> placeholderConnectorClass() {
        return (Class<? extends Connector>) (Class<?>) Object.class;
    }

    private void registerDefaultStrategies() {
        // Column-level rules
        attributeRules.add(new NullableAttributesAreNotRequiredRule());
        attributeRules.add(new LargeTypesNotReturnedByDefaultRule());
        attributeRules.add(new PrimaryKeyIsNotUpdatableRule());
        attributeRules.add(new AutoIncrementColumnIsNotEditableRule());
        // Explicit columns filter (applied at end when builder flag is set)
        attributeRules.add(new ExplicitColumnsMappingRule(() -> this.builder));
        // Table-level rules
        resourceRules.add(new ViewsShouldBeReadOnlyRule());
        resourceRules.add(new SinglePrimaryKeyIsUidRule());
        resourceRules.add(new CompositePkUidMappingRule());
        resourceRules.add(new UniqueAttributeAsFallbackUidRule());
        // Child table relationship detection (requires pre-phase)
        resourceRules.add(new ChildTableRelationshipDetectionRule(this));
    }

    public SqlSchemaTranslator connector(Class<? extends Connector> connectorClass, ContextLookup contextLookup) {
        this.connectorClass = connectorClass;
        this.contextLookup = contextLookup;
        return this;
    }

    public SqlSchemaTranslator addResourceRule(SqlResourceMappingRule rule) {
        this.resourceRules.add(rule);
        return this;
    }

    public SqlSchemaTranslator addAttributeRule(SqlAttributeMappingRule rule) {
        this.attributeRules.add(rule);
        return this;
    }

    /**
     * Populates the underlying schema builder from the discovered tables — does not freeze it.
     * Callers must call {@link #applyRules()} and then {@code build()} themselves.
     *
     * @return the populated, not-yet-built schema builder
     */
    public SqlSchemaBuilderImpl translate(Collection<ObjectClassInfo> additionalObjectClasses) {
        additionalObjectClasses.forEach(builder::defineObjectClass);
        return translateInternal();
    }

    public List<ChildTableRelationship> getTableRelationships(String tableName) {
        var rels = relationshipMap.get(tableName);
        return rels != null ? rels : Collections.emptyList();
    }

    public Set<String> getEmbeddedChildTables() {
        return Collections.unmodifiableSet(embeddedChildTableNames);
    }

    public Set<String> getJunctionTables() {
        return Collections.unmodifiableSet(junctionTableNames);
    }

    private record ForeignKeyMeta(String childTable, String childColumn,
                                  String targetTable, String referencedColumn,
                                  boolean isConstraintBased) {}

    @Deprecated
    public SqlSchemaBuilderImpl translate(Class<? extends Connector> connectorClass, ContextLookup contextLookup) {
        this.connectorClass = connectorClass;
        this.contextLookup = contextLookup;
        return translateInternal();
    }

    @Deprecated
    public SqlSchemaTranslator addStrategy(AttributeDetectionStrategy strategy) {
        return this;
    }

    private SqlSchemaBuilderImpl translateInternal() {
        if (Boolean.TRUE.equals(builder.getOnlyExplicitlyListed())) {
            // Snapshot before discovery adds attributes to the builders' remote-name sets.
            for (var objectClass : builder.allObjectClassBuilders()) {
                if (objectClass.hasObjectJoins()) {
                    explicitJoinedAttributes.put(objectClass, Set.copyOf(objectClass.getExplicitRemoteNames()));
                }
            }
        }
        detectRelationships();
        for (SqlTableInfo table : tables) {
            translateTable(table);
        }
        return builder;
    }

    /**
     * Pre-phase: analyzes all tables for foreign key relationships and classifies
     * child tables as SINGLE_VALUE_EMBEDDED, MULTI_VALUE_EMBEDDED, JUNCTION_TABLE (pure link
     * tables), or rich junctions — junctions carrying their own attribute columns, which are
     * exported as object classes of their own and referenced from both sides (WP 13777).
     */
    private void detectRelationships() {
        // Build case-insensitive table name lookup
        Map<String, SqlTableInfo> tableLookup = new HashMap<>();
        for (SqlTableInfo table : tables) {
            tableLookup.put(table.getName().toUpperCase(), table);
        }

        // Collect all FK constraints and convention-based FKs
        List<ForeignKeyMeta> allFks = new ArrayList<>();

        for (SqlTableInfo childTable : tables) {
            var childName = childTable.getName();
            Set<String> fkTargetTables = new LinkedHashSet<>();
            Map<String, ForeignKeyMeta> fkColumns = new LinkedHashMap<>();

            for (SqlColumnMeta col : childTable.getColumns()) {
                // Constraint-based FK
                if (col.getReferencedTable() != null && col.getForeignKeyName() != null) {
                    var refTable = col.getReferencedTable();
                    fkTargetTables.add(refTable.toUpperCase());
                    fkColumns.putIfAbsent(col.getName().toUpperCase(),
                            new ForeignKeyMeta(childName, col.getName(), refTable, col.getReferencedColumn(), true));
                }
                // Convention-based FK: column ends with _id and a matching table exists
                if (col.getName().toLowerCase().endsWith("_id") && col.getReferencedTable() == null) {
                    var possibleTable = col.getName().substring(0, col.getName().length() - 3).toLowerCase();
                    if (tableLookup.containsKey(possibleTable.toUpperCase())) {
                        fkTargetTables.add(possibleTable.toUpperCase());
                        if (!fkColumns.containsKey(col.getName().toUpperCase())) {
                            fkColumns.put(col.getName().toUpperCase(),
                                    new ForeignKeyMeta(childName, col.getName(),
                                            possibleTable, "id", false));
                        }
                    }
                }
            }

            // Only process if this table has FK references
            if (!fkTargetTables.isEmpty()) {
                allFks.addAll(fkColumns.values());

                // Classify based on number of FK targets
                if (fkTargetTables.size() >= 2) {
                    // FKs to 2+ tables: check if PK columns = FK columns (true junction pattern)
                    Set<String> pkCols = childTable.getColumns().stream()
                            .filter(SqlColumnMeta::isPrimaryKey)
                            .map(c -> c.getName().toUpperCase())
                            .collect(HashSet::new, (s, c) -> s.add(c), Set::addAll);
                    Set<String> fkCols = fkColumns.keySet();
                    boolean fkColsArePk = fkCols.equals(pkCols);

                    if (fkColsArePk) {
                        // A junction whose PK is exactly its FK columns may still carry its own
                        // attribute columns (assignment status, timestamps, ...). Pure link tables
                        // keep the historical projection; junctions with data columns are entities
                        // and are exported as object classes of their own (WP 13777).
                        var nonFkColumns = childTable.getColumns().stream()
                                .filter(col -> !fkColumns.containsKey(col.getName().toUpperCase()))
                                .map(SqlColumnMeta::getName)
                                .toList();

                        if (nonFkColumns.isEmpty()) {
                            addPureJunctionRelationships(childName, fkColumns, fkTargetTables, tableLookup);
                        } else {
                            addRichJunctionRelationships(childName, fkColumns, fkTargetTables, tableLookup);
                        }
                    }
                    // Tables with 2+ FK targets but FK ≠ PK: no special treatment,
                    // handled like regular tables with multiple foreign key columns
                } else {
                    // Embedded relationship: FK to exactly 1 table
                    // Detect when FK columns are part of the PK:
                    //   - SINGLE_VALUE: PK == FK columns only (one-to-one)
                    //   - MULTI_VALUE_ATTRIBUTE: PK ⊃ FK  + all non-FK PK columns are value columns
                    //     → becomes a normal multivalue attribute (not EmbeddedObject)
                    //   - MULTI_VALUE_EMBEDDED: everything else (surrogate PK, etc.)
                    // Tables whose FK is NOT part of PK remain standalone
                    Set<String> pkCols = new HashSet<>();
                    Set<String> fkCols = new HashSet<>();
                    for (SqlColumnMeta col : childTable.getColumns()) {
                        if (col.isPrimaryKey()) {
                            pkCols.add(col.getName().toUpperCase());
                        }
                        if (fkColumns.containsKey(col.getName().toUpperCase())) {
                            fkCols.add(col.getName().toUpperCase());
                        }
                    }

                    // Detect as child table if FK columns are part of the PK
                    // (FK forms the "identity" linking to parent)
                    boolean fkIsPartOfPk = !fkCols.isEmpty() && !pkCols.isEmpty() && pkCols.containsAll(fkCols);

                    if (fkIsPartOfPk) {
                        var targetKey = fkTargetTables.iterator().next();
                        var targetTable = tableLookup.get(targetKey);
                        if (targetTable == null) {
                            continue;
                        }

                        // PK == FK only → one-to-one (single-valued)
                        boolean pkEqualsFkOnly = pkCols.equals(fkCols);

                        // Count ALL non-FK columns in the table (not just PK)
                        // FK + single value column → multi-value simple attribute
                        // FK + additional data columns → multi-value embedded objects
                        Set<String> nonFkCols = childTable.getColumns().stream()
                                .filter(col -> !fkColumns.containsKey(col.getName().toUpperCase()))
                                .map(col -> col.getName().toUpperCase())
                                .collect(Collectors.toCollection(LinkedHashSet::new));

                        // Build join keys from FK columns
                        List<JoinKey> joinKeys = new ArrayList<>();
                        boolean anyConvention = false;
                        for (var fk : fkColumns.values()) {
                            String parentCol = fk.referencedColumn() != null ? fk.referencedColumn() : "id";
                            joinKeys.add(new JoinKey(parentCol, fk.childColumn()));
                            anyConvention = anyConvention || !fk.isConstraintBased();
                        }
                        var parentName = targetTable.getName();

                        if (pkEqualsFkOnly) {
                            embeddedChildTableNames.add(childName.toUpperCase());
                            relationshipMap.computeIfAbsent(parentName, k -> new ArrayList<>())
                                    .add(new EmbeddedRelationship(
                                            parentName, childName,
                                            joinKeys, ChildTableType.SINGLE_VALUE_EMBEDDED, anyConvention));
                        } else if (nonFkCols.size() == 1) {
                            // FK + exactly one additional column → simple multivalue attribute
                            // Child table is NOT an embedded OC, just a scalar attribute on parent
                            simpleAttributeChildTableNames.add(childName.toUpperCase());
                            SqlColumnMeta valueCol = null;
                            for (SqlColumnMeta col : childTable.getColumns()) {
                                if (!fkColumns.containsKey(col.getName().toUpperCase())) {
                                    valueCol = col;
                                    break;
                                }
                            }
                            if (valueCol != null) {
                                relationshipMap.computeIfAbsent(parentName, k -> new ArrayList<>())
                                        .add(new SimpleAttributeRelationship(
                                                parentName, childName,
                                                joinKeys, valueCol,
                                                ChildTableType.MULTI_VALUE_ATTRIBUTE, anyConvention));
                            }
                        } else {
                            // FK + multiple additional columns → multi-value embedded objects
                            embeddedChildTableNames.add(childName.toUpperCase());
                            relationshipMap.computeIfAbsent(parentName, k -> new ArrayList<>())
                                    .add(new EmbeddedRelationship(
                                            parentName, childName,
                                            joinKeys, ChildTableType.MULTI_VALUE_EMBEDDED, anyConvention));
                        }
                    }
                }
            }
        }
    }

    /**
     * Pure junction (PK is exactly the FK columns, no attribute columns of its own): keeps the
     * historical projection — the junction table itself is not exported as an object class, both
     * parents get reference attributes pointing at each other through the link table.
     */
    private void addPureJunctionRelationships(String childName, Map<String, ForeignKeyMeta> fkColumns,
                                              Set<String> fkTargetTables, Map<String, SqlTableInfo> tableLookup) {
        // JUNCTION: FKs to 2+ tables AND FK columns are the PK
        // Tables with independent PK (like project_membership with separate 'id')
        // are NOT treated as junction tables
        junctionTableNames.add(childName.toUpperCase());

        // Find the target table info for each FK target
        for (String targetKey : fkTargetTables) {
            var junctionTableForTarget = tableLookup.get(targetKey);
            if (junctionTableForTarget == null) {
                continue;
            }

            // Collect the FKs between junction and other targets (parent side)
            for (String otherTarget : fkTargetTables) {
                if (otherTarget.equals(targetKey)) {
                    continue;
                }
                var otherTable = tableLookup.get(otherTarget);
                if (otherTable == null) {
                    continue;
                }

                // Parent → target reference through junction
                var parentKeys = keysToTarget(fkColumns, otherTarget);
                var targetKeys = keysToTarget(fkColumns, targetKey);

                if (!parentKeys.isEmpty() && !targetKeys.isEmpty()) {
                    var parentName = otherTable.getName();
                    relationshipMap.computeIfAbsent(parentName, k -> new ArrayList<>())
                            .add(new JunctionRelationship(
                                    parentName, childName,
                                    parentKeys, targetKeys,
                                    junctionTableForTarget.getName(),
                                    ChildTableType.JUNCTION_TABLE, false));
                }
            }
        }
    }

    /**
     * Rich junction (PK is exactly the FK columns, but the table carries attribute columns): a real
     * entity — exported as an object class of its own and referenced from both sides (WP 13777).
     * For every FK target emits:
     * <ul>
     *   <li>a navigation reference on the parent, named after the junction table, whose target keys
     *       are the junction's full PK (row-identifying), and</li>
     *   <li>a writable single-valued link reference from the junction object back to the parent —
     *       backed by the junction's own FK column on create/update.</li>
     * </ul>
     */
    private void addRichJunctionRelationships(String childName, Map<String, ForeignKeyMeta> fkColumns,
                                              Set<String> fkTargetTables, Map<String, SqlTableInfo> tableLookup) {
        // Every FK column is also a PK column here, so the full PK identifies junction rows.
        var junctionRowKeys = new ArrayList<JoinKey>();
        for (var fk : fkColumns.values()) {
            junctionRowKeys.add(new JoinKey(fk.childColumn(), fk.childColumn()));
        }

        for (String targetKey : fkTargetTables) {
            var targetTable = tableLookup.get(targetKey);
            if (targetTable == null) {
                continue;
            }
            var targetName = targetTable.getName();
            var targetKeys = keysToTarget(fkColumns, targetKey);
            if (targetKeys.isEmpty()) {
                continue;
            }

            // Parent → junction-object reference.
            relationshipMap.computeIfAbsent(targetName, k -> new ArrayList<>())
                    .add(new JunctionRelationship(
                            targetName, childName,
                            targetKeys, junctionRowKeys,
                            childName,
                            ChildTableType.JUNCTION_TABLE, false));

            // Junction object → parent link, managed through the junction object itself.
            relationshipMap.computeIfAbsent(childName, k -> new ArrayList<>())
                    .add(new JunctionRelationship(
                            childName, childName,
                            junctionRowKeys, targetKeys,
                            targetName,
                            ChildTableType.JUNCTION_TABLE, false));
        }
    }

    private static List<JoinKey> keysToTarget(Map<String, ForeignKeyMeta> fkColumns, String targetKey) {
        var keys = new ArrayList<JoinKey>();
        for (var fk : fkColumns.values()) {
            if (fk.targetTable().toUpperCase().equals(targetKey)) {
                var referencedColumn = fk.referencedColumn() != null ? fk.referencedColumn() : "id";
                keys.add(new JoinKey(referencedColumn, fk.childColumn()));
            }
        }
        return keys;
    }

    private void translateTable(SqlTableInfo table) {
        if (table == null || table.getColumns() == null || table.getColumns().isEmpty()) {
            return;
        }
        var explicitJoinedRoot = builder.allObjectClassBuilders().stream().anyMatch(objectClass ->
                objectClass.hasObjectJoins() && table.getName().equals(objectClass.sql().table())
                        && (objectClass.sql().schema() == null || objectClass.sql().schema().isBlank()
                        || objectClass.sql().schema().equals(table.getSchema())));
        // Explicit flat objects may use a table otherwise detected as a child/junction. Only
        // *pure* junction tables are projected away — rich junctions are exported (WP 13777).
        if (junctionTableNames.contains(table.getName().toUpperCase()) && !explicitJoinedRoot) {
            return;
        }
        if (simpleAttributeChildTableNames.contains(table.getName().toUpperCase()) && !explicitJoinedRoot) {
            return;
        }
        if (builder.getOnlyExplicitlyListed() != null && builder.getOnlyExplicitlyListed()
                && !hasCorrelatedBuilder(table)) {
            return;
        }

        // Phase 1: Correlate builder
        var objectClass = correlateBuilder(table);

        // Phase 2: Create attributes with core setup (identity only — rule evaluation and
        // application is deferred to #applyRules).
        for (SqlColumnMeta column : getIncludedColumns(table)) {
            var attribute = (SqlAttributeBuilderImpl) objectClass.attribute(column.getName());
            setupCoreAttribute(table, attribute, column);
        }

        // Defer rule dispatch to #applyRules — this table's metadata must still be reachable
        // then, since it may run long after this table is processed.
        correlatedTables.put(objectClass, table);
    }

    /**
     * Applies {@link #applyRulesFor} to every object class this translator correlated to a table
     * (see {@link #translateTable}). Must be called before {@code build()}.
     */
    public void applyRules() {
        for (var entry : correlatedTables.entrySet()) {
            applyRulesFor(entry.getValue(), entry.getKey());
            applyObjectJoins(entry.getValue(), entry.getKey());
        }
        for (var objectClass : builder.allObjectClassBuilders()) {
            if (objectClass.hasObjectJoins() && !correlatedTables.containsKey(objectClass)) {
                throw new IllegalArgumentException("Root table was not detected for joined object " + objectClass.objectClass().getObjectClassValue());
            }
        }
    }

    private void applyObjectJoins(SqlTableInfo root, SqlObjectClassSchemaBuilderImpl objectClass) {
        if (!objectClass.hasObjectJoins()) {
            return;
        }
        var usedNames = root.getColumns().stream().map(column -> column.getName().toLowerCase(Locale.ROOT))
                .collect(Collectors.toCollection(HashSet::new));
        var explicitNames = explicitJoinedAttributes.getOrDefault(objectClass, Set.of());
        int index = 0;
        for (var joinBuilder : objectClass.objectJoinBuilders()) {
            var join = joinBuilder.resolve(root, tables, ++index);
            objectClass.addObjectJoin(join);
            for (var column : join.table().getColumns()) {
                if (!joinBuilder.includes(column.getName())) {
                    continue;
                }
                var name = joinBuilder.attributeName(column.getName());
                if (!explicitNames.isEmpty() && !explicitNames.contains(name)) {
                    continue;
                }
                if (!usedNames.add(name.toLowerCase(Locale.ROOT))
                        || Uid.NAME.equalsIgnoreCase(name) || Name.NAME.equalsIgnoreCase(name)) {
                    throw new IllegalArgumentException("Duplicate/reserved joined attribute " + name);
                }
                var attribute = (SqlAttributeBuilderImpl) objectClass.attribute(name);
                if (Uid.NAME.equalsIgnoreCase(attribute.connId().name().value())) {
                    throw new IllegalArgumentException("Joined attributes cannot replace the root UID");
                }
                // The attribute's source table is the joined table, not the root one.
                setupCoreAttribute(join.table(), attribute, column);
                attribute.sql().sourceTable(join.path());
                // Only column rules apply: joined primary keys must never replace the root UID.
                var context = new SqlAttributeMappingRule.Context(join.table(), column);
                for (var rule : attributeRules) {
                    if (rule.checkIfApplicable(context, objectClass, attribute)) {
                        var action = rule.createAction(context);
                        if (action != null) {
                            action.applyToAttribute(attribute);
                        }
                    }
                }
                // A LEFT JOIN may have no matching row, even for NOT NULL physical columns.
                attribute.connId().required(false);
            }
        }
        var uid = objectClass.findAttributes(attribute -> Uid.NAME.equals(attribute.connId().name().value()))
                .stream().findFirst().orElseThrow(() -> new IllegalArgumentException(
                        "Joined object requires a root UID: " + objectClass.objectClass().getObjectClassValue()));
        if (((SqlAttributeBuilderImpl) uid).sql().build() == null) {
            throw new IllegalArgumentException("Joined object requires a mapped root UID: " + objectClass.objectClass().getObjectClassValue());
        }
        var connIdNames = new HashSet<String>();
        objectClass.findAttributes(attribute -> true).forEach(attribute -> {
            if (!connIdNames.add(attribute.connId().name().value().toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("Duplicate joined object attribute " + attribute.connId().name().value());
            }
            attribute.creatable(false);
            attribute.updatable(false);
        });
    }

    /**
     * Evaluates and applies this translator's rules against the given table. Handler effects are
     * not applied here — see {@link #applyHandlerRulesFor}.
     */
    public void applyRulesFor(SqlTableInfo table, SqlObjectClassSchemaBuilderImpl objectClass) {
        // Column-level strategies
        for (SqlColumnMeta column : getIncludedColumns(table)) {
            var attribute = (SqlAttributeBuilderImpl) objectClass.attribute(column.getName());
            var context = new SqlAttributeMappingRule.Context(table, column);
            for (SqlAttributeMappingRule rule : attributeRules) {
                if (rule.checkIfApplicable(context, objectClass, attribute)) {
                    var action = rule.createAction(context);
                    if (action != null) {
                        action.applyToAttribute(attribute);
                    }
                }
            }
        }

        // Table-level rules (UID renaming/composite PK handled by UID strategies)
        for (SqlResourceMappingRule rule : resourceRules) {
            if (rule.checkIfApplicable(table, objectClass, null)) {
                var action = rule.createAction(table);
                if (action != null) {
                    action.applyToSchema(objectClass);
                }
            }
        }
    }

    /**
     * Re-evaluates resource-level rules against the given object class's correlated table,
     * applying any handler effect to the given handler builder. Called once handlers exist.
     */
    public void applyHandlerRulesFor(SqlObjectClassSchemaBuilderImpl objectClass, SqlObjectOperationBuilderImpl handlerBuilder) {
        var table = correlatedTables.get(objectClass);
        if (table == null) {
            return;
        }
        for (SqlResourceMappingRule rule : resourceRules) {
            if (rule.checkIfApplicable(table, objectClass, null)) {
                var action = rule.createAction(table);
                if (action != null) {
                    action.applyToHandler(handlerBuilder);
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private SqlObjectClassSchemaBuilderImpl correlateBuilder(SqlTableInfo table) {
        var maybeClassName = detected(new ObjectClass(table.getName()));
        var objectClass = (SqlObjectClassSchemaBuilderImpl) builder.correlateObjectClass(
                o -> sqlMatches(o, table),
                maybeClassName,
                o -> o.sql().schema(detected(table.getSchema())).table(detected(table.getName()))
        );
        // Enrich existing explicit definitions as well as newly created ones. Declared values
        // retain precedence, while omitted schema/table values receive their JDBC metadata value.
        objectClass.sql()
                .schema(detected(table.getSchema()))
                .table(detected(table.getName()));
        // Document the detected table mapping on the object class; a description declared in a
        // connector script (DECLARED origin) keeps precedence over this detected one.
        objectClass.description(detected(SqlMappingDocumentation.objectClass(table)));
        return objectClass;
    }

    private void setupCoreAttribute(SqlTableInfo table, SqlAttributeBuilder.Reference attribute, SqlColumnMeta column) {
        var sql = attribute.sql();
        sql.column(detected(column.getName()));
        var mapping = column.getValueMapping();
        if (mapping != null) {
            attribute.connId().type(detected(mapping.connIdType()));
            sql.valueMapping(DefinitionValue.detected(mapping));
        } else {
            attribute.connId().type(String.class);
        }
        var nativeType = column.getTypeName();
        if (nativeType != null && !nativeType.isBlank()) {
            sql.nativeType(detected(nativeType));
        }
        if (column.getReferencedTable() != null && column.getForeignKeyName() != null) {
            attribute.subtype(column.getForeignKeyName());
        }
        // Document the detected column mapping (with native type) on the attribute; a description
        // declared in a connector script (DECLARED origin) keeps precedence over this detected one.
        attribute.connId().description(detected(SqlMappingDocumentation.attribute(table, column)));
    }

    private List<SqlColumnMeta> getIncludedColumns(SqlTableInfo table) {
        List<SqlColumnMeta> columns = new ArrayList<>(table.getColumns());
        if (Boolean.TRUE.equals(builder.getOnlyExplicitlyListed())) {
            columns = filterExplicitColumns(table);
        }
        return columns;
    }

    private List<SqlColumnMeta> filterExplicitColumns(SqlTableInfo table) {
        if (!hasExplicitAttribute(table)) {
            return table.getColumns();
        }
        return table.getColumns().stream()
                .filter(col -> isExplicitColumn(table, col.getName()))
                .toList();
    }

    private boolean hasExplicitAttribute(SqlTableInfo table) {
        for (SqlObjectClassSchemaBuilderImpl oc : builder.allObjectClassBuilders()) {
            if (sqlMatches(oc, table)) {
                return !oc.getExplicitRemoteNames().isEmpty();
            }
        }
        return false;
    }

    private boolean isExplicitColumn(SqlTableInfo table, String columnName) {
        for (SqlObjectClassSchemaBuilderImpl oc : builder.allObjectClassBuilders()) {
            if (sqlMatches(oc, table)) {
                return oc.hasExplicitRemoteName(columnName);
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private boolean hasCorrelatedBuilder(SqlTableInfo table) {
        List<SqlObjectClassSchemaBuilder> builders =
                (List<SqlObjectClassSchemaBuilder>) (List<?>) builder.allObjectClassBuilders();
        for (SqlObjectClassSchemaBuilder oc : builders) {
            if (sqlMatches(oc, table)) {
                return true;
            }
        }
        return false;
    }

    private boolean sqlMatches(SqlObjectClassSchemaBuilder oc, SqlTableInfo table) {
        var sqlSchema = oc.sql().schema();
        var sqlTable = oc.sql().table();
        if (sqlSchema == null) sqlSchema = "";
        if (sqlTable == null) sqlTable = "";
        // Exact table-name match: attribute names are merged case-sensitively, so correlating a
        // table whose name only matches the declared one up to case would duplicate attributes
        // on case-normalizing databases (e.g. H2, which uppercases unquoted identifiers).
        return (sqlSchema.isEmpty() || sqlSchema.equals(table.getSchema()))
                && sqlTable.equals(table.getName());
    }

    /**
     * Resolves the object class name that cross-references should use for the given table: the
     * name declared by the object class mapped to that table (see {@link #correlateBuilder}), or
     * the table name itself when no object class maps to it.
     *
     * <p>Relationship detection generates references <em>between</em> object classes, so those
     * must target the declared object class name, not the raw detected table name — otherwise a
     * renamed object class (e.g. {@code CrewMember} for table {@code crew_member}) leaves
     * references pointing at a class that no longer exists in the schema (WP 13580).
     *
     * <p>The table match is case-insensitive here (unlike correlation, see {@link #sqlMatches}):
     * the result is only used to pick a reference target name and falls back to the table name,
     * so it never affects which attributes land on which object class.
     */
    public String objectClassNameForTable(String tableName) {
        if (tableName == null) {
            return null;
        }
        var table = this.tables.stream()
                .filter(candidate -> tableName.equalsIgnoreCase(candidate.getName()))
                .findFirst()
                .orElse(null);
        for (var objectClass : builder.allObjectClassBuilders()) {
            var declaredSchema = objectClass.sql().schema();
            var declaredTable = objectClass.sql().table();
            var tableSchema = table != null ? table.getSchema() : null;
            var resolvedTableName = table != null ? table.getName() : tableName;
            var tableMatches = declaredTable != null && declaredTable.equalsIgnoreCase(resolvedTableName);
            var schemaMatches = declaredSchema == null || declaredSchema.isEmpty()
                    || declaredSchema.equals(tableSchema);
            if (tableMatches && schemaMatches) {
                var objectClassName = objectClass.name();
                if (objectClassName != null) {
                    return objectClassName;
                }
            }
        }
        return tableName;
    }
}
