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

    public static final String ROUTING_RULE_CREATED = "ROUTING_RULE_CREATED";
    public static final String ROUTING_RULE_TOGGLED = "ROUTING_RULE_TOGGLED";

    /** 坐席动作（round23 票 72）：谁领了、谁放了、谁结的单。 */
    public static final String TICKET_CLAIMED = "TICKET_CLAIMED";
    public static final String TICKET_RELEASED = "TICKET_RELEASED";
    public static final String TICKET_RESOLVED = "TICKET_RESOLVED";

    /** 身份生命周期（round56 票 224 / ADR 0086）：锁定是安全事件，必须可查。 */
    public static final String ACCOUNT_LOCKED = "IDENTITY_ACCOUNT_LOCKED";

    /** 没有真人操作时的操作人占位值。与「匿名」区别开：它说明是系统动作，不是缺了操作人。 */
    public static final String SYSTEM_ACTOR = "system";
}
