package com.agentflow.gateway.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySourcesPropertyResolver;
import org.springframework.core.io.ClassPathResource;

/**
 * dev/prod 配置拆分契约（AF-P1-002 回归）：
 * base 不再携带 dev 密钥默认值；prod 缺任何必填 env 在占位解析期即失败；
 * dev profile 提供本地默认。用与 Spring 启动相同的 Yaml 加载 + 占位解析路径，
 * 不依赖真实数据库/Redis。
 */
class ProfileConfigContractTest {

    private static PropertySourcesPropertyResolver resolver(String... profiles) throws IOException {
        var loader = new YamlPropertySourceLoader();
        var sources = new MutablePropertySources();
        // profile 文件优先于 base，与 Spring Boot 的覆盖顺序一致
        for (String profile : profiles) {
            var resource = new ClassPathResource("application-" + profile + ".yml");
            for (var ps : loader.load(resource.getFilename(), resource)) {
                sources.addLast(ps);
            }
        }
        var base = new ClassPathResource("application.yml");
        for (var ps : loader.load(base.getFilename(), base)) {
            sources.addLast(ps);
        }
        // 刻意不挂 SystemEnvironmentPropertySource：模拟「未注入任何 env」的部署。
        return new PropertySourcesPropertyResolver(sources);
    }

    @Test
    void prodProfileWithoutEnvFailsAtPlaceholderResolution() throws IOException {
        var resolver = resolver("prod");
        assertThatThrownBy(() -> resolver.getProperty("agentflow.jwt.secret"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("AF_JWT_SECRET");
        assertThatThrownBy(() -> resolver.getProperty("agentflow.engine.internal-token"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("AF_ENGINE_INTERNAL_TOKEN");
    }

    @Test
    void baseAloneCarriesNoDevSecretDefaults() throws IOException {
        var resolver = resolver();
        assertThatThrownBy(() -> resolver.getProperty("agentflow.jwt.secret"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("AF_JWT_SECRET");
    }

    @Test
    void devProfileResolvesLocalDefaults() throws IOException {
        var resolver = resolver("dev");
        assertThat(resolver.getProperty("agentflow.jwt.secret"))
                .isEqualTo("dev-only-secret-key-0123456789abcdef");
        assertThat(resolver.getProperty("agentflow.engine.internal-token")).isNotBlank();
    }
}
