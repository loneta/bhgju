import json
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort
from transformers import AutoTokenizer
from onnxruntime.quantization import quantize_dynamic, QuantType

BASE = Path("ai/training")
OUT = BASE / "quantization-comparison"
ARTIFACT = Path("artifact")

def evaluate(path, batch, rows):
    session = ort.InferenceSession(
        str(path), providers=["CPUExecutionProvider"]
    )
    intent, relevance = session.run(
        ["intent_logits", "relevance_logits"],
        {
            "input_ids": np.asarray(batch["input_ids"], dtype=np.int64),
            "attention_mask": np.asarray(batch["attention_mask"], dtype=np.int64)
        }
    )

    predictions = []
    mistakes = []
    correct_intent = total_intent = 0
    correct_relevance = total_relevance = 0

    for i, row in enumerate(rows):
        label = int(row["label"])
        if label < 5:
            pred = int(np.argmax(intent[i]))
            expected = label
            total_intent += 1
            correct_intent += int(pred == expected)
            names = ["task", "create_category", "plan_today", "plan_week", "suggest_now"]
        else:
            pred = int(np.argmax(relevance[i]))
            expected = label - 5
            total_relevance += 1
            correct_relevance += int(pred == expected)
            names = ["irrelevant", "relevant"]

        predictions.append(pred)
        if pred != expected:
            mistakes.append({
                "text": row["text"],
                "expected": names[expected],
                "predicted": names[pred],
                "kind": "intent" if label < 5 else "relevance"
            })

    return {
        "accuracy": (total_intent and correct_intent or 0) + correct_relevance,
        "total": len(rows),
        "intent_accuracy": correct_intent / max(1, total_intent),
        "relevance_accuracy": correct_relevance / max(1, total_relevance),
        "predictions": predictions,
        "mistakes": mistakes
    } | {
        "accuracy": (correct_intent + correct_relevance) / len(rows)
    }


def main():
    fp32 = next(ARTIFACT.rglob("ahramit_e5_multitask_fp32.onnx"))
    model = onnx.load(str(fp32))
    onnx.checker.check_model(model)

    config = json.loads(
        (fp32.parent / "ahramit_model_config.json").read_text(encoding="utf-8")
    )
    tokenizer = AutoTokenizer.from_pretrained(
        fp32.parent / "tokenizer", local_files_only=True
    )

    rows = [
        json.loads(x)
        for x in (BASE / "dev.jsonl").read_text(encoding="utf-8").splitlines()
        if x.strip()
    ]
    texts = ["query: " + x["text"] for x in rows]
    batch = tokenizer(
        texts,
        max_length=int(config["max_length"]),
        padding=True,
        truncation=True,
        return_tensors="np"
    )

    OUT.mkdir(parents=True, exist_ok=True)
    reference = evaluate(fp32, batch, rows)
    output_names = {x.name for x in model.graph.output}
    excluded = [
        node.name for node in model.graph.node
        if output_names.intersection(node.output) and node.name
    ]

    print("FP32 baseline:", reference["accuracy"])
    print("Classifier output nodes:", excluded)

    variants = [
        ("full_int8_per_channel", ["MatMul", "Gemm"], True, QuantType.QInt8, []),
        ("keep_heads_fp32", ["MatMul", "Gemm"], True, QuantType.QInt8, excluded),
        ("matmul_only", ["MatMul"], True, QuantType.QInt8, []),
        ("int8_per_tensor", ["MatMul", "Gemm"], False, QuantType.QInt8, [])
    ]

    results = []
    candidates = []

    for name, ops, per_channel, weight_type, exclusions in variants:
        if name == "keep_heads_fp32" and not exclusions:
            results.append({"name": name, "error": "Classifier output nodes not identified"})
            continue

        path = OUT / (name + ".onnx")
        print("\nTesting:", name)

        try:
            quantize_dynamic(
                model_input=str(fp32),
                model_output=str(path),
                weight_type=weight_type,
                per_channel=per_channel,
                op_types_to_quantize=ops,
                nodes_to_exclude=exclusions
            )
            onnx.checker.check_model(onnx.load(str(path)))
            metrics = evaluate(path, batch, rows)
            size = path.stat().st_size
            match = sum(
                a == b for a, b in zip(reference["predictions"], metrics["predictions"])
            ) / len(rows)

            item = {
                "name": name,
                "accuracy": metrics["accuracy"],
                "intent_accuracy": metrics["intent_accuracy"],
                "relevance_accuracy": metrics["relevance_accuracy"],
                "match_with_fp32": match,
                "size_bytes": size,
                "size_mb": round(size / 1048576, 2),
                "reduction_percent": round((1 - size / fp32.stat().st_size) * 100, 2),
                "mistakes": metrics["mistakes"]
            }
            results.append(item)
            candidates.append((item, path))
            print("Accuracy:", item["accuracy"])
            print("INT8 size MB:", item["size_mb"])
            print("Match with FP32:", match)

        except Exception as e:
            results.append({"name": name, "error": str(e)[:1000]})
            print("FAILED:", str(e)[:500])


    if not candidates:
        raise RuntimeError("All quantization variants failed.")

    best, best_path = max(
        candidates,
        key=lambda x: (x[0]["accuracy"], -x[0]["size_bytes"])
    )

    import shutil
    shutil.copy2(best_path, OUT / "candidate_int8.onnx")

    for _, variant_path in candidates:
        if variant_path.exists():
            variant_path.unlink()

    report = {
        "schema": "ahramit-e5-quantization-comparison-v1",
        "dev_examples": len(rows),
        "fp32_baseline": {
            "accuracy": reference["accuracy"],
            "mistakes": reference["mistakes"]
        },
        "variants": results,
        "best_candidate": best["name"],
        "best_candidate_accuracy": best["accuracy"],
        "best_candidate_size_mb": best["size_mb"],
        "candidate_equals_fp32_accuracy": best["accuracy"] == reference["accuracy"],
        "approved_for_android": False,
        "warning": "Small pilot dev set; further Persian real-world evaluation is required."
    }

    (OUT / "quantization_comparison.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8"
    )

    print("\n===== BEST CANDIDATE =====")
    print("Variant:", best["name"])
    print("Accuracy:", best["accuracy"])
    print("Size MB:", best["size_mb"])
    print("Report:", OUT / "quantization_comparison.json")


if __name__ == "__main__":
    main()
