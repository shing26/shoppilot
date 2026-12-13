package com.shoppilot.gateway.identity;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import com.shoppilot.gateway.web.ApiError;
import com.shoppilot.gateway.web.ApiErrorWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * 验签并把身份写入 {@link TenantContext}，同时把四个请求坐标装进 MDC（ADR 0027）。
 *
 * <p>刻意不读任何来自 body / query / 普通 header 的 tenantId（ADR 0005 防线一）。
 * 若请求里出现这类字段，只记告警不改上下文——告警本身就是"有人在试探"的证据。
 *
 * <p>顺序有讲究：链路号先装填，再判要不要发那条告警。否则"有人在试探"这行恰恰是全仓唯一
 * 不带链路号的日志，最该被追到的一行追不到。
 *
 * <p>拒绝那一处与 {@code GatewayErrorHandler} 共用 {@link ApiErrorWriter}（ADR 0028）：filter 跑在
 * DispatcherServlet 之前，advice 看不见这里，两边各写一遍就会长成两种形状。
 */
@Component
public class AuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AuthFilter.class);

    private final JwtService jwtService;
    private final ApiErrorWriter errors;

    public AuthFilter(JwtService jwtService, ApiErrorWriter errors) {
        this.jwtService = jwtService;
        this.errors = errors;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        // 静态入口放行：产品导航在 `/`（round37）、坐席工作台在 `/workspace/`（round23 票 73）、
        // 买家中心在 `/buyer/`（round27 票 93）、调试台在 `/console.html` 与 `/admin/debug`。
        // `/admin` 只放行 debug 这一个精确路径——前缀放行会把未来任何 `/admin/*` 管理面
        // 变成匿名可访问（round37 安全审查 M3）。
        // **目录路径要单独放行**——下面按扩展名那几条只认 `<入口>/index.html`，
        // 浏览器首次访问打的是 `/workspace/`（无扩展名），不写这一条它就 401，而
        // 「打开页面先要 token」这件事正是清场日的活体验收抓出来的。
        // **入口写在一起**：那次的教训正是「加了一个新入口却忘了在别处放行」，
        // 列在一起的话，改一处就想得到另外几处。
        // 放行范围只到静态资源：ops 面在 `/api/v1/support/ops` 下，不受这里影响。
        return uri.startsWith("/actuator/") || uri.startsWith("/auth/") || uri.equals("/")
                || uri.equals("/workspace/") || uri.startsWith("/workspace/")
                || uri.equals("/buyer/") || uri.startsWith("/buyer/")
                // B15-SP：平台页是匿名静态入口（页面内是平台账号登录表单），公共店铺目录匿名可读。
                || uri.equals("/platform") || uri.equals("/platform/") || uri.startsWith("/platform/")
                || uri.equals("/api/v1/support/store-catalog")
                || uri.equals("/widget") || uri.equals("/widget/") || uri.startsWith("/widget/")
                || uri.startsWith("/api/v1/widget/")
                || uri.equals("/admin/debug") || uri.equals("/admin/debug/")
                || uri.endsWith(".html") || uri.endsWith(".js") || uri.endsWith(".css") || uri.endsWith(".ico");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // 清场放在最外层：401 的三条返回路径同样要清，否则线程归还池子时带着上一单的坐标
        try {
            RequestTrace.start();
            warnOnClientSuppliedTenant(request);
            String header = request.getHeader("Authorization");
            if (header == null || !header.startsWith("Bearer ")) {
                reject(response, ApiError.UNAUTHORIZED, "missing bearer token");
                return;
            }
            String conversationId = request.getHeader("X-Conversation-Id");
            if (conversationId == null || conversationId.isBlank()) {
                conversationId = UUID.randomUUID().toString();
            }
            String token = header.substring(7).trim();
            // B15-SP：按路径前缀二选一验签。平台路径只认平台令牌，其余只认租户令牌；
            // 两类令牌不可互换（JwtService 两侧都显式拒绝对方）。
            boolean platformPath = request.getRequestURI().startsWith("/api/v1/support/platform/");
            if (platformPath) {
                var platform = jwtService.verifyPlatform(token, conversationId);
                if (platform.isEmpty()) {
                    reject(response, ApiError.UNAUTHORIZED, "invalid or expired platform token");
                    return;
                }
                PlatformContext.set(platform.get());
                RequestTrace.bindPlatform(platform.get());
            } else {
                var identity = jwtService.verify(token, conversationId);
                if (identity.isEmpty()) {
                    reject(response, ApiError.UNAUTHORIZED, "invalid or expired token");
                    return;
                }
                TenantContext.set(identity.get());
                RequestTrace.bind(identity.get());
            }
            chain.doFilter(request, response);
        } finally {
            TenantContext.clear();
            PlatformContext.clear();
            RequestTrace.clear();
        }
    }

    private void warnOnClientSuppliedTenant(HttpServletRequest request) {
        String suspicious = request.getParameter("tenantId");
        if (suspicious != null || request.getHeader("X-Tenant-Id") != null) {
            log.warn("忽略客户端自带的租户标识 uri={} queryTenantId={} headerTenantId={}",
                    request.getRequestURI(), suspicious, request.getHeader("X-Tenant-Id"));
        }
    }

    private void reject(HttpServletResponse response, String code, String message) throws IOException {
        errors.write(response, HttpServletResponse.SC_UNAUTHORIZED, code, message);
    }
}
