/* SPDX-License-Identifier: EUPL-1.2 */
package com.evolveum.polygon.sql.base.catalog;

import com.evolveum.polygon.sql.base.SqlBaseContext;
import com.evolveum.polygon.sql.base.SqlConnectorConfiguration;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.exceptions.ConnectionFailedException;
import org.identityconnectors.framework.common.exceptions.PermissionDeniedException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

/** Optional driver properties and named readiness checks, separate from the pool's liveness query. */
public record JdbcConnectionPolicy(String testQuery, UrlSettings url, Map<String, Rule> rules,
                                   List<String> startupChecks, Scopes configuredScopes, Map<String, Check> checks) {
    public record UrlSettings(String scheme, String encryptionProperty, String certificateProperty,
                              String loopbackPlaintextProperty, List<String> forbiddenProperties) {}
    public record Rule(Bounds bounds, Integer uppercaseIdentifierLength) {}
    public record Bounds(Integer minimum, Integer maximum) {}
    public record Scopes(List<String> properties, List<String> checks, String timeoutProperty) {}
    public record Check(String query, String expect, String failure, String message) {}

    public static JdbcConnectionPolicy load(Class<?> owner) {
        try (var stream = owner.getResourceAsStream("/sql/connection.json")) {
            return stream == null ? null : JsonMapper.builder().build().readValue(stream, JdbcConnectionPolicy.class);
        } catch (IOException | tools.jackson.core.JacksonException e) {
            throw new ConfigurationException("Cannot read declared JDBC connection policy", e);
        }
    }

    private static Object property(SqlConnectorConfiguration configuration, String name) {
        try {
            String getter = "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
            return configuration.getClass().getMethod(getter).invoke(configuration);
        } catch (ReflectiveOperationException e) {
            throw new ConfigurationException("Unknown JDBC configuration property " + name, e);
        }
    }

    private static List<String> names(Object value) {
        if (value == null) return List.of();
        if (value instanceof String text) return List.of(text);
        if (value instanceof String[] array) return Arrays.asList(array);
        throw new ConfigurationException("Expected an identifier or array of identifiers");
    }

    public String url(String raw, SqlConnectorConfiguration configuration) {
        if (url == null || raw == null || raw.isEmpty()) return raw;
        if (!raw.startsWith("jdbc:" + url.scheme + "://")) {
            throw new ConfigurationException("Use a JDBC URL for the configured driver");
        }
        URI endpoint;
        try {
            endpoint = URI.create(raw.substring(5));
        } catch (IllegalArgumentException ex) {
            throw new ConfigurationException("Invalid JDBC URL");
        }
        if (endpoint.getHost() == null || endpoint.getUserInfo() != null || endpoint.getFragment() != null
                || !List.of("", "/").contains(endpoint.getRawPath())) {
            throw new ConfigurationException("Use one JDBC host without URL credentials or a fragment");
        }
        var forbidden = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        forbidden.addAll(List.of("user", "username", "password"));
        if (url.forbiddenProperties != null) forbidden.addAll(url.forbiddenProperties);
        var settings = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
        var forwarded = new ArrayList<String>();
        for (String item : Objects.toString(endpoint.getRawQuery(), "").split("&")) {
            if (item.isEmpty()) continue;
            String[] pair = item.split("=", 2);
            String key = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            String value = pair.length == 2 ? URLDecoder.decode(pair[1], StandardCharsets.UTF_8) : "";
            if (settings.put(key, value) != null) throw new ConfigurationException("Duplicate JDBC URL property");
            if (forbidden.contains(key)) throw new ConfigurationException("Credentials must be supplied separately from the JDBC URL");
            if (!key.equalsIgnoreCase(url.encryptionProperty) && !key.equalsIgnoreCase(url.certificateProperty)) {
                forwarded.add(item);
            }
        }
        boolean localOverride = url.loopbackPlaintextProperty != null
                && Boolean.TRUE.equals(property(configuration, url.loopbackPlaintextProperty));
        if (localOverride && !Set.of("localhost", "127.0.0.1", "[::1]", "::1").contains(endpoint.getHost())) {
            throw new ConfigurationException("Plaintext override is restricted to a loopback JDBC endpoint");
        }
        if (!"true".equals(settings.getOrDefault(url.certificateProperty, "true"))) {
            throw new ConfigurationException("JDBC certificate validation must be enabled");
        }
        String encryption = settings.getOrDefault(url.encryptionProperty, Boolean.toString(!localOverride));
        if (!"true".equals(encryption) && !(localOverride && "false".equals(encryption))) {
            throw new ConfigurationException("JDBC encryption must be enabled");
        }
        forwarded.add(url.encryptionProperty + "=" + encryption);
        forwarded.add(url.certificateProperty + "=true");
        return raw.split("\\?", 2)[0] + "?" + String.join("&", forwarded);
    }

    public void validateProperties(SqlConnectorConfiguration configuration) {
        if (rules == null) return;
        rules.forEach((name, rule) -> {
            Object value = property(configuration, name);
            var bounds = rule.bounds;
            if (bounds != null && (!(value instanceof Number number)
                    || bounds.minimum != null && number.longValue() < bounds.minimum
                    || bounds.maximum != null && number.longValue() > bounds.maximum)) {
                throw new ConfigurationException("Configuration value is outside the declared bounds: " + name);
            }
            if (rule.uppercaseIdentifierLength != null) {
                for (String id : names(value)) {
                    if (id == null || !id.matches("[\\p{L}_][\\p{L}\\p{M}\\p{N}_]*")
                            || id.toUpperCase(Locale.ROOT).length() > rule.uppercaseIdentifierLength) {
                        throw new ConfigurationException("Invalid identifier in configuration: " + name);
                    }
                }
            }
        });
    }

    public void startup(SqlBaseContext context) {
        try (var lease = context.getConnection()) {
            var connection = lease.getConnection();
            if (startupChecks != null) {
                for (String name : startupChecks) check(connection, name, List.of(), 30);
            }
            if (configuredScopes != null) {
                var scopes = new LinkedHashSet<String>();
                for (String name : configuredScopes.properties) {
                    for (String id : names(property(context.configuration(), name))) {
                        scopes.add(id.toUpperCase(Locale.ROOT));
                    }
                }
                int timeout = configuredScopes.timeoutProperty == null ? 30 :
                        (int) property(context.configuration(), configuredScopes.timeoutProperty);
                for (String scope : scopes) {
                    for (String name : configuredScopes.checks) check(connection, name, List.of(scope), timeout);
                }
            }
        } catch (SQLException e) {
            throw new ConnectionFailedException("JDBC readiness check failed (code " + e.getErrorCode() + ")");
        }
    }

    public void check(Connection connection, String name, List<?> values, int timeout) throws SQLException {
        var check = checks == null ? null : checks.get(name);
        if (check == null || check.query == null || timeout <= 0 ||
                check.expect != null && !Set.of("row", "positive").contains(check.expect)) {
            throw new ConfigurationException("Invalid declared JDBC check: " + name);
        }
        try (var statement = connection.prepareStatement(check.query)) {
            statement.setQueryTimeout(timeout);
            for (int i = 0; i < values.size(); i++) statement.setObject(i + 1, values.get(i));
            try (var rows = statement.executeQuery()) {
                if (check.expect != null && (!rows.next() || "positive".equals(check.expect) && rows.getInt(1) <= 0)) {
                    String message = Objects.toString(check.message, "JDBC connection check failed: " + name);
                    if ("permission-denied".equals(check.failure)) throw new PermissionDeniedException(message);
                    throw new ConfigurationException(message);
                }
            }
        }
    }
}
