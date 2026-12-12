/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.sql.base.build.api;

import com.evolveum.polygon.conndev.annotations.Script;
import com.evolveum.polygon.conndev.annotations.Yaml;
import com.evolveum.polygon.conndev.build.api.ObjectClassSchemaBuilder;
import com.evolveum.polygon.conndev.concepts.DefinitionValue;
import com.evolveum.polygon.conndev.concepts.GroovyClosures;
import com.evolveum.polygon.conndev.concepts.SourceLocation;
import groovy.lang.Closure;
import groovy.lang.DelegatesTo;

/**
 * Schema builder for a SQL object class, extended from the ConnId object class schema builder.
 *
 * <p>Provides SQL-specific mapping (table, schema) and attribute-level SQL metadata through
 * the nested {@link SqlMapping} interface.
 *
 * @see SqlObjectClassSchemaBuilderImpl
 * @see SqlAttributeBuilder
 */
public interface SqlObjectClassSchemaBuilder extends ObjectClassSchemaBuilder<SqlObjectClassSchemaBuilder, SqlAttributeBuilder<SqlAttributeBuilder.Reference>, SqlAttributeBuilder.Reference> {

    /**
     * Returns the SQL mapping for this object class.
     */
    @Yaml.Sub
    SqlMapping sql();

    /** Database sequence used to allocate a single-column primary key at insert time. */
    @Yaml.Key
    SqlObjectClassSchemaBuilder sequence(String name);

    /**
     * Sets SQL mapping using a Groovy closure.
     */
    default SqlMapping sql(@Script.Initialization
                                     @DelegatesTo(value = SqlMapping.class, strategy = Closure.DELEGATE_ONLY)
                                     Closure<?> closure) {
        return GroovyClosures.callAndReturnDelegate(closure, sql());
    }

    @Override
    default SqlAttributeBuilder<SqlAttributeBuilder.Reference> attribute(String name,
                               @Script.Initialization
                               @DelegatesTo(value = SqlAttributeBuilder.class, strategy = Closure.DELEGATE_ONLY)
                               Closure<?> closure) {
        return GroovyClosures.callAndReturnDelegate(closure, attribute(name));
    }

    /**
     * Sets whether only explicitly defined attributes should be detected.
     * When true, JDBC detection will only include columns that have an explicit
     * Groovy-defined attribute.
     * Default is {@code false}.
     *
     * @param value whether to only include explicitly listed attributes
     * @return this builder for chaining
     */
    @Yaml.Key
    SqlObjectClassSchemaBuilder onlyExplicitlyListed(boolean value);

    /**
     * Returns the current value of the onlyExplicitlyListed flag.
     *
     * @return the flag value
     */
    Boolean getOnlyExplicitlyListed();

    /**
     * Sets read-only flag. When true, the object class will have
     * {@code Creatable=false}, {@code Updatable=false}, {@code Removable=false}
     * in the ConnId schema. Used for SQL views — these are read-only and should
     * not support Create, Update, Delete operations. Sync and Search are still supported.
     *
     * @param value whether this object class is read-only
     * @return this builder for chaining
     */
    @Yaml.Key
    SqlObjectClassSchemaBuilder readOnly(boolean value);

    /**
     * Sets the read-only flag, merging with any existing value via
     * {@link DefinitionValue#moreSpecific(DefinitionValue)} — a more specific origin (e.g. an
     * explicit Groovy declaration) takes precedence over a merely detected one.
     *
     * @param value the read-only flag with metadata
     * @return this builder for chaining
     */
    SqlObjectClassSchemaBuilder readOnly(DefinitionValue<Boolean> value);

    /**
     * Returns the current value of the readOnly flag.
     *
     * @return the flag value, or {@code false} if not explicitly set
     */
    Boolean getReadOnly();

    /**
     * Convenience method to set the SQL table name.
     *
     * @param table the SQL table name
     * @return this SqlMapping for chaining
     */
    default SqlMapping table(String table) {
        return sql().table(DefinitionValue.from(table, SourceLocation.capture()));
    }

    /**
     * Convenience method to set the SQL schema name.
     *
     * @param schema the SQL schema name
     * @return this SqlMapping for chaining
     */
    default SqlMapping schema(String schema) {
        return sql().schema(DefinitionValue.from(schema, SourceLocation.capture()));
    }

    /**
     * Sets the locator (SQL table name) for this object class.
     * Used by auto-discovery to map the SQL table to this ConnId object class.
     *
     * @param table the SQL table name
     * @return this builder for chaining
     */
    default SqlObjectClassSchemaBuilder locator(String table) {
        sql().table(DefinitionValue.from(table, SourceLocation.capture()));
        return this;
    }

    /**
     * Sets the namespace (SQL schema name) for this object class.
     * Used by auto-discovery to provide SQL schema context.
     *
     * @param schema the SQL schema name
     * @return this builder for chaining
     */
    default SqlObjectClassSchemaBuilder namespace(String schema) {
        sql().schema(DefinitionValue.from(schema, SourceLocation.capture()));
        return this;
    }

    /**
     * SQL mapping interface for object classes.
     * Maps ConnId object classes to SQL tables.
     */
    interface SqlMapping {

        /** Adds a read-only LEFT JOIN exposing prefixed, flat attributes on this object class. */
        SqlJoinBuilder join();

        default SqlJoinBuilder join(@Script.Initialization
                @DelegatesTo(value = SqlJoinBuilder.class, strategy = Closure.DELEGATE_ONLY) Closure<?> closure) {
            return GroovyClosures.callAndReturnDelegate(closure, join());
        }

        /** Sets the SQL table name (String version). */
        @Yaml.Key
        void table(String table);

        /** Sets the SQL schema name (String version). */
        @Yaml.Key
        void schema(String schema);

        /** Returns the SQL schema name (empty string if not set). */
        String schema();

        /** Returns the SQL table name. */
        String table();

        /** Sets the SQL schema name. */
        SqlMapping schema(DefinitionValue<String> detected);

        /** Sets the SQL table name. */
        SqlMapping table(DefinitionValue<String> table);

    }

}
