/* SPDX-License-Identifier: EUPL-1.2 */
package com.evolveum.polygon.sql.base;

import com.evolveum.polygon.conndev.groovy.GroovySchemaLoader;
import com.evolveum.polygon.conndev.spi.PartialOperationException;
import com.evolveum.polygon.conndev.spi.UncertainOperationException;
import com.evolveum.polygon.conndev.groovy.GroovyScriptLoader;
import com.evolveum.polygon.sql.base.build.api.SqlSchemaBuilder;
import com.evolveum.polygon.sql.base.catalog.CatalogPlan;
import com.evolveum.polygon.sql.base.catalog.JdbcConnectionPolicy;
import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.api.operations.CreateApiOp;
import org.identityconnectors.framework.common.exceptions.*;
import org.identityconnectors.framework.common.objects.*;
import org.identityconnectors.framework.common.objects.filter.FilterBuilder;
import org.testng.annotations.*;

import java.sql.DriverManager;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

public class SqlCatalogIntegrationTest {
    private static final ObjectClass ACCOUNT = new ObjectClass("Account");
    private static final ObjectClass EMPLOYEE = new ObjectClass("Employee");
    private final OperationOptions options = new OperationOptionsBuilder().build();
    private SqlConnectorConfiguration configuration;
    private AbstractGroovySqlConnector connector;

    @BeforeMethod
    public void start() throws Exception {
        configuration = new SqlConnectorConfiguration();
        configuration.setScanTables(false);
        configuration.setScanViews(false);
        configuration.setPoolSize(1);
        configuration.setUsername("sa");
        configuration.setPassword(new GuardedString(new char[0]));
        configuration.setJdbcUrl("jdbc:h2:mem:catalog" + System.nanoTime()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        try (var connection = DriverManager.getConnection(configuration.getJdbcUrl(), "sa", "");
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE directory(id INT PRIMARY KEY, login VARCHAR, active BOOLEAN)");
            statement.execute("INSERT INTO directory VALUES(1,'first',TRUE),(2,'second',TRUE)");
            statement.execute("CREATE TABLE employee(id INT PRIMARY KEY, login VARCHAR NOT NULL, title VARCHAR, city VARCHAR)");
            statement.execute("CREATE SEQUENCE employee_id_seq START WITH 42");
        }
        connector = new AbstractGroovySqlConnector(false) {
            @Override protected void initializeSchema(SqlSchemaBuilder builder) { builder.onlyExplicitlyListed(true); }
            @Override protected void initializeSchema(GroovySchemaLoader loader) { loader.loadFromResource("/catalog/schema.yaml"); }
            @Override protected void initializeObjectClassHandler(GroovyScriptLoader loader) { loader.loadFromResource("/catalog/operations.yaml"); }
        };
        connector.init(configuration);
    }

    @AfterMethod
    public void stop() { connector.dispose(); }

    @Test
    public void sharedQueriesBindUidAndNameIndependently() {
        var rows = new ArrayList<ConnectorObject>();
        connector.executeQuery(ACCOUNT, FilterBuilder.equalTo(new Uid("2")), rows::add, options);
        assertThat(rows).extracting(row -> row.getName().getNameValue()).containsExactly("second");
        rows.clear();
        connector.executeQuery(ACCOUNT, FilterBuilder.equalTo(new Name("first")), rows::add, options);
        assertThat(rows).extracting(row -> row.getUid().getUidValue()).containsExactly("1");
    }

    @Test
    public void sharedQueriesRejectAmbiguousDeclarationsAndUnboundValues() {
        var predicates = Map.of("name", "login=? AND schema_name IS NULL", "uid", "id=?",
                "qualifiedName", "login=? AND schema_name=?");
        Map<String, Object> queries = Map.of("select", "SELECT id, login, schema_name FROM directory",
                "where", predicates, "page", "ORDER BY id LIMIT ? OFFSET ?");
        Map<String, Object> search = Map.of("columns", Map.of(Uid.NAME, "id", Name.NAME, "login"),
                "nameQualifierColumn", "schema_name", "queries", queries);
        var plan = new CatalogPlan(search, Map.of(), Map.of(), Map.of());
        assertThat(((Map<?, ?>) plan.search().get("queries")).get("qualifiedName")).isEqualTo(
                "SELECT id, login, schema_name FROM directory WHERE login=? AND schema_name=? ORDER BY id LIMIT ? OFFSET ?");
        assertThat(queries).hasSize(3);
        for (var invalid : List.of(Map.of("list", "SELECT * FROM directory"), Map.of("page", "ORDER BY id LIMIT ?"),
                Map.of("select", "SELECT ? FROM directory"), Map.of("select", "SELECT ${column} FROM directory"),
                Map.of("where", Map.of("name", "login=?", "uid", "id=?", "qualifiedName", "login=?")))) {
            var broken = new HashMap<>(queries);
            broken.putAll(invalid);
            var declaration = new HashMap<>(search);
            declaration.put("queries", broken);
            assertThatThrownBy(() -> new CatalogPlan(declaration, Map.of(), Map.of(), Map.of()))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    public void catalogReadAndMutationAreExplicitAndShareOneLease() throws Exception {
        var schema = connector.schema();
        assertThat(schema.getSupportedObjectClassesByOperation().get(CreateApiOp.class))
                .doesNotContain(schema.findObjectClassInfo("Account"));
        var result = new ArrayList<ConnectorObject>();
        connector.executeQuery(ACCOUNT, null, row -> { result.add(row); return false; }, options);
        assertThat(result).hasSize(1);
        assertThat(result.getFirst().getName().getNameValue()).isEqualTo("first");
        assertThatThrownBy(() -> connector.updateDelta(ACCOUNT, new Uid("1"),
                Set.of(AttributeDeltaBuilder.build("__ENABLE__", List.of(true))), options))
                .isInstanceOf(InvalidAttributeValueException.class);
        assertThat(connector.updateDelta(ACCOUNT, new Uid("1"),
                Set.of(AttributeDeltaBuilder.build("__ENABLE__", List.of(false))), options)).isEmpty();
        try (var connection = DriverManager.getConnection(configuration.getJdbcUrl(), "sa", "");
             var query = connection.createStatement().executeQuery("SELECT active FROM directory WHERE id=1")) {
            assertThat(query.next()).isTrue();
            assertThat(query.getBoolean(1)).isFalse();
        }
    }

    @Test
    public void allocatesSequenceAndHonorsExplicitProjection() {
        var fields = connector.schema().findObjectClassInfo("Employee").getAttributeInfo();
        assertThat(fields).filteredOn(field -> field.is(Uid.NAME)).allMatch(field -> !field.isCreateable());
        var uid = connector.create(EMPLOYEE, Set.of(new Name("example"), AttributeBuilder.build("title", "analyst"),
                AttributeBuilder.build("city", "London")), options);
        assertThat(uid.getUidValue()).isEqualTo("42");
        var result = new ArrayList<ConnectorObject>();
        connector.executeQuery(EMPLOYEE, FilterBuilder.equalTo(uid), result::add,
                new OperationOptionsBuilder().setAttributesToGet("title").build());
        assertThat(result).hasSize(1);
        assertThat(result.getFirst().getAttributeByName("title").getValue()).containsExactly("analyst");
        assertThat(result.getFirst().getAttributeByName("city")).isNull();
    }

    public static void interruptedWrite() throws java.sql.SQLException {
        throw new java.sql.SQLException("fixture-only message", "08006", 73);
    }

    @Test
    public void protectedNamesAreRejectedBeforeExecutionAndLaterFailuresRetainCreatedUid() throws Exception {
        var principal = new ObjectClass("Principal");
        assertThatThrownBy(() -> connector.create(principal, Set.of(new Name("root")), options))
                .isInstanceOf(PermissionDeniedException.class);
        assertThatThrownBy(() -> connector.create(principal, Set.of(new Name("newuser")), options))
                .isInstanceOf(PartialOperationException.class)
                .hasMessageContaining("UID=3").hasMessageContaining("confirmed statements=1");
        try (var connection = DriverManager.getConnection(configuration.getJdbcUrl(), "sa", "");
             var statement = connection.createStatement()) {
            try (var rows = statement.executeQuery("SELECT login FROM directory WHERE id=3")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("NEWUSER");
            }
            statement.execute("CREATE ALIAS interrupted_write FOR \"" + getClass().getName() + ".interruptedWrite\"");
        }
        assertThatThrownBy(() -> connector.delete(principal, new Uid("3"), options))
                .isInstanceOf(UncertainOperationException.class)
                .hasMessageContaining("confirmed statements=0")
                .hasMessageNotContaining("fixture-only message");
    }

    @Test
    public void mandatoryDriverPropertiesAreValidatedBeforePoolCreation() {
        var url = new JdbcConnectionPolicy.UrlSettings("sample", "encrypted", "verify", null, List.of());
        var policy = new JdbcConnectionPolicy(null, url, Map.of(
                "poolSize", new JdbcConnectionPolicy.Rule(new JdbcConnectionPolicy.Bounds(1, 10), null)),
                null, null, null);
        assertThat(policy.url("jdbc:sample://host/?other=1", configuration))
                .isEqualTo("jdbc:sample://host/?other=1&encrypted=true&verify=true");
        assertThatThrownBy(() -> policy.url("jdbc:sample://host/?verify=false", configuration))
                .isInstanceOf(ConfigurationException.class);
        configuration.setPoolSize(0);
        assertThatThrownBy(() -> policy.validateProperties(configuration))
                .isInstanceOf(ConfigurationException.class);
    }

    @Test
    public void readinessInspectsBoundResultInsteadOfOnlyExecutingTheQuery() throws Exception {
        var check = new JdbcConnectionPolicy.Check("SELECT COUNT(*) FROM directory WHERE login=?", "positive",
                "permission-denied", "Missing scope");
        var policy = new JdbcConnectionPolicy(null, null, null, null, null, Map.of("scope", check));
        try (var connection = DriverManager.getConnection(configuration.getJdbcUrl(), "sa", "")) {
            policy.check(connection, "scope", List.of("first"), 5);
            assertThatThrownBy(() -> policy.check(connection, "scope", List.of("absent"), 5))
                    .isInstanceOf(PermissionDeniedException.class).hasMessage("Missing scope");
        }
    }
}
