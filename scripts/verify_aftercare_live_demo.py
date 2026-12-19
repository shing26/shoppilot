"""B32-S2：ShopPilot Aftercare 本地实时演示页回归（事件流 / 脱敏 / loopback / 页面约束）。

只新增本文件，不改既有测试；覆盖契约 AC1–AC5 要点：事件顺序与四阶段文案、90001 可退 /
90003 WINDOW_EXPIRED 两分支、PII 递归脱敏、仅绑定 127.0.0.1、页面两条免责声明、
HITL 静态只读门三道治理门、无任何写按钮、零外部资源、setTimeout 轮询且无 SSE/定时器字面量、
无出站依赖、无真实数据库/环境配置读取，以及 selfcheck 入口退出 0。
"""

from __future__ import annotations

import io
import json
import re
import sys
import threading
import time
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import ProxyHandler, Request, build_opener

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from scripts import b32_aftercare_live_demo as live  # noqa: E402

WRITE_TOOL = "apply" + "Refund"
PII_VALUES = ("T001", "C001", "13800001234", "文三路 1 号", "演示买家")


def _run_once() -> tuple[dict[str, object], dict[str, object]]:
    sink = live.LiveEventSink()
    summary = live.run_demo(sink, pace_seconds=0.0)
    return sink.snapshot(), summary


class AftercareLiveDemoTest(unittest.TestCase):
    def test_event_stream_order_and_four_stage_text(self) -> None:
        snapshot, summary = _run_once()
        events = snapshot["events"]
        self.assertEqual(
            [event["type"] for event in events],
            ["step"] * 6 + ["verification", "awaiting_approval", "run_finished"],
        )
        steps = [event for event in events if event["type"] == "step"]
        self.assertEqual(
            [event["tool"] for event in steps],
            [
                "queryOrderDetail",
                "queryOrderDetail",
                "checkRefundEligibility",
                "checkRefundEligibility",
                "proposeRefund",
                "proposeRefund",
            ],
        )
        self.assertEqual(
            [event["stage"] for event in steps],
            [live.STAGES[0]] * 2 + [live.STAGES[1]] * 2 + [live.STAGES[2]] * 2,
        )
        awaiting = next(event for event in events if event["type"] == "awaiting_approval")
        self.assertEqual(awaiting["stage"], live.STAGES[3])
        self.assertEqual(awaiting["stage_title"], "4/4 等待人工审批（只读提案，未提交退款）")
        self.assertEqual(snapshot["stage_titles"], list(live.STAGE_TITLES))
        self.assertEqual(
            list(live.STAGE_TITLES),
            [
                "1/4 查询订单",
                "2/4 判断退款资格",
                "3/4 生成只读提案",
                "4/4 等待人工审批（只读提案，未提交退款）",
            ],
        )
        self.assertEqual(summary["status"], "completed")
        self.assertTrue(summary["ok"])
        self.assertEqual(summary["write_actions"], 0)
        for event in events:
            self.assertTrue(event["observed_at"])
            self.assertEqual(event["time_label"], live.TIME_LABEL)

    def test_90001_eligible_branch_and_90003_window_expired_branch(self) -> None:
        snapshot, _ = _run_once()
        steps = [event for event in snapshot["events"] if event["type"] == "step"]
        eligibility = {
            event["order_no"]: event["payload"]
            for event in steps
            if event["tool"] == "checkRefundEligibility"
        }
        self.assertTrue(eligibility["90001"]["eligible"])
        self.assertEqual(eligibility["90001"]["maxRefundableFen"], 19900)
        self.assertEqual(eligibility["90001"]["ruleVersion"], "refund-eligibility-v1")
        self.assertEqual(eligibility["90001"]["reasonCodes"], [])

        self.assertFalse(eligibility["90003"]["eligible"])
        self.assertEqual(eligibility["90003"]["reasonCodes"], ["WINDOW_EXPIRED"])
        self.assertIn("已超过 7 天退款时限", eligibility["90003"]["reasons"])
        self.assertIsNone(eligibility["90003"]["maxRefundableFen"])

        proposals = {
            event["order_no"]: event for event in steps if event["tool"] == "proposeRefund"
        }
        proposal_90001 = proposals["90001"]
        self.assertEqual(proposal_90001["outcome"], "ok")
        self.assertTrue(proposal_90001["payload"]["eligible"])
        self.assertEqual(proposal_90001["payload"]["amountFen"], 19900)
        self.assertTrue(proposal_90001["payload"]["requiresHumanApproval"])
        self.assertEqual(proposal_90001["payload"]["policyVersion"], "refund-eligibility-v1")
        self.assertIn("人工审核", proposal_90001["payload"]["disclaimer"])
        self.assertIn("支付渠道", proposal_90001["payload"]["disclaimer"])

        proposal_90003 = proposals["90003"]
        self.assertEqual(proposal_90003["status"], "STATE_NOT_ALLOWED")
        self.assertEqual(proposal_90003["outcome"], "rejected")
        self.assertIsNone(proposal_90003["payload"])
        self.assertEqual(proposal_90003["message"], "已超过 7 天退款时限")

        verification = next(
            event for event in snapshot["events"] if event["type"] == "verification"
        )
        self.assertTrue(verification["passed"])
        self.assertIn("90001 可退", verification["conclusion"])
        self.assertIn("90003 不可退 WINDOW_EXPIRED", verification["conclusion"])

    def test_pii_recursive_redaction_in_fixtures_events_and_page(self) -> None:
        snapshot, summary = _run_once()
        dumped_events = json.dumps(snapshot["events"], ensure_ascii=False)
        for value in PII_VALUES:
            self.assertNotIn(value, dumped_events)
        for key in ("receiverPhone", "receiverName", "detailAddress", "tenantId", "customerId"):
            self.assertNotIn(f'"{key}"', dumped_events)
        for event in snapshot["events"]:
            if event["type"] != "step":
                continue
            payload = event.get("payload")
            if isinstance(payload, dict):
                for key in ("tenantId", "customerId", "address", "receiverPhone", "detailAddress"):
                    self.assertNotIn(key, payload)
                self.assertNotIn("address", payload.get("observation", ""))

        # 直接单测递归脱敏：嵌套 dict/list 全部剔除，自由文本手机号替换。
        dirty = {
            "tenantId": "T001",
            "customerId": "C001",
            "nested": {
                "address": {"receiverPhone": "13800001234", "detailAddress": "文三路 1 号"},
                "receiverName": "演示买家",
                "items": [{"phone": "13900000000", "note": "联系 13800001234"}],
            },
        }
        clean = live.sanitize_value(dirty)
        dumped = json.dumps(clean, ensure_ascii=False)
        for value in PII_VALUES + ("13900000000",):
            self.assertNotIn(value, dumped)
        for key in ("tenantId", "customerId", "address", "receiverPhone", "detailAddress"):
            self.assertNotIn(key, dumped)
        self.assertIn("REDACTED", dumped)

        # 直接写入 sink 的含 PII 事件同样在入流前脱敏。
        sink = live.LiveEventSink()
        sink.emit(
            {
                "type": "step",
                "tool": "queryOrderDetail",
                "arguments": {"orderNo": "90001", "tenantId": "T001", "phone": "13800001234"},
                "observation": "receiverPhone=13800001234 detailAddress=文三路 1 号",
            }
        )
        dumped_sink = json.dumps(sink.snapshot(), ensure_ascii=False)
        for value in PII_VALUES:
            self.assertNotIn(value, dumped_sink)

        page = live.render_page()
        for value in PII_VALUES:
            self.assertNotIn(value, page)
        self.assertEqual(summary["proposal"]["requiresHumanApproval"], True)

    def test_page_surface_disclaimers_hitl_gates_no_write_buttons_no_external_resources(
        self,
    ) -> None:
        page = live.render_page()
        for title in live.STAGE_TITLES:
            self.assertIn(title, page)
        for stage in live.STAGES:
            self.assertIn(stage, page)
        self.assertIn(live.DISCLAIMER, page)
        self.assertIn(live.NO_WRITE_NOTE, page)
        self.assertIn("合成演示数据", page)
        self.assertIn("无资金写入、未创建退款/工单、未推送", page)
        self.assertIn("脚本化演示，非真实模型决策", page)
        self.assertIn("非真实 dispatch 证据", page)

        # HITL 静态只读门要素。
        self.assertIn(live.AWAITING_HEADLINE, page)
        self.assertIn("requiresHumanApproval", page)
        self.assertIn("true", page)
        self.assertIn(live.POLICY_VERSION, page)
        self.assertIn(live.FIXED_MESSAGE, page)
        self.assertIn(live.PROPOSAL_DISCLAIMER, page)
        gates = live.static_gates()
        self.assertEqual(len(gates), 3)
        for gate in gates:
            self.assertIn(gate["name"], page)
            self.assertIn(gate["status"], page)
            self.assertIn(gate["source"], page)
        self.assertIn(WRITE_TOOL, page)
        self.assertIn("TOOL_NOT_ALLOWED", page)
        self.assertIn("403 role.denied", page)
        self.assertIn("customerId", page)
        self.assertIn("ToolContracts.java:28-30", page)
        self.assertIn("AftercareProposalService.java:170-176", page)
        self.assertIn("AftercareProposalController.java:35-38", page)

        # 无任何写按钮：页面只有一个重播按钮，无表单/提交/审批接口。
        self.assertEqual(page.count("<button"), 1)
        self.assertRegex(page, r'<button id="replay-btn" type="button">重播')
        self.assertIn("重播（仅重跑本演示脚本）", page)
        self.assertIn("api/replay", page)
        for forbidden in (
            "<form",
            'type="submit"',
            "onclick=",
            "api/approve",
            "api/refund",
            "api/apply",
            "同意退款",
            "受理退款",
            "放行",
            "受理",
        ):
            self.assertNotIn(forbidden, page)
        self.assertNotIn(WRITE_TOOL + "(", page)

        # 零外部资源 + setTimeout 递归轮询，无 SSE/定时器字面量。
        for forbidden in ("http://", "https://", "<link", "<img", "<iframe", "@import", "src="):
            self.assertNotIn(forbidden, page)
        self.assertIn("setTimeout", page)
        self.assertIn("api/events", page)
        for forbidden in ("set" + "Interval", "Event" + "Source", "Web" + "Socket", "text/event-stream"):
            self.assertNotIn(forbidden, page)

    def test_script_source_grep_clean_no_write_call_no_outbound_no_db_env(self) -> None:
        source = Path(live.__file__).read_text(encoding="utf-8")
        forbidden = [
            WRITE_TOOL,
            "requests" + ".",
            "httpx",
            "set" + "Interval",
            "Event" + "Source",
            "Web" + "Socket",
            "text/event-" + "stream",
            ".env",
            "dotenv",
            "jdbc:",
            "sqlite3",
            "psycopg",
            "pymysql",
            "os.environ",
            "subprocess",
        ]
        for token in forbidden:
            self.assertNotIn(token, source)
        # 自检只访问本项目 127.0.0.1 loopback；不得绑定非本机地址。
        self.assertIn('LOOPBACK_HOST = "127.0.0.1"', source)
        self.assertNotIn("0.0.0.0", source)

    def test_server_binds_only_loopback_and_replay_reruns_script_itself(self) -> None:
        controller = live.DemoController(pace_seconds=0.1)
        token = "selfcheck-token"
        server = live.create_server(controller, token, 0)
        host = str(server.server_address[0])
        port = int(server.server_address[1])
        self.assertEqual(host, "127.0.0.1")
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        opener = build_opener(ProxyHandler({}))
        try:
            with opener.open(f"http://127.0.0.1:{port}/{token}/", timeout=5) as response:
                page = response.read().decode("utf-8")
                self.assertEqual(response.status, 200)
            self.assertIn(live.DISCLAIMER, page)
            self.assertIn(live.NO_WRITE_NOTE, page)

            with opener.open(f"http://127.0.0.1:{port}/{token}/api/events", timeout=5) as response:
                snapshot = json.loads(response.read().decode("utf-8"))
            self.assertEqual(snapshot["events"], [])
            self.assertEqual(snapshot["disclaimer"], live.DISCLAIMER)

            with self.assertRaises(HTTPError) as wrong_token:
                opener.open(f"http://127.0.0.1:{port}/wrong/api/events", timeout=5)
            self.assertEqual(wrong_token.exception.code, 404)

            replay = Request(
                f"http://127.0.0.1:{port}/{token}/api/replay", data=b"", method="POST"
            )
            with opener.open(replay, timeout=5) as response:
                started = json.loads(response.read().decode("utf-8"))
                self.assertEqual(response.status, 202)
            self.assertTrue(started["started"])

            with self.assertRaises(HTTPError) as busy:
                opener.open(replay, timeout=5)
            self.assertEqual(busy.exception.code, 409)

            deadline = time.monotonic() + 30.0
            snapshot = {}
            while time.monotonic() < deadline:
                with opener.open(
                    f"http://127.0.0.1:{port}/{token}/api/events", timeout=5
                ) as response:
                    snapshot = json.loads(response.read().decode("utf-8"))
                if snapshot.get("status") in {"completed", "failed", "error"}:
                    break
                time.sleep(0.05)
            self.assertEqual(snapshot.get("status"), "completed", snapshot)
            events = snapshot["events"]
            self.assertEqual(
                [event["type"] for event in events],
                ["step"] * 6 + ["verification", "awaiting_approval", "run_finished"],
            )

            other_post = Request(
                f"http://127.0.0.1:{port}/{token}/api/other", data=b"", method="POST"
            )
            with self.assertRaises(HTTPError) as unknown_post:
                opener.open(other_post, timeout=5)
            self.assertEqual(unknown_post.exception.code, 404)
        finally:
            server.shutdown()
            server.server_close()

    def test_selfcheck_entry_exits_zero_and_prints_pass(self) -> None:
        buffer = io.StringIO()
        with redirect_stdout(buffer):
            code = live.main(["--no-open", "--port", "0", "--selfcheck"])
        captured = buffer.getvalue()
        self.assertEqual(code, 0)
        self.assertIn("结果：通过", captured)
        self.assertIn("仅 127.0.0.1 loopback", captured)
        self.assertIn(live.DISCLAIMER, captured)
        self.assertIn(live.NO_WRITE_NOTE, captured)
        self.assertNotRegex(captured, re.compile(r"\[失败\]"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
