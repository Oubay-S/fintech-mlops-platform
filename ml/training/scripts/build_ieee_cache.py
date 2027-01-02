"""Build the git-ignored IEEE-CIS Parquet cache (role 4, Part 2).

Run from the repository root:

    python -m ml.training.scripts.build_ieee_cache
    python -m ml.training.scripts.build_ieee_cache --force
"""
from __future__ import annotations

import argparse
import json

from ml.ieee.data import build_cache


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--force", action="store_true", default=False)
    args = parser.parse_args()
    manifest = build_cache(force=args.force)
    print(json.dumps(manifest, indent=2))


if __name__ == "__main__":
    main()
