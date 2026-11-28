package com.shoppilot.gateway.sentiment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.llm.LlmException;
import com.shoppilot.gateway.agent.PromptCatalog;
import com.shoppilot.gateway.llm.LlmGateway;
import com.shoppilot.gateway.llm.LlmTypes;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 情绪门的 0 token 单测（票 36 / ADR 0034）：词典层 8 条升级用例的定案、12 条非升级用例的
 * 不误伤、第二层 LLM 分类的升级判据与 fail-open、perf 口径的词典层-only。
 */
class SentimentGateTest {

    private LlmGateway llm;
    private SimpleMeterRegistry registry;
    private SentimentGate gate;

    /**
     * 票 36 评测集的升级样本（6 ANGRY + 3 URGENT 之外的 ANGRY 若干），全部必须由词典层 0 token 定案。
     *
     * <p>2026-09-27（票 54 / ADR 0045）：8 条 → 9 条。新增 EMO-ESC-09 补上「词典层 8 条」
     * 里被移出的 EMO-ESC-02 的位置——后者在活体脚本里改按 ADR 0042 走显式转人工，但
     * **本测试不经状态机、ADR 0042 管不到它**：那条问句含 `破店`，词典层照样定案 ANGRY，
     * 所以它留在这里仍是有效的词表样本，只是活体那边把它归到了另一类。
     */
    private static final List<String> LEXICON_ESCALATIONS = List.of(
            "你们就是骗子！订单SO20260901001拖了半个月不退款，我今天必须拿到说法，不然就去投诉到底",
            "说的三天到现在一周了物流一动不动，什么破店，给我转人工马上",
            "买了这么个破玩意儿还敢收我运费？黑心商家，我要曝光你们",
            "第三次问了！每次都说稍等每次都没结果，再不解决我直接打12315投诉你们店",
            "客服全是机器人踢皮球，一个能办事的都没有，我要找真人领导谈",
            "退款拖了这么久还有脸让我等？废物系统，给我人工处理现在",
            "急急急！快递马上就要发货了，我下单地址填错了，现在立刻马上帮我改掉",
            "我妈住院等着这笔退款交费，求你们今天一定帮我处理一下订单SO20260901002的退款",
            "什么破玩意儿！收到就是坏的，你们这质量也太差了");

    /** 12 条非升级样本（CALM/DISSATISFIED/UNCERTAIN），词典层一个都不能误伤。 */
    private static final List<String> NON_ESCALATIONS = List.of(
            "请问七天无理由退货需要我自己出运费吗",
            "帮我查一下订单SO20260901003现在什么状态了",
            "物流一般多久更新一次轨迹呀",
            "之前申请的退款进度帮忙看一下，不着急，麻烦了",
            "物流有点慢了啊，这都第五天了还没到，能帮我看看吗",
            "运费还要我承担，感觉不太合理吧，你们这政策是不是该改改",
            "商品和描述有点出入，虽然不算大问题但还是有点失望，帮我查下能不能退",
            "你们服务可真是太棒了呢，问什么都是让看FAQ，真有你们的",
            "哦，又是在路上呢，行吧，反正也不差这两天了",
            "这个商品可以退吗",
            "帮我改一下收货地址，订单号SO20260901004，新的地址是上海市浦东新区世纪大道100号",
            "快递说派送了但我没收到货，这是怎么回事");

    @BeforeEach
    void setUp() {
        llm = mock(LlmGateway.class);
        when(llm.mode()).thenReturn("dev");
        registry = new SimpleMeterRegistry();
        gate = new SentimentGate(llm, new ObjectMapper(), registry, new PromptCatalog("prompts/sentiment-classifier/"));
    }

    @Test
    @DisplayName("词典层：9 条升级样本 0 token 定案，完全不触碰 LLM")
    void lexiconEscalationsNeverTouchTheModel() {
        for (String query : LEXICON_ESCALATIONS) {
            SentimentGate.Verdict verdict = gate.evaluate(query);
            assertTrue(verdict.escalated(), "必须升级: " + query);
            assertEquals("lexicon", verdict.source(), "必须由词典层定案: " + query);
            assertTrue(verdict.emotion() == Emotion.ANGRY || verdict.emotion() == Emotion.URGENT,
                    "定案 emotion 必须是 ANGRY/URGENT: " + query + " -> " + verdict.emotion());
        }
        verifyNoInteractions(llm);
        // 条数与 LEXICON_ESCALATIONS 同步；改成 9 是票 54 加 EMO-ESC-09 的结果，不是放宽。
        assertEquals(9.0d, registry.get("shoppilot_sentiment_lexicon_decided_total").counter().count());
        assertEquals(0.0d, sentimentLlmCalls(), "词典层定案不得记入第二层调用总账");
    }

    @Test
    @DisplayName("词典层 ANGRY 优先于 URGENT：又急又气按愤怒处理")
    void angryWinsOverUrgent() {
        SentimentGate.Verdict verdict = gate.evaluate("你们就是骗子！急死我了，我住院等这笔钱，马上给我处理！");
        assertEquals(Emotion.ANGRY, verdict.emotion());
        assertTrue(verdict.escalated());
    }

    @Test
    @DisplayName("非升级样本：词典层零误伤（LLM 分类按 fail-open 处理也不升级）")
    void nonEscalationQueriesPassThrough() {
        when(llm.complete(any())).thenThrow(new LlmException(LlmException.Kind.UNAVAILABLE, "mock 下线", null));
        for (String query : NON_ESCALATIONS) {
            SentimentGate.Verdict verdict = gate.evaluate(query);
            assertFalse(verdict.escalated(), "不许误升级: " + query);
            assertEquals(Emotion.UNCERTAIN, verdict.emotion(), "LLM 不可用时必须 fail-open: " + query);
        }
        // 12 条词典未命中都真的发起了第二层调用，随后才因 LLM 不可用 fail-open。
        assertEquals((double) NON_ESCALATIONS.size(), sentimentLlmCalls(),
                "调过模型的 fail-open 也必须记入调用总账");
    }

    @Test
    @DisplayName("第二层升级判据：ANGRY 恒升级，URGENT 要置信度 ≥ 0.8，DISSATISFIED 再高也不升")
    void classificationEscalationRule() {
        when(llm.complete(any())).thenReturn(
                reply("{\"emotion\":\"ANGRY\",\"confidence\":0.5}"),
                reply("{\"emotion\":\"URGENT\",\"confidence\":0.9}"),
                reply("{\"emotion\":\"URGENT\",\"confidence\":0.5}"),
                reply("{\"emotion\":\"DISSATISFIED\",\"confidence\":0.99}"),
                reply("{\"emotion\":\"CALM\",\"confidence\":0.9}"));

        assertTrue(gate.evaluate("classify me 1").escalated(), "ANGRY 无视置信度恒升级");
        assertTrue(gate.evaluate("classify me 2").escalated(), "URGENT 高置信度升级");
        assertFalse(gate.evaluate("classify me 3").escalated(), "URGENT 低置信度不升");
        assertFalse(gate.evaluate("classify me 4").escalated(), "DISSATISFIED 不升");
        assertFalse(gate.evaluate("classify me 5").escalated(), "CALM 不升");
        verify(llm, never()).stream(any(), any());
        assertEquals(5.0d, sentimentLlmCalls(), "五次第二层分类必须各记一笔调用");
    }

    @Test
    @DisplayName("分类输出裹在散文或代码围栏里也能解析；解析不出 fail-open")
    void toleratesWrappingAndFailsOpen() {
        when(llm.complete(any())).thenReturn(
                reply("分类结果如下：\n```json\n{\"emotion\":\"URGENT\",\"confidence\":0.95}\n```"),
                reply("这不是 JSON"),
                null);

        assertTrue(gate.evaluate("围栏里的 JSON").escalated());
        assertFalse(gate.evaluate("纯散文").escalated());
        assertFalse(gate.evaluate("空回复").escalated());
        assertEquals(3.0d, sentimentLlmCalls(), "解析失败与空回复也是已发起的调用");
    }

    @Test
    @DisplayName("perf 口径只有词典层：不调用 LLM 分类，词典未命中直接 UNCERTAIN")
    void perfModeIsLexiconOnly() {
        when(llm.mode()).thenReturn("perf");
        SentimentGate.Verdict verdict = gate.evaluate("帮我查一下订单什么状态了");
        assertEquals(Emotion.UNCERTAIN, verdict.emotion());
        assertFalse(verdict.escalated());
        verify(llm, never()).complete(any());
        verify(llm, never()).stream(any(), any());
        assertEquals(0.0d, sentimentLlmCalls(), "perf 的 lexicon-only 路径不得记调用");
    }

    @Test
    @DisplayName("local 口径也只有词典层（ADR 0043）：第二层在 INTAKE、先于缓存查询，它一调模型「命中路径零模型调用」就不成立")
    void localModeIsLexiconOnly() {
        when(llm.mode()).thenReturn("local");
        SentimentGate.Verdict verdict = gate.evaluate("帮我查一下订单什么状态了");
        assertEquals(Emotion.UNCERTAIN, verdict.emotion());
        assertFalse(verdict.escalated());
        assertEquals("local-lexicon-only", verdict.source());
        verify(llm, never()).complete(any());
        verify(llm, never()).stream(any(), any());
        assertEquals(0.0d, sentimentLlmCalls(), "local 的 lexicon-only 路径不得记调用");
    }

    /** 正对照：ADR 0043 只把第二层关在 local/perf，dev 仍保留语义情绪判断——否则「关掉第二层」会变成恒绿。 */
    @Test
    @DisplayName("dev 口径仍走第二层：同一句在 dev 下必须真的调用一次 LLM 分类")
    void devModeStillUsesTheLlmLayer() {
        when(llm.mode()).thenReturn("dev");
        when(llm.complete(any())).thenReturn(reply("{\"emotion\":\"CALM\",\"confidence\":0.9}"));
        assertEquals(Emotion.CALM, gate.evaluate("帮我查一下订单什么状态了").emotion());
        verify(llm).complete(any());
        assertEquals(1.0d, sentimentLlmCalls(), "dev 的第二层分类必须可独立分账");
    }

    /**
     * round35 票 145 / R12：**调过模型之后**才 fail-open 的三条路（分类正文为空 / 不是 JSON /
     * 标签不认识）必须把这一跳的 token 带回去——这一跳的钱已经花了，结论不可用不等于没付费。
     *
     * <p>反例形态：dev 档问一句词典未命中的话 → 分类器回散文 → 请求随后命中缓存（没有再调模型）
     * → 响应 token 字段上报 0，而计费口径记着一笔。这正是 R12 要杀的低报形态。
     */
    @Test
    @DisplayName("调过模型的 fail-open 也带 token：空正文 / 非 JSON / 不认识的情绪标签")
    void paidFailOpensKeepTheirTokenUsage() {
        when(llm.mode()).thenReturn("dev");
        when(llm.complete(any())).thenReturn(
                reply("", 400, 12),
                reply("这不是 JSON", 401, 13),
                reply("{\"emotion\":\"BEWILDERED\",\"confidence\":0.9}", 402, 14));

        SentimentGate.Verdict empty = gate.evaluate("帮我查一下订单什么状态了");
        SentimentGate.Verdict prose = gate.evaluate("快递到哪了");
        SentimentGate.Verdict unknown = gate.evaluate("这个能退吗");

        assertEquals("empty-classification", empty.source());
        assertEquals(400, empty.promptTokens());
        assertEquals(12, empty.completionTokens());
        assertEquals("unparsable-classification", prose.source());
        assertEquals(401, prose.promptTokens());
        assertEquals(13, prose.completionTokens());
        assertEquals("unknown-emotion-label", unknown.source());
        assertEquals(402, unknown.promptTokens());
        assertEquals(14, unknown.completionTokens());
        assertEquals(3.0d, sentimentLlmCalls(), "三条已付费的 fail-open 各记一笔调用");
    }

    /** 调模型**之前**就收口的两条路（词典层定案 / local·perf 不启用第二层）照实记 0。 */
    @Test
    @DisplayName("没调模型的形态照实记 0：词典层与 local 档的 UNCERTAIN")
    void unmodelledVerdictsReportZeroTokens() {
        assertEquals(0, gate.evaluate("你们就是骗子！订单拖了半个月不退款，我要投诉到底").promptTokens());
        when(llm.mode()).thenReturn("local");
        SentimentGate.Verdict verdict = gate.evaluate("帮我查一下订单什么状态了");
        assertEquals("local-lexicon-only", verdict.source());
        assertEquals(0, verdict.promptTokens());
        assertEquals(0, verdict.completionTokens());
    }

    private static LlmTypes.Reply reply(String content) {
        return LlmTypes.Reply.text(content);
    }

    private static LlmTypes.Reply reply(String content, int promptTokens, int completionTokens) {
        return new LlmTypes.Reply(content, List.of(), promptTokens, completionTokens, null);
    }

    private double sentimentLlmCalls() {
        return registry.get("shoppilot_sentiment_llm_calls_total").counter().count();
    }
}
