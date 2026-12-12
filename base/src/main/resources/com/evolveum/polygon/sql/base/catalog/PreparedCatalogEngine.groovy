/* SPDX-License-Identifier: EUPL-1.2 */
package com.evolveum.polygon.sql.base.catalog

import com.evolveum.polygon.conndev.spi.ObjectSearchOperation
import com.evolveum.polygon.sql.base.SqlBaseContext

/** Build an independent set of handlers for each catalog class from the parsed YAML plan. */
final class PreparedCatalogEngine implements CatalogEngine {
    @Override
    CatalogEngine.Handlers prepare(SqlBaseContext context, String type, CatalogPlan plan) {
        def catalog = new JdbcCatalogSearch(type, plan.search())
        def search = { lookup, filter, handler, options ->
            catalog.search(context, filter, handler, options)
        } as ObjectSearchOperation
        CatalogPlan.Mutations writes = null
        if (plan.mutations()) {
            writes = plan.mutations().principal ?
                new JdbcPrincipalMutations(context, plan, catalog) :
                new JdbcCatalogMutations(context, plan, catalog)
        }
        new CatalogEngine.Handlers(search, writes)
    }
}
