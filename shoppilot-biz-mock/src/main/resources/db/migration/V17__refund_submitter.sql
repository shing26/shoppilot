-- SEC-A1：退款审批 maker-checker（提交人 ≠ 审核人）
--
-- 提交人只由网关从已验签令牌解出（username → accountId → customerId）并经 X-Actor 下发，
-- applyRefund 受理时写入；不得取请求体或客户端自报头。
-- 可空：迁移前的存量退款没有提交人；审核侧只在提交人存在时才做自批比对。
alter table refunds add column submitted_by varchar(64);
