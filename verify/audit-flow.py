"""Exercise the real audit verdict on a bounded set of report states."""
from copy import deepcopy
from itertools import product

from check_sites import flow_status


def check(condition, reason):
    if not condition:
        raise SystemExit("FAIL audit-flow: " + reason)


stages = ("registration", "home", "search", "next_page", "repeat_search", "empty_search")
base = {
    "status": "complete",
    "checks": {stage: {"status": "ok"} for stage in stages},
    "samples": [{"checks": {stage: {"status": "ok"} for stage in ("listing_cover", "detail", "detail_cover", "video")}}],
}
base["checks"]["sample_plan"] = {"status": "ok", "count": 1}
base["checks"]["search"]["hasNext"] = True
states = 0
for stage, replacement, sample, process in product(
    stages, ("ok", None, "timeout", "access_restricted"), ("ok", None, "preview_only"), ("complete", "timeout"),
):
    report = deepcopy(base)
    report["status"] = process
    if replacement is None:
        del report["checks"][stage]
    else:
        report["checks"][stage]["status"] = replacement
    if sample is None:
        del report["samples"][0]["checks"]["video"]
    else:
        report["samples"][0]["checks"]["video"]["status"] = sample
    expected = replacement == sample == "ok" and process == "complete"
    check((flow_status(report) == "ok") == expected, f"wrong verdict for {stage}, {replacement}, {sample}, {process}")
    states += 1

for has_next in (True, False, None):
    report = deepcopy(base)
    report["checks"]["search"]["hasNext"] = has_next
    report["checks"]["next_page"]["status"] = "not_applicable"
    check((flow_status(report) == "ok") == (has_next is False), "advertised pagination was skipped")
    states += 1

report = deepcopy(base)
report["samples"].clear()
check(flow_status(report) != "ok", "absent media evidence was marked ok")
report = deepcopy(base)
report["checks"]["sample_plan"]["count"] = 2
check(flow_status(report) != "ok", "a truncated sample plan was marked ok")
report = deepcopy(base)
report["samples"][0]["checks"]["listing_cover"]["status"] = "unexpected_payload"
check(flow_status(report) != "ok", "an invalid listing image was marked ok")
print(f"PASS audit-flow: {states + 3} bounded report states, no false passes")
