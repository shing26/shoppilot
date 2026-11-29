"""压测请求的身份生成器（票 239）。

会话号必须逐请求唯一：旧实现用 ``perf-{customer}-{int(started)}``，
同一买家在同一秒的并发请求会共用一个会话，动作流量因此堆进同一会话，
产生 ``SLOT_UNRESOLVED``，让 mix80 的准入前流失看起来像缓存命中下降。

命名空间 = 运行级随机 ID + 进程 ID；进程内用单调序号。多进程/多轮运行
天然不重叠，也不需要时钟同步。
"""

import os
import uuid
from itertools import count


RUN_ID = uuid.uuid4().hex[:12]


class RequestIdMinter:
    def __init__(self, run_id=None, pid=None, prefix="perf"):
        self.run_id = run_id or RUN_ID
        self.pid = os.getpid() if pid is None else pid
        self.prefix = prefix
        self._sequence = count()

    def conversation(self, customer):
        return f"{self.prefix}-{self.run_id}-{self.pid}-{customer}-{next(self._sequence)}"

    def idempotency(self):
        return f"{self.prefix}-{self.run_id}-{self.pid}-{uuid.uuid4().hex}"


MINTER = RequestIdMinter()
