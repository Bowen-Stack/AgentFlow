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
    void explicitProductionFlagOverridesDevMarker() {
        // 生产环境里残留的 AF_ENV=dev 不能关掉显式声明的生产守护。
        assertTrue(ProductionGuard.productionEnabled(Map.of(
                "AF_ENV", "dev", "AF_PRODUCTION", "true"), null));
        assertTrue(ProductionGuard.productionEnabled(Map.of("AF_ENV", "dev"), "true"));
    }
}
