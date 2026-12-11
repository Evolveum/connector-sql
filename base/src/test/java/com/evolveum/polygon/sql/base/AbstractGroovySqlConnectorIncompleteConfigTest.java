/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.sql.base;

import com.evolveum.polygon.conndev.dev.ConnDevObjectClass;
import com.evolveum.polygon.sql.base.dev.SqlDevelopmentMode;
import com.evolveum.polygon.sql.base.test.TestConnectors;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.objects.AttributeInfo;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.ObjectClassInfo;
import org.identityconnectors.framework.common.objects.Uid;
import org.testng.annotations.Test;

import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * A wizard-fresh testing resource has a repository OID before the user has typed any
 * credentials into it. midPoint's "complete resource" step calls {@code schema()} on such a
 * resource anyway (to derive capabilities), so {@code schema()} must degrade to the locally
 * defined schema instead of trying to connect.
 */
@Test(singleThreaded = true)
public class AbstractGroovySqlConnectorIncompleteConfigTest {

    @Test
    public void schemaWithMissingCredentialsDoesNotConnect() {
        var config = new SqlConnectorConfiguration();
        // jdbcUrl / username / password intentionally left unset - isComplete() == false

        var connector = TestConnectors.of();
        connector.init(config);

        assertThatCode(connector::schema).doesNotThrowAnyException();
    }

    /**
     * Regression test for #13725: the generator wizard filled the JDBC URL, username and the
     * connection test query, but the password was omitted. {@code test()} must surface that as
     * a handled {@link ConfigurationException} instead of an NPE from the pool setup
     * ({@code getPassword().access(...)} on a null password).
     */
    @Test
    public void testWithMissingPasswordFailsWithConfigurationException() {
        var config = new SqlConnectorConfiguration();
        config.setJdbcUrl("jdbc:h2:mem:missingpassword;DB_CLOSE_DELAY=-1");
        config.setUsername("sa");
        config.setTestConnectionQuery("SELECT 1");
        // password intentionally left unset

        var connector = TestConnectors.of();
        connector.init(config);

        assertThatExceptionOfType(ConfigurationException.class)
                .isThrownBy(connector::test)
                .withMessage("Password is required");
    }

    @Test
    public void schemaWithMissingCredentialsInDevelopmentModeExposesConnDevMetadata() {
        var config = new SqlConnectorConfiguration();
        config.setDevelopmentMode(true);

        var connector = TestConnectors.of();
        connector.init(config);

        var schema = connector.schema();

        List<String> types = schema.getObjectClassInfo().stream()
                .map(ObjectClassInfo::getType)
                .collect(Collectors.toList());

        assertThat(types).contains(ConnDevObjectClass.OBJECT_CLASS_NAME, SqlDevelopmentMode.TABLE_OC_NAME);
    }

    @Test
    public void schemaWithJoinsAndMissingCredentialsUsesLocalDefinitions() {
        var connector = TestConnectors.of(null, loader -> loader.load("""
                objectClass('Organization') {
                    sql {
                        table 'organization'
                        join { table 'organization_i18n'; prefixAttributes 'en_' }
                    }
                    attribute('id') { connId { name '__UID__'; type String } }
                    attribute('en_title') { connId { type String } }
                }
                """));
        connector.init(new SqlConnectorConfiguration());
        try {
            var info = connector.schema().findObjectClassInfo("Organization");
            assertThat(info).isNotNull();
            assertThat(info.getAttributeInfo()).extracting(AttributeInfo::getName)
                    .containsExactlyInAnyOrder(Uid.NAME, Name.NAME, "en_title");
        } finally {
            connector.dispose();
        }
    }
}
