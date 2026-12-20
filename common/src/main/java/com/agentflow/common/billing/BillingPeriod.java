package com.agentflow.common.billing;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;

/**
 * 计费/用量账期的唯一时间口径（AF3-41）。
 *
 * <p>历史实现里账期在 Java 侧固定按 Asia/Shanghai 计算，而管理端账期校验与用量日统计
 * 又各自调用 {@code YearMonth.now()} / {@code LocalDate.now()}（跟随 JVM 默认时区）。
 * 部署在 UTC 主机或跨月边界时，同一个月度额度会被拆成两个账期。所有与账期相关的
 * 「当前月份 / 今天」都应从这里取，时区由 {@code agentflow.billing.timezone} 配置
 * （默认 Asia/Shanghai，与既有行为一致）。
 *
 * <p>这里用静态状态承载配置：现有调用点（Mapper 静态方法、纯计算工具）无法注入 Bean，
 * 而每个服务进程只加载一份配置；配置非法时立刻抛出，不让错误时区静默生效。
 */
public final class BillingPeriod {

    public static final String DEFAULT_ZONE = "Asia/Shanghai";
    public static final String ZONE_PROPERTY = "agentflow.billing.timezone";
    public static final String ZONE_ENV = "AF_BILLING_TIMEZONE";

    private static volatile ZoneId zone = resolveInitial();

    private BillingPeriod() {
    }

    private static ZoneId resolveInitial() {
        String raw = System.getProperty(ZONE_PROPERTY);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(ZONE_ENV);
        }
        return parse(raw);
    }

    /** 由各服务的 Spring 配置在启动时调用（application.yml 属性优先于环境变量）。 */
    public static void configure(String timezone) {
        zone = parse(timezone);
    }

    private static ZoneId parse(String raw) {
        String value = raw == null || raw.isBlank() ? DEFAULT_ZONE : raw.trim();
        try {
            return ZoneId.of(value);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(
                    "invalid billing timezone (property " + ZONE_PROPERTY + " / env "
                            + ZONE_ENV + "): " + value, e);
        }
    }

    public static ZoneId zone() {
        return zone;
    }

    /** 当前账期 yyyy-MM。 */
    public static String currentPeriod() {
        return YearMonth.now(zone).toString();
    }

    /** 用量统计里的「今天」，与账期同一时区。 */
    public static LocalDate today() {
        return LocalDate.now(zone);
    }

    /** 指定瞬间所在账期（测试与历史数据换算用）。 */
    public static String periodOf(java.time.Instant instant) {
        return YearMonth.from(instant.atZone(zone)).toString();
    }

    /** 账期起点（含），格式 yyyy-MM-dd HH:mm:ss，按配置时区的墙钟时间。 */
    public static String periodStart(String period) {
        return YearMonth.parse(period).atDay(1).atStartOfDay()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    /** 账期终点（不含），即下一账期起点。 */
    public static String periodEndExclusive(String period) {
        return YearMonth.parse(period).plusMonths(1).atDay(1).atStartOfDay()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }
}