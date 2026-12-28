package com.shoppilot.gateway.channel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.lark.oapi.event.EventDispatcher;
import com.lark.oapi.ws.Client;
import com.shoppilot.gateway.agent.AgentResult;
import com.shoppilot.gateway.agent.AgentStateMachine;
import com.shoppilot.gateway.agent.EventSink;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.tool.config.PostureGuard;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.ExecutorService;

/**
 * 飞书长连接客户端（round31 票 113 / ADR 0065）。
 *
 * <p>通过 WebSocket 长连接接收飞书事件，无需公网 IP 或回调地址（零暴露红线）。
 * SDK 负责心跳、重连和生命周期管理。
 *
 * <p>事件处理流程：
 * <ol>
 *   <li>FeishuAdapter.normalize() 归一化事件</li>
 *   <li>手动设置 TenantContext（飞书无 JWT，使用默认身份）</li>
 *   <li>手动设置 ChannelContext（FEISHU）</li>
 *   <li>调用 AgentStateMachine.run() 获取答案</li>
 *   <li>通过 FeishuReplySender 发送回复</li>
 *   <li>finally 清理 ThreadLocal</li>
 * </ol>
 *
 * <p><b>可测试性</b>：{@link #handleEvent(Map)} 是包级可见的测试入口，
 * 不依赖真实 WebSocket 连接。SDK 客户端的启动/断开由 {@link #start()} 和 {@link #stop()} 管理，
 * 测试时直接调用 {@code handleEvent()} 即可。
 *
 * <p><b>身份推导</b>：飞书长连接没有 JWT。L1 使用配置的默认 tenant/customer；
 * L2（票 171）支持身份映射文件，按 chat_id → open_id → default 解析；未知身份拒绝执行，
 * 不静默落到默认租户。{@code conversationId} 由 FeishuAdapter 派生（{@code "feishu:chat:<chatId>"}）。
 *
 * <p><b>断连语义</b>：SDK 的 {@code autoReconnect=true} 自动重连。
 * {@link #stop()} 在应用关闭时断开连接。
 */
@Component
public class FeishuLongConnectionClient {

    private static final Logger log = LoggerFactory.getLogger(FeishuLongConnectionClient.class);

    /**
     * 蛇形命名 ObjectMapper：飞书 SDK 的 Java 字段是驼峰（messageId），
     * 但 FeishuAdapter.normalize() 期望飞书 JSON 蛇形格式（message_id）。
     * 用 SNAKE_CASE 策略做 convertValue 转换。
     */
    private static final ObjectMapper SNAKE_MAPPER = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

    private final FeishuAdapter adapter;
    private final AgentStateMachine agentStateMachine;
    private final FeishuReplySender replySender;
    private final GatewayProperties properties;
    private final FeishuIdentityResolver identityResolver;

    @Autowired(required = false)
    private ChannelConnectionStore channelConnectionStore;

    @Autowired(required = false)
    private ChannelConversationStore conversationStore;
    private final String bindAddress;
    private final ObjectMapper objectMapper;

    /** SDK 长连接客户端，未启用时为 null。 */
    private volatile Client wsClient;

    /** 可替换的连接工厂：生产走飞书 SDK，测试注入 fake。 */
    interface FeishuConnectionFactory {
        ManagedFeishuConnection create(GatewayProperties.Feishu config);
    }

    /** 一条可启动/可安全停止的长连接。stop 返回 false 表示「无法确认已关闭」。 */
    interface ManagedFeishuConnection {
        void start();

        boolean stop();

        /**
         * 关闭能力预检：反射成员缺失时返回 false，调用方应**先不启动新连接**，
         * 直接降级为需重启（ADR 0087 §1）。
         */
        default boolean canStopSafely() {
            return true;
        }
    }

    private final FeishuConnectionFactory connectionFactory;
    private volatile ManagedFeishuConnection activeConnection;
    private volatile ManagedFeishuConnection leakedCandidate;
    private volatile GatewayProperties.Feishu activeFeishu;

    /** 手动切换结果：APPLIED / NOT_SUPPORTED（需重启）/ UNSAFE（双连接无法关闭）/ FAILED（新连接启动失败）。 */
    enum SwitchResult {
        APPLIED, NOT_SUPPORTED, UNSAFE, FAILED
    }

    @Autowired
    public FeishuLongConnectionClient(FeishuAdapter adapter, AgentStateMachine agentStateMachine,
                                       FeishuReplySender replySender, GatewayProperties properties,
                                       @Value("${server.address:}") String bindAddress,
                                       ObjectMapper objectMapper) {
        this(adapter, agentStateMachine, replySender, properties, bindAddress, objectMapper,
                null);
    }

    FeishuLongConnectionClient(FeishuAdapter adapter, AgentStateMachine agentStateMachine,
                               FeishuReplySender replySender, GatewayProperties properties,
                               String bindAddress, ObjectMapper objectMapper,
                               FeishuConnectionFactory connectionFactory) {
        this.adapter = adapter;
        this.agentStateMachine = agentStateMachine;
        this.replySender = replySender;
        this.properties = properties;
        this.identityResolver = new FeishuIdentityResolver(this::currentFeishu);
        this.bindAddress = bindAddress;
        this.objectMapper = objectMapper;
        this.connectionFactory = connectionFactory == null ? this::sdkConnection : connectionFactory;
    }

    /**
     * 启动飞书长连接（如果已启用）。
     *
     * <p>凭据家法（PostureGuard 集成，票 114 / ADR 0065）：
     * <ul>
     *   <li>非回环绑定 + 启用 + 空凭据 → 拒启（{@link IllegalStateException}）</li>
     *   <li>回环绑定 + 空凭据 → WARN + 不注册长连接</li>
     *   <li>凭据非空 → 正常启动 SDK 长连接</li>
     * </ul>
     */
    private GatewayProperties.Feishu currentFeishu() {
        if (channelConnectionStore != null) {
            return channelConnectionStore.current();
        }
        return properties == null ? null : properties.feishu();
    }

    @PostConstruct
    void start() {
        GatewayProperties.Feishu feishu = currentFeishu();
        if (feishu == null || !feishu.enabled()) {
            log.info("飞书长连接未启用（enabled=false）");
            return;
        }

        boolean appIdBlank = isMissingCredential(feishu.appId());
        boolean appSecretBlank = isMissingCredential(feishu.appSecret());

        if (appIdBlank || appSecretBlank) {
            if (PostureGuard.isLoopback(bindAddress)) {
                log.warn("飞书长连接启用但凭据为空，回环绑定下不注册长连接；"
                        + "请在 .env 中配置 SHOPPILOT_IM_FEISHU_APP_ID 和 SHOPPILOT_IM_FEISHU_APP_SECRET");
                if (channelConnectionStore != null) {
                    channelConnectionStore.markRestartRequired("飞书连接已启用但凭据为空，未启动；补齐凭据后重启网关。");
                }
                return;
            }
            throw new IllegalStateException(feishuStartupBlockerMessage(feishu, bindAddress));
        }

        try {
            ManagedFeishuConnection connection = connectionFactory.create(feishu);
            connection.start();
            this.activeConnection = connection;
            this.activeFeishu = feishu;
            log.info("飞书长连接已启动");
            if (channelConnectionStore != null) {
                channelConnectionStore.markApplied();
            }
        } catch (Exception e) {
            log.error("飞书长连接启动失败", e);
            if (channelConnectionStore != null) {
                channelConnectionStore.markRestartRequired(
                        "飞书长连接启动失败：" + e.getClass().getSimpleName() + "；请检查凭据/网络后重启网关。");
            }
        }
    }

    /**
     * 热切换（票 225 / ADR 0087）：先起新连接，再停旧连接；旧连接停不掉就回滚新连接。
     *
     * <p>返回 {@code NOT_SUPPORTED} 时**当前 active 连接保持原样**，调用方应把配置
     * 留在磁盘并标记 {@code RESTART_REQUIRED}——这是「不假装热生效」的那一格。
     */
    synchronized SwitchResult restart(GatewayProperties.Feishu next) {
        if (next == null || !next.enabled()) {
            if (activeConnection == null) {
                activeFeishu = null;
                return SwitchResult.APPLIED;
            }
            if (activeConnection.stop()) {
                activeConnection = null;
                activeFeishu = null;
                wsClient = null;
                log.info("飞书长连接已停止");
                return SwitchResult.APPLIED;
            }
            return SwitchResult.NOT_SUPPORTED;
        }
        // 占位凭据与空值同口径：热切换也不能把 replace-with-* 交给 SDK。
        if (isMissingCredential(next.appId()) || isMissingCredential(next.appSecret())) {
            if (PostureGuard.isLoopback(bindAddress)) {
                log.warn("飞书长连接热切换被跳过：凭据为空或占位，回环绑定下不启动 SDK");
                return SwitchResult.FAILED;
            }
            throw new IllegalStateException(feishuStartupBlockerMessage(next, bindAddress));
        }
        // 关闭能力预检：SDK 反射成员缺失时，**先不启动新连接**，否则会留下两条。
        if (activeConnection != null && !activeConnection.canStopSafely()) {
            log.warn("当前飞书长连接不支持安全关闭；不启动新连接，降级为需重启");
            return SwitchResult.NOT_SUPPORTED;
        }
        ManagedFeishuConnection candidate;
        try {
            candidate = connectionFactory.create(next);
            candidate.start();
        } catch (Exception failed) {
            log.error("新飞书长连接启动失败，保留旧连接", failed);
            return SwitchResult.FAILED;
        }
        if (activeConnection == null) {
            activeConnection = candidate;
            activeFeishu = next;
            log.info("飞书长连接已启动（热切换）");
            return SwitchResult.APPLIED;
        }
        if (activeConnection.stop()) {
            activeConnection = candidate;
            activeFeishu = next;
            log.info("飞书长连接已启动（热切换），旧连接已停止");
            return SwitchResult.APPLIED;
        }
        // 旧连接停不掉：必须回滚新连接，否则两个连接同时收事件。
        boolean candidateStopped = candidate.stop();
        log.error("旧飞书长连接无法安全关闭；新连接已{}", candidateStopped ? "回滚" : "启动且无法回滚");
        if (candidateStopped) {
            return SwitchResult.NOT_SUPPORTED;
        }
        // 两条都停不掉：保留候选引用，关停时再试一次；配置不回落，重启后只起新连接。
        leakedCandidate = candidate;
        return SwitchResult.UNSAFE;
    }

    /**
     * 断开飞书长连接。
     *
     * <p>SDK 的 {@code disconnect()} 是 protected，不能直接调用。
     * JVM 关闭时 WebSocket 连接会自动断开，这里只清理引用。
     */
    @PreDestroy
    void stop() {
        if (activeConnection != null) {
            activeConnection.stop();
        }
        if (leakedCandidate != null) {
            leakedCandidate.stop();
        }
        this.activeConnection = null;
        this.leakedCandidate = null;
        this.activeFeishu = null;
        this.wsClient = null;
        log.info("飞书长连接已清理");
    }

    /** 实际仍在运行的连接配置；没有活动连接时返回 null。 */
    GatewayProperties.Feishu activeFeishu() {
        return activeFeishu;
    }

    /** 生产连接：飞书 SDK + 反射关闭三个成员（ADR 0087 §1）。 */
    private ManagedFeishuConnection sdkConnection(GatewayProperties.Feishu feishu) {
        EventDispatcher eventDispatcher = EventDispatcher.newBuilder(feishu.appId(), feishu.appSecret())
                .onP2MessageReceiveV1(new com.lark.oapi.service.im.ImService.P2MessageReceiveV1Handler() {
                    @Override
                    public void handle(com.lark.oapi.service.im.v1.model.P2MessageReceiveV1 event) {
                        Map<String, Object> payload = SNAKE_MAPPER.convertValue(event, Map.class);
                        FeishuLongConnectionClient.this.handleEvent(payload);
                    }
                })
                .onP2ChatAccessEventBotP2pChatEnteredV1(new com.lark.oapi.service.im.ImService.P2ChatAccessEventBotP2pChatEnteredV1Handler() {
                    @Override
                    public void handle(com.lark.oapi.service.im.v1.model.P2ChatAccessEventBotP2pChatEnteredV1 event) {
                        log.debug("用户进入飞书单聊，无需处理");
                    }
                })
                .onP2MessageReadV1(new com.lark.oapi.service.im.ImService.P2MessageReadV1Handler() {
                    @Override
                    public void handle(com.lark.oapi.service.im.v1.model.P2MessageReadV1 event) {
                        log.debug("消息已读回执，无需处理");
                    }
                })
                .build();
        Client client = new Client.Builder(feishu.appId(), feishu.appSecret())
                .eventHandler(eventDispatcher)
                .autoReconnect(true)
                .build();
        return new ManagedFeishuConnection() {
            @Override
            public void start() {
                client.start();
            }

            @Override
            public boolean stop() {
                return closeSdkClient(client);
            }

            @Override
            public boolean canStopSafely() {
                return reflectiveCloseSupported();
            }
        };
    }

    static boolean reflectiveCloseSupported() {
        try {
            Client.class.getDeclaredField("autoReconnect");
            Client.class.getDeclaredMethod("disconnect");
            Client.class.getDeclaredField("executor");
            return true;
        } catch (ReflectiveOperationException | RuntimeException unsupported) {
            return false;
        }
    }

    static boolean closeSdkClient(Client client) {
        if (client == null) {
            return true;
        }
        try {
            Field autoReconnect = Client.class.getDeclaredField("autoReconnect");
            autoReconnect.setAccessible(true);
            autoReconnect.set(client, Boolean.FALSE);

            Method disconnect = Client.class.getDeclaredMethod("disconnect");
            disconnect.setAccessible(true);
            disconnect.invoke(client);

            Field executor = Client.class.getDeclaredField("executor");
            executor.setAccessible(true);
            Object pool = executor.get(client);
            if (pool instanceof ExecutorService service) {
                service.shutdownNow();
            }
            return true;
        } catch (ReflectiveOperationException | RuntimeException unsupported) {
            log.warn("无法安全关闭飞书 SDK 连接，将降级为需重启：{}", unsupported.getMessage());
            return false;
        }
    }

    /**
     * 处理飞书事件（可测试入口）。
     *
     * <p>SDK 的 {@code EventDispatcher.doWithoutValidation()} 返回反序列化后的事件对象，
     * 需要转为 {@code Map<String, Object>} 供 {@link FeishuAdapter#normalize(Map)} 使用。
     *
     * <p>本方法不依赖真实 WebSocket 连接，测试时直接调用即可。
     *
     * @param payload 飞书事件报文（JSON 对象）
     */
    void handleEvent(Map<String, Object> payload) {
        ChannelAdapter.NormalizedChat chat = adapter.normalize(payload);

        // 从 conversationId 提取 chatId
        // conversationId = "feishu:chat:<chatId>"
        String conversationId = chat.conversationId();
        String chatId = extractChatId(conversationId);

        // L2：先按 chat_id / open_id 解析身份；未知身份拒绝，不静默落到默认租户。
        String openId = objectMapper.valueToTree(payload).path("event")
                .path("sender").path("sender_id").path("open_id").asText("");
        FeishuIdentityResolver.Identity resolved = identityResolver.resolve(chatId, openId).orElse(null);
        if (resolved == null) {
            log.warn("飞书身份未绑定，拒绝执行 chatId={} openId={}", chatId, openId);
            replySender.send(chatId, "当前飞书账号尚未绑定店铺，请联系管理员完成绑定。");
            return;
        }
        log.info("飞书消息身份 chatId={} tenant={} customer={}",
                chatId, resolved.tenant(), resolved.customer());
        if (conversationStore != null) {
            conversationStore.recordInbound(resolved.tenant(), resolved.customer(),
                    conversationId, "feishu", chat.query());
            if (conversationStore.isAgent(resolved.tenant(), conversationId)) {
                log.info("渠道会话已被坐席接管，跳过 Agent 自动回复: {}", conversationId);
                return;
            }
        }
        TenantContext.Identity identity = new TenantContext.Identity(
                resolved.tenant(), resolved.customer(), conversationId);
        TenantContext.set(identity);
        ChannelContext.set(Channel.FEISHU);

        try {
            // 调用状态机（使用 NOOP sink，回复通过飞书 API 发送）
            AgentResult result = agentStateMachine.run(chat.query(), chat.clientToken(), EventSink.NOOP);

            // 发送回复
            if (result.answer() != null && !result.answer().isBlank()) {
                replySender.send(chatId, result.answer());
                if (conversationStore != null) {
                    conversationStore.recordBotReply(resolved.tenant(), conversationId, result.answer());
                }
            }
        } finally {
            TenantContext.clear();
            ChannelContext.clear();
        }
    }

    /**
     * 从 conversationId 提取 chatId。
     *
     * <p>conversationId 格式为 {@code "feishu:chat:<chatId>"}，
     * 由 {@link ChannelAdapter#deriveConversationId(Channel, String)} 派生。
     */
    private static String extractChatId(String conversationId) {
        String prefix = "feishu:chat:";
        if (conversationId != null && conversationId.startsWith(prefix)) {
            return conversationId.substring(prefix.length());
        }
        return conversationId;
    }

    /**
     * 拒启消息三要素：哪个凭据缺、为什么危险、怎么配（同 B2 拒启消息的家法）。
     */
    private static String feishuStartupBlockerMessage(GatewayProperties.Feishu feishu, String bindAddress) {
        StringBuilder sb = new StringBuilder("拒绝启动飞书长连接：");
        boolean appIdBlank = isMissingCredential(feishu.appId());
        boolean appSecretBlank = isMissingCredential(feishu.appSecret());
        if (appIdBlank) {
            sb.append("SHOPPILOT_IM_FEISHU_APP_ID 未设置");
        }
        if (appIdBlank && appSecretBlank) {
            sb.append("、");
        }
        if (appSecretBlank) {
            sb.append("SHOPPILOT_IM_FEISHU_APP_SECRET 未设置");
        }
        sb.append("。非回环绑定（").append(bindAddress).append("）下空凭据不能启动长连接")
                .append("——飞书 SDK 需要有效凭据才能建立 WebSocket 连接。")
                .append("请在 .env 中配置这两个环境变量。");
        return sb.toString();
    }

    /** 空值、空白值以及模板占位值（replace-with-*）都不算可用飞书凭据。 */
    private static boolean isMissingCredential(String value) {
        if (value == null || value.isBlank()) {
            return true;
        }
        return value.trim().toLowerCase(java.util.Locale.ROOT).contains("replace-with-");
    }
}
