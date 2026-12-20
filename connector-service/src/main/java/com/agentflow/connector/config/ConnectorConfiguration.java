package com.agentflow.connector.config;

import com.agentflow.common.billing.BillingPeriod;
import com.agentflow.common.cache.RedisCircuitGuard;
import com.agentflow.common.health.DependencyHealth;
import com.agentflow.common.health.HealthController;
import com.agentflow.common.health.HealthProbe;
import com.agentflow.common.health.RedisHealthProbe;
import com.agentflow.common.security.JwtService;
import com.agentflow.common.web.GlobalExceptionHandler;
import com.agentflow.common.web.JsonBodyLimitFilter;
import com.agentflow.common.web.TraceIdFilter;
import com.agentflow.connector.crypto.CredentialCipher;
import com.agentflow.connector.service.BoundedBodyReader;
import com.agentflow.connector.service.SandboxPolicy;
import java.util.List;
import java.util.concurrent.ExecutorService;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

/** 连接器服务装配：JWT 验签、凭据密钥、沙箱策略、横切组件。 */
@Configuration
public class ConnectorConfiguration {

    public ConnectorConfiguration(
            @Value("${agentflow.billing.timezone:Asia/Shanghai}") String billingTimezone,
            @Value("${agentflow.redis-circuit.cooldown-ms:5000}") long redisCooldownMs) {
        BillingPeriod.configure(billingTimezone);
        RedisCircuitGuard.configure(redisCooldownMs);
    }

    @Bean
    public JsonBodyLimitFilter jsonBodyLimitFilter(
            @Value("${agentflow.http.max-json-body-bytes:1048576}") int maxBytes) {
        return new JsonBodyLimitFilter(maxBytes);
    }

    @Bean
    public JwtService jwtService(@Value("${agentflow.jwt.secret}") String secret) {
        return new JwtService(secret, 0);
    }

    @Bean
    public CredentialCipher credentialCipher(
            @Value("${agentflow.credential.master-key}") String masterKey,
            @Value("${agentflow.credential.previous-keys:}") String previousKeys) {
        java.util.List<String> keys = java.util.Arrays.stream(previousKeys.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
        return new CredentialCipher(masterKey, keys);
    }

    @Bean
    public SandboxPolicy sandboxPolicy(
            @Value("${agentflow.sandbox.allow-insecure-http:false}") boolean allowInsecureHttp,
            @Value("${agentflow.sandbox.allow-loopback:false}") boolean allowLoopback) {
        return new SandboxPolicy(allowInsecureHttp, allowLoopback);
    }

    /**
     * 出网响应体读取专用有界池：阻塞读可能挂满整个 budget（滴流上游），
     * 与 commonPool 共用会饿死无关并行计算；池满立即拒绝而不是无界排队。
     * 上限可配，默认 32 个并发读取。
     */
    @Bean(destroyMethod = "shutdown")
    public ExecutorService upstreamBodyReadExecutor(
            @Value("${agentflow.upstream.max-concurrent-body-reads:32}") int maxReads) {
        return BoundedBodyReader.newBoundedExecutor(maxReads);
    }

    @Bean
    public BoundedBodyReader boundedBodyReader(ExecutorService upstreamBodyReadExecutor) {
        return new BoundedBodyReader(upstreamBodyReadExecutor);
    }

    @Bean
    public TraceIdFilter traceIdFilter() {
        return new TraceIdFilter();
    }

    @Bean
    public GlobalExceptionHandler globalExceptionHandler() {
        return new GlobalExceptionHandler();
    }

    /** 健康度 = MySQL（连接器与凭据元数据）+ Redis（调用幂等缓存）。 */
    @Bean
    public HealthController healthController(DataSource dataSource, StringRedisTemplate redis) {
        List<HealthProbe> probes = List.of(
                jdbcProbe(dataSource),
                new RedisHealthProbe(redis));
        return new HealthController("connector", probes);
    }

    /** 取一次连接并 isValid(2)：只验证可用性，不触业务读写。 */
    private static HealthProbe jdbcProbe(DataSource dataSource) {
        return () -> {
            try (var connection = dataSource.getConnection()) {
                return connection.isValid(2)
                        ? DependencyHealth.up("mysql")
                        : DependencyHealth.down("mysql", "connection invalid");
            } catch (Exception e) {
                return DependencyHealth.down("mysql", DependencyHealth.summarise(e));
            }
        };
    }
}
