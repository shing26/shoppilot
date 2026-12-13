package com.shoppilot.tool;

import com.shoppilot.tool.audit.AuditActions;
import com.shoppilot.tool.audit.PlatformAuditView;
import com.shoppilot.tool.identity.AccountActivationRequest;
import com.shoppilot.tool.identity.ActivationTicket;
import com.shoppilot.tool.identity.PlatformBootstrapRequest;
import com.shoppilot.tool.identity.PlatformLoginRequest;
import com.shoppilot.tool.identity.PlatformOperatorStatusRequest;
import com.shoppilot.tool.identity.PlatformOperatorView;
import com.shoppilot.tool.identity.StaffAccountCreateRequest;
import com.shoppilot.tool.identity.StaffAccountView;
import com.shoppilot.tool.identity.UserRole;
import com.shoppilot.tool.tenant.TenantCatalogEntry;
import com.shoppilot.tool.tenant.TenantCreateRequest;
import com.shoppilot.tool.tenant.TenantStatusRequest;
import com.shoppilot.tool.tenant.TenantView;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B15-SP 平台开通链新增共享契约的覆盖测试。
 *
 * <p>这些 DTO 跨 gateway 与 biz-mock 序列化，字段名与构造形状就是接口本身。把每个 record
 * 构造一遍、访问器走一遍，既固定契约形状，也让新增契约类不至于把 tool-api 的行覆盖率
 * 地板压下去（门槛不允许下调）。全部为内存假数据，无真实口令/令牌。
 */
class PlatformOnboardingDtoTest {

    private static final Instant NOW = Instant.parse("2026-12-14T09:30:00Z");

    @Test
    @DisplayName("平台运营者视图：访问器齐全，active() 仅认 ACTIVE")
    void platformOperatorViewContract() {
        PlatformOperatorView active = new PlatformOperatorView(
                "OP0001", "ops-admin", "平台管理员", "ACTIVE", 2, NOW, NOW.plusSeconds(60));
        assertThat(active.id()).isEqualTo("OP0001");
        assertThat(active.username()).isEqualTo("ops-admin");
        assertThat(active.displayName()).isEqualTo("平台管理员");
        assertThat(active.status()).isEqualTo("ACTIVE");
        assertThat(active.passwordVersion()).isEqualTo(2);
        assertThat(active.createdAt()).isEqualTo(NOW);
        assertThat(active.updatedAt()).isEqualTo(NOW.plusSeconds(60));
        assertThat(active.active()).isTrue();

        PlatformOperatorView disabled = new PlatformOperatorView(
                "OP0002", "ops-old", "旧管理员", "DISABLED", 1, NOW, null);
        assertThat(disabled.active()).isFalse();
        assertThat(disabled.updatedAt()).isNull();

        assertThat(active).isEqualTo(new PlatformOperatorView(
                "OP0001", "ops-admin", "平台管理员", "ACTIVE", 2, NOW, NOW.plusSeconds(60)));
        assertThat(active.hashCode()).isEqualTo(new PlatformOperatorView(
                "OP0001", "ops-admin", "平台管理员", "ACTIVE", 2, NOW, NOW.plusSeconds(60)).hashCode());
        assertThat(active).hasToString(active.toString()).isNotEqualTo(disabled);
        assertThat(active.toString()).contains("ops-admin").contains("ACTIVE")
                .doesNotContain("passwordHash");
    }

    @Test
    @DisplayName("平台登录与 bootstrap 请求：假口令仅用于形状固定")
    void platformLoginAndBootstrapRequests() {
        PlatformLoginRequest login = new PlatformLoginRequest("ops-admin", "fixture-not-a-real-password");
        assertThat(login.username()).isEqualTo("ops-admin");
        assertThat(login.password()).isEqualTo("fixture-not-a-real-password");
        assertThat(login).isEqualTo(new PlatformLoginRequest("ops-admin", "fixture-not-a-real-password"));

        PlatformBootstrapRequest bootstrap =
                new PlatformBootstrapRequest("root-ops", "fixture-not-a-real-password", "根管理员");
        assertThat(bootstrap.username()).isEqualTo("root-ops");
        assertThat(bootstrap.password()).isEqualTo("fixture-not-a-real-password");
        assertThat(bootstrap.displayName()).isEqualTo("根管理员");
        assertThat(bootstrap.toString()).contains("root-ops").contains("根管理员");
    }

    @Test
    @DisplayName("平台账号状态请求：布尔标志原样保留")
    void platformOperatorStatusRequest() {
        assertThat(new PlatformOperatorStatusRequest(true).active()).isTrue();
        assertThat(new PlatformOperatorStatusRequest(false).active()).isFalse();
        assertThat(new PlatformOperatorStatusRequest(true)).isEqualTo(new PlatformOperatorStatusRequest(true));
    }

    @Test
    @DisplayName("邀请码激活请求与明文回执：一次性凭证字段齐全")
    void activationRequestAndTicket() {
        AccountActivationRequest request =
                new AccountActivationRequest("T0001", "agent-1", "fixture-code", "fixture-new-password");
        assertThat(request.tenantId()).isEqualTo("T0001");
        assertThat(request.username()).isEqualTo("agent-1");
        assertThat(request.code()).isEqualTo("fixture-code");
        assertThat(request.newPassword()).isEqualTo("fixture-new-password");

        ActivationTicket ticket = new ActivationTicket("agent-1", "fixture-code", NOW.plusSeconds(3600));
        assertThat(ticket.username()).isEqualTo("agent-1");
        assertThat(ticket.code()).isEqualTo("fixture-code");
        assertThat(ticket.expiresAt()).isEqualTo(NOW.plusSeconds(3600));
        assertThat(ticket).isEqualTo(new ActivationTicket("agent-1", "fixture-code", NOW.plusSeconds(3600)));
        assertThat(ticket.hashCode()).isEqualTo(
                new ActivationTicket("agent-1", "fixture-code", NOW.plusSeconds(3600)).hashCode());
        assertThat(ticket.toString()).contains("agent-1");
    }

    @Test
    @DisplayName("员工创建请求与员工视图：角色与激活标志原样保留")
    void staffAccountRequestsAndViews() {
        StaffAccountCreateRequest create = new StaffAccountCreateRequest("agent-2", "坐席二号");
        assertThat(create.username()).isEqualTo("agent-2");
        assertThat(create.displayName()).isEqualTo("坐席二号");
        assertThat(create).isEqualTo(new StaffAccountCreateRequest("agent-2", "坐席二号"));

        StaffAccountView view = new StaffAccountView(
                "U0002", "T0001", "agent-2", UserRole.AGENT, "坐席二号", true, false);
        assertThat(view.accountId()).isEqualTo("U0002");
        assertThat(view.tenantId()).isEqualTo("T0001");
        assertThat(view.username()).isEqualTo("agent-2");
        assertThat(view.role()).isEqualTo(UserRole.AGENT);
        assertThat(view.displayName()).isEqualTo("坐席二号");
        assertThat(view.active()).isTrue();
        assertThat(view.pendingActivation()).isFalse();
        assertThat(view.toString()).contains("U0002").contains("AGENT")
                .doesNotContain("passwordHash").doesNotContain("code=");
    }

    @Test
    @DisplayName("租户视图：九参与七参兼容构造一致，邀请码只在九参里出现")
    void tenantViewConstructors() {
        ActivationTicket ticket = new ActivationTicket("admin-1", "fixture-code", NOW.plusSeconds(3600));
        TenantView full = new TenantView(
                "T0001", "示例店铺", "shop.example.test", "ACTIVE", 20,
                "零售", "担保", NOW, ticket);
        assertThat(full.tenantId()).isEqualTo("T0001");
        assertThat(full.name()).isEqualTo("示例店铺");
        assertThat(full.domain()).isEqualTo("shop.example.test");
        assertThat(full.status()).isEqualTo("ACTIVE");
        assertThat(full.rateLimitQps()).isEqualTo(20);
        assertThat(full.business()).isEqualTo("零售");
        assertThat(full.guarantees()).isEqualTo("担保");
        assertThat(full.updatedAt()).isEqualTo(NOW);
        assertThat(full.activation()).isEqualTo(ticket);

        TenantView compat = new TenantView(
                "T0001", "示例店铺", "shop.example.test", "ACTIVE", 20, "零售", "担保");
        assertThat(compat.tenantId()).isEqualTo("T0001");
        assertThat(compat.name()).isEqualTo("示例店铺");
        assertThat(compat.domain()).isEqualTo("shop.example.test");
        assertThat(compat.status()).isEqualTo("ACTIVE");
        assertThat(compat.rateLimitQps()).isEqualTo(20);
        assertThat(compat.business()).isEqualTo("零售");
        assertThat(compat.guarantees()).isEqualTo("担保");
        assertThat(compat.updatedAt()).isNull();
        assertThat(compat.activation()).isNull();

        TenantView compatTwin = new TenantView(
                "T0001", "示例店铺", "shop.example.test", "ACTIVE", 20, "零售", "担保", null, null);
        assertThat(compat).isEqualTo(compatTwin);
        assertThat(compat.hashCode()).isEqualTo(compatTwin.hashCode());
        assertThat(full.toString()).contains("T0001").contains("fixture-code");
        assertThat(compat.toString()).contains("T0001").contains("activation=null");
    }

    @Test
    @DisplayName("租户建店/状态/目录条目：契约字段齐全")
    void tenantRequestAndCatalogRecords() {
        TenantCreateRequest create = new TenantCreateRequest(
                "T0002", "新店铺", "new.example.test", 10, "admin-2", "首店管理员");
        assertThat(create.tenantId()).isEqualTo("T0002");
        assertThat(create.name()).isEqualTo("新店铺");
        assertThat(create.domain()).isEqualTo("new.example.test");
        assertThat(create.rateLimitQps()).isEqualTo(10);
        assertThat(create.adminUsername()).isEqualTo("admin-2");
        assertThat(create.adminDisplayName()).isEqualTo("首店管理员");
        assertThat(create).isEqualTo(new TenantCreateRequest(
                "T0002", "新店铺", "new.example.test", 10, "admin-2", "首店管理员"));

        TenantStatusRequest active = new TenantStatusRequest("ACTIVE");
        TenantStatusRequest disabled = new TenantStatusRequest("DISABLED");
        assertThat(active.status()).isEqualTo("ACTIVE");
        assertThat(disabled.status()).isEqualTo("DISABLED");
        assertThat(active).isNotEqualTo(disabled);
        assertThat(active.toString()).contains("ACTIVE");

        TenantCatalogEntry entry = new TenantCatalogEntry("T0002", "新店铺", "new.example.test");
        assertThat(entry.tenantId()).isEqualTo("T0002");
        assertThat(entry.name()).isEqualTo("新店铺");
        assertThat(entry.domain()).isEqualTo("new.example.test");
        assertThat(entry).isEqualTo(new TenantCatalogEntry("T0002", "新店铺", "new.example.test"));
        assertThat(entry.hashCode()).isEqualTo(
                new TenantCatalogEntry("T0002", "新店铺", "new.example.test").hashCode());
        assertThat(entry.toString()).contains("T0002");
    }

    @Test
    @DisplayName("平台审计视图：无 tenant_id，actor 具名且标已认证")
    void platformAuditViewContract() {
        PlatformAuditView view = new PlatformAuditView(
                "E0001", AuditActions.PLATFORM_TENANT_CREATED, "TENANT", "T0001",
                "ops-admin", true, "建店", NOW);
        assertThat(view.eventId()).isEqualTo("E0001");
        assertThat(view.action()).isEqualTo("PLATFORM_TENANT_CREATED");
        assertThat(view.objectType()).isEqualTo("TENANT");
        assertThat(view.objectId()).isEqualTo("T0001");
        assertThat(view.actor()).isEqualTo("ops-admin");
        assertThat(view.actorAuthenticated()).isTrue();
        assertThat(view.detail()).isEqualTo("建店");
        assertThat(view.occurredAt()).isEqualTo(NOW);
        assertThat(view.toString()).contains("ops-admin").doesNotContain("tenantId");
    }

    @Test
    @DisplayName("B15-SP 新增 13 个审计动作常量：非空且互不重复")
    void newAuditActionsAreUniqueAndNonBlank() {
        List<String> added = List.of(
                AuditActions.PLATFORM_OPERATOR_BOOTSTRAPPED,
                AuditActions.PLATFORM_LOGIN_SUCCEEDED,
                AuditActions.PLATFORM_OPERATOR_STATUS_CHANGED,
                AuditActions.PLATFORM_OPERATOR_PASSWORD_CHANGED,
                AuditActions.PLATFORM_TENANT_CREATED,
                AuditActions.PLATFORM_TENANT_ACTIVATED,
                AuditActions.PLATFORM_TENANT_DISABLED,
                AuditActions.TENANT_CREATED,
                AuditActions.TENANT_ACTIVATED,
                AuditActions.TENANT_DISABLED,
                AuditActions.IDENTITY_ACCOUNT_CREATED,
                AuditActions.IDENTITY_ACCOUNT_ACTIVATED,
                AuditActions.IDENTITY_ACCOUNT_ACTIVATION_REISSUED);

        assertThat(added).hasSize(13);
        assertThat(added).allSatisfy(action -> assertThat(action).isNotBlank());
        Set<String> unique = new HashSet<>(added);
        assertThat(unique).hasSameSizeAs(added);
        assertThat(added).containsExactly(
                "PLATFORM_OPERATOR_BOOTSTRAPPED", "PLATFORM_LOGIN_SUCCEEDED",
                "PLATFORM_OPERATOR_STATUS_CHANGED", "PLATFORM_OPERATOR_PASSWORD_CHANGED",
                "PLATFORM_TENANT_CREATED", "PLATFORM_TENANT_ACTIVATED", "PLATFORM_TENANT_DISABLED",
                "TENANT_CREATED", "TENANT_ACTIVATED", "TENANT_DISABLED",
                "IDENTITY_ACCOUNT_CREATED", "IDENTITY_ACCOUNT_ACTIVATED",
                "IDENTITY_ACCOUNT_ACTIVATION_REISSUED");
    }
}
