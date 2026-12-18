package com.agentflow.audit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** The audit datasource must use its independently provisioned least-privilege credential. */
class AuditDatasourceContractTest {

    private static String resource(String name) throws Exception {
        try (var input = AuditDatasourceContractTest.class.getResourceAsStream(name)) {
            assertTrue(input != null, name + " must be on the test classpath");
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void auditPasswordUsesAuditSpecificEnvironmentVariable() throws Exception {
        // dev/prod 拆分后契约不变：三个档位都必须用审计专属账号变量，
        // 绝不能回落到与 workflow 共享的 AF_MYSQL_PASSWORD。
        String base = resource("/application.yml");
        String dev = resource("/application-dev.yml");
        String prod = resource("/application-prod.yml");

        assertTrue(base.contains("password: ${AF_AUDIT_MYSQL_PASSWORD}"));
        assertTrue(dev.contains("password: ${AF_AUDIT_MYSQL_PASSWORD:root}"));
        assertTrue(prod.contains("password: ${AF_AUDIT_MYSQL_PASSWORD}"));
        for (String yaml : new String[] {base, dev, prod}) {
            assertFalse(yaml.contains("password: ${AF_MYSQL_PASSWORD"),
                    "audit must not share the workflow datasource credential");
        }
    }
}