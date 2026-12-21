"""轻译真机录像标注统计。仅使用 Python 标准库，不读取原文或截图。

python3 tools/scroll_report.py frames.csv
每个场景、帧、应译块一行，滑动时仍须记录。缺失译文的坐标留空。
block 使用页面内稳定的匿名编号，内容变化后换号。source_y 与 overlay_y
为同一帧同一锚点的屏幕纵坐标（像素）。complete、clipped 为 0/1。
request 为可选的匿名请求编号，result 为 ok/fail/pending。相同请求可跨帧，
最终回包状态按请求去重。无请求的缓存命中将最后两列留空。

scenario,frame,block,source_y,overlay_y,complete,clipped,request,result
slow,1,b1,90,91,1,0,q1,ok
slow,2,b1,86,,0,0,,
reverse,3,b1,94,90,0,1,,
"""
import argparse
import csv
import json
import math
from collections import defaultdict

FIELDS = "scenario frame block source_y overlay_y complete clipped request result".split()


def coordinate(value):
    number = float(value)
    if not math.isfinite(number):
        raise ValueError("坐标必须是有限数值")
    return number


def percent(n, d):
    return round(100 * n / d, 3) if d else None


def summarize(rows):
    errors = []
    complete = clipped = 0
    for row in rows:
        if row["overlay_y"]:
            errors.append(abs(float(row["overlay_y"]) - float(row["source_y"])))
        complete += int(row["complete"])
        clipped += int(row["clipped"])
    errors.sort()
    return {
        "应译块帧": len(rows),
        "缺失块帧": len(rows) - len(errors),
        "纵向偏移P95_px": errors[math.ceil(.95 * len(errors)) - 1] if errors else None,
        "纵向偏移最大值_px": max(errors, default=None),
        "译文完整率_pct": percent(complete, len(rows)),
        "遮挡裁切率_pct": percent(clipped, len(errors)),
    }


def report(stream):
    reader = csv.DictReader(stream)
    if reader.fieldnames != FIELDS:
        raise ValueError("表头应为 " + ",".join(FIELDS))
    groups = defaultdict(list)
    seen = set()
    requests = {}
    for row in reader:
        try:
            if None in row or None in row.values():
                raise ValueError("列数错误")
            key = row["scenario"], int(row["frame"]), row["block"]
            if not key[0] or key[1] < 0 or not key[2] or key in seen:
                raise ValueError("帧或块编号无效、重复")
            seen.add(key)
            coordinate(row["source_y"])
            for field in ("complete", "clipped"):
                if row[field] not in ("0", "1"):
                    raise ValueError("标志只能为 0 或 1")
            if row["overlay_y"]:
                coordinate(row["overlay_y"])
            elif row["complete"] == "1" or row["clipped"] == "1":
                raise ValueError("缺失块不能标为完整或裁切")
            if row["complete"] == row["clipped"] == "1":
                raise ValueError("裁切块不能标为完整")
            rid, status = row["request"], row["result"]
            if rid:
                if status not in ("ok", "fail", "pending"):
                    raise ValueError("请求状态错误")
                old = requests.get(rid, "pending")
                if old != "pending" and status not in (old, "pending"):
                    raise ValueError("同一请求出现冲突终态")
                if old == "pending":
                    requests[rid] = status
            elif status:
                raise ValueError("请求状态缺少对应编号")
            groups[key[0]].append(row)
        except ValueError as exc:
            raise ValueError(f"第 {reader.line_num} 行 {exc}") from exc
    if not seen:
        raise ValueError("无标注数据")
    return {
        "分场景": {s: summarize(rows) for s, rows in groups.items()},
        "整体": summarize([r for rows in groups.values() for r in rows]),
        "派发请求": len(requests),
        "尚未返回": sum(s == "pending" for s in requests.values()),
        "翻译成功率_pct": percent(sum(s == "ok" for s in requests.values()), len(requests)),
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("csv_path")
    args = parser.parse_args()
    with open(args.csv_path, encoding="utf-8-sig", newline="") as stream:
        print(json.dumps(report(stream), ensure_ascii=False, indent=2))
