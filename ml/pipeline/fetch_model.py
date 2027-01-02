"""Fetch and cryptographically verify the official trained model from GitHub Releases.

Queries the GitHub Releases API dynamically (defaulting to the latest published
release, or an explicit `--tag` if provided) with zero hardcoded version tags,
filenames, or checksums:
1. Resolves the release metadata from GitHub API (`/releases/latest` or `/releases/tags/<tag>`).
2. Locates the `.zip` archive asset and its companion `.sha256` checksum asset.
3. Downloads both into memory and verifies the archive SHA-256 digest.
4. Verifies the inner `model/final_contract_model.joblib` SHA-256 against `SHA256SUMS`
    inside the archive.
5. Extracts only `final_contract_model.joblib` to `ml/data/processed/final_contract_model.joblib`
   (without creating any extra directories) and validates the fitted scikit-learn Pipeline.
"""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
import sys
import tempfile
import urllib.error
import urllib.request
import zipfile
from pathlib import Path
from typing import Any

from ml.pipeline.mlflow_config import (
    DEFAULT_MODEL_FAMILY,
    EXIT_INFRA_ERROR,
    EXIT_SUCCESS,
    MODEL_FAMILIES,
    REPO_ROOT,
    ModelFamilySpec,
    PipelineInfraError,
    get_model_family,
)
from ml.pipeline.populate_mlflow import load_champion_pipeline

DEFAULT_GITHUB_REPO = "Oubay-S/fintech-mlops-platform"
MODEL_RELEASE_TAG_PREFIX = MODEL_FAMILIES[DEFAULT_MODEL_FAMILY].release_tag_prefix
MODEL_ARCHIVE_PREFIX = MODEL_FAMILIES[DEFAULT_MODEL_FAMILY].archive_prefix
MODEL_ZIP_SUFFIX = str(MODEL_FAMILIES[DEFAULT_MODEL_FAMILY].model_zip_suffix)
SHA256SUMS_SUFFIX = "SHA256SUMS"


def _http_get_bytes(url: str, *, accept: str = "application/octet-stream") -> bytes:
    """Perform an HTTP GET request and return raw response bytes, or raise PipelineInfraError."""
    headers = {
        "User-Agent": "fintech-mlops-pipeline",
        "Accept": accept,
    }
    github_token = os.environ.get("GITHUB_TOKEN", "").strip()
    if github_token:
        headers["Authorization"] = f"Bearer {github_token}"

    req = urllib.request.Request(url, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=60) as resp:
            return resp.read()
    except urllib.error.HTTPError as exc:
        raise PipelineInfraError(
            f"HTTP {exc.code} when fetching '{url}': {exc.reason}"
        ) from exc
    except urllib.error.URLError as exc:
        raise PipelineInfraError(f"Network error when fetching '{url}': {exc}") from exc


def _matches_other_family_tag(tag_name: str, family: ModelFamilySpec) -> str | None:
    """Return the conflicting family name if `tag_name` belongs to another model family."""
    for other_name, other_spec in MODEL_FAMILIES.items():
        if other_name == family.name:
            continue
        if other_spec.compiled_tag_pattern().fullmatch(tag_name):
            return other_name
        # Catch longer prefixes such as 'model-ieee-' before PaySim's shorter 'model-'
        if len(other_spec.release_tag_prefix) > len(
            family.release_tag_prefix
        ) and tag_name.startswith(other_spec.release_tag_prefix):
            return other_name
    return None


def resolve_release_assets(
    *,
    repo: str = DEFAULT_GITHUB_REPO,
    tag: str = "latest",
    family: str | ModelFamilySpec = DEFAULT_MODEL_FAMILY,
) -> tuple[str, str, str]:
    """Return `(resolved_tag, zip_download_url, sha256_download_url)` for `family`."""
    spec = get_model_family(family)
    tag_re = spec.compiled_tag_pattern()
    clean_tag = tag.strip()
    if not clean_tag:
        raise PipelineInfraError("Release tag must be a non-empty string.")

    if clean_tag == "latest":
        endpoint = f"https://api.github.com/repos/{repo}/releases"
        raw_json = _http_get_bytes(endpoint, accept="application/vnd.github+json")
        try:
            releases = json.loads(raw_json.decode("utf-8"))
        except Exception as exc:
            raise PipelineInfraError(
                f"Malformed JSON response from GitHub Releases API '{endpoint}': {exc}"
            ) from exc

        if not isinstance(releases, list) or not releases:
            raise PipelineInfraError(
                f"GitHub Releases API '{endpoint}' returned no published releases for repo '{repo}'."
            )

        # Strictly select non-draft, non-prerelease releases matching this family's exact tag regex
        candidate_releases = [
            r
            for r in releases
            if isinstance(r, dict)
            and not bool(r.get("draft", False))
            and not bool(r.get("prerelease", False))
            and bool(tag_re.fullmatch(str(r.get("tag_name", "")).strip()))
        ]
        if not candidate_releases:
            raise PipelineInfraError(
                f"No published stable '{spec.name}' model release found in repo '{repo}'. "
                f"Expected a non-draft, non-prerelease tag matching '{spec.release_tag_pattern}'."
            )
        release_data = candidate_releases[0]
    else:
        conflicting = _matches_other_family_tag(clean_tag, spec)
        if conflicting is not None:
            raise PipelineInfraError(
                f"Invalid model release tag '{clean_tag}' for family '{spec.name}': "
                f"tag belongs to model family '{conflicting}'."
            )
        if not clean_tag.startswith(spec.release_tag_prefix):
            raise PipelineInfraError(
                f"Invalid model release tag '{clean_tag}' for family '{spec.name}': "
                f"must match '{spec.release_tag_pattern}'."
            )
        endpoint = f"https://api.github.com/repos/{repo}/releases/tags/{clean_tag}"
        raw_json = _http_get_bytes(endpoint, accept="application/vnd.github+json")
        try:
            release_data = json.loads(raw_json.decode("utf-8"))
        except Exception as exc:
            raise PipelineInfraError(
                f"Malformed JSON response from GitHub Releases API '{endpoint}': {exc}"
            ) from exc
        if (
            not isinstance(release_data, dict)
            or bool(release_data.get("draft", False))
            or bool(release_data.get("prerelease", False))
        ):
            raise PipelineInfraError(
                f"Release '{clean_tag}' in '{repo}' is invalid, a draft, or a prerelease."
            )

    resolved_tag = str(release_data.get("tag_name", "")).strip()
    if not tag_re.fullmatch(resolved_tag):
        raise PipelineInfraError(
            f"Invalid model release tag '{resolved_tag}' for family '{spec.name}': "
            f"must match '{spec.release_tag_pattern}'."
        )

    assets = release_data.get("assets")
    if not isinstance(assets, list) or not assets:
        raise PipelineInfraError(
            f"Release '{clean_tag}' in '{repo}' has no valid downloadable model assets."
        )

    zip_candidates = [
        a
        for a in assets
        if isinstance(a, dict)
        and str(a.get("name", "")).startswith(spec.archive_prefix)
        and str(a.get("name", "")).endswith(".zip")
    ]
    sha_candidates = [
        a
        for a in assets
        if isinstance(a, dict)
        and str(a.get("name", "")).endswith((".zip.sha256", ".sha256"))
    ]

    matched_pairs: list[tuple[dict[str, Any], dict[str, Any]]] = []
    for z in zip_candidates:
        z_name = str(z.get("name", ""))
        stem = z_name[:-4]  # remove .zip
        for s in sha_candidates:
            s_name = str(s.get("name", ""))
            if s_name in (f"{z_name}.sha256", f"{stem}.sha256"):
                matched_pairs.append((z, s))
                break

    if not matched_pairs:
        raise PipelineInfraError(
            f"Release '{resolved_tag}' in '{repo}' has no paired '{spec.archive_prefix}*.zip' and '.sha256' assets."
        )

    if len(matched_pairs) > 1:
        asset_names = [p[0].get("name") for p in matched_pairs]
        raise PipelineInfraError(
            f"Release '{resolved_tag}' in '{repo}' contains multiple ambiguous model archives: {asset_names}."
        )

    zip_asset, sha_asset = matched_pairs[0]
    zip_url = str(zip_asset.get("browser_download_url", "")).strip()
    sha_url = str(sha_asset.get("browser_download_url", "")).strip()
    if not zip_url.startswith(("https://", "http://")) or not sha_url.startswith(
        ("https://", "http://")
    ):
        raise PipelineInfraError(
            f"Release '{resolved_tag}' in '{repo}' has missing or invalid asset browser_download_url."
        )

    return (
        resolved_tag,
        zip_url,
        sha_url,
    )


def _parse_sha256_file(content: str) -> str:
    """Extract and validate a 64-character hex SHA-256 digest from a `.sha256` file."""
    tokens = content.strip().split()
    if not tokens:
        raise PipelineInfraError("Downloaded .sha256 checksum file is empty.")
    digest = tokens[0].strip().lower()
    if len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest):
        raise PipelineInfraError(
            f"Invalid SHA-256 digest format in checksum file: '{digest}'."
        )
    return digest


def _parse_inner_model_sha256(
    sha256sums_text: str,
    *,
    model_zip_suffix: str = MODEL_ZIP_SUFFIX,
) -> str:
    """Extract the expected SHA-256 for `model_zip_suffix` from `SHA256SUMS`."""
    for line in sha256sums_text.splitlines():
        parts = line.strip().split()
        if len(parts) >= 2 and parts[1].replace("\\", "/").endswith(model_zip_suffix):
            return _parse_sha256_file(parts[0])
    raise PipelineInfraError(
        f"Archive SHA256SUMS is missing an entry for '{model_zip_suffix}'."
    )


def extract_and_verify_archive(
    *,
    zip_bytes: bytes,
    expected_zip_sha256: str,
    output_path: Path | None = None,
    expected_config_path: Path | None = None,
    family: str | ModelFamilySpec = DEFAULT_MODEL_FAMILY,
) -> Path:
    """Verify outer and inner SHA-256 checksums, extract `.joblib`, and validate the Pipeline."""
    spec = get_model_family(family)
    if not spec.model_zip_suffix:
        raise PipelineInfraError(
            f"Inner model archive path is not configured yet for model family '{spec.name}'. "
            "Wait for Role 4 to freeze the release archive layout before fetching this family."
        )

    resolved_output_path = (
        output_path if output_path is not None else spec.local_model_path
    )
    if resolved_output_path is None:
        raise PipelineInfraError(
            f"Destination model path is not configured yet for model family '{spec.name}'. "
            "Provide --output once Role 4 freezes the release archive layout."
        )

    resolved_config_path = (
        expected_config_path
        if expected_config_path is not None
        else spec.uncertainty_json_path
    )

    actual_zip_sha256 = hashlib.sha256(zip_bytes).hexdigest().lower()
    if actual_zip_sha256 != expected_zip_sha256.lower():
        raise PipelineInfraError(
            f"Archive SHA-256 mismatch: expected {expected_zip_sha256}, "
            f"got {actual_zip_sha256}."
        )

    try:
        with zipfile.ZipFile(io.BytesIO(zip_bytes)) as zf:
            names = zf.namelist()
            model_entries = [
                n for n in names if n.replace("\\", "/").endswith(spec.model_zip_suffix)
            ]
            if not model_entries:
                raise PipelineInfraError(
                    f"Release archive does not contain '{spec.model_zip_suffix}'."
                )
            if len(model_entries) > 1:
                raise PipelineInfraError(
                    f"Release archive contains multiple ambiguous model entries matching "
                    f"'{spec.model_zip_suffix}': {model_entries}."
                )
            model_entry = model_entries[0]

            # Verify inner model checksum against SHA256SUMS in the archive
            sha_entries = [
                n for n in names if n.replace("\\", "/").endswith(SHA256SUMS_SUFFIX)
            ]
            if not sha_entries:
                raise PipelineInfraError(
                    f"Release archive is missing '{SHA256SUMS_SUFFIX}' manifest for inner file verification."
                )
            if len(sha_entries) > 1:
                raise PipelineInfraError(
                    f"Release archive contains multiple ambiguous '{SHA256SUMS_SUFFIX}' manifests: {sha_entries}."
                )

            model_bytes = zf.read(model_entry)
            sha256sums_text = zf.read(sha_entries[0]).decode("utf-8")
    except PipelineInfraError:
        raise
    except Exception as exc:
        raise PipelineInfraError(
            f"Failed to read or decode entries from release ZIP archive: {exc}"
        ) from exc

    expected_model_sha256 = _parse_inner_model_sha256(
        sha256sums_text, model_zip_suffix=spec.model_zip_suffix
    )
    actual_model_sha256 = hashlib.sha256(model_bytes).hexdigest().lower()
    if actual_model_sha256 != expected_model_sha256:
        raise PipelineInfraError(
            f"Inner model SHA-256 mismatch for '{model_entry}': "
            f"expected {expected_model_sha256}, got {actual_model_sha256}."
        )

    try:
        resolved_output_path.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.NamedTemporaryFile(
            dir=str(resolved_output_path.parent),
            prefix=".tmp_model_",
            suffix=".joblib",
            delete=False,
        ) as tmp_file:
            tmp_path = Path(tmp_file.name)
            tmp_file.write(model_bytes)
    except Exception as exc:
        raise PipelineInfraError(
            f"Failed to write temporary model artifact in '{resolved_output_path.parent}': {exc}"
        ) from exc

    try:
        # Validate that the extracted file is a genuine fitted contract Pipeline and config before replacing target
        load_champion_pipeline(
            local_model_path=tmp_path,
            expected_config_path=resolved_config_path,
            family=spec,
        )
        os.replace(tmp_path, resolved_output_path)
    except PipelineInfraError:
        if tmp_path.exists():
            tmp_path.unlink(missing_ok=True)
        raise
    except Exception as exc:
        if tmp_path.exists():
            tmp_path.unlink(missing_ok=True)
        raise PipelineInfraError(
            f"Failed to install validated model artifact at '{resolved_output_path}': {exc}"
        ) from exc

    return resolved_output_path


def fetch_model(
    *,
    repo: str = DEFAULT_GITHUB_REPO,
    tag: str = "latest",
    output_path: Path | None = None,
    family: str | ModelFamilySpec = DEFAULT_MODEL_FAMILY,
) -> dict[str, str]:
    """Download, verify, and extract the trained model artifact from GitHub Releases."""
    spec = get_model_family(family)
    if not spec.model_zip_suffix:
        raise PipelineInfraError(
            f"Inner model archive path is not configured yet for model family '{spec.name}'. "
            "Wait for Role 4 to freeze the release archive layout before fetching this family."
        )

    resolved_tag, zip_url, sha_url = resolve_release_assets(
        repo=repo, tag=tag, family=spec
    )
    raw_sha = _http_get_bytes(sha_url, accept="text/plain")
    try:
        sha_text = raw_sha.decode("utf-8")
    except Exception as exc:
        raise PipelineInfraError(
            f"Failed to decode .sha256 checksum asset from '{sha_url}': {exc}"
        ) from exc

    expected_zip_sha256 = _parse_sha256_file(sha_text)
    zip_bytes = _http_get_bytes(zip_url)

    saved_path = extract_and_verify_archive(
        zip_bytes=zip_bytes,
        expected_zip_sha256=expected_zip_sha256,
        output_path=output_path,
        family=spec,
    )
    model_sha256 = hashlib.sha256(saved_path.read_bytes()).hexdigest()
    try:
        display_path = str(saved_path.relative_to(REPO_ROOT))
    except ValueError:
        display_path = str(saved_path)

    return {
        "status": "SUCCESS",
        "model_family": spec.name,
        "repo": repo,
        "tag": resolved_tag,
        "archive_sha256": expected_zip_sha256,
        "model_sha256": model_sha256,
        "output_path": display_path,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--model-family",
        choices=tuple(MODEL_FAMILIES.keys()),
        default=DEFAULT_MODEL_FAMILY,
        help=f"Model family to fetch (default: {DEFAULT_MODEL_FAMILY})",
    )
    parser.add_argument(
        "--tag",
        default="latest",
        help="GitHub Release tag to fetch (default: 'latest' automatically resolves the newest release for the family)",
    )
    parser.add_argument(
        "--repo",
        default=DEFAULT_GITHUB_REPO,
        help=f"GitHub repository in 'owner/name' format (default: {DEFAULT_GITHUB_REPO})",
    )
    parser.add_argument(
        "--output",
        default=None,
        help="Optional destination path override for the extracted .joblib artifact",
    )
    args = parser.parse_args(argv)

    try:
        report = fetch_model(
            repo=args.repo,
            tag=args.tag,
            output_path=Path(args.output) if args.output else None,
            family=args.model_family,
        )
        print(json.dumps(report, indent=2))
        return EXIT_SUCCESS
    except Exception as exc:  # noqa: BLE001
        infra_exc = (
            exc
            if isinstance(exc, PipelineInfraError)
            else PipelineInfraError(f"Unexpected fetch_model failure: {exc}")
        )
        print(
            json.dumps(
                {
                    "status": "INFRA_ERROR",
                    "exit_code": EXIT_INFRA_ERROR,
                    "error": str(infra_exc),
                },
                indent=2,
            ),
            file=sys.stderr,
        )
        return EXIT_INFRA_ERROR


if __name__ == "__main__":
    raise SystemExit(main())
