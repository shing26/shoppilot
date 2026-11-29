import sys
import unittest
from pathlib import Path


HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

from request_ids import RequestIdMinter  # noqa: E402


class RequestIdMinterTest(unittest.TestCase):
    def test_twenty_thousand_conversations_are_unique(self):
        minter = RequestIdMinter(run_id="run-a", pid=101)
        ids = {minter.conversation("C001") for _ in range(20_000)}
        self.assertEqual(20_000, len(ids))

    def test_twenty_thousand_idempotency_tokens_are_unique(self):
        minter = RequestIdMinter(run_id="run-a", pid=101)
        ids = {minter.idempotency() for _ in range(20_000)}
        self.assertEqual(20_000, len(ids))

    def test_same_customer_in_same_second_is_not_reused(self):
        # 这是旧实现失败的形状：同一买家、同一秒、两次并发请求。
        minter = RequestIdMinter(run_id="run-a", pid=101)
        self.assertNotEqual(minter.conversation("C001"), minter.conversation("C001"))

    def test_run_and_process_namespaces_do_not_overlap(self):
        first = RequestIdMinter(run_id="run-a", pid=101)
        second = RequestIdMinter(run_id="run-b", pid=101)
        third = RequestIdMinter(run_id="run-a", pid=202)
        ids = {
            first.conversation("C001"),
            second.conversation("C001"),
            third.conversation("C001"),
        }
        self.assertEqual(3, len(ids))

    def test_locustfile_uses_the_minter(self):
        source = (HERE / "locustfile.py").read_text(encoding="utf-8")
        self.assertIn("MINTER.conversation", source)
        self.assertIn("MINTER.idempotency", source)
        self.assertNotIn("perf-{self.customer}-{int(started)}", source)

    def test_async_generator_uses_a_run_namespace(self):
        source = (HERE / "AsyncLoadGen.java").read_text(encoding="utf-8")
        self.assertIn("RUN_ID", source)
        self.assertIn("int workerIndex = worker;", source)
        self.assertIn('RUN_ID + "-" + workerIndex + "-" + account[0] + "-" + seq', source)
        self.assertNotIn('"async-" + account[0] + "-" + seq', source)


if __name__ == "__main__":
    unittest.main()
