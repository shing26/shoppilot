#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""Independent live probe for S-P1 (verifier, read-only except fixture creation).
Reads credentials from repo .env; never prints secret values.
"""
import json, os, sys, time, urllib.request, urllib.error

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", ".."))
GW = "http://127.0.0.1:8082"
BM = "http://127.0.0.1:8091"
OUT = os.path.dirname(os.path.abspath(__file__))

def dotenv():
    vals = {}
    with open(os.path.join(ROOT, ".env"), "r", encoding="utf-8", errors="replace") as f:
        for line in f:
            t = line.strip()
            if not t or t.startswith("#") or "=" not in t:
                continue
            k, v = t.split("=", 1)
            vals[k.strip()] = v.strip().strip('"').strip("'")
    return vals

ENV = dotenv()
PW = ENV.get("SHOPPILOT_IDENTITY_DEMO_PASSWORD")
INTERNAL = ENV.get("SHOPPILOT_INTERNAL_TOKEN")
OPS = ENV.get("SHOPPILOT_OPS_TOKEN")

def req(method, url, headers=None, body=None, timeout=30):
    data = None
    h = dict(headers or {})
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        h.setdefault("Content-Type", "application/json")
    r = urllib.request.Request(url, data=data, headers=h, method=method)
    try:
        with urllib.request.urlopen(r, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", "replace")
            return resp.status, (json.loads(raw) if raw.strip() else None)
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "replace")
        try:
            parsed = json.loads(raw) if raw.strip() else None
        except Exception:
            parsed = raw[:300]
        return e.code, parsed

def login(user):
    code, body = req("POST", GW + "/auth/login",
                     body={"tenantId": "T001", "username": user, "password": PW})
    assert code == 200, ("login %s -> %s %s" % (user, code, body))
    return body["token"], body.get("capabilities")

def reset():
    return req("POST", BM + "/api/admin/demo/reset", {"X-Internal-Token": INTERNAL}, None)

def apply_refund(tenant, order, cust="C001"):
    tok = "probe-%s-%s" % (order, time.time_ns())
    code, body = req("POST", BM + "/api/tools/applyRefund",
                     {"X-Internal-Token": INTERNAL, "X-Tenant-Id": tenant, "X-Actor": "verifier",
                      "X-Actor-Authenticated": "true", "X-Customer-Id": cust,
                      "Idempotency-Token": tok},
                     {"orderNo": order})
    return code, body

def pending_bm(tenant):
    code, body = req("GET", BM + "/api/refunds/pending",
                     {"X-Internal-Token": INTERNAL, "X-Tenant-Id": tenant})
    return code, body

def review_gw(agent_token, refund_id, decision, note):
    return req("POST", GW + "/api/v1/support/ops/refunds/%s/review" % refund_id,
               {"Authorization": "Bearer " + agent_token},
               {"decision": decision, "note": note})

def summary(admin_token, days=7):
    return req("GET", GW + "/api/v1/support/ops/operations/summary?days=%d" % days,
               {"Authorization": "Bearer " + admin_token})

def tickets(admin_token):
    return req("GET", GW + "/api/v1/support/ops/tickets", {"Authorization": "Bearer " + admin_token})

def pending_gw(admin_token):
    return req("GET", GW + "/api/v1/support/ops/refunds/pending",
               {"Authorization": "Bearer " + admin_token})

def operations_bm(tenant, days=7):
    return req("GET", BM + "/api/refunds/operations?days=%d&auditLimit=20" % days,
               {"X-Internal-Token": INTERNAL, "X-Tenant-Id": tenant})

def parse_instant(s):
    # ISO-8601 with optional offset
    from datetime import datetime, timezone
    if s is None:
        return None
    txt = s.replace("Z", "+00:00")
    try:
        dt = datetime.fromisoformat(txt)
    except ValueError:
        # trim fractional to 6 digits
        import re
        txt2 = re.sub(r"(\.\d{6})\d+", r"\1", txt)
        dt = datetime.fromisoformat(txt2)
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    return dt

def secs(a, b):
    return (parse_instant(a) - parse_instant(b)).total_seconds()

def overdue_count(ticket_list):
    from datetime import datetime, timezone
    now = datetime.now(timezone.utc)
    n = 0
    for t in ticket_list:
        if t.get("status") == "RESOLVED":
            continue
        if t.get("escalatedAt"):
            n += 1
            continue
        sla = t.get("slaDeadline")
        if sla:
            try:
                if parse_instant(sla) < now:
                    n += 1
            except Exception:
                pass
    return n

result = {"environment": {"gateway": GW, "bizmock": BM}, "checks": {}, "secrets_present": {
    "demo_password": bool(PW), "internal_token": bool(INTERNAL), "ops_token": bool(OPS)}}

# ---- logins ----
admin_t, admin_caps = login("admin")
agent_t, agent_caps = login("agent")
buyer_t, buyer_caps = login("buyer")
result["checks"]["capabilities"] = {"admin": admin_caps, "agent": agent_caps, "buyer": buyer_caps}

# ---- AC1 auth matrix ----
url = GW + "/api/v1/support/ops/operations/summary?days=7"
m = {}
c, b = req("GET", url, {"Authorization": "Bearer " + admin_t}); m["admin_bearer"] = {"status": c}
c, b = req("GET", url, {"Authorization": "Bearer " + agent_t}); m["agent_bearer"] = {"status": c, "code": (b or {}).get("code") if isinstance(b, dict) else None}
c, b = req("GET", url, {"Authorization": "Bearer " + buyer_t}); m["buyer_bearer"] = {"status": c, "code": (b or {}).get("code") if isinstance(b, dict) else None}
c, b = req("GET", url, {"X-Ops-Token": OPS}); m["ops_token_only"] = {"status": c}
c, b = req("GET", url, {"X-Ops-Token": OPS, "Authorization": "Bearer " + agent_t}); m["ops_token_agent"] = {"status": c, "code": (b or {}).get("code") if isinstance(b, dict) else None}
result["checks"]["ac1_auth_matrix"] = m

# ---- Phase 1: pending equality + null average ----
reset()
p1 = {}
for order in ("90001", "90002"):
    c, b = apply_refund("T001", order)
    p1[order] = {"apply_status": c, "refundId": (b or {}).get("payload", {}).get("refundId"),
                 "createdAt": (b or {}).get("payload", {}).get("createdAt")}
cp, pb = pending_bm("T001")
cg, pg = pending_gw(admin_t)
cs, s1 = summary(admin_t)
result["checks"]["ac2_pending"] = {
    "summary_pendingRefunds": s1.get("pendingRefunds") if cs == 200 else None,
    "bizmock_pending_len": len(pb or []) if cp == 200 else None,
    "gateway_pending_len": len(pg or []) if cg == 200 else None,
    "funnel": s1.get("refundFunnel") if cs == 200 else None,
    "averageReviewSeconds": s1.get("averageReviewSeconds") if cs == 200 else None,
    "guardBlocks": s1.get("guardBlocks") if cs == 200 else None,
    "applied": p1,
}

# ---- Phase 2: 3 reviewed samples (reject, re-apply, approve, approve) ----
reset()
import time as _t
r1c, r1 = apply_refund("T001", "90001")   # will be rejected
r1_id = (r1 or {}).get("payload", {}).get("refundId")
r1_created = (r1 or {}).get("payload", {}).get("createdAt")
rc, rb = review_gw(agent_t, r1_id, "REJECT", "probe reject")
_t.sleep(0.3)
r2c, r2 = apply_refund("T001", "90001")   # after reject, order reverted
r2_id = (r2 or {}).get("payload", {}).get("refundId")
r2_created = (r2 or {}).get("payload", {}).get("createdAt")
r3c, r3 = apply_refund("T001", "90002")
r3_id = (r3 or {}).get("payload", {}).get("refundId")
r3_created = (r3 or {}).get("payload", {}).get("createdAt")
rc2, rb2 = review_gw(agent_t, r2_id, "APPROVE", "probe approve")
rc3, rb3 = review_gw(agent_t, r3_id, "APPROVE", "probe approve")
_t.sleep(0.5)

cs, s2 = summary(admin_t)
cs_again, s2b = summary(admin_t)
ct, tk = tickets(admin_t)

samples = [
    {"refundId": r1_id, "createdAt": r1_created, "decision": "REJECT", "review_resp": rb, "expected_status": "REJECTED"},
    {"refundId": r2_id, "createdAt": r2_created, "decision": "APPROVE", "review_resp": rb2, "expected_status": "PROCESSING"},
    {"refundId": r3_id, "createdAt": r3_created, "decision": "APPROVE", "review_resp": rb3, "expected_status": "PROCESSING"},
]
events = {str(e.get("objectId")): e for e in (s2.get("recentRefundEvents") or [])} if cs == 200 else {}
ac5 = []
for smp in samples:
    ev = events.get(str(smp["refundId"]))
    lat = secs(ev["occurredAt"], smp["createdAt"]) if ev and smp["createdAt"] else None
    ac5.append({
        "refundId": smp["refundId"],
        "expected_status": smp["expected_status"],
        "review_response_status": (smp["review_resp"] or {}).get("payload", {}).get("status") if isinstance(smp["review_resp"], dict) else None,
        "audit_present": ev is not None,
        "actorAuthenticated": ev.get("actorAuthenticated") if ev else None,
        "occurredAt": ev.get("occurredAt") if ev else None,
        "createdAt": smp["createdAt"],
        "latencySeconds": round(lat, 3) if lat is not None else None,
    })
valid_lat = [x["latencySeconds"] for x in ac5 if x["latencySeconds"] is not None]
recomputed_avg = round(sum(valid_lat) / len(valid_lat), 1) if valid_lat else None

funnel = s2.get("refundFunnel") if cs == 200 else None
recent = s2.get("recentRefundEvents") or []
actions_ok = all(e.get("action") in ("REFUND_APPROVED", "REFUND_REJECTED") for e in recent)
desc_ok = all(parse_instant(recent[i]["occurredAt"]) >= parse_instant(recent[i + 1]["occurredAt"]) for i in range(len(recent) - 1))
fields_ok = all(e.get("actor") and e.get("action") and e.get("occurredAt") and e.get("objectId") and (e.get("actorAuthenticated") is not None) for e in recent)

result["checks"]["ac3_funnel"] = {
    "funnel": funnel,
    "identity_holds": bool(funnel) and funnel["proposed"] == funnel["released"] + funnel["rejected"] + funnel["pending"],
    "generatedAt": s2.get("generatedAt"),
    "windowStart": s2.get("windowStart"),
    "windowDays": s2.get("windowDays"),
    "windowStart_minus_generatedAt_days": round(secs(s2.get("generatedAt"), s2.get("windowStart")) / 86400, 4) if cs == 200 else None,
    "clamp_days0": (summary(admin_t, 0)[1] or {}).get("windowDays"),
    "clamp_days99": (summary(admin_t, 99)[1] or {}).get("windowDays"),
}
result["checks"]["ac4_recent"] = {
    "count": len(recent),
    "only_refund_actions": actions_ok,
    "descending": desc_ok,
    "fields_nonempty": fields_ok,
    "reviewAudit": s2.get("reviewAudit"),
    "sample_objectIds": [e.get("objectId") for e in recent[:6]],
}
result["checks"]["ac5_samples"] = {"samples": ac5, "recomputed_average": recomputed_avg,
                                    "summary_average": s2.get("averageReviewSeconds") if cs == 200 else None,
                                    "all_three_pass": bool(valid_lat) and len(valid_lat) == 3
                                    and all(x["audit_present"] and x["actorAuthenticated"] for x in ac5)}
result["checks"]["ac2_recompute"] = {
    "average": s2.get("averageReviewSeconds") if cs == 200 else None,
    "recomputed": recomputed_avg,
    "delta": round(abs((s2.get("averageReviewSeconds") or 0) - (recomputed_avg or 0)), 3) if (cs == 200 and recomputed_avg is not None) else None,
    "slaOverdue_summary": s2.get("slaOverdueTickets") if cs == 200 else None,
    "slaOverdue_recomputed": overdue_count(tk or []) if ct == 200 else None,
    "guardBlocks": s2.get("guardBlocks") if cs == 200 else None,
}
# ---- AC6: two consecutive summaries identical (excluding generatedAt) ----
def strip_time(d):
    d = dict(d or {})
    d.pop("generatedAt", None)
    return d
result["checks"]["ac6_readonly"] = {
    "two_calls_equal_excluding_generatedAt": strip_time(s2) == strip_time(s2b),
    "pending_equal": s2.get("pendingRefunds") == s2b.get("pendingRefunds"),
    "funnel_equal": s2.get("refundFunnel") == s2b.get("refundFunnel"),
    "review_equal": s2.get("reviewAudit") == s2b.get("reviewAudit"),
    "recent_equal": (s2.get("recentRefundEvents") or []) == (s2b.get("recentRefundEvents") or []),
    "sla_equal": s2.get("slaOverdueTickets") == s2b.get("slaOverdueTickets"),
}

# ---- AC12: T002 isolation ----
t1_before = summary(admin_t)[1]
t2_apply_c, t2_apply = apply_refund("T002", "91001")
t2_id = (t2_apply or {}).get("payload", {}).get("refundId")
t2_review_c, t2_review = review_gw(agent_t, t2_id, "APPROVE", "probe t002")
_t.sleep(0.3)
t1_after = summary(admin_t)[1]
bm_t2 = operations_bm("T002")
bm_t1 = operations_bm("T001")
result["checks"]["ac12_isolation"] = {
    "t2_apply_status": t2_apply_c,
    "t2_review_status": t2_review_c,
    "t1_pending_before": t1_before.get("pendingRefunds"),
    "t1_pending_after": t1_after.get("pendingRefunds"),
    "t1_funnel_before": t1_before.get("refundFunnel"),
    "t1_funnel_after": t1_after.get("refundFunnel"),
    "t1_recent_contains_t2_refund": any(str(e.get("objectId")) == str(t2_id) for e in (t1_after.get("recentRefundEvents") or [])),
    "bm_t2_funnel": (bm_t2[1] or {}).get("funnel") if bm_t2[0] == 200 else bm_t2[0],
    "bm_t1_funnel": (bm_t1[1] or {}).get("funnel") if bm_t1[0] == 200 else bm_t1[0],
}

with open(os.path.join(OUT, "live-probe.json"), "w", encoding="utf-8") as f:
    json.dump(result, f, ensure_ascii=False, indent=2)
print("PROBE_WROTE", os.path.join(OUT, "live-probe.json"))
print("auth_matrix", {k: v.get("status") for k, v in result["checks"]["ac1_auth_matrix"].items()})
print("ac2_pending", result["checks"]["ac2_pending"]["summary_pendingRefunds"], result["checks"]["ac2_pending"]["bizmock_pending_len"], result["checks"]["ac2_pending"]["gateway_pending_len"])
print("funnel", result["checks"]["ac3_funnel"]["funnel"], "identity", result["checks"]["ac3_funnel"]["identity_holds"])
print("avg summary/recomp/delta", result["checks"]["ac2_recompute"]["average"], result["checks"]["ac2_recompute"]["recomputed"], result["checks"]["ac2_recompute"]["delta"])
print("ac5 all3", result["checks"]["ac5_samples"]["all_three_pass"], [x["latencySeconds"] for x in result["checks"]["ac5_samples"]["samples"]])
print("ac6 two_equal", result["checks"]["ac6_readonly"]["two_calls_equal_excluding_generatedAt"])
print("ac12 t1 before/after", result["checks"]["ac12_isolation"]["t1_pending_before"], result["checks"]["ac12_isolation"]["t1_pending_after"], "t2 refund in t1 recent", result["checks"]["ac12_isolation"]["t1_recent_contains_t2_refund"])
