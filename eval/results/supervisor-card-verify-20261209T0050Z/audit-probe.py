import json, os, urllib.request, urllib.error, datetime

ROOT = r'D:\orca\workspaces\ShopPilot\conger'
OUT = os.path.join(ROOT, 'eval', 'results', 'supervisor-card-verify-20261209T0050Z')
BASE = 'http://127.0.0.1:8082'
BIZ = 'http://127.0.0.1:8091'

def load_env(path):
    vals = {}
    with open(path, 'r', encoding='utf-8-sig') as f:
        for line in f:
            t = line.strip()
            if not t or t.startswith('#') or '=' not in t:
                continue
            k, v = t.split('=', 1)
            vals[k.strip()] = v.strip().strip('"').strip("'")
    return vals

env = load_env(os.path.join(ROOT, '.env'))
internal = env['SHOPPILOT_INTERNAL_TOKEN']

def get(url, headers):
    r = urllib.request.Request(url, headers=headers, method='GET')
    with urllib.request.urlopen(r, timeout=60) as resp:
        return json.loads(resp.read().decode('utf-8'))

def parse(ts):
    return datetime.datetime.fromisoformat(ts.replace('Z', '+00:00'))

audits = get(BIZ + '/api/audit?limit=200', {'X-Internal-Token': internal, 'X-Tenant-Id': 'T001'})

created = {
    '3': '2026-12-09T01:03:42.116715+00:00',
    '4': '2026-12-09T01:03:55.831814+00:00',
    '5': '2026-12-09T01:04:09.289349+00:00',
}
expected = {'3': 'REFUND_APPROVED', '4': 'REFUND_APPROVED', '5': 'REFUND_REJECTED'}

rows = []
for rid in ('3', '4', '5'):
    c = parse(created[rid])
    # Contract §3.1 matching: occurredAt >= refund.createdAt; choose earliest such.
    cands = [a for a in audits
             if str(a.get('objectId')) == rid
             and a.get('action') in ('REFUND_APPROVED', 'REFUND_REJECTED')
             and parse(a['occurredAt']) >= c]
    cands.sort(key=lambda a: parse(a['occurredAt']))
    exactly_one = len(cands) == 1
    row = {'refundId': rid, 'exactlyOneMatchInWindow': exactly_one,
           'allMatchesTotal': len([a for a in audits if str(a.get('objectId')) == rid])}
    if cands:
        ev = cands[0]
        lat = (parse(ev['occurredAt']) - c).total_seconds()
        row.update({
            'action': ev['action'], 'expectedAction': expected[rid],
            'actionMatchesDecision': ev['action'] == expected[rid],
            'actor': ev.get('actor'), 'actorAuthenticated': ev.get('actorAuthenticated'),
            'occurredAt': ev['occurredAt'], 'latencySeconds': round(lat, 3),
        })
    rows.append(row)

# AC2: recorded avg at S1 time (live-verify.json) vs computed S1 latency
with open(os.path.join(OUT, 'live-verify.json'), 'r', encoding='utf-8') as f:
    lv = json.load(f)
recorded_avg = lv.get('AC2', {}).get('avgFromSummary')
s1_lat = next((r.get('latencySeconds') for r in rows if r['refundId'] == '3'), None)

result = {
    'ac5': rows,
    'ac5_all_three_pass': all(
        r.get('exactlyOneMatchInWindow') and r.get('actionMatchesDecision') and r.get('actorAuthenticated') is True
        for r in rows),
    'ac2': {
        'recordedAvgAtS1FromLiveVerify': recorded_avg,
        'computedS1Latency': s1_lat,
        'delta': (round(abs(recorded_avg - s1_lat), 3) if (recorded_avg is not None and s1_lat is not None) else None),
        'tolerance0_1': (abs(recorded_avg - s1_lat) <= 0.1 if (recorded_avg is not None and s1_lat is not None) else None),
    },
}
print(json.dumps(result, ensure_ascii=False, indent=2))
with open(os.path.join(OUT, 'audit-probe.json'), 'w', encoding='utf-8') as f:
    json.dump(result, f, ensure_ascii=False, indent=2)
