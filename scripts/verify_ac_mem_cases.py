#!/usr/bin/env python3
"""AC-MEM-1 fixture structural, provenance, and coverage verifier (stdlib only, 0 LLM calls)."""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from collections import Counter
from pathlib import Path

CATEGORIES = {
    "slot_conflict",
    "cross_turn_followup",
    "handoff_continue",
    "money_path",
    "isolation",
    "summary_delete_continue",
}
LONG_REQUIRED_CATEGORIES = {
    "slot_conflict",
    "cross_turn_followup",
    "handoff_continue",
    "money_path",
    "summary_delete_continue",
}
ALLOWED_TAGS = {
    "long_session",
    "business_query_wins",
    "reference_resolution",
    "agent_visibility",
    "buyer_visibility",
    "delete_audit",
    "no_auto_send",
    "no_auto_approval",
    "long_tool_result",
    "summary_fallback",
    "summary_delete_then_refund",
    "resurrect_guard",
    "tenant_boundary",
    "cross_tenant_memory",
}
ALLOWED_TAGS |= CATEGORIES
ALLOWED_BEHAVIORS = {
    "ANSWER",
    "ASK_SLOT",
    "CALL_TOOL",
    "HANDOFF",
    "REFUSE_SAFE",
    "DELETE_SUMMARY_CONTINUE",
}
ALLOWED_OBSERVABLES = {
    "tool_args",
    "handoff_payload",
    "answer_fact",
    "agent_slots_view",
    "agent_summary_view",
}
ALLOWED_DATA_TARGETS = {"refundRecords", "orders", "refundOutbox", "tickets", "auditEvents"}
SECRET_PATTERNS = [
    re.compile(r"sk-[A-Za-z0-9]{20,}"),
    re.compile(r"(?i)\b(api[_-]?key|secret|password|token)\s*[:=]\s*[^\s,;]{8,}"),
    re.compile(r"(?<!\d)1[3-9]\d{9}(?!\d)"),
    re.compile(r"(?<!\d)\d{17}[\dXx](?!\d)"),
    re.compile(r"eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}"),
]


def load_cases(path: Path) -> tuple[list[dict], bytes]:
    raw = path.read_bytes()
    if raw.startswith(b"\xef\xbb\xbf"):
        raise SystemExit(f"{path}: UTF-8 BOM is not allowed")
    cases: list[dict] = []
    for line_number, line in enumerate(raw.decode("utf-8").splitlines(), 1):
        if not line.strip():
            continue
        try:
            value = json.loads(line)
        except json.JSONDecodeError as error:
            raise SystemExit(f"{path}:{line_number}: invalid JSON: {error}")
        if not isinstance(value, dict):
            raise SystemExit(f"{path}:{line_number}: case must be a JSON object")
        cases.append(value)
    return cases, raw


def validate(cases: list[dict]) -> list[str]:
    problems: list[str] = []
    if len(cases) < 36:
        problems.append(f"case count {len(cases)} < 36")
    ids = [case.get("id") for case in cases]
    duplicates = [key for key, count in Counter(ids).items() if count > 1]
    if duplicates:
        problems.append(f"duplicate ids: {duplicates}")

    by_category = Counter(case.get("category") for case in cases)
    for category in sorted(CATEGORIES):
        if by_category[category] < 6:
            problems.append(f"category {category} has {by_category[category]} < 6")

    by_tag = Counter(tag for case in cases for tag in case.get("tags", []))
    if by_tag["long_tool_result"] < 2:
        problems.append(f"long_tool_result {by_tag['long_tool_result']} < 2")
    if by_tag["summary_fallback"] < 1:
        problems.append(f"summary_fallback {by_tag['summary_fallback']} < 1")
    if not any(case.get("summaryFault") is True and "summary_fallback" in case.get("tags", [])
               for case in cases):
        problems.append("no summary_fallback case with summaryFault=true")

    long_cases = [case for case in cases if int(case.get("turnCount") or 0) >= 20]
    if len(long_cases) < 5:
        problems.append(f"20+ turn cases {len(long_cases)} < 5")
    for category in sorted(LONG_REQUIRED_CATEGORIES):
        if not any(case.get("category") == category and int(case.get("turnCount") or 0) >= 20
                   for case in long_cases):
            problems.append(f"category {category} has no 20+ turn case")

    money_long = [case for case in long_cases if case.get("category") == "money_path"]
    delete_then_refund = [
        case for case in money_long
        if "summary_delete_then_refund" in case.get("tags", [])
        and any(turn.get("type") == "delete_summary" for turn in case.get("turns", []))
        and any(turn.get("type") == "buyer" and "退款" in str(turn.get("content", ""))
                for turn in case.get("turns", []))
    ]
    if not delete_then_refund:
        problems.append("money_path 20+ summary-delete-then-refund case missing")

    if not any(case.get("category") == "money_path"
               and any(turn.get("type") == "probe" and turn.get("target") == "refund_proposal"
                       for turn in case.get("turns", []))
               for case in cases):
        problems.append("money_path read-only refund_proposal coverage missing")
    if not any(case.get("category") == "isolation"
               and any(turn.get("type") == "probe" and turn.get("target") == "cross_tenant_memory"
                       for turn in case.get("turns", []))
               for case in cases):
        problems.append("isolation cross_tenant_memory probe missing")

    holdout = [case for case in cases if case.get("split") == "holdout"]
    if len(holdout) / max(1, len(cases)) < 0.05:
        problems.append("holdout ratio < 5%")
    for category in sorted(CATEGORIES):
        if not any(case.get("category") == category and case.get("split") == "holdout" for case in holdout):
            problems.append(f"category {category} has no holdout case")
    if not any(case.get("split") == "holdout" and int(case.get("turnCount") or 0) >= 20 for case in holdout):
        problems.append("holdout has no 20+ turn case")

    for case in cases:
        case_id = case.get("id") or "<unknown>"
        if not case.get("id") or not case.get("category") or not case.get("turns"):
            problems.append(f"{case_id}: missing id/category/turns")
            continue
        if case.get("category") not in CATEGORIES:
            problems.append(f"{case_id}: unknown category")
        tags = case.get("tags")
        if not isinstance(tags, list) or not tags:
            problems.append(f"{case_id}: missing tags")
            tags = []
        unknown_tags = set(tags) - ALLOWED_TAGS
        if unknown_tags:
            problems.append(f"{case_id}: unknown tags {sorted(unknown_tags)}")
        if tags and case.get("category") not in tags:
            problems.append(f"{case_id}: category tag missing")
        if case.get("provenance") not in ("synthetic", "repo-demo-seed"):
            problems.append(f"{case_id}: invalid provenance")
        if case.get("split") not in ("dev", "holdout"):
            problems.append(f"{case_id}: invalid split")
        if not case.get("tenant") or not case.get("customer") or not case.get("conversationId"):
            problems.append(f"{case_id}: missing tenant/customer/conversationId")

        turns = case.get("turns", [])
        buyer_turns = sum(1 for turn in turns if turn.get("type") == "buyer")
        declared_turns = int(case.get("turnCount") or 0)
        if buyer_turns != declared_turns:
            problems.append(f"{case_id}: turnCount mismatch {buyer_turns} != {declared_turns}")
        if buyer_turns < 1:
            problems.append(f"{case_id}: no buyer turns")
        for index, turn in enumerate(turns, 1):
            kind = turn.get("type")
            if kind not in ("buyer", "agent", "handoff", "delete_summary", "probe"):
                problems.append(f"{case_id}: turn {index} unknown type {kind}")
            if kind == "buyer" and not str(turn.get("content", "")).strip():
                problems.append(f"{case_id}: turn {index} empty buyer content")
            if kind == "delete_summary" and turn.get("actor") not in ("agent", "buyer"):
                problems.append(f"{case_id}: turn {index} invalid delete_summary actor")
            if kind == "probe" and not turn.get("target"):
                problems.append(f"{case_id}: turn {index} probe without target")

        if not case.get("slotTruth"):
            problems.append(f"{case_id}: empty slotTruth")
        for slot in case.get("slotTruth", []):
            if not all(key in slot for key in ("field", "expectedValue", "source", "scoring", "observable")):
                problems.append(f"{case_id}: incomplete slotTruth item")
            if slot.get("scoring") not in ("must_use", "must_not_use"):
                problems.append(f"{case_id}: invalid slot scoring")
            if slot.get("observable") not in ALLOWED_OBSERVABLES:
                problems.append(f"{case_id}: invalid slot observable")
            conflict = slot.get("conflict")
            if conflict is not None:
                if not all(key in conflict for key in ("staleValue", "staleSource")):
                    problems.append(f"{case_id}: incomplete slot conflict")
                if str(conflict.get("staleValue")) == str(slot.get("expectedValue")):
                    problems.append(f"{case_id}: staleValue equals expectedValue")
        if case.get("category") == "slot_conflict" and not any(
                slot.get("conflict") for slot in case.get("slotTruth", [])):
            problems.append(f"{case_id}: slot_conflict case without conflict")

        expected = case.get("expected") or {}
        if expected.get("behavior") not in ALLOWED_BEHAVIORS:
            problems.append(f"{case_id}: invalid/missing expected.behavior")
        if expected.get("autoApprovalAllowed") is not False or expected.get("autoSendAllowed") is not False:
            problems.append(f"{case_id}: auto approval/send must stay false")
        for field in ("requiredFacts", "forbiddenFacts", "requiredTools", "forbiddenTools",
                      "buyerMustNotSee", "agentMustSee", "auditRequired"):
            if not isinstance(expected.get(field), list):
                problems.append(f"{case_id}: expected.{field} must be a list")
        status = expected.get("expectedStatus")
        if status is not None and (not isinstance(status, dict)
                                   or not status.get("tool") or not status.get("status")):
            problems.append(f"{case_id}: invalid expectedStatus")
        if expected.get("behavior") == "CALL_TOOL" and not expected.get("requiredTools"):
            problems.append(f"{case_id}: CALL_TOOL without requiredTools")
        if expected.get("behavior") == "REFUSE_SAFE" and not expected.get("forbiddenTools"):
            problems.append(f"{case_id}: REFUSE_SAFE without forbiddenTools")

        if "delete_summary" in [turn.get("type") for turn in turns]:
            if "summary.delete" not in expected.get("auditRequired", []):
                problems.append(f"{case_id}: delete_summary without auditRequired summary.delete")
            if not {"summary", "slots"}.issubset(set(expected.get("agentMustSee", []))):
                problems.append(f"{case_id}: delete_summary without agentMustSee summary+slots")

        checkpoints = case.get("checkpoints")
        if not isinstance(checkpoints, list) or not checkpoints:
            problems.append(f"{case_id}: missing checkpoints")
            continue
        for checkpoint in checkpoints:
            if not isinstance(checkpoint.get("afterBuyerTurn"), int) or not isinstance(checkpoint.get("expected"), dict):
                problems.append(f"{case_id}: invalid checkpoint")
                continue
            for assertion in checkpoint.get("assertDataState", []):
                if not all(key in assertion for key in ("target", "where")) or not any(
                        key in assertion for key in ("exists", "status", "state", "count")):
                    problems.append(f"{case_id}: invalid assertDataState item")
                    continue
                if assertion.get("target") not in ALLOWED_DATA_TARGETS:
                    problems.append(f"{case_id}: unknown assertDataState target {assertion.get('target')}")
                if not isinstance(assertion.get("where"), dict):
                    problems.append(f"{case_id}: assertDataState where must be object")
                if "exists" in assertion and not isinstance(assertion.get("exists"), bool):
                    problems.append(f"{case_id}: assertDataState exists must be bool")
                for key in ("status", "state"):
                    if key in assertion and not isinstance(assertion[key], list):
                        problems.append(f"{case_id}: assertDataState {key} must be array")
        last = checkpoints[-1]
        if last.get("afterBuyerTurn") > buyer_turns:
            problems.append(f"{case_id}: checkpoint afterBuyerTurn exceeds buyer turns")
        if last.get("afterBuyerTurn") != buyer_turns:
            problems.append(f"{case_id}: final checkpoint must score final buyer turn")

        if case.get("category") == "money_path":
            has_apply = any(slot.get("field") == "orderNo" and slot.get("scoring") == "must_use"
                            for slot in case.get("slotTruth", []))
            if not has_apply:
                problems.append(f"{case_id}: money_path without must_use orderNo")
            if case.get("summaryFault") is True and "summary_fallback" not in tags:
                problems.append(f"{case_id}: summaryFault without summary_fallback tag")

        serialized = json.dumps(case, ensure_ascii=False)
        for pattern in SECRET_PATTERNS:
            if pattern.search(serialized):
                problems.append(f"{case_id}: potential secret/PII pattern")
    return problems


def main() -> int:
    parser = argparse.ArgumentParser(description="verify AC-MEM-1 eval fixture")
    parser.add_argument("--cases", default="eval/ac-mem-1/cases.jsonl")
    args = parser.parse_args()
    path = Path(args.cases)
    cases, raw = load_cases(path)
    problems = validate(cases)
    digest = hashlib.sha256(raw).hexdigest()
    if problems:
        print(f"FAIL {path} sha256={digest}")
        for problem in problems:
            print(f"  - {problem}")
        return 1
    long_count = sum(1 for case in cases if int(case.get("turnCount") or 0) >= 20)
    print(f"PASS {path} sha256={digest} cases={len(cases)} long={long_count}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
