package com.agentflow.connector.service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * OpenAI 兼容 {@code /models} 响应的白名单字段解析（从 ConnectorInvoker 拆出）。
 *
 * <p>只搬白名单字段（id / 上下文窗口 / 输出上限 / 模态 / 参数 / 思考强度开关）——探测结果
 * 会写进连接配置并落库，上游 {@code /models} 的 owner、created、权限等字段与选模型无关。
 * 纯静态、无状态，便于单独单测。
 */
final class ModelCatalogParser {

    private static final int MAX_MODEL_ENTRIES = 200;
    private static final int MAX_MODEL_ID_LENGTH = 200;
    /** 模态与参数列表都只用于展示，截断到前 16 项足够，也避免配置体积被上游撑大。 */
    private static final int MAX_FIELD_ENTRIES = 16;

    private ModelCatalogParser() {
    }

    /**
     * 从 OpenAI 兼容响应里取 {@code data[]}：按 id 去重排序，条数、id 长度与列表字段都截断。
     *
     * <p>探测结果会被写进连接配置并落库，所以这里只搬白名单字段——上游 {@code /models} 还有
     * owner、created、权限等与选模型无关的内容，多搬一个就多一份会过期的数据。
     */
    static List<ConnectorInvoker.ModelItem> modelItems(Map<String, Object> body) {
        Object raw = body.get("data");
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        Map<String, ConnectorInvoker.ModelItem> byId = new TreeMap<>();
        for (Object entry : list) {
            if (!(entry instanceof Map<?, ?> map)) {
                continue;
            }
            String id = modelId(map.get("id"));
            if (id == null) {
                continue;
            }
            byId.putIfAbsent(id, new ConnectorInvoker.ModelItem(id, contextWindow(map),
                    maxOutputTokens(map), modalities(map), parameters(map), supportsEffort(map)));
            if (byId.size() >= MAX_MODEL_ENTRIES) {
                break;
            }
        }
        return List.copyOf(byId.values());
    }

    private static String modelId(Object value) {
        if (!(value instanceof String text) || text.isBlank()) {
            return null;
        }
        String trimmed = text.trim();
        return trimmed.length() > MAX_MODEL_ID_LENGTH
                ? trimmed.substring(0, MAX_MODEL_ID_LENGTH) : trimmed;
    }

    private static Integer positiveInt(Object value) {
        if (!(value instanceof Number number)) {
            return null;
        }
        long parsed = number.longValue();
        return parsed <= 0 ? null : (int) Math.min(parsed, Integer.MAX_VALUE);
    }

    private static Integer firstInt(Map<?, ?> source, String... names) {
        for (String name : names) {
            Integer found = positiveInt(source.get(name));
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static Integer contextWindow(Map<?, ?> item) {
        return firstInt(item, "context_length", "context_window", "max_context_length",
                "max_model_len");
    }

    /** 输出上限有的端点写在顶层，有的挂在 {@code top_provider} 下。 */
    private static Integer maxOutputTokens(Map<?, ?> item) {
        Integer direct = firstInt(item, "max_output_tokens", "max_completion_tokens", "max_tokens");
        if (direct != null) {
            return direct;
        }
        return item.get("top_provider") instanceof Map<?, ?> top
                ? firstInt(top, "max_completion_tokens", "max_output_tokens") : null;
    }

    /** 输入模态可能写在顶层，也可能挂在 {@code architecture} 下，两种都认。 */
    private static List<String> modalities(Map<?, ?> item) {
        for (Object source : new Object[] {item, item.get("architecture")}) {
            if (source instanceof Map<?, ?> map) {
                List<String> values = strings(map.get("input_modalities"));
                if (!values.isEmpty()) {
                    return values;
                }
            }
        }
        return List.of();
    }

    private static List<String> parameters(Map<?, ?> item) {
        return strings(item.get("supported_parameters"));
    }

    /** {@code effort.supported_levels} 这类「思考强度」开关只有推理型模型才会给。 */
    private static boolean supportsEffort(Map<?, ?> item) {
        return item.get("effort") instanceof Map<?, ?> effort
                && effort.get("supported_levels") instanceof List<?> levels
                && !levels.isEmpty();
    }

    private static List<String> strings(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        Set<String> values = new LinkedHashSet<>();
        for (Object entry : list) {
            if (!(entry instanceof String text) || text.isBlank()) {
                continue;
            }
            values.add(text.trim().toLowerCase(Locale.ROOT));
            if (values.size() >= MAX_FIELD_ENTRIES) {
                break;
            }
        }
        return List.copyOf(values);
    }
}
