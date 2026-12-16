/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.sql.base.schema;

import com.evolveum.polygon.sql.base.build.api.SqlAttributeBuilder;
import com.evolveum.polygon.sql.base.build.api.SqlObjectClassSchemaBuilder;
import com.evolveum.polygon.sql.base.build.api.SqlObjectClassSchemaBuilderImpl;
import org.identityconnectors.framework.common.objects.Uid;

import java.util.List;

import static com.evolveum.polygon.conndev.concepts.DefinitionValue.detected;

/**
 * Shared "found this column, make it the UID" logic used by the 4 UID-detection resource rules
 * ({@code SinglePrimaryKeyIsUidRule}, {@code ColumnsMatchingPatternAsUidRule},
 * {@code UniqueAttributeAsFallbackUidRule}, {@code CompositePkUidMappingRule}). Each rule's
 * {@code createAction} builds one of these (usually as a small record capturing the detected
 * column(s)) and returns it directly.
 *
 * <p>For <b>composite</b> keys the UID is an attribute of its own, <b>separate from the native
 * column attributes</b>: the key columns keep their own attributes (e.g. {@code crew_member_id}
 * stays visible as a regular attribute), while {@code __UID__} becomes an independent derived
 * attribute mapped to the (composite) key columns. An earlier version renamed the first key
 * column's attribute to {@code __UID__} in place for every table — which hid that column from
 * the schema (asymmetrically, for composite keys: only the first key column disappeared, the
 * additional ones stayed), so the junction objects of WP 13777 lost their
 * {@code crew_member_id} attribute while midPoint could not resolve the relationship
 * references through the native column values. Single-column keys keep the historical in-place
 * rename (see {@link #applyToSchema}).</p>
 */
public interface UidDetectionAction extends SqlMappingAction {

    /** The column this action identifies as the UID (or the primary composite-PK column). */
    SqlColumnMeta column();

    /**
     * Ensures the object class has a {@code __UID__} attribute mapped to {@link #column()}:
     * <ul>
     *   <li><b>Composite key(s)</b> ({@link #getAdditionalPkColumns()} non-empty): a dedicated
     *       {@code __UID__} attribute is created, mapped to the (composite) key column(s) — the
     *       key columns keep their own native attributes (the old in-place rename hid the first
     *       key column from the schema, asymmetrically leaving the additional ones visible;
     *       see WP 13777 follow-up). An attribute already named {@code __UID__} (e.g. declared
     *       by a connector script) keeps precedence and is completed with the additional columns.</li>
     *   <li><b>Single column</b>: the historical behavior is kept — the key column's attribute
     *       is renamed to {@code __UID__} in place (the column stays mapped, only its ConnId
     *       name changes). Every deployed SQL template and the midPoint schema conventions
     *       were built around this; changing it is a separate design decision.</li>
     * </ul>
     */
    @Override
    default void applyToSchema(SqlObjectClassSchemaBuilder objectClass) {
        var uidColumn = column();
        var additionalPks = getAdditionalPkColumns();

        if (additionalPks.isEmpty()) {
            // Single-column UID: rename the key column's attribute in place (historical behavior).
            var maybeAttribute = objectClass.findAttributes(attr -> attr.sql().column().isPresent()
                    && attr.sql().column().value().equals(uidColumn.getName()));
            SqlAttributeBuilder<SqlAttributeBuilder.Reference> attribute = maybeAttribute.isEmpty()
                    ? objectClass.reference(uidColumn.getName())
                    : maybeAttribute.iterator().next();
            attribute.connId().name(Uid.NAME);
            return;
        }

        // Composite key: dedicated __UID__ attribute, key columns stay visible as native attributes.
        var existingUid = objectClass.findAttributes(
                        attr -> Uid.NAME.equals(attr.connId().name().value())).stream()
                .findFirst().orElse(null);
        var attribute = existingUid != null ? existingUid : newUidAttribute(objectClass, uidColumn);

        applyCompositePk(attribute, additionalPks);
        // The description names only the main key column for the column attribute — the UID
        // gets one covering the whole composite key (a declared description keeps precedence).
        attribute.connId().description(detected(
                SqlMappingDocumentation.compositeKey(objectClass.sql().table(), uidColumn, additionalPks)));
    }

    /**
     * Creates the dedicated {@code __UID__} attribute, mapped to the key column exactly like a
     * column attribute would be (value mapping, ConnId type, native type, FK subtype and the
     * mapping documentation) — see the column setup in {@code SqlSchemaTranslator}. The key
     * column's own attribute (created during column setup) is not touched.
     */
    default SqlAttributeBuilder<SqlAttributeBuilder.Reference> newUidAttribute(
            SqlObjectClassSchemaBuilder objectClass, SqlColumnMeta uidColumn) {
        var attribute = (SqlAttributeBuilder.Reference) objectClass.attribute(Uid.NAME);
        var sql = attribute.sql();
        sql.column(detected(uidColumn.getName()));
        var mapping = uidColumn.getValueMapping();
        if (mapping != null) {
            attribute.connId().type(detected(mapping.connIdType()));
            sql.valueMapping(detected(mapping));
        } else {
            attribute.connId().type(detected(String.class));
        }
        var nativeType = uidColumn.getTypeName();
        if (nativeType != null && !nativeType.isBlank()) {
            sql.nativeType(detected(nativeType));
        }
        // Key-column editability rules mirrored from the column-level rules (the column
        // attributes went through them during column setup; the derived UID missed them):
        // auto-increment keys are generated by the DB and can never be written; key columns
        // are not updatable after creation.
        if (uidColumn.isAutoIncrement()) {
            attribute.connId().creatable(detected(false));
            attribute.connId().updatable(detected(false));
        } else {
            attribute.connId().updatable(detected(false));
        }
        if (uidColumn.getReferencedTable() != null && uidColumn.getForeignKeyName() != null) {
            attribute.subtype(uidColumn.getForeignKeyName());
        }
        // The synthesized __UID__ name is not a native column definition — it must not count as
        // an explicit attribute definition (which would flip the onlyExplicitlyListed filtering
        // for this object class). attribute()/reference() registration adds it; undo that.
        if (objectClass instanceof SqlObjectClassSchemaBuilderImpl impl) {
            impl.getExplicitRemoteNames().remove(Uid.NAME);
        }
        // No mapping documentation here: the key column's own attribute carries the column
        // documentation (it is no longer the UID), and the caller sets a composite-key
        // description on the UID.
        return attribute;
    }

    /**
     * Returns additional PK columns for composite UID mappings.
     * Empty list if this is a single-column UID.
     */
    default List<SqlColumnMeta> getAdditionalPkColumns() {
        return List.of();
    }

    default void applyCompositePk(SqlAttributeBuilder<SqlAttributeBuilder.Reference> uidAttr,
                                  List<SqlColumnMeta> additionalPks) {
        if (additionalPks.isEmpty()) {
            return;
        }
        var sqlMapping = uidAttr.sql();
        for (SqlColumnMeta pk : additionalPks) {
            if (pk.getValueMapping() != null) {
                sqlMapping.additionalColumns().column(pk.getName(), pk.getValueMapping());
            }
        }
    }

    /** A UID detected from a single column, with no additional composite-PK columns. */
    record SingleColumnUidAction(SqlColumnMeta column) implements UidDetectionAction {
    }
}
