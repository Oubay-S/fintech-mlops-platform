"""Export PCA/t-SNE/UMAP coordinates for IEEE-CIS V3 serving `/viz/{method}`.

Reads the P6 packaged IEEE artifact + config, samples 5,000 stratified rows
from the untouched temporal test split, and writes:
    ml/visualization/data/ieee/{pca,tsne,umap}.json

Payload shape matches EmbeddingVizResponse; for IEEE the `type` field is the
approved `product_code` (`W/C/R/H/S`) and `balance_drain_ratio` is null.

Run from the repository root:

    python -m ml.visualization.export_ieee_embeddings
"""
from __future__ import annotations

import argparse
import json
from datetime import UTC, datetime
from pathlib import Path

import joblib
import numpy as np
import pandas as pd
from sklearn.decomposition import PCA
from sklearn.manifold import TSNE
from sklearn.model_selection import train_test_split

from ml.ieee.artifact_contract import IeeeUncertaintyConfig, prediction_set
from ml.ieee.data import load_ieee
from ml.ieee.paths import ML_DIR, REPO_ROOT
from ml.ieee.preprocessing import temporal_feature_splits

DEFAULT_MODEL = ML_DIR / "data" / "processed" / "ieee" / "final_ieee_contract_model.joblib"
DEFAULT_OUTPUT = ML_DIR / "visualization" / "data" / "ieee"
DEFAULT_SAMPLE = 5_000


def resolve(path: str | Path) -> Path:
    path = Path(path)
    return path if path.is_absolute() else REPO_ROOT / path


def _points(
    xy: np.ndarray,
    features: pd.DataFrame,
    true_labels: np.ndarray,
    probs: np.ndarray,
    config: IeeeUncertaintyConfig,
) -> list[dict]:
    points = []
    for index, (x, y) in enumerate(xy):
        p = float(probs[index])
        labels = prediction_set(p, config)
        true_label = int(true_labels[index])
        predicted_label = int(p >= 0.5)
        points.append(
            {
                "x": float(x),
                "y": float(y),
                "true_label": true_label,
                "predicted_label": predicted_label,
                "uncertain": len(labels) != 1,
                "error": predicted_label != true_label,
                "type": str(features.iloc[index]["product_code"]),
                "amount": float(features.iloc[index]["amount"]),
                "balance_drain_ratio": None,
            }
        )
    return points


def export_method(
    method: str,
    transformed: np.ndarray,
    features: pd.DataFrame,
    true_labels: np.ndarray,
    probs: np.ndarray,
    config: IeeeUncertaintyConfig,
    output_dir: Path,
) -> dict:
    if method == "pca":
        xy = PCA(n_components=2, random_state=42).fit_transform(transformed)
    elif method == "tsne":
        xy = TSNE(
            n_components=2,
            random_state=42,
            perplexity=30,
            init="pca",
            learning_rate="auto",
        ).fit_transform(transformed)
    elif method == "umap":
        import umap

        xy = umap.UMAP(
            n_components=2,
            random_state=42,
            n_neighbors=15,
            min_dist=0.1,
        ).fit_transform(transformed)
    else:
        raise ValueError(f"Unknown method: {method}")

    payload = {
        "schema_version": "1.0",
        "method": method,
        "n_points": int(len(features)),
        "generated_at": datetime.now(UTC).isoformat(),
        "points": _points(xy, features, true_labels, probs, config),
    }
    path = output_dir / f"{method}.json"
    path.write_text(json.dumps(payload, separators=(",", ":")), encoding="utf-8")
    return {"method": method, "path": str(path), "n_points": payload["n_points"]}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", default=str(DEFAULT_MODEL))
    parser.add_argument("--output-dir", default=str(DEFAULT_OUTPUT))
    parser.add_argument("--sample-size", type=int, default=DEFAULT_SAMPLE)
    parser.add_argument("--methods", default="pca,tsne,umap")
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args()

    artifact = joblib.load(resolve(args.model))
    model = artifact["model"]
    pipeline = artifact["pipeline"]
    config = IeeeUncertaintyConfig.from_dict(artifact["config"])
    config.validate()

    df = load_ieee()
    _, _, (X_test, y_test) = temporal_feature_splits(df)
    if len(X_test) <= args.sample_size:
        sample = X_test.reset_index(drop=True)
        labels = y_test.reset_index(drop=True)
    else:
        idx, _ = train_test_split(
            np.arange(len(X_test)),
            train_size=args.sample_size,
            stratify=y_test.to_numpy(),
            random_state=args.seed,
        )
        idx = np.sort(idx)
        sample = X_test.iloc[idx].reset_index(drop=True)
        labels = y_test.iloc[idx].reset_index(drop=True)

    preprocessor = pipeline.named_steps["preprocessor"]
    transformed = preprocessor.transform(sample)
    probs = model.predict_proba(sample)[:, 1]
    output_dir = resolve(args.output_dir)
    output_dir.mkdir(parents=True, exist_ok=True)
    methods = [m.strip() for m in args.methods.split(",") if m.strip()]
    results = [
        export_method(
            method,
            transformed,
            sample,
            labels.to_numpy(),
            probs,
            config,
            output_dir,
        )
        for method in methods
    ]
    print(
        json.dumps(
            {
                "sample_size": len(sample),
                "fraud_rate": float(labels.mean()),
                "results": results,
            },
            indent=2,
        )
    )


if __name__ == "__main__":
    main()
