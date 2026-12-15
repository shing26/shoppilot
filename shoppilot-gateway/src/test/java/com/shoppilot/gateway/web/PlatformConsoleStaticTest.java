package com.shoppilot.gateway.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B17-SP / AC2、AC3、AC4、AC6、AC7、AC8、AC9、AC10、AC11、AC12：平台控制台静态源码断言。
 *
 * <p>这里只钉静态页的契约形状：视图、端点、内存令牌、一次性邀请码、状态动作与诚实性文案。
 * 浏览器行为由 {@code scripts/verify-platform-console.mjs} 活体冒烟补足。
 */
class PlatformConsoleStaticTest {

    private static final String HTML_PATH = "static/platform/index.html";
    private static final String JS_PATH = "static/platform/app.js";
    private static final String CSS_PATH = "static/platform/platform.css";

    private static String resource(String path) throws IOException {
        try (var input = new ClassPathResource(path).getInputStream()) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("平台页壳：登录 + 租户/审计两个页签，模块脚本与样式同源")
    void shellAndModuleAssets() throws IOException {
        String html = resource(HTML_PATH);
        String app = resource(JS_PATH);

        assertThat(html).contains(
                "id=\"login-view\"", "id=\"login-form\"", "id=\"login-username\"", "id=\"login-password\"",
                "id=\"console-view\"", "id=\"operator-name\"", "id=\"logout-button\"",
                "id=\"tab-tenants\"", "id=\"tab-audit\"",
                "id=\"tenants-panel\"", "id=\"audit-panel\"",
                "id=\"tenants-table\"", "id=\"tenants-body\"", "id=\"tenants-error\"", "id=\"tenants-retry\"",
                "id=\"audit-table\"", "id=\"audit-body\"", "id=\"audit-error\"", "id=\"audit-retry\"",
                "<script type=\"module\" src=\"/platform/app.js\"></script>",
                "href=\"/platform/platform.css\"");
        assertThat(app).contains(
                "/auth/platform/login",
                "/api/v1/support/platform/tenants",
                "/api/v1/support/platform/audit",
                "Authorization",
                "Bearer ",
                "switchTab",
                "enterConsole",
                "leaveConsole",
                "handleUnauthorized",
                "logout");
    }

    @Test
    @DisplayName("AC2/AC3：令牌只在模块闭包；不落盘、不拼 URL、不自动重试 401")
    void tokenStaysInMemoryAnd401ReturnsToLogin() throws IOException {
        String html = resource(HTML_PATH);
        String app = resource(JS_PATH);

        for (String text : new String[]{html, app}) {
            assertThat(text).doesNotContain("localStorage", "sessionStorage", "document.cookie", "indexedDB");
        }
        assertThat(app).doesNotContain("location.hash", "history.", "?token", "token=",
                "window.", "alert(", "prompt(", "setInterval", "setTimeout", "refreshToken", "refresh_token");
        assertThat(app).contains("let platformToken = null", "response.status === 401",
                "平台会话已失效，请重新登录");
        assertThat(app).doesNotContain("console.");
    }

    @Test
    @DisplayName("AC11：只用 Bearer，无内部头/运维令牌注入，不拼 innerHTML")
    void noSecretsOrUnsafeHtml() throws IOException {
        String html = resource(HTML_PATH);
        String app = resource(JS_PATH);
        String css = resource(CSS_PATH);

        for (String text : new String[]{html, app, css}) {
            assertThat(text).doesNotContain("X-Ops-Token", "X-Platform-Operator", "X-Actor",
                    "X-Internal-Token", "DEEPSEEK_API_KEY");
        }
        assertThat(app).doesNotContain("innerHTML", "insertAdjacentHTML", "outerHTML", "document.write");
        assertThat(app).contains("headers['Authorization'] = 'Bearer ' + platformToken");
    }

    @Test
    @DisplayName("AC8：建店表单、一次性邀请码面板与只显示一次语义")
    void createFormAndOneTimeInvite() throws IOException {
        String html = resource(HTML_PATH);
        String app = resource(JS_PATH);

        assertThat(html).contains(
                "id=\"tenant-id\"", "id=\"tenant-name\"", "id=\"tenant-domain\"", "id=\"tenant-qps\"",
                "id=\"tenant-admin-username\"", "id=\"tenant-admin-display-name\"",
                "id=\"create-tenant-form\"", "id=\"create-tenant-submit\"",
                "id=\"invite-panel\"", "id=\"invite-username\"", "id=\"invite-code\"",
                "id=\"invite-expires\"", "id=\"invite-copy\"", "id=\"invite-dismiss\"",
                "只显示一次，关闭后无法再次查看", "我已保存");
        assertThat(app).contains(
                "validateTenantForm",
                "^T[0-9]{3,6}$",
                "name.length < 1 || name.length > 64",
                "qps < 1 || qps > 10000",
                "domain !== 'ECOMMERCE' && domain !== 'HOTEL'",
                "adminUsername.length < 1 || adminUsername.length > 64",
                "showInvite",
                "clearInvite",
                "body.activation",
                "expiresAt",
                "invite-panel");
    }

    @Test
    @DisplayName("AC4/AC6：审计查询控件、列与错误/空态诚实文案")
    void auditViewControlsAndHonesty() throws IOException {
        String html = resource(HTML_PATH);
        String app = resource(JS_PATH);

        assertThat(html).contains(
                "id=\"audit-action\"", "list=\"audit-actions\"", "id=\"audit-operator\"",
                "id=\"audit-object-id\"", "id=\"audit-limit\"",
                "PLATFORM_OPERATOR_BOOTSTRAPPED", "PLATFORM_LOGIN_SUCCEEDED",
                "PLATFORM_OPERATOR_STATUS_CHANGED", "PLATFORM_OPERATOR_PASSWORD_CHANGED",
                "PLATFORM_TENANT_CREATED", "PLATFORM_TENANT_ACTIVATED", "PLATFORM_TENANT_DISABLED",
                "平台审计账本 · 最近 50 条", "当前账本", "当前筛选下暂无审计事件",
                "时间</th>", "动作</th>", "对象类型</th>", "对象 ID</th>", "操作人</th>",
                "认证</th>", "详情</th>");
        assertThat(app).contains(
                "URLSearchParams",
                "params.set('action'", "params.set('operator'", "params.set('objectId'", "params.set('limit'",
                "已认证", "未认证", "平台服务不可达", "loadAudit", "buildAuditQuery");
    }

    @Test
    @DisplayName("AC7/AC10：租户状态徽标、合法动作与停用二次确认；无删除/改名/重发文案")
    void tenantLifecycleActionsAndForbiddenCopy() throws IOException {
        String html = resource(HTML_PATH);
        String app = resource(JS_PATH);
        String css = resource(CSS_PATH);

        assertThat(html).contains(
                "id=\"tenants-empty\"", "id=\"confirm-dialog\"", "id=\"confirm-cancel\"", "id=\"confirm-ok\"",
                "暂无租户", "确认停用租户");
        assertThat(app).contains(
                "DRAFT", "ACTIVE", "DISABLED",
                "草稿", "已启用", "已停用",
                "启用", "停用",
                "停用后首页/买家端不再可见",
                "openDisableDialog", "confirmDisable", "closeConfirmDialog");
        for (String text : new String[]{html, app, css}) {
            assertThat(text).doesNotContain("全量", "永久", "实时监控", "删除", "改名", "重发");
        }
    }
}
