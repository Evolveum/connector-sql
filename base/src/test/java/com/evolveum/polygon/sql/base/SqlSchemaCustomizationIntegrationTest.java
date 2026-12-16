/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.sql.base;

import com.evolveum.polygon.conndev.groovy.GroovyScriptLoader;
import com.evolveum.polygon.sql.base.groovy.impl.ManifestBasedConnector;
import com.evolveum.polygon.sql.base.test.SqlSchemaAssertions;
import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.common.objects.AttributeBuilder;
import org.identityconnectors.framework.common.objects.AttributeUtil;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.ConnectorObjectReference;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.ObjectClassInfo;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.Uid;
import org.identityconnectors.framework.common.objects.filter.FilterBuilder;
import org.testng.annotations.Test;

import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration test for schema customization via manifest-based Groovy scripts.
 * Uses {@link ManifestBasedConnector} which loads scripts from {@code connector.manifest.json}
 * on the test classpath.
 */
@Test(singleThreaded = true)
public class SqlSchemaCustomizationIntegrationTest {

    private static final String URL = "jdbc:h2:mem:schemacust;DB_CLOSE_DELAY=-1";

    /**
     * Variant for tests that QUERY the customized object classes: H2's PostgreSQL mode with
     * DATABASE_TO_LOWER makes the detected table names lowercase, which is what the schema
     * script declares (sqlMatches() correlates declared and detected tables case-sensitively —
     * on the default uppercasing H2 the lowercase declarations would not correlate and the
     * declared object classes would end up without SQL mappings).
     */
    private static final String JUNCTION_URL =
            "jdbc:h2:mem:schemacustjunction;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;"
                    + "DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH";

    private static class TestSqlConnector extends ManifestBasedConnector {
        TestSqlConnector() {
            var config = new SqlConnectorConfiguration();
            config.setJdbcUrl(URL);
            config.setUsername("sa");
            config.setPassword(new GuardedString("".toCharArray()));
            config.setScanTables(true);
            config.setScanViews(true);
            TestSqlConnector.super.init(config);
        }

        @Override
        protected void initializeObjectClassHandler(GroovyScriptLoader builder) { }
    }

    /** Connector for the junction-reference test: PostgreSQL-mode H2 (lowercase identifiers)
     * so the script's lowercase table declarations correlate; scans only the test tables
     * (PostgreSQL mode exposes the pg_catalog tables). */
    private static class JunctionTestConnector extends ManifestBasedConnector {
        JunctionTestConnector() {
            var config = new SqlConnectorConfiguration();
            config.setJdbcUrl(JUNCTION_URL);
            config.setUsername("sa");
            config.setPassword(new GuardedString("".toCharArray()));
            config.setScanTables(true);
            config.setScanViews(false);
            config.setScanTableFilter("app_user|app_group|user_group");
            JunctionTestConnector.super.init(config);
        }

        @Override
        protected void initializeObjectClassHandler(GroovyScriptLoader builder) { }
    }

    private void initTables() throws Exception {
        initTables(URL);
    }

    private void initTables(String url) throws Exception {
        try (var c = DriverManager.getConnection(url, "sa", "");
             var s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS app_user CASCADE");
            s.execute("DROP TABLE IF EXISTS app_group CASCADE");
            s.execute("DROP TABLE IF EXISTS user_group CASCADE");
            s.execute("""
                    CREATE TABLE app_user (
                        user_id INT PRIMARY KEY,
                        user_name VARCHAR(50) NOT NULL,
                        user_email VARCHAR(100),
                        user_created_at TIMESTAMP,
                        user_status VARCHAR(20))""");
            s.execute("""
                    CREATE TABLE app_group (
                        group_id INT PRIMARY KEY,
                        group_name VARCHAR(50) NOT NULL,
                        group_description VARCHAR(200))""");
            // Pure junction table (FKs = PK, no attributes of its own) — auto-detected as a
            // link: both sides get a read-only navigation reference through it. It is NOT
            // declared in the schema script, so its link references attach to the declared
            // Person/Team object classes.
            s.execute("""
                    CREATE TABLE user_group (
                        user_id INT NOT NULL,
                        group_id INT NOT NULL,
                        PRIMARY KEY (user_id, group_id),
                        FOREIGN KEY (user_id) REFERENCES app_user(user_id),
                        FOREIGN KEY (group_id) REFERENCES app_group(group_id))""");
            s.execute("INSERT INTO app_user VALUES (1, 'alice', 'alice@test.com', CURRENT_TIMESTAMP(), 'active')");
            s.execute("INSERT INTO app_user VALUES (2, 'bob', 'bob@test.com', CURRENT_TIMESTAMP(), 'active')");
            s.execute("INSERT INTO app_group VALUES (10, 'Admins', 'System administrators')");
            s.execute("INSERT INTO app_group VALUES (20, 'Users', 'Regular users')");
            s.execute("INSERT INTO user_group VALUES (1, 10)");
        }
    }

    private TestSqlConnector newConnector() throws Exception {
        initTables();
        return new TestSqlConnector();
    }

    // ── Schema object class names ──
    // Person maps to app_user with __UID__=user_id, __NAME__=user_name
    // Team maps to app_group with __UID__=group_id, __NAME__=group_name
    // SQL table names must NOT appear in schema

    @Test
    public void objectClassNamesCustomized() throws Exception {
        var conn = newConnector();
        try {
            var schema = conn.schema();
            List<String> names = schema.getObjectClassInfo().stream()
                    .map(ObjectClassInfo::getType).collect(Collectors.toList());
            assertThat(names).contains("Person", "Team");
            assertThat(names).doesNotContain("app_user", "app_group");
        } finally {
            conn.dispose();
        }
    }

    // ── Person: __UID__ → user_id, __NAME__ → user_name ──
    // Custom attribute: emailAddress (from user_email)
    // Custom attribute: loginCount (not on SQL table)

    @Test
    public void personUidAndNameMapping() throws Exception {
        var conn = newConnector();
        try {
            SqlSchemaAssertions.sqlAssert(conn.schema())
                    .objectClass("Person")
                    .hasUidColumn("user_id")
                    .hasNameColumn("user_name");
        } finally {
            conn.dispose();
        }
    }

    @Test
    public void emailAddressAttributeConnIdName() throws Exception {
        var conn = newConnector();
        try {
            SqlSchemaAssertions.sqlAssert(conn.schema())
                    .objectClass("Person")
                    .hasAttribute("emailAddress")
                    .nativeName("user_email");
        } finally {
            conn.dispose();
        }
    }

    @Test
    public void customLoginCountAttribute() throws Exception {
        var conn = newConnector();
        try {
            SqlSchemaAssertions.sqlAssert(conn.schema())
                    .objectClass("Person")
                    .hasAttribute("loginCount")
                    .nativeName("loginCount")
                    .type(String.class);
        } finally {
            conn.dispose();
        }
    }

    // ── Team: __UID__ → group_id, __NAME__ → group_name ──

    @Test
    public void teamUidAndNameMapping() throws Exception {
        var conn = newConnector();
        try {
            SqlSchemaAssertions.sqlAssert(conn.schema())
                    .objectClass("Team")
                    .hasUidColumn("group_id")
                    .hasNameColumn("group_name");
        } finally {
            conn.dispose();
        }
    }

    // ── Junction references carry the name value mapped by the target object class ──
    // The links Person ↔ Team go through the undeclared pure-junction table user_group; the
    // reference identifications must carry __NAME__ from the target class definition's mapping
    // (Team: group_name — 'Admins'), NOT the UID. (With the default schema the __NAME__ role is
    // derived from the UID, and the UID value is used instead — covered by
    // ComplexRelationshipPostgresTest.)

    @Test
    public void junctionReferenceIdentificationCarriesMappedNameValue() throws Exception {
        initTables(JUNCTION_URL);
        var conn = new JunctionTestConnector();
        try {
            var results = new ArrayList<ConnectorObject>();
            conn.executeQuery(new ObjectClass("Person"),
                    FilterBuilder.equalTo(AttributeBuilder.build(Uid.NAME, "1")),
                    results::add, new OperationOptions(Map.of()));
            assertThat(results).hasSize(1);

            var reference = (ConnectorObjectReference) results.getFirst()
                    .getAttributeByName("app_group").getValue().getFirst();
            var identification = reference.getValue();
            assertThat(identification.getObjectClass().getObjectClassValue()).isEqualTo("Team");
            assertThat(AttributeUtil.getUidAttribute(identification.getAttributes()).getUidValue())
                    .isEqualTo("10");

            var nameAttribute = identification.getAttributes().stream()
                    .filter(attribute -> Name.NAME.equalsIgnoreCase(attribute.getName()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError(
                            "No __NAME__ in the reference identification: " + identification));
            assertThat(AttributeUtil.getStringValue(nameAttribute))
                    .as("the identification must carry the name value mapped by the target "
                            + "object class definition (Team: group_name), not the UID")
                    .isEqualTo("Admins");
        } finally {
            conn.dispose();
        }
    }
}
