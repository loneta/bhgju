import argparse
import json
import subprocess
from pathlib import Path

def make_request(case):
    context = case.get("context", {})
    now = context.get("now", {})
    now_minute = int(now.get("hour", 12)) * 60 + int(now.get("minute", 0))

    tasks = []
    for task in context.get("tasks", []):
        has_time = bool(task.get("hasTime", False))
        item = {
            "id": task.get("id", ""),
            "title": task.get("title", ""),
            "description": task.get("description", ""),
            "state": task.get("state", "ACTIVE"),
            "hasTime": has_time,
            "dueDayOffset": int(task.get("dayOffset", 0)),
            "durationMinutes": task.get("durationMinutes")
        }
        if has_time:
            item["dueMinuteOfDay"] = (
                int(task.get("hour", 0)) * 60 + int(task.get("minute", 0))
            )
        tasks.append(item)

    return {
        "query": case.get("text", ""),
        "profile": context.get("profile", {}),
        "nowMinuteOfDay": now_minute,
        "tasks": tasks
    }

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--runner", required=True)
    parser.add_argument("--dataset", required=True)
    parser.add_argument("--report", required=True)
    args = parser.parse_args()

    dataset = json.loads(Path(args.dataset).read_text(encoding="utf-8"))
    cases = dataset["cases"]
    requests = [make_request(case) for case in cases]
    payload = "".join(json.dumps(x, ensure_ascii=False) + "\n" for x in requests)

    process = subprocess.run(
        [args.runner], input=payload, text=True, capture_output=True
    )
    if process.returncode != 0:
        raise SystemExit("Planner runner failed:\n" + process.stderr)

    lines = process.stdout.splitlines()
    if len(lines) != len(cases):
        raise SystemExit(
            f"Expected {len(cases)} outputs, received {len(lines)}"
        )

    results = [json.loads(line) for line in lines]
    correct = 0
    reason_correct = 0
    reason_total = 0
    mismatches = []

    for case, result in zip(cases, results):
        expected = case["expected"]
        expected_id = expected.get("recommendTaskId")
        actual_id = result.get("recommendTaskId")
        id_ok = actual_id == expected_id
        if id_ok:
            correct += 1
        else:
            mismatches.append({
                "id": case["id"],
                "field": "recommendTaskId",
                "expected": expected_id,
                "actual": actual_id
            })

        if "reason" in expected:
            reason_total += 1
            if result.get("reason") == expected["reason"]:
                reason_correct += 1
            else:
                mismatches.append({
                    "id": case["id"],
                    "field": "reason",
                    "expected": expected["reason"],
                    "actual": result.get("reason")
                })

    report = {
        "schema": "ahramit-planner-baseline-v1",
        "dataset": args.dataset,
        "case_count": len(cases),
        "recommendation_correct": correct,
        "recommendation_accuracy": round(correct / len(cases), 4) if cases else 0,
        "reason_checks": reason_total,
        "reason_correct": reason_correct,
        "reason_accuracy": round(reason_correct / reason_total, 4) if reason_total else None,
        "mismatches": mismatches,
        "results": [
            {"id": c["id"], **r} for c, r in zip(cases, results)
        ],
        "notes": [
            "This is a small handcrafted benchmark, not a general quality guarantee.",
            "Planner is currently independent of the Android app; JNI integration comes after this benchmark passes."
        ]
    }

    path = Path(args.report)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    print(f"PLANNER CASES: {len(cases)}")
    print(f"RECOMMENDATIONS: {correct}/{len(cases)}")
    print(f"RECOMMENDATION ACCURACY: {report['recommendation_accuracy']:.1%}")
    if reason_total:
        print(f"REASON ACCURACY: {reason_correct}/{reason_total}")
    for item in mismatches:
        print("MISMATCH:", item)
    print("REPORT:", path)

if __name__ == "__main__":
    main()
