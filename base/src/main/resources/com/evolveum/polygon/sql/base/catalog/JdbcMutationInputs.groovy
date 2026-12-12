/* SPDX-License-Identifier: EUPL-1.2 */
package com.evolveum.polygon.sql.base.catalog

import org.identityconnectors.common.security.GuardedString
import org.identityconnectors.framework.common.exceptions.InvalidAttributeValueException
import org.identityconnectors.framework.common.objects.Attribute
import org.identityconnectors.framework.common.objects.AttributeDelta

/** Preflights a complete ConnId mutation using the declared native SQL attribute schema. */
final class JdbcMutationInputs {
    private static final Map<String,Class> TYPES = [
        String:String, GuardedString:GuardedString, Boolean:Boolean, Integer:Integer,
        Long:Long, BigInteger:BigInteger, Float:Float, Double:Double, BigDecimal:BigDecimal]
    private final Map declaration

    JdbcMutationInputs(Map declaration) { this.declaration = declaration }

    Map<String,List> create(Set<Attribute> attributes) {
        Map result = [:]
        attributes.each { attribute ->
            String name = attribute.name
            Map field = writable(result,name,'create')
            List values = attribute.value ?: []
            validate(field,name,values)
            result[name] = values
        }
        declaration.fields.each { name, field ->
            if (field.create && field.required && !result[name]) {
                throw new InvalidAttributeValueException('Required attribute is missing: ' + name)
            }
        }
        result
    }

    Map<String,AttributeDelta> update(Set<AttributeDelta> changes) {
        Map result = [:]
        changes.each { change ->
            String name = change.name
            Map field = writable(result,name,'update')
            if (field.many != true && (change.valuesToReplace == null || change.valuesToAdd || change.valuesToRemove)) {
                throw new InvalidAttributeValueException('Scalar attributes require replacement: ' + name)
            }
            if (change.valuesToReplace != null && (change.valuesToAdd || change.valuesToRemove)) {
                throw new InvalidAttributeValueException('Cannot combine replacement with add or remove')
            }
            [change.valuesToReplace,change.valuesToAdd,change.valuesToRemove].findAll { it != null }.each {
                validate(field,name,it)
            }
            result[name] = change
        }
        declaration.updateRequires.each { name, dependency ->
            if (result.containsKey(name) && !result.containsKey(dependency)) {
                throw new InvalidAttributeValueException(name + ' requires ' + dependency)
            }
        }
        result
    }

    Map arguments(Map values) {
        Map result = [:]
        declaration.arguments.each { name, binding ->
            if (values.containsKey(binding.attribute)) {
                List supplied = values[binding.attribute]
                result[name] = supplied ? supplied.first() : null
            } else if (binding.containsKey('default')) {
                result[name] = binding.default
            }
        }
        result
    }

    Object referenceId(String attribute, String value) {
        declaration.fields[attribute]?.encoding == 'int64' ? parseId(value) : value
    }

    private Map writable(Map result, String name, String operation) {
        Map field = declaration.fields[name]
        if (!field?.get(operation) || result.containsKey(name)) {
            throw new InvalidAttributeValueException('Unexpected or duplicate writable attribute: ' + name)
        }
        field
    }

    private static void validate(Map field, String name, List values) {
        Class type = TYPES[field.type]
        if (type == null || values.any { !type.isInstance(it) } || field.many != true && values.size() > 1) {
            throw new InvalidAttributeValueException('Invalid value type or cardinality: ' + name)
        }
        if (!values && field.clearable != true) {
            throw new InvalidAttributeValueException('Attribute cannot be cleared: ' + name)
        }
        if (field.acceptedValues != null && !field.acceptedValues.containsAll(values)) {
            throw new InvalidAttributeValueException('Unsupported writable value for attribute: ' + name)
        }
        if (field.encoding == 'int64') { values.each { parseId(it as String) } }
        if (field.encoding == 'utc-timestamp') { values.each { JdbcAdministrativeWrite.timestamp(it as long) } }
        if (field.encoding == 'guarded-identifier') {
            values.each { value -> (value as GuardedString).access { chars -> JdbcAdministrativeWrite.validateGuarded(chars) } }
        }
    }

    static long parseId(String value) {
        if (!value || !(value ==~ /(?:0|[1-9][0-9]*)/)) { throw new InvalidAttributeValueException('Invalid numeric UID') }
        try { Long.parseLong(value) }
        catch (NumberFormatException ignored) { throw new InvalidAttributeValueException('UID is outside the supported range') }
    }
}
