package com.shoppilot.tool.audit;

/**
 * 审计动作（round23 票 71 / ADR 0056）。命名用「对象 + 动作」，读的人不看代码也知道发生了什么。
 *
 * <p>本清单只收**不可逆或要留痕**的动作。普通读、单据状态的每一次流转不进这里——审计一旦
 * 什么都记，它就查不动了；被逼着记流水账的审计，最后没人看。
 */
public final class AuditActions {

    private AuditActions() {
    }

    public static final String REFUND_APPROVED = "REFUND_APPROVED";
    public static final String REFUND_REJECTED = "REFUND_REJECTED";
    public static final String FEEDBACK_REVIEWED = "FEEDBACK_REVIEWED";

    /** 知识修订（round43 票 185 / ADR 0078）：附稿、发布、驳回都是人工动作，各自留痕。 */
    public static final String KNOWLEDGE_REVISION_FILED = "KNOWLEDGE_REVISION_FILED";
    public static final String KNOWLEDGE_REVISION_PUBLISHED = "KNOWLEDGE_REVISION_PUBLISHED";
    public static final String KNOWLEDGE_REVISION_REJECTED = "KNOWLEDGE_REVISION_REJECTED";

    /** B14-SP / ADR 0092：发布即生效的终态留痕（生效 / 失败可重试），只加常量、不改既有值。 */
    public static final String KNOWLEDGE_REVISION_EFFECTIVE = "KNOWLEDGE_REVISION_EFFECTIVE";
    public static final String KNOWLEDGE_REVISION_PUBLISH_FAILED = "KNOWLEDGE_REVISION_PUBLISH_FAILED";

    /** AC-KB-1：批量 FAQ 上传、发布、回滚均整批留痕，不伪装成逐条人工修订。 */
    public static final String KNOWLEDGE_UPLOAD_CREATED = "KNOWLEDGE_UPLOAD_CREATED";
    public static final String KNOWLEDGE_UPLOAD_EFFECTIVE = "KNOWLEDGE_UPLOAD_EFFECTIVE";
    public static final String KNOWLEDGE_UPLOAD_PUBLISH_FAILED = "KNOWLEDGE_UPLOAD_PUBLISH_FAILED";
    public static final String KNOWLEDGE_UPLOAD_ROLLED_BACK = "KNOWLEDGE_UPLOAD_ROLLED_BACK";
    public static final String KNOWLEDGE_UPLOAD_ROLLBACK_FAILED = "KNOWLEDGE_UPLOAD_ROLLBACK_FAILED";

    public static final String ROUTING_RULE_CREATED = "ROUTING_RULE_CREATED";
    public static final String ROUTING_RULE_TOGGLED = "ROUTING_RULE_TOGGLED";

    /** 坐席动作（round23 票 72）：谁领了、谁放了、谁结的单。 */
    public static final String TICKET_CLAIMED = "TICKET_CLAIMED";
    public static final String TICKET_RELEASED = "TICKET_RELEASED";
    public static final String TICKET_RESOLVED = "TICKET_RESOLVED";

    /** 会话摘要记忆（AC-MEM-1）：坐席删除摘要与槽位，保留检查点。 */
    public static final String SUMMARY_DELETE = "summary.delete";

    /** 坐席 Copilot 推荐回复草稿（AC-COPILOT-1）：采纳/修改/拒绝三路径脱敏留痕，可统计采纳率。 */
    public static final String COPILOT_DRAFT_ADOPTED = "copilot.draft.adopted";
    public static final String COPILOT_DRAFT_MODIFIED = "copilot.draft.modified";
    public static final String COPILOT_DRAFT_REJECTED = "copilot.draft.rejected";

    /** 身份生命周期（round56 票 224 / ADR 0086）：锁定是安全事件，必须可查。 */
    public static final String ACCOUNT_LOCKED = "IDENTITY_ACCOUNT_LOCKED";

    /** 没有真人操作时的操作人占位值。与「匿名」区别开：它说明是系统动作，不是缺了操作人。 */
    public static final String SYSTEM_ACTOR = "system";

    // ---- B15-SP / ADR 0093 平台开通链：只加常量，既有值一字不动 ----
    public static final String PLATFORM_OPERATOR_BOOTSTRAPPED = "PLATFORM_OPERATOR_BOOTSTRAPPED";
    public static final String PLATFORM_LOGIN_SUCCEEDED = "PLATFORM_LOGIN_SUCCEEDED";
    public static final String PLATFORM_OPERATOR_STATUS_CHANGED = "PLATFORM_OPERATOR_STATUS_CHANGED";
    public static final String PLATFORM_OPERATOR_PASSWORD_CHANGED = "PLATFORM_OPERATOR_PASSWORD_CHANGED";
    public static final String PLATFORM_TENANT_CREATED = "PLATFORM_TENANT_CREATED";
    public static final String PLATFORM_TENANT_ACTIVATED = "PLATFORM_TENANT_ACTIVATED";
    public static final String PLATFORM_TENANT_DISABLED = "PLATFORM_TENANT_DISABLED";
    public static final String TENANT_CREATED = "TENANT_CREATED";
    public static final String TENANT_ACTIVATED = "TENANT_ACTIVATED";
    public static final String TENANT_DISABLED = "TENANT_DISABLED";
    public static final String IDENTITY_ACCOUNT_CREATED = "IDENTITY_ACCOUNT_CREATED";
    public static final String IDENTITY_ACCOUNT_ACTIVATED = "IDENTITY_ACCOUNT_ACTIVATED";
    public static final String IDENTITY_ACCOUNT_ACTIVATION_REISSUED = "IDENTITY_ACCOUNT_ACTIVATION_REISSUED";
}
