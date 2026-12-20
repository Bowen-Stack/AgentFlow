package com.agentflow.common.security;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

class ProductionGuardTest {

    @Test
    void noEnvironmentDefaultsToProtectedProductionMode() {
        assertTrue(ProductionGuard.productionEnabled(Map.of(), null));
    }

    @Test
    void explicitDevelopmentMarkersAreTheOnlyOptOut() {
        for (String marker : new String[] {"dev", "local", "test", "development", " DEV "}) {
            assertFalse(ProductionGuard.productionEnabled(Map.of("AF_ENV", marker), null));
        }
    }

    @Test
    void productionSignalsRemainForcefulWithoutDevExemption() {
        assertTrue(ProductionGuard.productionEnabled(Map.of("AF_PRODUCTION", "true"), null));
        assertTrue(ProductionGuard.productionEnabled(Map.of(), "true"));
        assertTrue(ProductionGuard.productionEnabled(Map.of("AF_ENV", "staging"), null));
        assertTrue(ProductionGuard.productionEnabled(
                Map.of("SPRING_PROFILES_ACTIVE", "metrics,prod"), null));
    }

    @Test
    void devExemptionAlsoAllowsProdProfileDebugging() {
        assertFalse(ProductionGuard.productionEnabled(Map.of(
                "AF_ENV", "dev", "SPRING_PROFILES_ACTIVE", "prod"), null));
    }

    @Test
    void placeholdersAndLowEntropyValuesAreRejected() {
        for (String value : new String[] {
                "CHANGE_ME_JWT_SECRET", "changeme", "change-me-please",
                "placeholder-value-123", "your-secret-token", "<fill-me-in>",
                "${JWT_SECRET}", "aaaaaaaaaaaaaaaa", "123412341234", "short"}) {
            assertTrue(ProductionGuard.isWeakValue(value), "应拒绝: " + value);
        }
        for (String value : new String[] {
                "k9Qm2xV7pL4zT8wR", "ZGV2LW9ubHktY3JlZC1tYXN0ZXIta2V5PTMy",
                "f3a9c22e-9b7d-4a10-a5c1-1f6ea8d3b2c4"}) {
            assertFalse(ProductionGuard.isWeakValue(value), "应接受: " + value);
        }
    }

    @Test
    void explicitProductionFlagOverridesDevMarker() {
        // 生产环境里残留的 AF_ENV=dev 不能关掉显式声明的生产守护。
        assertTrue(ProductionGuard.productionEnabled(Map.of(
                "AF_ENV", "dev", "AF_PRODUCTION", "true"), null));
        assertTrue(ProductionGuard.productionEnabled(Map.of("AF_ENV", "dev"), "true"));
    }
}
