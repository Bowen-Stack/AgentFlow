package com.agentflow.connector.service;

import com.agentflow.connector.crypto.CredentialCipher;
import com.agentflow.connector.domain.ConnectorRepository;
import com.agentflow.connector.domain.ConnectorRepository.ConnectorRow;
import com.agentflow.connector.domain.ConnectorRepository.CredentialRow;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 连接器出网凭据注入（从 ConnectorInvoker 拆出）：NONE / API Key / BASIC / OAUTH2。
 *
 * <p>凭据只在本进程内存中短暂以明文存在，注入 header 后即丢弃；日志与返回体都不含凭据。
 * OAUTH2 access token 过期且有 refresh_token 时透明刷新并写回（服务端可能轮换 refresh_token）。
 */
final class ConnectorAuthApplier {

    private static final Logger log = LoggerFactory.getLogger(ConnectorAuthApplier.class);

    private final ConnectorRepository repo;
    private final CredentialCipher cipher;
    private final SandboxPolicy sandbox;
    private final HttpClient http;
    private final BoundedBodyReader bodyReader;

    ConnectorAuthApplier(ConnectorRepository repo, CredentialCipher cipher, SandboxPolicy sandbox,
                         HttpClient http, BoundedBodyReader bodyReader) {
        this.repo = repo;
        this.cipher = cipher;
        this.sandbox = sandbox;
        this.http = http;
        this.bodyReader = bodyReader;
    }

    /** 按连接 authType 为其注入认证 header；凭据缺失/过期/密钥版本不匹配抛 CredentialException。 */
    void apply(HttpRequest.Builder builder, ConnectorRow connector, JsonNode config,
               String tenantId) {
        String authType = connector.authType();
        if ("NONE".equals(authType)) {
            return;
        }
        CredentialRow credential = repo.findCredential(connector.id())
                .orElseThrow(() -> new ConnectorInvoker.CredentialException("CONN-CREDENTIAL-001",
                        "credential not configured"));
        if (!credential.tenantId().equals(connector.tenantId())) {
            throw new ConnectorInvoker.CredentialException("CONN-CREDENTIAL-001",
                    "credential tenant mismatch");
        }
        byte[] aad = CredentialCipher.aad(connector.id(), connector.tenantId());
        if ("OAUTH2".equals(authType)) {
            if (credential.oauthToken() == null) {
                throw new ConnectorInvoker.CredentialException("CONN-CREDENTIAL-001",
                        "oauth token not configured");
            }
            // 过期且有 refresh_token 时透明刷新，避免调用方因 access token 过期直接失败
            JsonNode token = resolveOauthToken(connector, config, credential, aad);
            String type = token.path("tokenType").asText("Bearer");
            builder.header("Authorization", type + " " + token.path("accessToken").asText());
            return;
        }
        if (credential.secret() == null) {
            throw new ConnectorInvoker.CredentialException("CONN-CREDENTIAL-001",
                    "secret not configured");
        }
        String secret = new String(cipher.open(credential.secret(), aad,
                credential.keyId() == null ? cipher.keyId() : credential.keyId()),
                StandardCharsets.UTF_8);
        if ("BASIC".equals(authType)) {
            builder.header("Authorization",
                    "Basic " + Base64.getEncoder().encodeToString(
                            secret.getBytes(StandardCharsets.UTF_8)));
        } else {
            String headerName = config.path("auth").path("headerName").asText("X-API-Key");
            builder.header(headerName, authValue(config, secret));
        }
    }

    /**
     * 凭据头取值。OpenAI 兼容端点要求 {@code Authorization: Bearer sk-xxx}，即密文前要加固定
     * 前缀；前缀由连接配置声明（{@code auth.valuePrefix}），默认空以兼容既有连接器。
     *
     * <p>前缀来自配置而非用户输入的密钥，仍做字符校验：header 值里出现 CR/LF 会被 JDK 拒绝，
     * 但报错发生在出网时，早失败并给出明确原因更利于排查。
     */
    static String authValue(JsonNode config, String secret) {
        String prefix = config.path("auth").path("valuePrefix").asText("");
        if (prefix.isEmpty()) {
            return secret;
        }
        if (prefix.length() > 32 || prefix.chars().anyMatch(c -> c < 0x20 || c > 0x7e)) {
            throw new ConnectorInvoker.CredentialException("CONN-CONFIG-001",
                    "auth.valuePrefix malformed");
        }
        return prefix + secret;
    }

    /**
     * 解析 OAUTH2 access token。过期时若有 refresh_token 则透明刷新并写回，
     * 否则抛过期错误；未过期或无过期时间直接返回。
     */
    private JsonNode resolveOauthToken(ConnectorRow connector, JsonNode config,
                                       CredentialRow credential, byte[] aad) {
        JsonNode token;
        try {
            token = ConnectorInvoker.JSON.readTree(cipher.open(credential.oauthToken(), aad,
                    credential.keyId() == null ? cipher.keyId() : credential.keyId()));
        } catch (Exception e) {
            throw new ConnectorInvoker.CredentialException("CONN-CREDENTIAL-002",
                    "oauth token unreadable");
        }
        long expiresAt = token.path("expiresAt").asLong(0);
        if (expiresAt <= 0 || expiresAt >= System.currentTimeMillis() / 1000) {
            return token;
        }
        String refreshToken = token.path("refreshToken").asText("");
        if (refreshToken.isBlank()) {
            throw new ConnectorInvoker.CredentialException("CONN-CREDENTIAL-EXPIRED",
                    "oauth token expired");
        }
        return refreshOauthToken(connector, config, credential, aad, refreshToken);
    }

    /**
     * 用 refresh_token 换新 access_token 并写回凭据。服务端可能轮换 refresh_token，
     * 一并落库；刷新失败按过期处理（重试无益，需管理员重新授权）。
     */
    private JsonNode refreshOauthToken(ConnectorRow connector, JsonNode config,
                                       CredentialRow credential, byte[] aad,
                                       String refreshToken) {
        JsonNode oauth = config.path("oauth");
        String tokenUrl = oauth.path("tokenUrl").asText("");
        if (tokenUrl.isBlank()) {
            throw new ConnectorInvoker.CredentialException("CONN-CREDENTIAL-001",
                    "oauth.tokenUrl required");
        }
        URI uri = sandbox.validate(tokenUrl, oauthHosts(config));
        if (credential.secret() == null) {
            throw new ConnectorInvoker.CredentialException("CONN-CREDENTIAL-001",
                    "oauth client secret not configured");
        }
        String clientSecret = new String(cipher.open(credential.secret(), aad,
                credential.keyId() == null ? cipher.keyId() : credential.keyId()),
                StandardCharsets.UTF_8);
        String form = "grant_type=refresh_token"
                + "&refresh_token=" + URLEncoder.encode(refreshToken, StandardCharsets.UTF_8)
                + "&client_id=" + URLEncoder.encode(oauth.path("clientId").asText(""),
                        StandardCharsets.UTF_8)
                + "&client_secret=" + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8);
        try {
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<InputStream> response = http.send(request,
                    HttpResponse.BodyHandlers.ofInputStream());
            byte[] payload;
            try (InputStream stream = response.body()) {
                payload = bodyReader.readBody(stream, ConnectorInvoker.MAX_RESPONSE_BYTES,
                        Duration.ofSeconds(10));
            }
            if (payload == null || response.statusCode() >= 400) {
                throw new ConnectorInvoker.CredentialException("CONN-CREDENTIAL-EXPIRED",
                        "oauth refresh failed");
            }
            JsonNode refreshed = ConnectorInvoker.JSON.readTree(payload);
            String accessToken = refreshed.path("access_token").asText("");
            if (accessToken.isBlank()) {
                throw new ConnectorInvoker.CredentialException("CONN-CREDENTIAL-EXPIRED",
                        "oauth refresh returned no access_token");
            }
            long expiresIn = refreshed.path("expires_in").asLong(0);
            Map<String, Object> stored = new LinkedHashMap<>();
            stored.put("accessToken", accessToken);
            stored.put("tokenType", refreshed.path("token_type").asText("Bearer"));
            stored.put("scope", refreshed.path("scope").asText(""));
            String rotated = refreshed.path("refresh_token").asText(refreshToken);
            if (!rotated.isBlank()) {
                stored.put("refreshToken", rotated);
            }
            stored.put("expiresAt", expiresIn > 0
                    ? System.currentTimeMillis() / 1000 + expiresIn : 0);
            byte[] sealed = cipher.seal(
                    ConnectorInvoker.JSON.writeValueAsString(stored)
                            .getBytes(StandardCharsets.UTF_8), aad);
            repo.upsertCredential(UUID.randomUUID().toString(), connector.id(), connector.tenantId(),
                    credential.secret(), sealed, cipher.keyId(),
                    expiresIn > 0 ? new Timestamp(System.currentTimeMillis() + expiresIn * 1000) : null,
                    stored.get("scope").toString());
            return ConnectorInvoker.JSON.valueToTree(stored);
        } catch (ConnectorInvoker.CredentialException e) {
            throw e;
        } catch (Exception e) {
            log.warn("oauth refresh failed for connector {}: {}", connector.id(), e.toString());
            throw new ConnectorInvoker.CredentialException("CONN-CREDENTIAL-EXPIRED",
                    "oauth refresh failed");
        }
    }

    /** oauth.allowedHosts 优先，缺省回退顶层 allowedHosts。 */
    private List<String> oauthHosts(JsonNode config) {
        JsonNode oauth = config.path("oauth");
        JsonNode node = oauth.path("allowedHosts").isMissingNode()
                ? config.path("allowedHosts") : oauth.path("allowedHosts");
        return ConnectorInvoker.JSON.convertValue(node,
                ConnectorInvoker.JSON.getTypeFactory().constructCollectionType(List.class,
                        String.class));
    }
}
