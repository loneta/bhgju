import os
os.environ["TOKENIZERS_PARALLELISM"] = "false"

import json
import random
from collections import Counter
from pathlib import Path

import torch
import torch.nn as nn
import torch.nn.functional as F
from torch.utils.data import DataLoader
from transformers import AutoModel, AutoTokenizer
from safetensors.torch import save_file

MODEL_ID = "alphaedge-ai/multilingual-e5-small-fas-16384"
BASE = Path("ai/training")
OUT = BASE / "output"

SEED = 42
EPOCHS = 10
BATCH_SIZE = 8
LEARNING_RATE = 2e-5
MAX_LENGTH = 192
LABELS = {
    0: "task",
    1: "create_category",
    2: "plan_today",
    3: "plan_week",
    4: "suggest_now",
    5: "irrelevant",
    6: "relevant"
}

def load_data(filename):
    path = BASE / filename
    rows = [
        json.loads(line)
        for line in path.read_text(encoding="utf-8").splitlines()
        if line.strip()
    ]
    if not rows:
        raise RuntimeError(f"Dataset is empty: {filename}")

    for row in rows:
        label = int(row["label"])
        if label not in LABELS or not isinstance(row.get("text"), str):
            raise RuntimeError(f"Invalid record in {filename}")

    return rows

class AhramitE5(nn.Module):
    def __init__(self, encoder):
        super().__init__()
        self.encoder = encoder
        hidden = encoder.config.hidden_size
        self.dropout = nn.Dropout(0.15)
        self.intent_head = nn.Linear(hidden, 5)
        self.relevance_head = nn.Linear(hidden, 2)

    def forward(self, input_ids, attention_mask):
        output = self.encoder(
            input_ids=input_ids,
            attention_mask=attention_mask,
            return_dict=True
        )

        hidden = output.last_hidden_state
        mask = attention_mask.unsqueeze(-1).to(hidden.dtype)

        pooled = (hidden * mask).sum(dim=1)
        pooled = pooled / mask.sum(dim=1).clamp(min=1.0)

        pooled = F.normalize(pooled, p=2, dim=-1)
        pooled = self.dropout(pooled)

        return (
            self.intent_head(pooled),
            self.relevance_head(pooled)
        )

def collate(rows, tokenizer):
    # E5's query prefix is retained consistently for classification inputs.
    texts = ["query: " + row["text"] for row in rows]

    encoded = tokenizer(
        texts,
        max_length=MAX_LENGTH,
        truncation=True,
        padding=True,
        return_tensors="pt"
    )

    return {
        "input_ids": encoded["input_ids"],
        "attention_mask": encoded["attention_mask"],
        "labels": torch.tensor(
            [int(row["label"]) for row in rows],
            dtype=torch.long
        )
    }

def calculate_loss(intent_logits, relevance_logits, labels):
    losses = []

    intent_mask = labels < 5
    relevance_mask = labels >= 5

    if intent_mask.any():
        losses.append(
            F.cross_entropy(
                intent_logits[intent_mask],
                labels[intent_mask]
            )
        )

    if relevance_mask.any():
        losses.append(
            F.cross_entropy(
                relevance_logits[relevance_mask],
                labels[relevance_mask] - 5
            )
        )

    return torch.stack(losses).mean()

def evaluate(model, rows, tokenizer, device):
    model.eval()
    loader = DataLoader(
        rows,
        batch_size=BATCH_SIZE,
        shuffle=False,
        collate_fn=lambda batch: collate(batch, tokenizer)
    )

    correct = 0
    total_loss = 0.0
    task_stats = {
        "intent": [0, 0],
        "relevance": [0, 0]
    }
    predictions = []

    with torch.inference_mode():
        for batch in loader:
            labels = batch.pop("labels").to(device)
            batch = {k: v.to(device) for k, v in batch.items()}

            intent_logits, relevance_logits = model(**batch)
            loss = calculate_loss(
                intent_logits, relevance_logits, labels
            )
            total_loss += loss.item() * len(labels)

            for i, label in enumerate(labels.tolist()):
                if label < 5:
                    predicted = int(intent_logits[i].argmax().item())
                    kind = "intent"
                else:
                    predicted = 5 + int(relevance_logits[i].argmax().item())
                    kind = "relevance"

                ok = predicted == label
                correct += int(ok)
                task_stats[kind][1] += 1
                task_stats[kind][0] += int(ok)

                predictions.append({
                    "expected": LABELS[label],
                    "predicted": LABELS[predicted],
                    "correct": ok,
                    "kind": kind
                })

    model.train()
    return {
        "correct": correct,
        "total": len(rows),
        "accuracy": correct / len(rows),
        "loss": total_loss / max(1, len(loader.dataset)),
        "intent": {
            "correct": task_stats["intent"][0],
            "total": task_stats["intent"][1]
        },
        "relevance": {
            "correct": task_stats["relevance"][0],
            "total": task_stats["relevance"][1]
        },
        "predictions": predictions
    }

def save_checkpoint(model, tokenizer, report):
    OUT.mkdir(parents=True, exist_ok=True)

    model.encoder.save_pretrained(
        OUT / "encoder",
        safe_serialization=True
    )
    tokenizer.save_pretrained(OUT / "tokenizer")

    heads = {}
    for prefix, layer in (
        ("intent", model.intent_head),
        ("relevance", model.relevance_head)
    ):
        for name, tensor in layer.state_dict().items():
            heads[f"{prefix}.{name}"] = tensor.detach().cpu().contiguous()

    save_file(heads, str(OUT / "heads.safetensors"))

    config = {
        "model_id": MODEL_ID,
        "architecture": "shared-e5-encoder-multitask",
        "pooling": "attention_mask_mean",
        "normalization": "l2",
        "input_prefix": "query: ",
        "max_length": MAX_LENGTH,
        "hidden_size": model.encoder.config.hidden_size,
        "intent_labels": {str(k): v for k, v in LABELS.items() if k < 5},
        "relevance_labels": {
            "0": "irrelevant",
            "1": "relevant"
        }
    }

    (OUT / "ahramit_model_config.json").write_text(
        json.dumps(config, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8"
    )
    (OUT / "training_report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8"
    )

def main():
    random.seed(SEED)
    torch.manual_seed(SEED)
    torch.set_num_threads(min(4, os.cpu_count() or 4))

    train = load_data("train.jsonl")
    dev = load_data("dev.jsonl")

    train_texts = {x["text"] for x in train}
    dev_texts = {x["text"] for x in dev}

    if train_texts & dev_texts:
        raise RuntimeError("Training/dev data leakage detected")

    train_counts = Counter(int(x["label"]) for x in train)
    dev_counts = Counter(int(x["label"]) for x in dev)

    if set(train_counts) != set(range(7)):
        raise RuntimeError(f"Missing training classes: {train_counts}")
    if set(dev_counts) != set(range(7)):
        raise RuntimeError(f"Missing dev classes: {dev_counts}")

    print("MODEL:", MODEL_ID)
    print("TRAIN:", len(train), dict(train_counts))
    print("DEV:", len(dev), dict(dev_counts))

    device = torch.device(
        "cuda" if torch.cuda.is_available() else "cpu"
    )
    print("DEVICE:", device)

    tokenizer = AutoTokenizer.from_pretrained(
        MODEL_ID,
        use_fast=True
    )
    encoder = AutoModel.from_pretrained(MODEL_ID)

    print("PARAMETERS:", sum(p.numel() for p in encoder.parameters()))
    print("HIDDEN SIZE:", encoder.config.hidden_size)
    print("VOCABULARY:", tokenizer.vocab_size)

    if encoder.config.hidden_size != 384:
        raise RuntimeError("Unexpected E5 hidden size")
    if tokenizer.vocab_size != 16384:
        raise RuntimeError("Unexpected E5 vocabulary size")

    model = AhramitE5(encoder).to(device)

    loader = DataLoader(
        train,
        batch_size=BATCH_SIZE,
        shuffle=True,
        collate_fn=lambda batch: collate(batch, tokenizer),
        num_workers=0
    )

    optimizer = torch.optim.AdamW(
        model.parameters(),
        lr=LEARNING_RATE,
        weight_decay=0.01
    )

    best_key = (-1.0, float("-inf"))
    best_epoch = 0
    history = []

    for epoch in range(EPOCHS):
        model.train()
        train_loss = 0.0

        for batch in loader:
            labels = batch.pop("labels").to(device)
            batch = {k: v.to(device) for k, v in batch.items()}

            optimizer.zero_grad(set_to_none=True)
            intent_logits, relevance_logits = model(**batch)

            loss = calculate_loss(
                intent_logits, relevance_logits, labels
            )
            loss.backward()

            torch.nn.utils.clip_grad_norm_(
                model.parameters(), max_norm=1.0
            )
            optimizer.step()

            train_loss += loss.item()

        train_metrics = evaluate(model, train, tokenizer, device)
        dev_metrics = evaluate(model, dev, tokenizer, device)

        record = {
            "epoch": epoch + 1,
            "training_loss": train_loss / max(1, len(loader)),
            "train_accuracy": train_metrics["accuracy"],
            "dev_accuracy": dev_metrics["accuracy"],
            "dev_loss": dev_metrics["loss"],
            "intent": dev_metrics["intent"],
            "relevance": dev_metrics["relevance"]
        }
        history.append(record)
        print(json.dumps(record, ensure_ascii=False))

        current_key = (
            dev_metrics["accuracy"],
            -dev_metrics["loss"]
        )

        if current_key > best_key:
            best_key = current_key
            best_epoch = epoch + 1

            report = {
                "schema": "ahramit-e5-stage1-v1",
                "model": MODEL_ID,
                "best_epoch": best_epoch,
                "train_examples": len(train),
                "dev_examples": len(dev),
                "train_distribution": dict(train_counts),
                "dev_distribution": dict(dev_counts),
                "train_metrics": train_metrics,
                "dev_metrics": dev_metrics,
                "history": history,
                "status": "pilot_only",
                "warning": (
                    "Small synthetic pilot dataset. "
                    "Not production-ready and not a general reasoning model."
                )
            }
            save_checkpoint(model, tokenizer, report)

    print("TRAINING FINISHED")
    print("BEST EPOCH:", best_epoch)
    print("BEST DEV ACCURACY:", best_key[0])
    print("ARTIFACT DIRECTORY:", OUT)

if __name__ == "__main__":
    main()
