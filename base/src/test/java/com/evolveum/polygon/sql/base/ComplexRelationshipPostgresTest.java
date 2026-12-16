/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.sql.base;

import com.evolveum.polygon.sql.base.test.PostgresDatabaseInitializer;
import com.evolveum.polygon.sql.base.test.TestConnectors;
import org.identityconnectors.framework.common.exceptions.AlreadyExistsException;
import org.identityconnectors.framework.common.objects.AttributeBuilder;
import org.identityconnectors.framework.common.objects.AttributeDeltaBuilder;
import org.identityconnectors.framework.common.objects.AttributeInfo;
import org.identityconnectors.framework.common.objects.AttributeUtil;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.ConnectorObjectBuilder;
import org.identityconnectors.framework.common.objects.ConnectorObjectReference;
import org.identityconnectors.framework.common.objects.filter.FilterBuilder;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.ObjectClassInfo;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.Schema;
import org.identityconnectors.framework.common.objects.Uid;
import org.identityconnectors.framework.common.objects.filter.Filter;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Regression tests for WP 13777: a junction table whose primary key is exactly its foreign-key
 * columns but which carries additional attribute columns (<c>crew_member_role</c>: assigned_at,
 * assigned_by, assignment_status, expires_at) is a real entity — a <em>rich junction</em>. It
 * must be exported as an object class of its own (String UID composed from the composite PK),
 * the parents must reference the junction object (replacing the old parent-to-parent references),
 * and the junction's own links must be creatable/updatable so assignments can be managed through
 * the junction object end-to-end (create/update/delete).
 *
 * <p>Runs against embedded PostgreSQL 16 (zonky) using the exact schema from the work package
 * ({@code complex-relationship/content.sql}) with plain automatic detection — no customization
 * scripts.</p>
 */
@Test(singleThreaded = true)
public class ComplexRelationshipPostgresTest {

    private static final ObjectClass CREW_MEMBER_ROLE = new ObjectClass("crew_member_role");
    private static final OperationOptions OPTIONS = new OperationOptions(Map.of());

    private PostgresDatabaseInitializer postgres;

    @BeforeMethod
    public void setUp() throws Exception {
        postgres = PostgresDatabaseInitializer.create();
        try (var conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), "postgres");
             var stmt = conn.createStatement()) {
            stmt.execute(readResource("complex-relationship/content.sql"));
        }
    }

    @AfterMethod
    public void tearDown() {
        if (postgres != null) {
            postgres.close();
            postgres = null;
        }
    }

    @Test
    public void richJunctionIsExportedAsObjectClass() throws Exception {
        var connector = newConnector();
        try {
            var schema = connector.schema();

            // Every detected table becomes an object class — including the rich junction, which
            // used to be swallowed by the pure-junction projection.
            assertThat(objectClassTypes(schema))
                    .contains("crew_member", "crew_role", "clearance_level", "department",
                            "crew_member_audit", "crew_member_role");

            var junction = findObjectClass(schema, "crew_member_role");
            assertThat(junction.isEmbedded()).isFalse();

            // The composite PK is exposed as one composed String UID (midPoint supports String
            // UIDs only).
            assertThat(attributeInfo(junction, Uid.NAME).getType()).isEqualTo(String.class);
            assertThat(junction.getAttributeInfo())
                    .extracting(AttributeInfo::getName)
                    .contains("assigned_at", "assigned_by", "assignment_status", "expires_at",
                            "crew_role_id");

            // The junction links back to both parents: single-valued, writable references.
            for (var parent : List.of("crew_member", "crew_role")) {
                var link = referenceAttribute(schema, "crew_member_role", parent);
                assertThat(link.isReference()).isTrue();
                assertThat(link.isMultiValued()).isFalse();
                assertThat(link.isCreateable()).isTrue();
                assertThat(link.isUpdateable()).isTrue();
                assertThat(link.getRoleInReference())
                        .isEqualTo(AttributeInfo.RoleInReference.SUBJECT.toString());
                assertThat(link.getReferencedObjectClassName()).isEqualTo(parent);
            }

            // midPoint schema-processing contracts still hold.
            assertMidPointAcceptableReferenceRoles(schema);
            assertAllReferenceTypesResolve(schema);
        } finally {
            connector.dispose();
        }
    }

    @Test
    public void parentsReferenceTheJunctionObjectInsteadOfEachOther() throws Exception {
        var connector = newConnector();
        try {
            var schema = connector.schema();

            // Both parents get a multivalued navigation reference named after the junction ...
            for (var parent : List.of("crew_member", "crew_role")) {
                var reference = referenceAttribute(schema, parent, "crew_member_role");
                assertThat(reference.getType()).isEqualTo(ConnectorObjectReference.class);
                assertThat(reference.isMultiValued()).isTrue();
                assertThat(reference.isCreateable()).isFalse();
                assertThat(reference.isUpdateable()).isFalse();
                assertThat(reference.getRoleInReference())
                        .isEqualTo(AttributeInfo.RoleInReference.SUBJECT.toString());
                assertThat(reference.getReferencedObjectClassName()).isEqualTo("crew_member_role");
            }

            // ... and the old parent-to-parent references are gone (replaced, WP 13777).
            assertThat(findObjectClass(schema, "crew_member").getAttributeInfo())
                    .extracting(AttributeInfo::getName)
                    .doesNotContain("crew_role");
            assertThat(findObjectClass(schema, "crew_role").getAttributeInfo())
                    .extracting(AttributeInfo::getName)
                    .doesNotContain("crew_member");
        } finally {
            connector.dispose();
        }
    }

    @Test
    public void searchResolvesJunctionReferences() throws Exception {
        var connector = newConnector();
        try {
            var members = search(connector, new ObjectClass("crew_member"), null);
            assertThat(members).hasSize(6);

            // Mira Voss (crew-1001) holds Station Security (role 4) and External Contractors
            // (role 6): the references point at her two assignment objects, identified by the
            // composite UID "<crew_member_id>.<crew_role_id>".
            var mira = byUid(members, "1");
            assertThat(referenceUids(mira, "crew_member_role"))
                    .containsExactlyInAnyOrder("1.4", "1.6");
            var firstReference = (ConnectorObjectReference) values(mira, "crew_member_role").getFirst();
            assertThat(firstReference.getValue().getObjectClass()).isEqualTo(CREW_MEMBER_ROLE);

            // Jonas Weber (crew-1006) has no assignments: no reference attribute at all.
            var jonas = byUid(members, "6");
            assertThat(values(jonas, "crew_member_role")).isEmpty();

            // The other side resolves too: Station Security is held by Mira only, via "1.4".
            var roles = search(connector, new ObjectClass("crew_role"), null);
            var stationSecurity = byUid(roles, "4");
            assertThat(referenceUids(stationSecurity, "crew_member_role")).containsExactly("1.4");
        } finally {
            connector.dispose();
        }
    }

    @Test
    public void junctionObjectsExposeResolvedLinksAndAttributes() throws Exception {
        var connector = newConnector();
        try {
            var assignments = search(connector, CREW_MEMBER_ROLE, null);
            assertThat(assignments).hasSize(6);

            var miraSecurity = byUid(assignments, "1.4");
            assertThat(value(miraSecurity, "assignment_status")).isEqualTo("ACTIVE");
            assertThat(value(miraSecurity, "assigned_by")).isEqualTo("system-bootstrap");
            assertThat(referenceUids(miraSecurity, "crew_member")).containsExactly("1");
            assertThat(referenceUids(miraSecurity, "crew_role")).containsExactly("4");

            var miraContractors = byUid(assignments, "1.6");
            assertThat(referenceUids(miraContractors, "crew_role")).containsExactly("6");

            // Fetching by the composed UID works through the split-and-AND filter.
            var byComposedUid = search(connector, CREW_MEMBER_ROLE,
                    FilterBuilder.equalTo(AttributeBuilder.build(Uid.NAME, "1.4")));
            assertThat(byComposedUid).hasSize(1);
            assertThat(byComposedUid.getFirst().getUid().getUidValue()).isEqualTo("1.4");
        } finally {
            connector.dispose();
        }
    }

    @Test
    public void crudJunctionObjectEndToEnd() throws Exception {
        var connector = newConnector();
        try {
            // Create an assignment through the writable link references (member 6 / role 1 has
            // no seeded row).
            var created = connector.create(CREW_MEMBER_ROLE, Set.of(
                    AttributeBuilder.build("crew_member", reference("crew_member", "6")),
                    AttributeBuilder.build("crew_role", reference("crew_role", "1")),
                    AttributeBuilder.build("assignment_status", "PENDING"),
                    AttributeBuilder.build("assigned_by", "tester")), OPTIONS);
            assertThat(created.getUidValue()).isEqualTo("6.1");

            var assignment = byUid(search(connector, CREW_MEMBER_ROLE, uidFilter("6.1")), "6.1");
            assertThat(value(assignment, "assignment_status")).isEqualTo("PENDING");
            assertThat(referenceUids(assignment, "crew_member")).containsExactly("6");
            assertThat(referenceUids(assignment, "crew_role")).containsExactly("1");

            // The parent side sees the new assignment immediately.
            assertThat(referenceUids(byUid(search(connector, new ObjectClass("crew_member"), null), "6"),
                    "crew_member_role")).containsExactly("6.1");

            // Update a plain attribute.
            connector.updateDelta(CREW_MEMBER_ROLE, new Uid("6.1"), Set.of(
                    AttributeDeltaBuilder.build("assignment_status", List.of("EXPIRED"))), OPTIONS);
            assertThat(value(byUid(search(connector, CREW_MEMBER_ROLE, uidFilter("6.1")), "6.1"),
                    "assignment_status")).isEqualTo("EXPIRED");

            // Delete removes the row.
            connector.delete(CREW_MEMBER_ROLE, new Uid("6.1"), OPTIONS);
            assertThat(search(connector, CREW_MEMBER_ROLE, uidFilter("6.1"))).isEmpty();
            assertThat(values(byUid(search(connector, new ObjectClass("crew_member"), null), "6"),
                    "crew_member_role")).isEmpty();

            // A duplicate assignment is rejected.
            assertThatThrownBy(() -> connector.create(CREW_MEMBER_ROLE, Set.of(
                    AttributeBuilder.build("crew_member", reference("crew_member", "1")),
                    AttributeBuilder.build("crew_role", reference("crew_role", "4"))), OPTIONS))
                    .isInstanceOf(AlreadyExistsException.class);

            // Mixed write styles: a link reference plus an individual key-column value.
            var mixed = connector.create(CREW_MEMBER_ROLE, Set.of(
                    AttributeBuilder.build("crew_member", reference("crew_member", "5")),
                    AttributeBuilder.build("crew_role_id", BigInteger.valueOf(2))), OPTIONS);
            assertThat(mixed.getUidValue()).isEqualTo("5.2");
            connector.delete(CREW_MEMBER_ROLE, mixed, OPTIONS);
        } finally {
            connector.dispose();
        }
    }

    // ─── helpers ───

    private TestConnectors.DefaultTestConnector newConnector() throws Exception {
        var connector = TestConnectors.of();
        var config = new SqlConnectorConfiguration();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        config.setPoolSize(5);
        config.setConnectionTimeout(10000);
        config.setValidateConnectionOnBorrow(true);
        config.setScanTables(true);
        config.setScanViews(false);
        connector.init(config);
        return connector;
    }

    private static List<ConnectorObject> search(TestConnectors.DefaultTestConnector connector,
            ObjectClass objectClass, Filter filter) {
        var results = new ArrayList<ConnectorObject>();
        connector.executeQuery(objectClass, filter, results::add, OPTIONS);
        return results;
    }

    private static Filter uidFilter(String uid) {
        return FilterBuilder.equalTo(AttributeBuilder.build(Uid.NAME, uid));
    }

    private static ConnectorObjectReference reference(String objectClass, String uid) {
        var identification = new ConnectorObjectBuilder()
                .setObjectClass(new ObjectClass(objectClass))
                .setUid(new Uid(uid))
                .buildIdentification();
        return new ConnectorObjectReference(identification);
    }

    private static List<String> objectClassTypes(Schema schema) {
        return schema.getObjectClassInfo().stream().map(ObjectClassInfo::getType).toList();
    }

    private static ObjectClassInfo findObjectClass(Schema schema, String name) {
        return schema.getObjectClassInfo().stream()
                .filter(oc -> name.equalsIgnoreCase(oc.getType()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Object class '%s' not found in schema; present: %s"
                        .formatted(name, objectClassTypes(schema))));
    }

    private static AttributeInfo attributeInfo(ObjectClassInfo objectClass, String name) {
        return objectClass.getAttributeInfo().stream()
                .filter(a -> name.equals(a.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Attribute '%s' not found on object class '%s'; attributes: %s"
                        .formatted(name, objectClass.getType(),
                                objectClass.getAttributeInfo().stream().map(AttributeInfo::getName).toList())));
    }

    private static AttributeInfo referenceAttribute(Schema schema, String objectClass, String attribute) {
        var info = attributeInfo(findObjectClass(schema, objectClass), attribute);
        assertThat(info.isReference())
                .describedAs("Attribute '%s' on object class '%s' should be a reference", attribute, objectClass)
                .isTrue();
        return info;
    }

    /**
     * Replicates midPoint's {@code ConnIdSchemaParser#determineParticipantRole}: every reference
     * attribute must carry a role of {@code __SUBJECT__} or {@code __OBJECT__}.
     */
    private static void assertMidPointAcceptableReferenceRoles(Schema schema) {
        for (var oc : schema.getObjectClassInfo()) {
            for (var attr : oc.getAttributeInfo()) {
                if (!attr.isReference()) {
                    continue;
                }
                assertThat(attr.getRoleInReference())
                        .describedAs("Missing role in reference in <%s> of object class '%s'",
                                attr, oc.getType())
                        .isIn(
                                AttributeInfo.RoleInReference.SUBJECT.toString(),
                                AttributeInfo.RoleInReference.OBJECT.toString());
            }
        }
    }

    /**
     * Replicates midPoint's {@code ResourceSchemaParser#parseNativeReferenceTypes}: every
     * reference attribute must reference an object class present in the schema.
     */
    private static void assertAllReferenceTypesResolve(Schema schema) {
        var classNames = objectClassTypes(schema);
        for (var oc : schema.getObjectClassInfo()) {
            for (var attr : oc.getAttributeInfo()) {
                if (!attr.isReference()) {
                    continue;
                }
                var referenced = attr.getReferencedObjectClassName();
                assertThat(referenced)
                        .describedAs("Reference attribute <%s> of object class '%s' has no referencedObjectClass",
                                attr, oc.getType())
                        .isNotNull();
                assertThat(classNames)
                        .describedAs("midPoint fails resource schema processing: No object class "
                                + "definition for '%s' (in %s)", referenced, classNames)
                        .anySatisfy(existing -> assertThat(existing).isEqualToIgnoringCase(referenced));
            }
        }
    }

    private static ConnectorObject byUid(List<ConnectorObject> objects, String uid) {
        return objects.stream()
                .filter(object -> uid.equals(object.getUid().getUidValue()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Object with UID %s not found; got: %s"
                        .formatted(uid, objects.stream().map(o -> o.getUid().getUidValue()).toList())));
    }

    private static Object value(ConnectorObject object, String name) {
        var attribute = object.getAttributeByName(name);
        return attribute == null || attribute.getValue() == null || attribute.getValue().isEmpty()
                ? null
                : AttributeUtil.getSingleValue(attribute);
    }

    private static List<Object> values(ConnectorObject object, String name) {
        var attribute = object.getAttributeByName(name);
        return attribute == null || attribute.getValue() == null
                ? List.of()
                : attribute.getValue();
    }

    private static List<String> referenceUids(ConnectorObject object, String name) {
        return values(object, name).stream()
                .map(ConnectorObjectReference.class::cast)
                .map(reference -> AttributeUtil.getUidAttribute(
                        reference.getValue().getAttributes()).getUidValue())
                .toList();
    }

    private static String readResource(String path) throws Exception {
        try (var is = Thread.currentThread().getContextClassLoader().getResourceAsStream(path)) {
            if (is == null) {
                throw new Exception("Resource not found: " + path);
            }
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}