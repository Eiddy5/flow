#!/usr/bin/env python3
"""统计 docs/architecture/drift-log.md 中的 OPEN 架构偏移并检查是否触发重构阈值。"""

from __future__ import annotations

import argparse
import collections
import json
import pathlib
import sys


DEFAULT_DRIFT_LOG = pathlib.Path("docs/architecture/drift-log.md")
MODULE_OPEN_THRESHOLD = 3


def parse_drift_log(path: pathlib.Path) -> list[dict[str, str]]:
    if not path.exists():
        raise FileNotFoundError(f"未找到偏移账本文件: {path}")

    entries: list[dict[str, str]] = []
    for raw_line in path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line.startswith("|") or not line.endswith("|"):
            continue
        cells = [cell.strip() for cell in line.strip("|").split("|")]
        if len(cells) < 10:
            continue
        drift_id = cells[0]
        if drift_id in ("Drift-ID", "---") or drift_id.startswith("---"):
            continue
        if drift_id.startswith("*(") or not drift_id or drift_id == "-":
            continue
        entries.append(
            {
                "id": drift_id,
                "date": cells[1],
                "ref": cells[2],
                "module": cells[3],
                "baseline": cells[4],
                "severity": cells[5].upper(),
                "summary": cells[6],
                "reason": cells[7],
                "status": cells[8].upper(),
                "proposal": cells[9],
            }
        )
    return entries


def evaluate(entries: list[dict[str, str]], threshold: int) -> dict:
    open_entries = [e for e in entries if e["status"] == "OPEN"]
    proposed_entries = [e for e in entries if e["status"] == "PROPOSED"]
    resolved_entries = [e for e in entries if e["status"] == "RESOLVED"]

    by_module: dict[str, list[str]] = collections.defaultdict(list)
    high_open: list[dict[str, str]] = []
    for entry in open_entries:
        by_module[entry["module"]].append(entry["id"])
        if entry["severity"] in ("HIGH", "P0", "CRITICAL"):
            high_open.append(entry)

    triggered_modules = {
        module: ids for module, ids in sorted(by_module.items()) if len(ids) >= threshold
    }
    triggered = bool(triggered_modules or high_open)

    return {
        "total": len(entries),
        "open_count": len(open_entries),
        "proposed_count": len(proposed_entries),
        "resolved_count": len(resolved_entries),
        "open_by_module": {k: len(v) for k, v in sorted(by_module.items())},
        "threshold": threshold,
        "triggered": triggered,
        "triggered_modules": triggered_modules,
        "high_severity_open": [
            {"id": e["id"], "module": e["module"], "summary": e["summary"]}
            for e in high_open
        ],
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="检查架构偏移账本是否触发重构阈值")
    parser.add_argument(
        "--file",
        type=pathlib.Path,
        default=DEFAULT_DRIFT_LOG,
        help="drift-log.md 路径（默认 docs/architecture/drift-log.md）",
    )
    parser.add_argument(
        "--threshold",
        type=int,
        default=MODULE_OPEN_THRESHOLD,
        help="同模块 OPEN 偏移触发阈值（默认 3）",
    )
    parser.add_argument(
        "--json",
        action="store_true",
        help="以 JSON 格式输出",
    )
    parser.add_argument(
        "--strict",
        action="store_true",
        help="触发重构阈值时返回退出码 2（用于 CI/自动化强提醒）",
    )
    args = parser.parse_args()

    entries = parse_drift_log(args.file)
    report = evaluate(entries, args.threshold)

    if args.json:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    else:
        print(
            f"Drift Log 统计: 总计 {report['total']} | "
            f"OPEN {report['open_count']} | "
            f"PROPOSED {report['proposed_count']} | "
            f"RESOLVED {report['resolved_count']}"
        )
        if report["open_by_module"]:
            print("各模块 OPEN 分布:")
            for module, count in report["open_by_module"].items():
                print(f"  - {module}: {count}")
        if report["triggered"]:
            print("\n[重构预警] 已触发架构重构提案阈值:")
            for module, ids in report["triggered_modules"].items():
                print(f"  - 模块 '{module}' 累计 OPEN={len(ids)} (>= {report['threshold']}): {', '.join(ids)}")
            for item in report["high_severity_open"]:
                print(f"  - 高危偏移 {item['id']} ({item['module']}): {item['summary']}")
        else:
            print("状态: 正常（未触发重构阈值）")

    if args.strict and report["triggered"]:
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
