/* SPDX-License-Identifier: EUPL-1.2 */
package com.evolveum.polygon.sql.base.catalog

import com.evolveum.polygon.sql.base.SqlBaseContext
import org.identityconnectors.framework.common.exceptions.*
import org.identityconnectors.framework.common.objects.*
import java.sql.Connection
import java.sql.SQLException

/** Runs declared scalar mutations with catalog identity checks and shared input/error handling. */
final class JdbcCatalogMutations implements CatalogPlan.Mutations {
    private final SqlBaseContext context
    private final CatalogPlan plan
    private final JdbcCatalogSearch catalog
    private final JdbcMutationInputs inputs

    JdbcCatalogMutations(SqlBaseContext context, CatalogPlan plan, JdbcCatalogSearch catalog) {
        this.context = context
        this.plan = plan
        this.catalog = catalog
        this.inputs = new JdbcMutationInputs(plan.mutations())
    }

    ConnectorObject create(Set<Attribute> attributes, OperationOptions options) {
        Map values = inputs.create(attributes)
        Map arguments = inputs.arguments(values) + [name:AttributeUtil.getNameFromAttributes(attributes).nameValue]
        Set requested = catalog.projection(options)
        connection { Connection c ->
            def write = writer(c)
            if (write.lookupCreatedUid(arguments)) throw new AlreadyExistsException('Account name already exists')
            write.runSequence('create', null, arguments) { uid -> account(c, uid, requested) }
        }
    }

    Set<AttributeDelta> updateDelta(Uid target, Set<AttributeDelta> changes, OperationOptions options) {
        Map deltas = inputs.update(changes)
        Map arguments = inputs.arguments(deltas.collectEntries { name, delta -> [(name):delta.valuesToReplace] })
        connection { Connection c ->
            String name = account(c, target.uidValue).name.nameValue
            writer(c) {
                if (account(c, target.uidValue).name.nameValue != name) throw new UnknownUidException('Account identity changed before the write')
            }.runSequence('update', target.uidValue, arguments + [name:name]) { uid ->
                account(c, uid)
                Collections.emptySet()
            }
        }
    }

    void delete(Uid target, OperationOptions options) {
        connection { Connection c ->
            String name = account(c, target.uidValue).name.nameValue
            writer(c).runSequence('delete', target.uidValue, [name:name])
        }
    }

    private ConnectorObject account(Connection c, String uid, Set requested = [] as Set) {
        ConnectorObject row = catalog.byUid(c, uid, requested, timeout())
        if (!row) throw new UnknownUidException('Account UID no longer exists')
        row
    }

    private int timeout() { catalog.timeout(context.configuration()) }
    private JdbcAdministrativeWrite writer(Connection c, Closure guard = null) {
        new JdbcAdministrativeWrite(plan.statements(), c, timeout(), guard, plan.failureCodes(), plan.mutations())
    }
    private def connection(Closure action) {
        try { context.connection.withCloseable { lease -> action(lease.connection) } }
        catch (SQLException error) { throw JdbcAdministrativeWrite.readFailure(plan, error) }
    }
}
