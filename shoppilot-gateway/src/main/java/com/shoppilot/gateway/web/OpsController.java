package com.shoppilot.gateway.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.agent.BizMockClient;
import com.shoppilot.gateway.cache.CacheService;
import com.shoppilot.gateway.config.DevDefaultsPolicy;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.config.OpsAccess;
import com.shoppilot.gateway.config.TenantDomainRegistry;
import com.shoppilot.gateway.identity.Capabilities;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.llm.LlmFaultInjector;
import com.shoppilot.gateway.llm.TokenBudget;
import com.shoppilot.gateway.knowledge.Domain;
import com.shoppilot.gateway.knowledge.HybridRetriever;
import com.shoppilot.gateway.knowledge.KbEpoch;
import com.shoppilot.gateway.knowledge.KnowledgePublishService;
import com.shoppilot.tool.Intent;
import com.shoppilot.tool.audit.Actor;
import com.shoppilot.tool.audit.ActorHeaders;
import com.shoppilot.tool.identity.UserRole;
import com.shoppilot.tool.view.RefundOperationsView;
import io.micrometer.core.instrument.Counter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 运维代理端点（ticket 14、15）。
 *
 * <p>存在的唯一理由是把 biz-mock 挡在网关后面：调试台要注入故障、拉工单队列，
 * 但 {@code X-Internal-Token} 一旦进浏览器就等于没有这道门，而 biz-mock 只监听本机、
 * 跨 origin 直连必被 CORS 拦。所以浏览器只跟同源网关说话，凭证由网关在服务端补。
 *
 * <p>工单是租户级数据，身份取自已验签的 {@link TenantContext}，不接受路径或查询参数里的租户号。
 * 故障注入与演示复位是平台级动作，额外要求运维凭证。
 *
 * <p>错误体两分（ADR 0028）：网关自己拒的一律经 {@link ApiErrorWriter} 出 {@code code} / {@code message}
 * / {@code traceId}；代理透传回来的下游体逐字节原样出，包一层外壳就把「谁拒的」这个信息抹平了。
 */
@RestController
@RequestMapping("/api/v1/support/ops")
public class OpsController {

    private static final Logger log = LoggerFactory.getLogger(OpsController.class);

    private final HttpClient http;
    private final GatewayProperties properties;
    private final BizMockClient bizMockClient;
    private final ObjectMapper mapper;
    private final LlmFaultInjector llmFaultInjector;
    private final CacheService cacheService;
    private final KbEpoch kbEpoch;
    private final TokenBudget tokenBudget;
    private final HybridRetriever retriever;
    private final KnowledgePublishService publishService;
    private final TenantDomainRegistry domainRegistry;
    private final DevDefaultsPolicy devDefaults;
    private final ApiErrorWriter errors;
    private final io.micrometer.core.instrument.MeterRegistry registry;

    public OpsController(HttpClient http, GatewayProperties properties, BizMockClient bizMockClient,
                         ObjectMapper mapper, LlmFaultInjector llmFaultInjector, CacheService cacheService,
                         KbEpoch kbEpoch, TokenBudget tokenBudget,
                         HybridRetriever retriever, KnowledgePublishService publishService,
                         TenantDomainRegistry domainRegistry,
                         DevDefaultsPolicy devDefaults, ApiErrorWriter errors,
                         io.micrometer.core.instrument.MeterRegistry registry) {
        this.http = http;
        this.properties = properties;
        this.bizMockClient = bizMockClient;
        this.mapper = mapper;
        this.llmFaultInjector = llmFaultInjector;
        this.cacheService = cacheService;
        this.kbEpoch = kbEpoch;
        this.tokenBudget = tokenBudget;
        this.retriever = retriever;
        this.publishService = publishService;
        this.domainRegistry = domainRegistry;
        this.devDefaults = devDefaults;
        this.errors = errors;
        this.registry = registry;
    }

    /**
     * 本店工单队列（工单数据在工单服务，票 72）。
     *
     * <p><b>要运维凭证</b>（票 73 补）：队列里是别人的会话原文与诉求，读队列和改队列一样要门。
     * 此前它只过买家 JWT——那在本仓的口径下等于「任何登录用户都能翻人工队列」。
     */
    @GetMapping("/tickets")
    public ResponseEntity<String> listTickets(
            @RequestParam(required = false) String queue,
            @RequestParam(required = false) String status,
            @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        String query = (queue == null || queue.isBlank()) ? "" : "?queue=" + queue
                + (status == null || status.isBlank() ? "" : "&status=" + status);
        return guardedTicket("GET", "/api/tickets" + query, null, opsToken, null);
    }

    /** 坐席领取：同一张单恰好一人领得到，领不到回 409（工单服务侧的条件更新保证）。 */
    @PostMapping("/tickets/{ticketId}/claim")
    public ResponseEntity<String> claimTicket(@PathVariable String ticketId,
                                              @RequestHeader(value = "X-Agent", required = false) String agent,
                                              @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        return guardedTicket("POST", "/api/tickets/" + ticketId + "/claim", null, opsToken, agent);
    }

    @PostMapping("/tickets/{ticketId}/release")
    public ResponseEntity<String> releaseTicket(@PathVariable String ticketId,
                                                @RequestHeader(value = "X-Agent", required = false) String agent,
                                                @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        return guardedTicket("POST", "/api/tickets/" + ticketId + "/release", null, opsToken, agent);
    }

    @PostMapping("/tickets/{ticketId}/resolve")
    public ResponseEntity<String> resolveTicket(@PathVariable String ticketId,
                                                @RequestBody Map<String, Object> body,
                                                @RequestHeader(value = "X-Agent", required = false) String agent,
                                                @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        return guardedTicket("POST", "/api/tickets/" + ticketId + "/resolve", body, opsToken, agent);
    }

    /**
     * ingest 待复核队列（ADR 0039）：DOWN 且未复核的反馈，人工从这里认领。
     *
     * <p>{@code status} 透传给 biz-mock（round46 票 194）：工作台刷新后要按 {@code REVIEWED}
     * 把「已复核 · 可附稿」取回来。不传时下游默认 PENDING，老行为不变。
     */
    @GetMapping("/feedback/review-queue")
    public ResponseEntity<String> feedbackReviewQueue(@RequestParam(required = false) String status) {
        String query = (status == null || status.isBlank()) ? "" : "?status=" + status;
        return forward("GET", "/api/feedback/review-queue" + query, null, true);
    }

    /**
     * 复核完成写口（round43 票 186 / ADR 0078）：复核队列此前只有读口，
     * {@code markReviewed} 只能拿内部令牌直调 biz-mock——浏览器到不了，
     * 反向沉淀链在网关断头，这是补上的第一环。
     */
    @PatchMapping("/feedback/{feedbackId}/review")
    public ResponseEntity<String> reviewFeedback(@PathVariable String feedbackId,
                                                 @RequestBody Map<String, Object> body,
                                                 @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        return guardedBizMock("PATCH", "/api/feedback/" + feedbackId + "/review", body, opsToken);
    }

    /**
     * 附修订稿（round43 票 186 / ADR 0078）：正文必须出自人工，系统不生成、不润色
     * （ADR 0039 红线，机器落点在 biz-mock 的复核前置与发布门）。非资金动作，
     * ops token 合法（ADR 0063），守卫与工单口同款「两条准入线取或」。
     */
    @PostMapping("/feedback/{feedbackId}/revision")
    public ResponseEntity<String> fileKnowledgeRevision(@PathVariable String feedbackId,
                                                        @RequestBody Map<String, Object> body,
                                                        @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        ResponseEntity<String> response = guardedBizMock("POST", "/api/feedback/" + feedbackId + "/revision",
                body, opsToken);
        if (response.getStatusCode().is2xxSuccessful()) {
            registry.counter("shoppilot_knowledge_revisions_total", "result", "filed").increment();
        }
        return response;
    }

    /** 本店修订列表（发布面前置）。 */
    @GetMapping("/knowledge/revisions")
    public ResponseEntity<String> knowledgeRevisions(
            @RequestParam(value = "status", required = false) String status,
            @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        String query = status == null || status.isBlank() ? "" : "?status=" + status;
        return guardedBizMock("GET", "/api/knowledge/revisions" + query, null, opsToken);
    }

    /**
     * 发布即生效（B14-SP / ADR 0092）：先翻 biz-mock 状态（DRAFT → PUBLISHED + PENDING，
     * 保留两道人工门与审计），再由网关在同一请求内持锁双写 + 推纪元 + 回报 EFFECTIVE。
     *
     * <p>409（EFFECTIVE / PENDING 重复发布）由 biz-mock 原样透传，不会进入编排、不产生第二次 bump；
     * 编排失败时修订已落 FAILED，这里返回 502 并带下游原因，前端据列表里的 publishState 显示「失败，可重试」。
     */
    @PostMapping("/knowledge/revisions/{id}/publish")
    public ResponseEntity<String> publishKnowledgeRevision(@PathVariable String id,
                                                           @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        ResponseEntity<String> accepted = guardedBizMock("POST", "/api/knowledge/revisions/" + id + "/publish",
                null, opsToken);
        if (!accepted.getStatusCode().is2xxSuccessful()) {
            return accepted;
        }
        registry.counter("shoppilot_knowledge_revisions_total", "result", "published").increment();
        return orchestratePublish(id, "publish");
    }

    /** B14-SP：FAILED 原 id 重试，与 publish 走同一条持锁编排链。 */
    @PostMapping("/knowledge/revisions/{id}/retry")
    public ResponseEntity<String> retryKnowledgeRevision(@PathVariable String id,
                                                         @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        ResponseEntity<String> accepted = guardedBizMock("POST", "/api/knowledge/revisions/" + id + "/retry",
                null, opsToken);
        if (!accepted.getStatusCode().is2xxSuccessful()) {
            return accepted;
        }
        registry.counter("shoppilot_knowledge_revisions_total", "result", "retried").increment();
        return orchestratePublish(id, "retry");
    }

    private ResponseEntity<String> orchestratePublish(String id, String action) {
        try {
            KnowledgePublishService.Outcome outcome = "retry".equals(action)
                    ? publishService.retry(id) : publishService.publish(id);
            registry.counter("shoppilot_knowledge_revisions_total", "result", "effective").increment();
            return ResponseEntity.ok(writeJson(Map.of(
                    "id", outcome.revisionId(),
                    "status", "PUBLISHED",
                    "publishState", "EFFECTIVE",
                    "targetEpoch", outcome.targetEpoch(),
                    "kbEpoch", outcome.kbEpoch())));
        } catch (RuntimeException failure) {
            log.warn("知识修订 {} {} 编排失败（已落 FAILED，纪元不变）", id, action, failure);
            return errors.entity(HttpStatus.BAD_GATEWAY.value(), ApiError.DOWNSTREAM_UNREACHABLE,
                    "知识修订发布失败：" + failure.getMessage());
        }
    }

    @PostMapping("/knowledge/revisions/{id}/reject")
    public ResponseEntity<String> rejectKnowledgeRevision(@PathVariable String id,
                                                          @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        ResponseEntity<String> response = guardedBizMock("POST", "/api/knowledge/revisions/" + id + "/reject",
                null, opsToken);
        if (response.getStatusCode().is2xxSuccessful()) {
            registry.counter("shoppilot_knowledge_revisions_total", "result", "rejected").increment();
        }
        return response;
    }

    /**
     * 退款审核队列（ADR 0047 票 61）：待人工放行/驳回的退款申请。
     *
     * <p>名字与 {@code /feedback/review-queue} 的区别必须能被读出来：那条是**反馈点踩**的复核队列
     * （对象是答案），这条是**退款申请**的审核队列（对象是资金动作）；`CONTEXT.md` 把两者钉成两件事。
     *
     * <p><b>B3 起加守卫</b>（ADR 0063）：资金动作的队列只允许坐席/管理员账号读，
     * 不允许 ops token——买家不能读退款审核队列（信息泄露），ops token 不能用于资金动作（不可抵赖）。
     */
    @GetMapping("/refunds/pending")
    public ResponseEntity<String> refundReviewQueue() {
        if (!staff()) {
            return errors.entity(HttpStatus.FORBIDDEN.value(), "role.denied", "退款审核需要坐席或管理员账号");
        }
        return forward("GET", "/api/refunds/pending", null, true);
    }

    /**
     * 放行或驳回一笔退款申请（ADR 0047）：走 biz-mock 的状态迁移门，网关只做代理与身份补全。
     *
     * <p><b>B3 起改为只允许 staff()</b>（ADR 0063）：资金动作的责任人必须是已验签的账号，
     * ops token 不能用于退款审核（不可抵赖）。放行是不可逆的资金动作，它的责任人必须可抵赖。
     */
    @PostMapping("/refunds/{refundId}/review")
    public ResponseEntity<String> reviewRefund(@PathVariable String refundId,
                                               @RequestBody Map<String, Object> body,
                                               @RequestHeader(value = "X-Reviewer", required = false) String reviewer) {
        if (!staff()) {
            return errors.entity(HttpStatus.FORBIDDEN.value(), "role.denied", "退款审核需要坐席或管理员账号");
        }
        return forward("POST", "/api/refunds/" + refundId + "/review", body, true, selfReported(reviewer));
    }

    /**
     * 店铺清单：调试台的租户下拉从这里取，不在页面里写死一份名单。
     * 写死的那份会和 biz-mock 的 tenants 表悄悄分家，届时"选不到店"会被当成前端 bug 查。
     *
     * <p>票 221：渠道凭据与平台店铺枚举同属管理员面；坐席账号返回 403。
     * 运维凭证仍是平台路径，调试台不受影响。
     */
    @GetMapping("/tenants")
    public ResponseEntity<String> tenants(
            @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        OpsAccess access = opsAccess(opsToken);
        if (!access.allowed() && !adminOnly()) {
            return access == OpsAccess.DISABLED ? denied(access)
                    : errors.entity(HttpStatus.FORBIDDEN.value(), "role.denied", "店铺清单需要管理员账号");
        }
        return forward("GET", "/api/admin/tenants", null, false);
    }

    /**
     * 主管运营视图（S-P1 / 票 246，契约 §3.3）。
     *
     * <p><b>仅 ADMIN 账号</b>：拦截器把 {@code /operations} 列为管理员专属面，但有效 ops token
     * 会在拦截器先放行，所以这里必须再做一次角色能力判定——ops token 单独不放行。
     *
     * <p>只读聚合：退款侧走 biz-mock 的 {@code /api/refunds/operations}，工单侧复用
     * {@code /api/tickets} 并在网关按未解决 + 超时计；guard 计数来自进程内日分桶指标。
     * 不写退款/订单/工单；审计收流是 biz-mock 既有读路径。
     */
    @GetMapping("/operations/summary")
    public ResponseEntity<String> operationsSummary(
            @RequestParam(defaultValue = "7") int days) {
        if (!adminOnlyOperations()) {
            return errors.entity(HttpStatus.FORBIDDEN.value(), "role.denied", "运营视图需要管理员账号");
        }
        int windowDays = Math.max(1, Math.min(days, 30));
        ResponseEntity<String> refunds = forward("GET",
                "/api/refunds/operations?days=" + windowDays + "&auditLimit=20", null, true);
        if (!refunds.getStatusCode().is2xxSuccessful()) {
            return errors.entity(HttpStatus.BAD_GATEWAY.value(), ApiError.DOWNSTREAM_UNREACHABLE,
                    "退款运营聚合不可用");
        }
        ResponseEntity<String> tickets = forwardToTicket("GET", "/api/tickets", null, null);
        if (!tickets.getStatusCode().is2xxSuccessful()) {
            return errors.entity(HttpStatus.BAD_GATEWAY.value(), ApiError.DOWNSTREAM_UNREACHABLE,
                    "工单队列不可用");
        }
        try {
            RefundOperationsView refundView = mapper.readValue(refunds.getBody(), RefundOperationsView.class);
            long slaOverdueTickets = countOverdueTickets(mapper.readTree(tickets.getBody()), Instant.now());
            RefundOperationsView.Review review = refundView.review();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("generatedAt", refundView.generatedAt());
            body.put("windowDays", refundView.windowDays());
            body.put("windowStart", refundView.windowStart());
            body.put("pendingRefunds", refundView.pendingTotal());
            body.put("averageReviewSeconds", review.averageSeconds());
            body.put("guardBlocks", Map.of(
                    "today", guardBlocksToday(),
                    "semantics", "process_local_day",
                    "processStartedAt", Instant.ofEpochMilli(
                            ManagementFactory.getRuntimeMXBean().getStartTime())));
            body.put("slaOverdueTickets", slaOverdueTickets);
            body.put("refundFunnel", refundView.funnel());
            body.put("reviewAudit", Map.of(
                    "reviewed", review.reviewed(),
                    "complete", review.complete(),
                    "missing", review.missing(),
                    "missingRefundIds", review.missingRefundIds()));
            body.put("recentRefundEvents", refundView.recentEvents());
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                    .body(mapper.writeValueAsString(body));
        } catch (Exception failure) {
            return errors.entity(HttpStatus.INTERNAL_SERVER_ERROR.value(), ApiError.INTERNAL_ERROR,
                    "运营聚合读取失败：" + failure.getMessage());
        }
    }

    /**
     * 状态流转保留：调试台（运维页，ADR 0057 的过渡态）还在用它。
     * 坐席台走 claim/release/resolve 三个动作端点，不再直接改状态——
     * 「谁把单结掉的」需要动作留痕，而状态机本身允许 OPEN 直接到 RESOLVED。
     */
    @PatchMapping("/tickets/{ticketId}/status")
    public ResponseEntity<String> updateTicketStatus(@PathVariable String ticketId,
                                                     @RequestBody Map<String, Object> body,
                                                     @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        return guardedTicket("PATCH", "/api/tickets/" + ticketId + "/status", body, opsToken, null);
    }

    @GetMapping("/fault")
    public ResponseEntity<String> getFault(@RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        return guarded("GET", "/api/admin/fault", null, opsToken);
    }

    @PutMapping("/fault")
    public ResponseEntity<String> setFault(@RequestHeader(value = "X-Ops-Token", required = false) String opsToken,
                                           @RequestBody Map<String, Object> body) {
        return guarded("PUT", "/api/admin/fault", body, opsToken);
    }

    @GetMapping("/stats")
    public ResponseEntity<String> stats(@RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        return guarded("GET", "/api/admin/stats", null, opsToken);
    }

    /** 把四张演示固定单恢复初始状态，供彩排与验收脚本重复执行。 */
    @PostMapping("/demo/reset")
    public ResponseEntity<String> resetDemo(@RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        return guarded("POST", "/api/admin/demo/reset", null, opsToken);
    }

    /**
     * **买家自己的**工单（round27 票 92，买家端页面唯一的新依赖）。
     *
     * <p>它挂在 ops 命名空间下是**有意的**：运维面与买家面共用一条 URL 前缀，
     * 但这一条**只过买家 JWT、不需要 ops 凭证**——买家不该有运维凭证，
     * 而「我的工单」是买家自己的数据（ADR 0005 说的会话归属：按店铺 + 买家）。
     *
     * <p><b>不接受任何买家号参数</b>：买家号一律取自已验签的 {@link TenantContext}。
     * 就算调用方传了 {@code customerId=别人的}，下游看的也还是令牌里的那个。
     */
    @GetMapping("/tickets/mine")
    public ResponseEntity<String> myTickets() {
        return forwardToTicket("GET", "/api/tickets/mine", null, null);
    }

    /** 买家自己的单张工单详情（UX-03）；隔离由下游按已验签买家号再判一次。 */
    @GetMapping("/tickets/mine/{ticketId}")
    public ResponseEntity<String> myTicket(@PathVariable String ticketId) {
        return forwardToTicket("GET", "/api/tickets/mine/" + ticketId, null, null);
    }

    /** 熔断器状态来自网关进程自己，不需要代理。 */
    @GetMapping("/circuit")
    public Map<String, Object> circuit() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("circuitState", bizMockClient.circuitState());
        view.put("lastToolLatencyMs", bizMockClient.lastLatencyMs());
        view.put("llmMode", properties.llm().mode());
        // 评测脚本要记录"这组数字是哪个模型跑出来的"，以及跑之前预算还剩多少（ADR 0012）
        view.put("llmModel", activeModelName());
        // 只记模型名不够：dev 模式指向哪个端点决定了这组数字是云端真模型还是本地兼容端点
        view.put("llmBaseUrl", activeBaseUrl());
        view.put("tokensUsedToday", tokenBudget.usedToday());
        view.put("dailyTokenBudget", properties.llm().dailyTokenBudget());
        // ADR 0029：默认凭证只在回环上合法，所以「是不是回环」与「正在吃哪几处默认值」得能被机器读到。
        // 注意绑定回环只是必要条件、不是防线——反向代理打进来的也是 127.0.0.1。
        view.put("bindLoopback", devDefaults.loopback());
        view.put("devDefaultsInUse", devDefaults.devDefaultsInUse());
        return view;
    }

    /**
     * 实验开关回读（ticket 18 压测矩阵）。
     *
     * <p>起因：YAML 里一次缩进手误把 {@code no-embedding-cache} 的属性挂到了 {@code spring:} 下面，
     * profile 照样"生效"、健康检查照样 UP，但那组压测数据已经和对照组完全相同——日志层面的
     * profile 断言挡不住这种失败。压测脚本必须先回读这份实际生效值，再决定要不要跑。
     *
     * <p>{@code virtualThreadRequest} 读的是"处理这个请求的线程是不是虚拟线程"，比读配置更接近真相。
     */
    @GetMapping("/switches")
    public Map<String, Object> switches() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("llmMode", properties.llm().mode());
        view.put("llmBaseUrl", activeBaseUrl());
        view.put("virtualThreadRequest", Thread.currentThread().isVirtual());
        view.put("cacheEnabled", properties.cache().enabled());
        view.put("singleflightEnabled", properties.cache().singleflightEnabled());
        view.put("semanticThreshold", properties.cache().semanticThreshold());
        view.put("embeddingBaseUrl", properties.embedding().baseUrl());
        view.put("embeddingModel", properties.embedding().model());
        view.put("embeddingInProcessCache", properties.embedding().inProcessCache());
        view.put("ratelimitOverrideTenantQuota", properties.ratelimit().overrideTenantQuota());
        return view;
    }

    private String activeModelName() {
        GatewayProperties.Llm llm = properties.llm();
        if (llm.dev()) {
            return llm.model();
        }
        if (llm.local()) {
            return llm.localModel();
        }
        return "MockLLM";
    }

    /** 当前模式真正在打的端点（不含 key）。perf 没有外部端点，直接写 mock。 */
    private String activeBaseUrl() {
        GatewayProperties.Llm llm = properties.llm();
        if (llm.dev()) {
            return llm.baseUrl();
        }
        if (llm.local()) {
            return llm.localBaseUrl();
        }
        return "mock://none";
    }

    /**
     * 模型侧故障注入（none|timeout|unavailable|budget）。
     *
     * <p>这是网关自己的状态，不代理给 biz-mock——被注入的是模型调用链，不是业务链。
     */
    @GetMapping("/llm-fault")
    public Map<String, Object> getLlmFault() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("mode", llmFaultInjector.mode());
        view.put("modes", LlmFaultInjector.MODES);
        return view;
    }

    @PutMapping("/llm-fault")
    public ResponseEntity<String> setLlmFault(
            @RequestHeader(value = "X-Ops-Token", required = false) String opsToken,
            @RequestBody Map<String, Object> body) {
        OpsAccess access = opsAccess(opsToken);
        if (!access.allowed()) {
            return denied(access);
        }
        try {
            llmFaultInjector.configure(String.valueOf(body.getOrDefault("mode", "none")));
            return ResponseEntity.ok(mapper.writeValueAsString(getLlmFault()));
        } catch (IllegalArgumentException | JsonProcessingException rejected) {
            return errors.entity(400, ApiError.INVALID_REQUEST, "故障模式设置失败：" + rejected.getMessage());
        }
    }

    /** 给某个问法打负缓存标记，用于稳定复现 {@code INTENT_UNRESOLVED}。 */
    @PostMapping("/negative-cache")
    public ResponseEntity<String> markNegative(
            @RequestHeader(value = "X-Ops-Token", required = false) String opsToken,
            @RequestBody Map<String, Object> body) {
        OpsAccess access = opsAccess(opsToken);
        if (!access.allowed()) {
            return denied(access);
        }
        String query = String.valueOf(body.getOrDefault("query", ""));
        Intent intent;
        try {
            intent = Intent.valueOf(String.valueOf(body.getOrDefault("intent", Intent.POLICY_RETURN.name())));
        } catch (IllegalArgumentException unknownIntent) {
            return errors.entity(400, ApiError.INVALID_REQUEST,
                    "未知意图：" + body.getOrDefault("intent", ""));
        }
        if (query.isBlank()) {
            return errors.entity(400, ApiError.INVALID_REQUEST, "query 不能为空");
        }
        TenantContext.Identity identity = TenantContext.current();
        cacheService.markNegative(identity.tenantId(), domainRegistry.resolve(identity.tenantId()), intent,
                kbEpoch.current(), query);
        return ResponseEntity.ok("{\"marked\":true}");
    }

    /** 开关关闭与令牌不匹配是两件事，分开报；以前这里返回布尔，两件事就只能共用一句话。 */
    private OpsAccess opsAccess(String opsToken) {
        GatewayProperties.Ops ops = properties.ops();
        return OpsAccess.evaluate(ops.enabled(), ops.token(), opsToken);
    }

    private ResponseEntity<String> denied(OpsAccess access) {
        return errors.entity(HttpStatus.FORBIDDEN.value(), access.code(), access.message());
    }

    /**
     * 检索质量对比探针：同一次召回里分别取 dense / lexical / fused 三种序，
     * 供 {@code scripts/retrieval_compare.py} 生成 ticket 08 的 dense-only 对比表。
     */
    @GetMapping("/retrieval")
    public ResponseEntity<String> retrievalProbe(
            @RequestHeader(value = "X-Ops-Token", required = false) String opsToken,
            @RequestParam("query") String query,
            @RequestParam(value = "intent", required = false) String intent,
            @RequestParam(value = "limit", defaultValue = "10") int limit) {
        OpsAccess access = opsAccess(opsToken);
        if (!access.allowed()) {
            return denied(access);
        }
        try {
            var diagnosis = retriever.diagnose(query, TenantContext.current().tenantId(),
                    domainRegistry.resolve(TenantContext.current().tenantId()),
                    intent == null || intent.isBlank() ? null : Intent.valueOf(intent),
                    Math.max(1, Math.min(20, limit)));
            return ResponseEntity.ok(mapper.writeValueAsString(diagnosis));
        } catch (Exception failure) {
            return ResponseEntity.ok("{\"error\":\"" + failure.getClass().getSimpleName() + "\"}");
        }
    }

    /**
     * 推进知识库纪元：演示"政策一改、旧答案整体作废"这条链路（ADR 0003）。
     * 注意副作用：纪元同时是检索过滤器，推完必须重跑入库，否则政策条款会被整体摘出检索范围。
     */
    @PostMapping("/epoch/bump")
    public ResponseEntity<String> bumpEpoch(
            @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        OpsAccess access = opsAccess(opsToken);
        if (!access.allowed()) {
            return denied(access);
        }
        return ResponseEntity.ok("{\"kbEpoch\":" + kbEpoch.bump() + "}");
    }

    /**
     * 清空答案缓存（L1 正文 + 负标记 + L2 向量表），不动知识库纪元。
     *
     * <p>验收脚本靠它把上一轮留下的命中清干净，否则"未命中路径"根本走不到模型。
     * 这里不能用纪元推进代替：纪元同时是检索过滤器，推一次等于把政策条款整体摘出检索范围。
     */
    @PostMapping("/cache/flush")
    public ResponseEntity<String> flushCache(
            @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        OpsAccess access = opsAccess(opsToken);
        if (!access.allowed()) {
            return denied(access);
        }
        try {
            return ResponseEntity.ok(mapper.writeValueAsString(cacheService.flush()));
        } catch (JsonProcessingException failure) {
            return ResponseEntity.ok("{\"l1KeysDeleted\":-1}");
        }
    }

    /**
     * 知识修订面的守卫（round43 票 186 / ADR 0078）：与 {@link #guardedTicket} 同一条
     * 「运维凭证或坐席账号」取或语义，目标是 biz-mock 而不是工单服务。
     * 操作人一律从令牌解；只有运维凭证时落到 system 占位（没有真人可署）。
     */
    private ResponseEntity<String> guardedBizMock(String method, String path, Map<String, Object> body,
                                                  String opsToken) {
        OpsAccess access = opsAccess(opsToken);
        if (!access.allowed() && !staff()) {
            return access == OpsAccess.DISABLED ? denied(access)
                    : errors.entity(HttpStatus.FORBIDDEN.value(), "role.denied", "知识修订需要坐席或管理员账号");
        }
        return forward(method, path, body, true, selfReported(null));
    }

    private ResponseEntity<String> guarded(String method, String path, Map<String, Object> body, String opsToken) {
        OpsAccess access = opsAccess(opsToken);
        if (!access.allowed()) {
            return denied(access);
        }
        return forward(method, path, body, false);
    }

    /**
     * 工单动作端点的守卫：**先验运维凭证，再转给工单服务**。
     *
     * <p>票 73 建工作台时补上——票 72 新增的 claim/release/resolve 只过了买家 JWT，
     * 而这三个动作会改工单状态与领取人。那不是「读队列」那种只读面。
     *
     * <p>凭证形态沿用既有运维口径（{@code X-Ops-Token}）：真身份域是下一轮（ADR 0056），
     * 在那之前它是**自报**的，所以它守的是「不是随便一个人」，不是「是谁」。
     */
    private ResponseEntity<String> guardedTicket(String method, String path, Map<String, Object> body,
                                                 String opsToken, String agent) {
        return guardedTicket(method, path, body, opsToken, agent, selfReported(agent));
    }

    /**
     * 工单动作端点的守卫（round25 票 82 / ADR 0058 第 3、4 条）。
     *
     * <p><b>两条准入线，取或</b>：坐席/管理员账号，或者运维凭证。理由不是「放水」——
     * 运维凭证本来就是平台级凭证（故障注入、清缓存、演示复位都在它后面），而拿到它的人就是
     * 这套栈的运维者，让他以兜底坐席的身份干活是合理的。真正的变化是<b>另一条</b>：
     * 持有坐席账号的人不必再持平台凭证就能处理工单，而在那之前只有运维凭证能碰这些端点。
     *
     * <p>两条都不满足时：运维面被显式关掉就仍然报 {@code ops.disabled}（那是运维自己做的选择，
     * 不该被说成「你的角色不对」）；否则报 {@code role.denied}，因为缺的是角色。
     *
     * <p><b>操作人一律从令牌解</b>：有账号 id 就用它（{@code authenticated=true}），
     * 只有运维凭证时才回落到请求头里的自称，并明确标成未认证。
     * 自称永远不能盖过令牌——否则任何登录用户都能替别人署名。
     */
    private ResponseEntity<String> guardedTicket(String method, String path, Map<String, Object> body,
                                                 String opsToken, String agent, Actor actor) {
        OpsAccess access = opsAccess(opsToken);
        if (!access.allowed() && !staff()) {
            return access == OpsAccess.DISABLED ? denied(access)
                    : errors.entity(HttpStatus.FORBIDDEN.value(), "role.denied", "工单动作需要坐席或管理员账号");
        }
        return forwardToTicket(method, path, body, actor);
    }

    /** 已验签身份是不是坐席或管理员。角色不是权限等级，这一句就是全部的动作级判定。 */
    private boolean staff() {
        UserRole role = TenantContext.current().role();
        return role == UserRole.AGENT || role == UserRole.ADMIN;
    }

    /** 管理员专属动作：从同一份能力映射判定，不在控制器里另写一套角色等级。 */
    private boolean adminOnly() {
        return TenantContext.present()
                && Capabilities.allows(TenantContext.current().role(), Capabilities.TENANTS);
    }

    /** 运营视图只认管理员角色；有效 ops token 在拦截器会被放行，所以这里必须再判一次。 */
    private boolean adminOnlyOperations() {
        return TenantContext.present()
                && Capabilities.allows(TenantContext.current().role(), Capabilities.OPERATIONS);
    }

    /** 进程内日分桶计数；跨日换 tag，重启清零（契约 §3.1）。 */
    private long guardBlocksToday() {
        Counter counter = registry.find("shoppilot_write_claim_blocked_total")
                .tag("day", LocalDate.now().toString())
                .counter();
        return counter == null ? 0L : (long) counter.count();
    }

    /** 未解决（status != RESOLVED）且已打超时戳或 SLA 截止已过的工单数。包级可见供单测。 */
    static long countOverdueTickets(JsonNode tickets, Instant now) {
        if (tickets == null || !tickets.isArray()) {
            return 0L;
        }
        long count = 0;
        for (JsonNode ticket : tickets) {
            if ("RESOLVED".equals(ticket.path("status").asText())) {
                continue;
            }
            JsonNode escalatedAt = ticket.get("escalatedAt");
            if (escalatedAt != null && !escalatedAt.isNull()) {
                count++;
                continue;
            }
            JsonNode slaDeadline = ticket.get("slaDeadline");
            if (slaDeadline != null && !slaDeadline.isNull()) {
                try {
                    if (Instant.parse(slaDeadline.asText()).isBefore(now)) {
                        count++;
                    }
                } catch (RuntimeException unparseable) {
                    // 读不懂的时间戳不并入超时数；宁可少报，不凭空多报。
                }
            }
        }
        return count;
    }

    /** 从令牌解出操作人；没有账号（mock 令牌与老令牌）才回落到自称，并标成未认证。 */
    private static Actor selfReported(String claimed) {
        TenantContext.Identity identity = TenantContext.current();
        return identity.accountId() == null || identity.accountId().isBlank()
                ? Actor.of(claimed)
                : Actor.authenticated(identity.actor());
    }

    /**
     * 转发到工单服务（round23 票 72）。与 {@link #forward} 的区别只有目标服务与
     * {@code X-Actor} 头——两条转发刻意分开写，不做成「目标可选」参数：
     * 那种写法会让「这个端点到底打向谁」变成每次读都要确认的事。
     */
    private ResponseEntity<String> forwardToTicket(String method, String path, Map<String, Object> body) {
        return forwardToTicket(method, path, body, null);
    }

    private ResponseEntity<String> forwardToTicket(String method, String path, Map<String, Object> body,
                                                   Actor actor) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(
                    URI.create(properties.ticket().baseUrl() + path))
                    .timeout(properties.ticket().readTimeout())
                    .header("Content-Type", "application/json")
                    .header("X-Internal-Token", properties.ticket().internalToken());
            TenantContext.Identity identity = TenantContext.current();
            builder.header("X-Tenant-Id", identity.tenantId());
            builder.header("X-Customer-Id", identity.customerId() == null ? "" : identity.customerId());
            if (actor != null) {
                builder.header(ActorHeaders.ACTOR, actor.name());
                builder.header(ActorHeaders.ACTOR_AUTHENTICATED, String.valueOf(actor.authenticated()));
            }
            HttpRequest.BodyPublisher publisher = body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(writeJson(body));
            builder.method(method, publisher);
            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            return ResponseEntity.status(response.statusCode())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response.body());
        } catch (Exception downstreamUnavailable) {
            return errors.entity(HttpStatus.BAD_GATEWAY.value(), ApiError.DOWNSTREAM_UNREACHABLE,
                    "工单服务不可达：" + downstreamUnavailable.getMessage());
        }
    }

    private ResponseEntity<String> forward(String method, String path, Map<String, Object> body,
                                           boolean tenantScoped) {
        return forward(method, path, body, tenantScoped, null);
    }

    private ResponseEntity<String> forward(String method, String path, Map<String, Object> body,
                                           boolean tenantScoped, Actor actor) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(properties.bizmock().baseUrl() + path))
                    .timeout(properties.bizmock().readTimeout())
                    .header("Content-Type", "application/json")
                    .header("X-Internal-Token", properties.bizmock().internalToken());
            if (tenantScoped) {
                TenantContext.Identity identity = TenantContext.current();
                builder.header("X-Tenant-Id", identity.tenantId());
                builder.header("X-Customer-Id", identity.customerId() == null ? "" : identity.customerId());
            }
            if (actor != null) {
                builder.header(ActorHeaders.ACTOR, actor.name());
                builder.header(ActorHeaders.ACTOR_AUTHENTICATED, String.valueOf(actor.authenticated()));
            }
            HttpRequest.BodyPublisher publisher = body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(writeJson(body));
            builder.method(method, publisher);
            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            return ResponseEntity.status(response.statusCode())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response.body());
        } catch (Exception downstreamUnavailable) {
            return errors.entity(HttpStatus.BAD_GATEWAY.value(), ApiError.DOWNSTREAM_UNREACHABLE,
                    "业务中台不可达：" + downstreamUnavailable.getMessage());
        }
    }

    private String writeJson(Map<String, Object> body) {
        try {
            return mapper.writeValueAsString(body);
        } catch (JsonProcessingException unserializable) {
            return "{}";
        }
    }
}
