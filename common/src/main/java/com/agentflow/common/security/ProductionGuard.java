package com.agentflow.common.security;

import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 生产环境配置守护（fail-fast）。
 *
 * <p>默认按生产对待：本地开发与单元测试必须显式设置 {@code AF_ENV=dev}（或
 * local/test/development）才能使用仓库内演示配置。「没有声明环境」不再等价于
 * 「可以裸奔」。判定优先级（强信号优先）：
 * <ol>
 * <li>{@code AF_PRODUCTION=true} 或 {@code -Dagentflow.production=true} 强制守护，
 *     即使 {@code AF_ENV=dev} 也不豁免——生产环境里残留的 dev 标记不能关掉守护；</li>
 * <li>{@code AF_ENV=dev/local/test/development} 显式豁免；</li>
 * <li>{@code AF_ENV=production/prod/staging} 或 active profiles 含 prod；</li>
 * <li>以上均未配置时仍开启守护（fail-closed）。</li>
 * </ol>
 *
 * <p>进入守护后，任何仍在使用仓库内 dev 默认值的敏感配置都会在启动期直接拒绝启动，
 * 避免公开仓库中的默认凭证被带入生产。
 */
public final class ProductionGuard {

    public static final String ENV_FLAG = "AF_PRODUCTION";
    public static final String SYS_FLAG = "agentflow.production";
    public static final String ENV_NAME = "AF_ENV";

    /** 仓库中出现过的 dev 默认值：JWT 密钥、内部令牌、凭据主密钥（base64）、DB 弱口令。 */
    private static final Set<String> WEAK_VALUES = Set.of(
            "root",
            "agentflow",
            "dev-internal-token",
            "dev-only-secret-key-0123456789abcdef",
            "ZGV2LW9ubHktY3JlZC1tYXN0ZXIta2V5LTMyYnl0ZXM=");

    /** 明确表示非生产的取值：出现时豁免弱信号（便于本地以 prod profile 调试）；
     *  但显式 AF_PRODUCTION=true 是更强的生产声明，不被 dev 标记覆盖。 */
    private static final Set<String> DEV_MARKERS = Set.of("dev", "local", "test", "development");

    /** 配置示例里的占位符/低熵值（AF-10）：生产守护必须拒绝，而不是只拒绝已知 dev 默认值。 */
    private static final Pattern PLACEHOLDER = Pattern.compile(
            "(?i)(change[_\\- ]?me|changeme|placeholder|replace[_\\- ]?me|replaceme"
                    + "|your[_\\- ]?(secret|token|key|password)|^example|example$|sample"
                    + "|todo|fixme|dummy|insufficient|not[-_ ]?set|\\.\\.\\.|<[^>]+>|\\$\\{[^}]+})");
    private static final int MIN_STRONG_LENGTH = 12;

    private ProductionGuard() {
    }

    /** 是否处于生产守护模式。 */
    public static boolean productionEnabled() {
        return productionEnabled(System.getenv(), System.getProperty(SYS_FLAG));
    }

    /** 可测试的纯判定入口；生产代码只通过上面的环境变量入口调用。 */
    static boolean productionEnabled(Map<String, String> env, String systemFlag) {
        // 显式生产声明最先判定：AF_ENV=dev 残留在生产环境里也不能关掉守护。
        String flag = env.get(ENV_FLAG);
        if (flag == null || flag.isBlank()) {
            flag = systemFlag;
        }
        if (Boolean.parseBoolean(flag)) {
            return true;
        }

        String envName = env.get(ENV_NAME);
        if (envName != null && DEV_MARKERS.contains(envName.trim().toLowerCase(Locale.ROOT))) {
            return false;
        }

        if (envName != null) {
            String normalized = envName.trim().toLowerCase(Locale.ROOT);
            if (normalized.equals("production") || normalized.equals("prod")
                    || normalized.equals("staging")) {
                return true;
            }
        }

        String profiles = env.get("SPRING_PROFILES_ACTIVE");
        if (profiles != null) {
            for (String profile : profiles.split(",")) {
                if (profile.trim().toLowerCase(Locale.ROOT).startsWith("prod")) {
                    return true;
                }
            }
        }
        // 未声明环境时按生产处理；只有上面的 DEV_MARKERS 是显式豁免。
        return true;
    }

    /** 生产环境下拒绝 dev 默认值 / 空值；非生产环境直接放行。 */
    public static void requireStrong(String name, String value) {
        if (!productionEnabled()) {
            return;
        }
        if (isWeakValue(value)) {
            throw new IllegalStateException(
                    "FAIL-FAST: " + name
                            + " still uses a development default, placeholder or low-entropy value."
                            + " Provide a strong random value in production.");
        }
    }

    /**
     * 判断是否属于弱值/占位符/低熵值（AF-10）。包级可见便于纯判定单测。
     *
     * <p>覆盖：已知 dev 默认值、{@code CHANGE_ME_*} / {@code changeme} / {@code <...>} /
     * {@code ${...}} 这类示例占位符、过短值（&lt;12）、去重后字符数 ≤4 的低熵值
     * （如 {@code aaaaaaaaaaaa}、{@code 123412341234}）。
     */
    static boolean isWeakValue(String value) {
        if (value == null || value.isBlank()) {
            return true;
        }
        String trimmed = value.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("dev-") || WEAK_VALUES.contains(trimmed)) {
            return true;
        }
        if (PLACEHOLDER.matcher(trimmed).find()) {
            return true;
        }
        if (trimmed.length() < MIN_STRONG_LENGTH) {
            return true;
        }
        Set<Character> distinct = new HashSet<>();
        for (int i = 0; i < trimmed.length(); i++) {
            distinct.add(trimmed.charAt(i));
            if (distinct.size() > 4) {
                return false;
            }
        }
        return true;
    }

    /** 生产环境要求指定布尔开关为 true（如 cookie-secure）。 */
    public static void requireTrue(String name, boolean value) {
        if (productionEnabled() && !value) {
            throw new IllegalStateException(
                    "FAIL-FAST: " + name + " must be true in production");
        }
    }

    /** 生产环境要求指定环境变量为 true（如数据库 TLS）。 */
    public static void requireEnvTrue(String name) {
        if (productionEnabled()
                && !Boolean.parseBoolean(System.getenv(name))) {
            throw new IllegalStateException(
                    "FAIL-FAST: " + name + " must be true in production");
        }
    }

    /**
     * 生产环境要求指定环境变量明确为 false（如 MySQL 的 allowPublicKeyRetrieval）。
     * 未设置视为 false（安全默认）；仅当显式设为 true 时拒绝启动。
     */
    public static void requireEnvFalse(String name) {
        String value = System.getenv(name);
        if (productionEnabled() && Boolean.parseBoolean(value)) {
            throw new IllegalStateException(
                    "FAIL-FAST: " + name + " must be false/absent in production");
        }
    }

    /**
     * 网关→引擎凭据必须与控制面凭据分离。只做「注入」而不强制分离的话，
     * 拿到控制面共享令牌的人依然可以绕开网关直连引擎 /internal/**。
     */
    public static void requireDistinct(String name, String controlPlaneToken,
                                       String engineToken) {
        if (!productionEnabled()) {
            return;
        }
        if (controlPlaneToken == null || engineToken == null
                || controlPlaneToken.isBlank() || engineToken.isBlank()
                || controlPlaneToken.equals(engineToken)) {
            throw new IllegalStateException(
                    "FAIL-FAST: " + name
                            + " must be a strong value distinct from the control-plane token");
        }
    }

    /**
     * 生产环境数据源账号必须由环境变量**显式注入**，且与 Spring 实际解析出的
     * datasource username 完全一致、不得为 root。
     *
     * <p>只校验 System.getenv 会漏掉两种绕过：{@code --spring.datasource.username=root}
     * 命令行覆盖，以及 {@code SPRING_APPLICATION_JSON} 注入。这里同时比对实际生效值，
     * 覆盖后与 env 不一致一律拒绝启动，least-privilege.sql 的 GRANT 才不会形同虚设。
     */
    public static void requireExplicitDbAccount(String envName, String explicitValue,
                                                 String resolvedValue) {
        if (!productionEnabled()) {
            return;
        }
        if (explicitValue == null || explicitValue.isBlank()
                || resolvedValue == null || resolvedValue.isBlank()
                || !explicitValue.equals(resolvedValue)
                || "root".equalsIgnoreCase(resolvedValue.trim())) {
            throw new IllegalStateException(
                    "FAIL-FAST: " + envName + " must explicitly name the least-privilege DB account "
                            + "that Spring actually uses (not root, not overridden via CLI/JSON)");
        }
    }
}
