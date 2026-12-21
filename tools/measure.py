"""Score manually labelled, synchronized device frames without capturing any screen content."""
import argparse
import csv
import json
import math
from collections import Counter, defaultdict

SCENARIOS = {"slow", "fast", "fling", "reverse", "stop", "update"}


def rate(a, b):
    return None if not b else round(a / b, 5)


def score(rows, requests):
    seen = set()
    n = complete = bad = displayed = 0
    offsets = []
    events = Counter()
    for row in rows:
        key = (row["scenario"], row["frame"], row["block"])
        if key in seen or not all(key):
            raise ValueError("empty or duplicate frame/block")
        seen.add(key)
        n += 1
        outcome = row["outcome"]
        events[outcome] += 1
        if outcome not in {"full", "missing", "partial", "overlap", "wrong", "blank"}:
            raise ValueError(outcome)
        complete += outcome == "full"
        bad += outcome in {"partial", "overlap", "blank", "wrong"}
        if outcome != "missing":
            displayed += 1
            dx = int(row["actual_x"]) - int(row["source_x"])
            dy = int(row["actual_y"]) - int(row["source_y"])
            offsets.append(math.hypot(dx, dy))
    offsets.sort()
    outcomes = {}
    for row in requests:
        if row["id"] in outcomes or row["result"] not in {"success", "failure", "timeout", "cancelled"}:
            raise ValueError("duplicate request or invalid outcome")
        outcomes[row["id"]] = row["result"]
    counts = Counter(outcomes.values())
    settled = len(outcomes) - counts["cancelled"]
    return dict(eligible=n, presented=displayed, outcomes=dict(events),
                offset_p95_px=round(offsets[math.ceil(.95*len(offsets))-1],2) if offsets else None,
                offset_max_px=round(max(offsets),2) if offsets else None,
                complete_rate=rate(complete,n), obscured_rate=rate(bad,displayed),
                requests=dict(counts), translation_success_rate=rate(counts["success"],settled))


def self_test():
    frames = [dict(scenario="slow",frame=str(i),block="a",outcome=v,
                   source_x=10,source_y=60,actual_x=13,actual_y=64)
              for i,v in enumerate(["full", "missing", "partial", "blank"])]
    requests = [dict(id=str(i),result=v) for i,v in enumerate(["success","timeout","cancelled"])]
    result = score(frames, requests)
    assert result["offset_p95_px"] == 5 and result["complete_rate"] == .25
    assert result["obscured_rate"] == .66667 and result["translation_success_rate"] == .5
    assert score(frames[1:2], [])["offset_p95_px"] is None
    assert score([], [])["complete_rate"] is None
    print("Synthetic scoring checks passed. No device observations.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("frames", nargs="?")
    parser.add_argument("requests", nargs="?")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        self_test()
    elif not args.frames or not args.requests:
        parser.error("supply both CSV files")
    else:
        with open(args.frames, encoding="utf-8-sig") as f, open(args.requests, encoding="utf-8-sig") as r:
            frames, requests = list(csv.DictReader(f)), list(csv.DictReader(r))
        groups = defaultdict(list)
        for frame in frames:
            groups[frame["scenario"]].append(frame)
        report = {k: score(v, [r for r in requests if r["scenario"] == k]) for k,v in groups.items()}
        print(json.dumps(dict(overall=score(frames,requests), by_scenario=report,
                              missing_scenarios=sorted(SCENARIOS - set(groups))), indent=2))
