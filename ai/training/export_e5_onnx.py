import json
import shutil
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort
import torch
import torch.nn as nn
import torch.nn.functional as F
from safetensors.torch import load_file
from transformers import AutoModel, AutoTokenizer
from onnxruntime.quantization import quantize_dynamic, QuantType

BASE = Path("ai/training")
SOURCE = BASE / "output"
DEST = BASE / "onnx-export"


class AhramitExportModel(nn.Module):
    def __init__(self, encoder, heads):
        super().__init__()
        self.encoder = encoder
        hidden = encoder.config.hidden_size
        self.intent_head = nn.Linear(hidden, 5)
        self.relevance_head = nn.Linear(hidden, 2)

        self.intent_head.load_state_dict({
            "weight": heads["intent.weight"],
            "bias": heads["intent.bias"]
        })
        self.relevance_head.load_state_dict({
            "weight": heads["relevance.weight"],
            "bias": heads["relevance.bias"]
        })

    def forward(self, input_ids, attention_mask):
        result = self.encoder(
            input_ids=input_ids,
            attention_mask=attention_mask,
            return_dict=True
        )
        hidden = result.last_hidden_state
        mask = attention_mask.unsqueeze(-1).to(hidden.dtype)
        pooled = (hidden * mask).sum(dim=1)
        pooled = pooled / mask.sum(dim=1).clamp(min=1.0)
        pooled = F.normalize(pooled, p=2, dim=-1)

        return (
            self.intent_head(pooled),
            self.relevance_head(pooled)
        )


def accuracy(intent, relevance, rows):
    correct = 0
    intent_ok = intent_total = 0
    relevance_ok = relevance_total = 0
    predictions = []

    for i, row in enumerate(rows):
        label = int(row["label"])

        if label < 5:
            pred = int(np.argmax(intent[i]))
            intent_total += 1
            intent_ok += int(pred == label)
        else:
            pred = int(np.argmax(relevance[i]))
            expected = label - 5
            relevance_total += 1
            relevance_ok += int(pred == expected)

        predictions.append(pred)
        correct += int(
            pred == (label if label < 5 else label - 5)
        )

    return {
        "accuracy": correct / len(rows),
        "intent_accuracy": intent_ok / max(1, intent_total),
        "relevance_accuracy": relevance_ok / max(1, relevance_total),
        "correct": correct,
        "total": len(rows),
        "predictions": predictions
    }


def run_onnx(path, ids, mask):
    options = ort.SessionOptions()
    options.intra_op_num_threads = 2
    options.inter_op_num_threads = 1

    session = ort.InferenceSession(
        str(path),
        sess_options=options,
        providers=["CPUExecutionProvider"]
    )
    return session.run(
        ["intent_logits", "relevance_logits"],
        {
            "input_ids": ids.numpy().astype(np.int64),
            "attention_mask": mask.numpy().astype(np.int64)
        }
    )


def main():
    torch.set_num_threads(2)

    report_path = next(SOURCE.rglob("training_report.json"), None)
    if not report_path:
        raise RuntimeError("training_report.json پیدا نشد.")

    model_dir = report_path.parent
    config = json.loads(
        (model_dir / "ahramit_model_config.json").read_text(encoding="utf-8")
    )
    max_length = int(config["max_length"])

    encoder = AutoModel.from_pretrained(
        model_dir / "encoder",
        local_files_only=True
    )
    tokenizer = AutoTokenizer.from_pretrained(
        model_dir / "tokenizer",
        local_files_only=True,
        use_fast=True
    )
    heads = load_file(str(model_dir / "heads.safetensors"))

    model = AhramitExportModel(encoder, heads).eval()

    rows = [
        json.loads(line)
        for line in (BASE / "dev.jsonl").read_text(encoding="utf-8").splitlines()
        if line.strip()
    ]
    texts = ["query: " + row["text"] for row in rows]

    batch = tokenizer(
        texts,
        max_length=max_length,
        truncation=True,
        padding=True,
        return_tensors="pt"
    )
    ids = batch["input_ids"]
    mask = batch["attention_mask"]

    with torch.inference_mode():
        torch_intent, torch_relevance = model(ids, mask)

    torch_intent = torch_intent.cpu().numpy()
    torch_relevance = torch_relevance.cpu().numpy()
    torch_metrics = accuracy(torch_intent, torch_relevance, rows)

    dummy = tokenizer(
        ["query: آزمایش تبدیل مدل اهرمیت"],
        max_length=max_length,
        truncation=True,
        return_tensors="pt"
    )

    if DEST.exists():
        shutil.rmtree(DEST)
    DEST.mkdir(parents=True)

    fp32_path = DEST / "ahramit_e5_multitask_fp32.onnx"
    int8_path = DEST / "ahramit_e5_multitask_int8.onnx"

    print("EXPORTING FP32 ONNX...")
    torch.onnx.export(
        model,
        (dummy["input_ids"], dummy["attention_mask"]),
        str(fp32_path),
        input_names=["input_ids", "attention_mask"],
        output_names=["intent_logits", "relevance_logits"],
        dynamic_axes={
            "input_ids": {0: "batch", 1: "sequence"},
            "attention_mask": {0: "batch", 1: "sequence"},
            "intent_logits": {0: "batch"},
            "relevance_logits": {0: "batch"}
        },
        opset_version=17,
        do_constant_folding=True,
        dynamo=False
    )

    onnx.checker.check_model(onnx.load(str(fp32_path)))

    print("QUANTIZING INT8...")
    quantize_dynamic(
        model_input=str(fp32_path),
        model_output=str(int8_path),
        weight_type=QuantType.QInt8,
        per_channel=True,
        op_types_to_quantize=["MatMul", "Gemm"]
    )

    onnx.checker.check_model(onnx.load(str(int8_path)))

    print("TESTING ONNX RUNTIME...")
    fp32_intent, fp32_relevance = run_onnx(fp32_path, ids, mask)
    int8_intent, int8_relevance = run_onnx(int8_path, ids, mask)

    fp32_metrics = accuracy(fp32_intent, fp32_relevance, rows)
    int8_metrics = accuracy(int8_intent, int8_relevance, rows)

    def match_rate(a, b):
        return float(np.mean(np.asarray(a) == np.asarray(b)))

    fp32_match = match_rate(
        torch_metrics["predictions"],
        fp32_metrics["predictions"]
    )
    int8_match = match_rate(
        fp32_metrics["predictions"],
        int8_metrics["predictions"]
    )

    fp32_size = fp32_path.stat().st_size
    int8_size = int8_path.stat().st_size

    shutil.copytree(
        model_dir / "tokenizer",
        DEST / "tokenizer"
    )
    shutil.copy2(
        model_dir / "ahramit_model_config.json",
        DEST / "ahramit_model_config.json"
    )
    shutil.copy2(
        report_path,
        DEST / "original_training_report.json"
    )

    result = {
        "schema": "ahramit-e5-onnx-int8-experiment-v1",
        "source_model": config["model_id"],
        "opset": 17,
        "quantization": "dynamic int8, per-channel",
        "dev_examples": len(rows),
        "pytorch": torch_metrics,
        "onnx_fp32": fp32_metrics,
        "onnx_int8": int8_metrics,
        "fp32_prediction_match_with_pytorch": fp32_match,
        "int8_prediction_match_with_fp32": int8_match,
        "fp32_max_logit_difference": {
            "intent": float(np.max(np.abs(torch_intent - fp32_intent))),
            "relevance": float(np.max(np.abs(torch_relevance - fp32_relevance)))
        },
        "file_sizes_bytes": {
            "fp32": fp32_size,
            "int8": int8_size
        },
        "size_reduction_percent": round(
            (1 - int8_size / fp32_size) * 100, 2
        ),
        "warning": (
            "Pilot dataset only; passing this test does not establish "
            "production accuracy or Android performance."
        )
    }

    (DEST / "onnx_export_report.json").write_text(
        json.dumps(result, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8"
    )

    print("\n===== ONNX EXPORT RESULTS =====")
    print("PyTorch accuracy:", torch_metrics["accuracy"])
    print("FP32 ONNX accuracy:", fp32_metrics["accuracy"])
    print("INT8 ONNX accuracy:", int8_metrics["accuracy"])
    print("FP32 prediction match:", fp32_match)
    print("INT8 vs FP32 prediction match:", int8_match)
    print("FP32 size (MB):", round(fp32_size / 1048576, 2))
    print("INT8 size (MB):", round(int8_size / 1048576, 2))
    print("Size reduction:", result["size_reduction_percent"], "%")
    print("REPORT:", DEST / "onnx_export_report.json")


if __name__ == "__main__":
    main()
