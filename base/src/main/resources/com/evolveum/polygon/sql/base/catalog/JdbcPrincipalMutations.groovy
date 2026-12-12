/* SPDX-License-Identifier: EUPL-1.2 */
package com.evolveum.polygon.sql.base.catalog

import com.evolveum.polygon.sql.base.SqlBaseContext
import org.identityconnectors.framework.common.exceptions.*
import org.identityconnectors.framework.common.objects.*

import java.sql.Connection
import java.sql.SQLException
import java.sql.Types

/** Prepares bounded catalog and authority checks before running declared principal writes. */
final class JdbcPrincipalMutations implements CatalogPlan.Mutations {
    private final SqlBaseContext context
    private final CatalogPlan plan
    private final JdbcCatalogSearch catalog
    private final JdbcMutationInputs inputs
    private final Map policy
    private final JdbcConnectionPolicy connectionPolicy

    JdbcPrincipalMutations(SqlBaseContext context, CatalogPlan plan, JdbcCatalogSearch catalog) {
        this.context = context
        this.plan = plan
        this.catalog = catalog
        inputs = new JdbcMutationInputs(plan.mutations())
        policy = plan.mutations().principal
        connectionPolicy = context.configuration().connectionPolicy()
        if (policy.scopes && connectionPolicy == null) {
            throw new ConfigurationException('Catalog scopes require a connection policy')
        }
    }

    ConnectorObject create(Set<Attribute> attributes, OperationOptions options) {
        Set requested = catalog.projection(options)
        Map values = inputs.create(attributes)
        String name = normalizeName(values[Name.NAME]?.first() as String)
        requireUnprotected(name)
        connection { Connection c ->
            String group = resolveScope(c,values,defaultScope())
            checkAuthority(c,group)
            checkValidity(c,values,null)
            JdbcAdministrativeWrite write = writer(c)
            if (write.lookupCreatedUid([name:name])) { throw new AlreadyExistsException('Account name already exists') }
            Map arguments = inputs.arguments(values) + [name:name]
            if (group != null) { arguments.group = group }
            String grantsField = policy.grants?.attribute
            if (grantsField && values.containsKey(grantsField)) {
                arguments.putAll(reconcile(c,null,[replace:values[grantsField]]))
            }
            write.runSequence('create',null,arguments) { uid -> account(c,uid,requested) }
        }
    }

    Set<AttributeDelta> updateDelta(Uid target, Set<AttributeDelta> changes, OperationOptions options) {
        Map deltas = inputs.update(changes)
        Map values = deltas.collectEntries { name, delta -> [(name):delta.valuesToReplace] }
        connection { Connection c ->
            String uid = target.uidValue
            ConnectorObject before = account(c,uid,policyAttributes())
            String name = before.name.nameValue
            requireUnprotected(name)
            String previousGroup = value(before,policy.scopes?.currentAttribute) as String
            requireScope(c,previousGroup)
            String group = resolveScope(c,values,previousGroup)
            checkValidity(c,values,before)
            Map arguments = inputs.arguments(values) + [name:name]
            AttributeDelta grants = policy.grants ? deltas[policy.grants.attribute] : null
            if (grants != null) {
                arguments.putAll(reconcile(c,name,[replace:grants.valuesToReplace,
                    add:grants.valuesToAdd,remove:grants.valuesToRemove]))
            }
            if (group != previousGroup) { arguments.group = group }
            JdbcAdministrativeWrite write = writer(c) {
                if (account(c,uid).name.nameValue != name) {
                    throw new UnknownUidException('Account identity changed before the write')
                }
            }
            write.runSequence('update',uid,arguments) { targetUid ->
                account(c,targetUid)
                Collections.emptySet()
            }
        }
    }

    void delete(Uid target, OperationOptions options) {
        connection { Connection c ->
            ConnectorObject row = account(c,target.uidValue,policyAttributes())
            String name = normalizeName(row.name.nameValue)
            requireUnprotected(name)
            requireScope(c,value(row,policy.scopes?.currentAttribute) as String)
            writer(c).runSequence('delete',target.uidValue,[name:name])
        }
    }

    private def connection(Closure action) {
        try { context.connection.withCloseable { lease -> action(lease.connection) } }
        catch (SQLException error) { throw JdbcAdministrativeWrite.readFailure(plan,error) }
    }

    private Object configuration() { context.configuration() }
    private int timeout() { catalog.timeout(configuration()) }

    private JdbcAdministrativeWrite writer(Connection connection, Closure before = null) {
        new JdbcAdministrativeWrite(plan.statements(), connection, timeout(), before, plan.failureCodes(), plan.mutations())
    }

    private ConnectorObject account(Connection c, String uid, Set<String> requested = [] as Set) {
        ConnectorObject result = catalog.byUid(c,uid,requested,timeout())
        if (!result) { throw new UnknownUidException('Account UID no longer exists') }
        result
    }

    private Set<String> policyAttributes() {
        [policy.scopes?.currentAttribute,policy.validity?.start,policy.validity?.end].findAll() as Set
    }

    private static Object value(ConnectorObject record, String attribute) {
        List values = attribute ? record?.getAttributeByName(attribute)?.value : null
        values ? values.first() : null
    }

    private String normalizeName(String candidate) {
        if (!candidate || candidate.length() > policy.nameLength || !(candidate ==~ /[\p{L}_][\p{L}\p{M}\p{N}_]*/)) {
            throw new InvalidAttributeValueException('Invalid unquoted account name')
        }
        String result = policy.nameCase == 'upper' ? candidate.toUpperCase(Locale.ROOT) : candidate
        if (result.length() > policy.nameLength) { throw new InvalidAttributeValueException('Canonical account name exceeds its declared length') }
        result
    }

    private void requireUnprotected(String name) {
        String candidate = normalizeName(name).toUpperCase(Locale.ROOT)
        List names = (policy.protectedNames ?: []) + [configuration().username] + configuredNames(policy.protectedNamesProperty)
        if (names.any { it?.toUpperCase(Locale.ROOT) == candidate } ||
            (policy.protectedPrefixes ?: []).any { candidate.startsWith(it.toUpperCase(Locale.ROOT)) }) {
            throw new PermissionDeniedException('The account is protected from connector writes')
        }
    }

    private List<String> configuredNames(String property) { property ? (configuration()[property] ?: []).toList() : [] }

    private String defaultScope() {
        String value = policy.scopes ? configuration()[policy.scopes.defaultProperty] as String : null
        value == null ? null : normalizeName(value)
    }

    private Set<String> managedScopes() {
        configuredNames(policy.scopes.managedProperty).collect { normalizeName(it) } as Set
    }

    private void requireScope(Connection c, String group) {
        if (!policy.scopes) { return }
        Set<String> allowed = managedScopes()
        String defaultGroup = defaultScope()
        if (defaultGroup != null) { allowed.add(defaultGroup) }
        if (allowed && !(group in allowed)) { throw new PermissionDeniedException('The account is outside the configured scopes') }
        checkAuthority(c,group)
    }

    private void checkAuthority(Connection c, String group) {
        if (!policy.scopes) { return }
        List checks = group == null ? policy.scopes.unscopedChecks : policy.scopes.scopedChecks
        List parameters = group == null ? [] : [group]
        checks.each { connectionPolicy.check(c,it as String,parameters,timeout()) }
    }

    private String resolveScope(Connection c, Map values, String fallback) {
        Map scope = policy.scopes
        if (!scope || !values.containsKey(scope.attribute)) { return fallback }
        List supplied = values[scope.attribute]
        if (supplied?.size() != 1) { throw new InvalidAttributeValueException('A single existing scope UID is required') }
        Map row = one(c,scope.lookup as String,[inputs.referenceId(scope.attribute,supplied.first())])
        if (row == null) { throw new InvalidAttributeValueException('Requested scope UID does not exist') }
        String group = row[scope.nameColumn]
        if (!(group in managedScopes())) {
            throw new PermissionDeniedException('Scope is outside the managed membership allowlist')
        }
        checkAuthority(c,group)
        group
    }

    private void checkValidity(Connection c, Map values, ConnectorObject existing) {
        Map validity = policy.validity
        if (!validity || !(values.containsKey(validity.start) || values.containsKey(validity.end))) { return }
        Date clock = one(c,validity.clockQuery as String,[])?.get(validity.clockColumn) as Date
        if (clock == null) { throw new ConnectorException('The database clock is unavailable') }
        long now = clock.time
        List requestedStart = values[validity.start]
        List requestedEnd = values[validity.end]
        Long start = values.containsKey(validity.start) ? (requestedStart ? requestedStart.first() : now) : value(existing,validity.start)
        Long end = values.containsKey(validity.end) ? (requestedEnd ? requestedEnd.first() : null) : value(existing,validity.end)
        if (requestedStart && start < now) {
            throw new InvalidAttributeValueException('The validity start must not precede the database clock')
        }
        if (end != null && end < Math.max(start ?: now,now)) {
            throw new InvalidAttributeValueException('The validity end must not precede its start or the database clock')
        }
    }

    private Map reconcile(Connection c, String name, Map delta) {
        Map rule = policy.grants
        List current = name == null ? [] : rows(c,rule.list as String,[name])
        List allowed = configuredNames(rule.managedProperty)
        Set currentIds = current.findAll { managed(it,rule,allowed) }.collect { grantUid(it,rule) } as Set
        Set desired = delta.replace == null ? ((currentIds + (delta.add ?: [])) - (delta.remove ?: [])) as Set : delta.replace as Set
        Set mentioned = ((delta.replace ?: []) + (delta.add ?: []) + (delta.remove ?: [])) as Set
        Map resolved = mentioned.collectEntries { String uid ->
            Map grant = one(c,rule.lookup as String,[inputs.referenceId(rule.attribute,uid)])
            if (grant == null) { throw new InvalidAttributeValueException('Requested grant UID does not exist') }
            if (grantUid(grant,rule) != uid || !managed(grant,rule,allowed)) {
                throw new PermissionDeniedException('Grant is outside the configured allowlist')
            }
            [(uid):parts(grant,rule)]
        }
        List revocations = (currentIds - desired).sort().collect { String uid ->
            List matches = current.findAll { grantUid(it,rule) == uid }
            if (matches.size() != 1) { throw new PermissionDeniedException('Cannot revoke a grant with multiple assignments') }
            Map grant = matches.first()
            if ((rule.denyWhenTrue ?: []).any { flag(grant[it]) } ||
                !grant[rule.ownerColumn]?.equalsIgnoreCase(configuration().username)) {
                throw new PermissionDeniedException('Grant is protected or belongs to another grantor')
            }
            parts(grant,rule)
        }
        [revocations:revocations, grants:(desired - currentIds).sort().collect { resolved[it] }]
    }

    private static boolean managed(Map row, Map rule, List allowed) {
        String name = row[rule.nameColumn]
        if (name in (rule.protectedNames ?: [])) { return false }
        List names = parts(row,rule)
        String qualified = names.collect { JdbcAdministrativeWrite.quoteIdentifier(it) }.join('.')
        qualified in allowed || rule.allowBareNames == true && names.size() == 1 && name in allowed
    }

    private static List<String> parts(Map row, Map rule) {
        Object qualifier = rule.qualifierColumn ? row[rule.qualifierColumn] : null
        qualifier ? [qualifier,row[rule.nameColumn]] : [row[rule.nameColumn]]
    }

    private static String grantUid(Map row, Map rule) {
        String uid = row[rule.uidColumn]?.toString()
        if (!uid) { throw new ConnectorException('Catalog grant is missing its UID') }
        uid
    }

    private static boolean flag(Object value) {
        if (value in [true,'TRUE']) { return true }
        if (value in [false,'FALSE']) { return false }
        throw new ConnectorException('Unexpected catalog flag')
    }

    private Map one(Connection c, String query, List parameters) {
        List matches = rows(c,query,parameters,2)
        if (matches.size() > 1) { throw new ConnectorException('Expected a unique catalog row') }
        matches ? matches.first() : null
    }

    private List<Map> rows(Connection c, String query, List parameters, int limit = 0) {
        c.prepareStatement(query).withCloseable { statement ->
            statement.queryTimeout = timeout()
            statement.fetchSize = catalog.batchSize(configuration())
            if (limit) { statement.maxRows = limit }
            parameters.eachWithIndex { value,index -> statement.setObject(index + 1,value) }
            statement.executeQuery().withCloseable { records ->
                def metadata = records.metaData
                List result = []
                while (records.next()) {
                    Map row = [:]
                    for (int column = 1; column <= metadata.columnCount; column++) {
                        row[metadata.getColumnLabel(column)] = metadata.getColumnType(column) == Types.TIMESTAMP ?
                            records.getTimestamp(column,Calendar.getInstance(TimeZone.getTimeZone('UTC'))) : records.getObject(column)
                    }
                    result.add(row)
                }
                result
            }
        }
    }
}
