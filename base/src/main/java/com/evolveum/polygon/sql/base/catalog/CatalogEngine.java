/* SPDX-License-Identifier: EUPL-1.2 */
package com.evolveum.polygon.sql.base.catalog;

import com.evolveum.polygon.conndev.groovy.GroovyContext;
import com.evolveum.polygon.conndev.spi.ObjectSearchOperation;
import com.evolveum.polygon.sql.base.SqlBaseContext;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Framework implementation compiled once by the host Groovy version, independently of connector data. */
public interface CatalogEngine {

    record Handlers(ObjectSearchOperation search, CatalogPlan.Mutations writes) {}

    Handlers prepare(SqlBaseContext context, String type, CatalogPlan plan);

    static CatalogEngine load(GroovyContext context) {
        // Check the connector's script settings even when a sibling already compiled the sources.
        var shell = context.createShell();
        synchronized (CatalogEngine.class) {
            if (Cache.engine == null) {
                try {
                    var loader = shell.getClassLoader();
                    for (String source : List.of("JdbcCatalogSearch", "JdbcAdministrativeWrite", "JdbcMutationInputs",
                            "JdbcCatalogMutations", "JdbcPrincipalMutations", "PreparedCatalogEngine")) {
                        try (var stream = CatalogEngine.class.getResourceAsStream(source + ".groovy")) {
                            if (stream == null) {
                                throw new ConfigurationException("Missing SQL catalog resource " + source);
                            }
                            loader.parseClass(new String(stream.readAllBytes(), StandardCharsets.UTF_8), source + ".groovy");
                        }
                    }
                    Cache.engine = loader.loadClass(CatalogEngine.class.getPackageName() + ".PreparedCatalogEngine")
                            .asSubclass(CatalogEngine.class).getConstructor().newInstance();
                } catch (IOException | ReflectiveOperationException e) {
                    throw new ConfigurationException("Cannot initialize SQL catalog engine", e);
                }
            }
            return Cache.engine;
        }
    }

    final class Cache {
        private Cache() {}
        private static CatalogEngine engine;
    }
}
