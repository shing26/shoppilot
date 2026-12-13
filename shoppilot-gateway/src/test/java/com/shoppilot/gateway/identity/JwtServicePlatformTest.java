package com.shoppilot.gateway.identity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.tool.identity.UserRole;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B15-SP / ADR 0093 / AC13：平台令牌与租户令牌分轨，同一签名密钥，互不互换。
 *
 * <p>平台令牌带 scope=PLATFORM、sub/usr/pv，无 tid/cid；租户令牌反之。
 * 验签两侧都显式拒绝对方，防「改 Header 即可越权」与交叉接受。
 */
class JwtServicePlatformTest {

    /** 显然伪造的测试密钥，仅用于本地 JWT 签名；不是任何真实凭证。 */
    private static final String FAKE_SECRET = "unit-test-fake-signing-key-0000000001";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JwtService jwt = new JwtService(FAKE_SECRET);

    @Test
    @DisplayName("issuePlatform/verifyPlatform 往返：identity 带 operator/sub/usr/pv，conversationId 来自请求")
    void platformRoundTrip() {
        String token = jwt.issuePlatform("OP-7", "platform-admin", 4);

        Optional<PlatformContext.Identity> verified = jwt.verifyPlatform(token, "conv-p7");

        assertThat(verified).isPresent();
        assertThat(verified.get().operatorId()).isEqualTo("OP-7");
        assertThat(verified.get().username()).isEqualTo("platform-admin");
        assertThat(verified.get().conversationId()).isEqualTo("conv-p7");
        assertThat(verified.get().passwordVersion()).isEqualTo(4);
    }

    @Test
    @DisplayName("平台令牌的 payload：scope=PLATFORM、sub/usr/pv 齐备，无 tid/cid")
    void platformClaimsShape() throws Exception {
        String token = jwt.issuePlatform("OP-7", "platform-admin", 4);
        JsonNode claims = payload(token);

        assertThat(claims.path("scope").asText()).isEqualTo("PLATFORM");
        assertThat(claims.path("sub").asText()).isEqualTo("OP-7");
        assertThat(claims.path("usr").asText()).isEqualTo("platform-admin");
        assertThat(claims.path("pv").asInt()).isEqualTo(4);
        assertThat(claims.path("typ").asText()).isEqualTo("access");
        assertThat(claims.has("tid")).isFalse();
        assertThat(claims.has("cid")).isFalse();
    }

    @Test
    @DisplayName("verify（租户验签）拒绝平台令牌")
    void tenantVerifyRejectsPlatformToken() {
        String platform = jwt.issuePlatform("OP-7", "platform-admin", 1);

        assertThat(jwt.verify(platform, "conv")).isEmpty();
    }

    @Test
    @DisplayName("verifyPlatform 拒绝租户令牌（普通 / 带角色 / 带账号）")
    void platformVerifyRejectsTenantTokens() {
        assertThat(jwt.verifyPlatform(jwt.issue("T001", "C001"), "conv")).isEmpty();
        assertThat(jwt.verifyPlatform(jwt.issue("T001", "C001", UserRole.ADMIN, "U-1", "admin1"), "conv")).isEmpty();
        assertThat(jwt.verifyPlatform(jwt.issueAccess("T001", "C001", UserRole.AGENT, "U-2", "agent1", 2), "conv"))
                .isEmpty();
    }

    @Test
    @DisplayName("过期平台令牌被拒（测试缝指定负 TTL）")
    void expiredPlatformTokenRejected() {
        String expired = jwt.issuePlatform("OP-7", "platform-admin", 1, Duration.ofSeconds(-30));

        assertThat(jwt.verifyPlatform(expired, "conv")).isEmpty();
    }

    @Test
    @DisplayName("伪造签名 / 非法串的平台令牌被拒")
    void forgedPlatformTokenRejected() {
        JwtService otherKey = new JwtService("another-fake-test-signing-key-not-the-same-one-0002");
        assertThat(jwt.verifyPlatform(otherKey.issuePlatform("OP-7", "platform-admin", 1), "conv")).isEmpty();
        assertThat(jwt.verifyPlatform("not-a-jwt", "conv")).isEmpty();
    }

    @Test
    @DisplayName("平台令牌缺 sub/usr 或夹带 tid 时拒绝（签发侧被污染即拒收）")
    void malformedPlatformClaimsRejected() {
        // 缺 scope / sub / usr
        assertThat(jwt.verifyPlatform(signed(c -> {}), "conv")).isEmpty();
        assertThat(jwt.verifyPlatform(signed(b -> b.claim("scope", "PLATFORM")
                .claim("usr", "admin")), "conv")).isEmpty();
        assertThat(jwt.verifyPlatform(signed(b -> b.claim("scope", "PLATFORM")
                .claim("sub", "OP-7")), "conv")).isEmpty();
        // 带 scope/sub/usr 但夹带 tid → 污染，拒收
        assertThat(jwt.verifyPlatform(signed(b -> b.claim("scope", "PLATFORM")
                .claim("sub", "OP-7").claim("usr", "admin").claim("tid", "T001")), "conv")).isEmpty();
    }

    /** 解出 JWT payload 的 JSON（只用于断言 claim 形状，不校验签名）。 */
    private static JsonNode payload(String token) throws Exception {
        String[] parts = token.split("\\.");
        assertThat(parts).hasSize(3);
        return JSON.readTree(Base64.getUrlDecoder().decode(parts[1]));
    }

    /** 用与被测服务相同的伪造密钥签一个自定义 claim 的令牌，模拟「签发侧污染」。 */
    private static String signed(java.util.function.Consumer<JwtBuilder> customize) {
        SecretKey key = Keys.hmacShaKeyFor(FAKE_SECRET.getBytes(StandardCharsets.UTF_8));
        Instant now = Instant.now();
        JwtBuilder builder = Jwts.builder()
                .claim("typ", "access")
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(600)));
        customize.accept(builder);
        return builder.signWith(key).compact();
    }
}
