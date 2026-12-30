import os
os.environ["TOKENIZERS_PARALLELISM"] = "false"

import json
import math
import random
from pathlib import Path

import torch
from torch.utils.data import DataLoader
from transformers import AutoTokenizer, AutoModelForSeq2SeqLM

MODEL_ID = "alphaedge-ai/mt5-small-fas-16384"
BASE = Path("ai/training")
OUTPUT = BASE / "output"

SEED = 42
EPOCHS = 5
BATCH_SIZE = 2
ACCUMULATION = 4
LEARNING_RATE = 3e-5
MAX_SOURCE = 192
MAX_TARGET = 40

INTENTS = {
    0: "task",
    1: "create_category",
    2: "plan_today",
    3: "plan_week",
    4: "suggest_now",
}

def load_jsonl(path):
    rows = []
    for line_no, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        if not line.strip():
            continue
        row = json.loads(line)
        if not isinstance(row.get("text"), str):
            raise ValueError(f"{path}:{line_no}: text missing")
        rows.append(row)
    if not rows:
        raise ValueError(f"Empty dataset: {path}")
    return rows

def convert(row):
    label = int(row["label"])

    if label in INTENTS:
        target = {"intent": INTENTS[label]}
        kind = "intent"
    elif label == 5:
        target = {"relevant": False}
        kind = "relevance"
    elif label == 6:
        target = {"relevant": True}
        kind = "relevance"
    else:
        raise ValueError(f"Unknown label: {label}")

    return {
        "source": row["text"],
        "target": json.dumps(target, ensure_ascii=False, separators=(",", ":")),
        "kind": kind,
    }

def canonical(value):
    try:
        if isinstance(value, bytes):
            value = value.decode("utf-8")
        if isinstance(value, str):
            value = value.strip()
            start, end = value.find("{"), value.rfind("}")
            if start >= 0 and end > start:
                value = value[start:end + 1]
            value = json.loads(value)
        return json.dumps(value, ensure_ascii=False, sort_keys=True)
    except Exception:
        return str(value).strip()

def evaluate(model, tokenizer, rows, device):
    model.eval()
    model.config.use_cache = True

    correct = 0
    per_kind = {
        "intent": [0, 0],
        "relevance": [0, 0],
    }
    predictions = []

    with torch.inference_mode():
        for start in range(0, len(rows), 4):
            batch = rows[start:start + 4]

            encoded = tokenizer(
                [x["source"] for x in batch],
                max_length=MAX_SOURCE,
                truncation=True,
                padding=True,
                return_tensors="pt",
            ).to(device)

            generated = model.generate(
                **encoded,
                max_new_tokens=MAX_TARGET,
                num_beams=1,
                do_sample=False,
            )

            decoded = tokenizer.batch_decode(
                generated, skip_special_tokens=True
            )

            for item, prediction in zip(batch, decoded):
                ok = canonical(prediction) == canonical(item["target"])
                correct += int(ok)
                per_kind[item["kind"]][1] += 1
                per_kind[item["kind"]][0] += int(ok)

                predictions.append({
                    "expected": item["target"],
                    "predicted": prediction,
                    "correct": ok,
                    "kind": item["kind"],
                })

    total = len(rows)
    accuracy = correct / total if total else 0

    model.config.use_cache = False

    return {
        "exact_correct": correct,
        "total": total,
        "exact_accuracy": accuracy,
        "intent": {
            "correct": per_kind["intent"][0],
            "total": per_kind["intent"][1],
        },
        "relevance": {
            "correct": per_kind["relevance"][0],
            "total": per_kind["relevance"][1],
        },
        "predictions": predictions,
    }

def collate(rows, tokenizer):
    sources = tokenizer(
        [x["source"] for x in rows],
        max_length=MAX_SOURCE,
        truncation=True,
        padding=True,
        return_tensors="pt",
    )

    targets = tokenizer(
        text_target=[x["target"] for x in rows],
        max_length=MAX_TARGET,
        truncation=True,
        padding=True,
        return_tensors="pt",
    )

    labels = targets["input_ids"]
    labels[labels == tokenizer.pad_token_id] = -100

    return {
        "input_ids": sources["input_ids"],
        "attention_mask": sources["attention_mask"],
        "labels": labels,
    }

def main():
    random.seed(SEED)
    torch.manual_seed(SEED)
    torch.set_num_threads(min(4, os.cpu_count() or 4))

    train = [convert(x) for x in load_jsonl(BASE / "train.jsonl")]
    dev = [convert(x) for x in load_jsonl(BASE / "dev.jsonl")]

    if set(x["source"] for x in train) & set(x["source"] for x in dev):
        raise RuntimeError("Training/dev leakage: identical input found")

    print("TRAIN:", len(train))
    print("DEV:", len(dev))
    print("MODEL:", MODEL_ID)

    tokenizer = AutoTokenizer.from_pretrained(
        MODEL_ID, use_fast=False
    )
    model = AutoModelForSeq2SeqLM.from_pretrained(MODEL_ID)

    print("PARAMETERS:", sum(p.numel() for p in model.parameters()))
    print("VOCABULARY:", tokenizer.vocab_size)

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    print("DEVICE:", device)

    model.to(device)
    model.config.use_cache = False

    train_loader = DataLoader(
        train,
        batch_size=BATCH_SIZE,
        shuffle=True,
        collate_fn=lambda rows: collate(rows, tokenizer),
        num_workers=0,
    )

    optimizer = torch.optim.AdamW(
        model.parameters(),
        lr=LEARNING_RATE,
        weight_decay=0.01,
    )

    optimizer_steps = math.ceil(len(train_loader) / ACCUMULATION)
    total_steps = optimizer_steps * EPOCHS
    warmup = max(1, int(total_steps * 0.08))
    scheduler = torch.optim.lr_scheduler.LambdaLR(
        optimizer,
        lambda step: min(
            (step + 1) / warmup,
            max(0.0, (total_steps - step) / max(1, total_steps - warmup))
        ),
    )

    best_accuracy = -1.0
    best_epoch = 0
    history = []

    OUTPUT.mkdir(parents=True, exist_ok=True)

    for epoch in range(EPOCHS):
        model.train()
        optimizer.zero_grad(set_to_none=True)
        total_loss = 0.0

        for index, batch in enumerate(train_loader):
            batch = {k: v.to(device) for k, v in batch.items()}

            loss = model(**batch).loss
            total_loss += loss.item()

            (loss / ACCUMULATION).backward()

            last_batch = index + 1 == len(train_loader)
            if (index + 1) % ACCUMULATION == 0 or last_batch:
                torch.nn.utils.clip_grad_norm_(
                    model.parameters(), max_norm=1.0
                )
                optimizer.step()
                scheduler.step()
                optimizer.zero_grad(set_to_none=True)

        metrics = evaluate(model, tokenizer, dev, device)
        average_loss = total_loss / max(1, len(train_loader))

        record = {
            "epoch": epoch + 1,
            "training_loss": average_loss,
            "dev_accuracy": metrics["exact_accuracy"],
            "intent": metrics["intent"],
            "relevance": metrics["relevance"],
        }
        history.append(record)

        print(json.dumps(record, ensure_ascii=False))

        if metrics["exact_accuracy"] >= best_accuracy:
            best_accuracy = metrics["exact_accuracy"]
            best_epoch = epoch + 1

            model.save_pretrained(
                OUTPUT, safe_serialization=True
            )
            tokenizer.save_pretrained(OUTPUT)

            report = {
                "schema": "ahramit-mt5-stage0-v1",
                "model": MODEL_ID,
                "best_epoch": best_epoch,
                "best_dev": metrics,
                "history": history,
                "training_examples": len(train),
                "validation_examples": len(dev),
                "warning": (
                    "Small synthetic pilot dataset. "
                    "Not a production-quality assistant."
                ),
            }
            (OUTPUT / "training_report.json").write_text(
                json.dumps(report, ensure_ascii=False, indent=2) + "\n",
                encoding="utf-8",
            )

        if device.type == "cuda":
            torch.cuda.empty_cache()

    print("TRAINING FINISHED")
    print("BEST EPOCH:", best_epoch)
    print("BEST DEV ACCURACY:", round(best_accuracy, 4))
    print("OUTPUT:", OUTPUT)

if __name__ == "__main__":
    main()
