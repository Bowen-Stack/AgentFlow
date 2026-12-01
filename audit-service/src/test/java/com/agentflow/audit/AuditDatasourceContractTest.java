package com.agentflow.audit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** The audit datasource must use its independently provisioned least-privilege credential. */
class AuditDatasourceContractTest {

    @Test
    void auditPasswordUsesAuditSpecificEnvironmentVariable() throws Exception {
        String yaml;
        try (var input = getClass().getResourceAsStream("/application.yml")) {
            assertTrue(input != null, "application.yml must be on the test classpath");
            yaml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }

        assertTrue(yaml.contains("password: ${AF_AUDIT_MYSQL_PASSWORD:root}"));
        assertFalse(yaml.contains("password: ${AF_MYSQL_PASSWORD:root}"));
    }
}
