import argparse
import json
import re
import subprocess
from pathlib import Path

TEXT_FIELDS = {"title", "description", "categoryName"}
TASK_FIELDS = (
    "title",
    "description",
    "dayOffset",
    "hour",
    "minute",
    "durationMinutes",
)

def normalize(value):
    text = str(value or "")
    table = str.maketrans(
        "يىك٠١٢٣٤٥٦٧٨٩",
        "ییک0123456789"
    )
    text = text.translate(table).replace("\u200c", " ")
    text = re.sub(r"\s+", " ", text).strip()
    return text.strip("،,؛;.!؟? ")

def equal(field, actual, expected):
    if field in TEXT_FIELDS:
        return normalize(actual) == normalize(expected)
    return actual == expected

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--runner", required=True)
    ap.add_argument("--dataset", required=True)
    ap.add_argument("--report", required=True)
    args = ap.parse_args()

    dataset = json.loads(
        Path(args.dataset).read_text(encoding="utf-8")
    )
    cases = dataset["cases"]

    process = subprocess.run(
        [args.runner],
        input="".join(c["text"].replace("\n", " ") + "\n" for c in cases),
        text=True,
        capture_output=True,
        check=False,
    )
    if process.returncode != 0:
        raise SystemExit(
            f"Parser execution failed:\n{process.stderr}"
        )

    lines = process.stdout.splitlines()
    if len(lines) != len(cases):
        raise SystemExit(
            f"Expected {len(cases)} outputs, received {len(lines)}"
        )

    outputs = []
    for index, line in enumerate(lines):
        try:
            outputs.append(json.loads(line))
        except json.JSONDecodeError as error:
            raise SystemExit(
                f"Invalid JSON from parser at case {index + 1}: {error}"
            )

    stats = {}
    case_results = []
    mismatches = []

    def check(case_id, field, actual, expected, case_checks):
        item = stats.setdefault(field, {"correct": 0, "total": 0})
        item["total"] += 1
        ok = equal(field, actual, expected)
        if ok:
            item["correct"] += 1
        else:
            mismatches.append({
                "id": case_id,
                "field": field,
                "expected": expected,
                "actual": actual
            })
        case_checks.append(ok)

    for case, actual in zip(cases, outputs):
        expected = case["expected"]
        checks = []

        check(
            case["id"], "intent",
            actual.get("intent"), expected.get("intent"), checks
        )

        if "task" in expected:
            for field in TASK_FIELDS:
                if field in expected["task"]:
                    check(
                        case["id"], field,
                        actual.get(field),
                        expected["task"][field],
                        checks
                    )

        if expected.get("intent") == "create_category":
            check(
                case["id"], "categoryName",
                actual.get("categoryName", ""),
                expected.get("categoryName", ""),
                checks
            )

        case_results.append({
            "id": case["id"],
            "all_fields_exact": all(checks),
            "checked_fields": len(checks)
        })

    total = sum(v["total"] for v in stats.values())
    correct = sum(v["correct"] for v in stats.values())
    exact_cases = sum(c["all_fields_exact"] for c in case_results)

    report = {
        "schema": "ahramit-parser-baseline-v1",
        "dataset": args.dataset,
        "case_count": len(cases),
        "field_checks": total,
        "field_correct": correct,
        "field_accuracy": round(correct / total, 4) if total else 0,
        "fully_correct_cases": exact_cases,
        "field_stats": stats,
        "mismatches": mismatches,
        "notes": [
            "This is a baseline measurement, not a release-quality score.",
            "Semantic task categories are not emitted by the current Rust parser.",
            "Planner cases are evaluated separately and are not included here."
        ]
    }

    report_path = Path(args.report)
    report_path.parent.mkdir(parents=True, exist_ok=True)
    report_path.write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8"
    )

    print(f"CASES: {len(cases)}")
    print(f"FIELD ACCURACY: {correct}/{total} ({report['field_accuracy']:.1%})")
    print(f"FULLY CORRECT CASES: {exact_cases}/{len(cases)}")
    print("FIELD RESULTS:")
    for field, values in stats.items():
        percent = values["correct"] / values["total"]
        print(
            f"  {field}: {values['correct']}/{values['total']} "
            f"({percent:.1%})"
        )

    print("FIRST MISMATCHES:")
    for mismatch in mismatches[:15]:
        print(
            f"  {mismatch['id']} | {mismatch['field']} | "
            f"expected={mismatch['expected']!r} "
            f"actual={mismatch['actual']!r}"
        )

    print(f"REPORT: {report_path}")

if __name__ == "__main__":
    main()
