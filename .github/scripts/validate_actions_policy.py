#!/usr/bin/env python3
"""Fail closed when the repository's GitHub Actions trust boundary regresses."""

from __future__ import annotations

from collections import Counter
from pathlib import Path
import re
import sys


ROOT = Path(__file__).resolve().parents[2]
WORKFLOW_DIR = ROOT / ".github" / "workflows"

# Each commit was resolved from the named upstream tag and its action manifest
# was reviewed at this exact commit before it was added here.
APPROVED_ACTIONS = {
    "actions/labeler": "b8dd2d9be0f68b860e7dae5dae7d772984eacd6d",  # v6
    "actions/checkout": "d23441a48e516b6c34aea4fa41551a30e30af803",  # v6
    "actions/setup-java": "03ad4de0992f5dab5e18fcb136590ce7c4a0ac95",  # v5
    "gradle/actions/setup-gradle": "3f131e8634966bd73d06cc69884922b02e6faf92",  # v6.2.0
    "actions/upload-release-asset": "e8f9f06c4b078e705bd2ea027f0926603fc9b4d5",  # v1.0.2
    "release-drafter/release-drafter": "eada3c96a64734dd381cfbda23511034e328ddb0",  # v7.6.0
    "r0adkll/upload-google-play": "935ef9c68bb393a8e6116b1575626a7f5be3a7fb",  # v1.1.3
}

EXPECTED_ACTION_COUNTS = Counter(
    {
        "actions/labeler": 1,
        "actions/checkout": 4,
        "actions/setup-java": 4,
        "gradle/actions/setup-gradle": 1,
        "actions/upload-release-asset": 1,
        "release-drafter/release-drafter": 1,
        "r0adkll/upload-google-play": 2,
    }
)

EXPECTED_WORKFLOWS = {
    "labels.yml",
    "on_publish.yml",
    "on_push.yml",
    "pull_request.yml",
    "release.yml",
}

USES_RE = re.compile(r"^\s*(?:-\s*)?uses:\s*([^\s#]+)")
FULL_SHA_RE = re.compile(r"^[0-9a-f]{40}$")
IF_RE = re.compile(r"^\s+if:\s*(.+?)\s*$")
PERMISSIONS_RE = re.compile(r"^(\s*)permissions:\s*(.*?)\s*$")
PERMISSION_ENTRY_RE = re.compile(r"^\s*([a-z-]+):\s*(read|write|none)\s*(?:#.*)?$")

UPSTREAM_REPOSITORY = "Adventech/sabbath-school-android"
PUBLISHED_RELEASE_GUARD = (
    f"github.repository == '{UPSTREAM_REPOSITORY}' && "
    "github.event_name == 'release' && github.event.action == 'published' && "
    "startsWith(github.ref, 'refs/tags/')"
)
PUSH_RELEASE_GUARD = (
    f"github.repository == '{UPSTREAM_REPOSITORY}' && github.event_name == 'push' && "
    "(github.ref == 'refs/heads/main' || github.ref == 'refs/heads/develop')"
)


def workflow_sources() -> dict[str, str]:
    paths = sorted((*WORKFLOW_DIR.glob("*.yml"), *WORKFLOW_DIR.glob("*.yaml")))
    return {path.name: path.read_text(encoding="utf-8").replace("\r\n", "\n") for path in paths}


def external_uses(text: str) -> list[tuple[int, str, str]]:
    uses: list[tuple[int, str, str]] = []
    for line_number, line in enumerate(text.splitlines(), 1):
        if line.lstrip().startswith("#"):
            continue
        match = USES_RE.match(line)
        if not match:
            continue
        reference = match.group(1)
        if reference.startswith("./") or reference.startswith("docker://"):
            continue
        if "@" not in reference:
            uses.append((line_number, reference, ""))
            continue
        action, revision = reference.rsplit("@", 1)
        uses.append((line_number, action, revision))
    return uses


def immutable_action_errors(sources: dict[str, str]) -> list[str]:
    errors: list[str] = []
    counts: Counter[str] = Counter()
    for name, source in sources.items():
        for line_number, action, revision in external_uses(source):
            counts[action] += 1
            approved = APPROVED_ACTIONS.get(action)
            if approved is None:
                errors.append(f"{name}:{line_number}: unreviewed external action {action}")
            elif not FULL_SHA_RE.fullmatch(revision):
                errors.append(f"{name}:{line_number}: mutable action ref {action}@{revision}")
            elif revision != approved:
                errors.append(f"{name}:{line_number}: unapproved commit for {action}")
    if counts != EXPECTED_ACTION_COUNTS:
        errors.append(f"external action inventory changed: expected {EXPECTED_ACTION_COUNTS}, got {counts}")
    return errors


def permission_blocks(source: str) -> tuple[list[tuple[int, dict[str, str]]], list[str]]:
    """Return active block permission maps; reject inline/broad/ambiguous forms."""
    blocks: list[tuple[int, dict[str, str]]] = []
    errors: list[str] = []
    lines = source.splitlines()
    for index, line in enumerate(lines):
        match = PERMISSIONS_RE.match(line)
        if not match:
            continue
        indent = len(match.group(1))
        inline = match.group(2)
        if inline:
            errors.append(f"line {index + 1}: inline or broad permissions are forbidden")
            continue

        values: dict[str, str] = {}
        for following in lines[index + 1 :]:
            if not following.strip() or following.lstrip().startswith("#"):
                continue
            following_indent = len(following) - len(following.lstrip())
            if following_indent <= indent:
                break
            if following_indent != indent + 2:
                continue
            entry = PERMISSION_ENTRY_RE.match(following)
            if not entry:
                errors.append(f"line {index + 1}: malformed permission entry {following.strip()!r}")
                continue
            key, access = entry.groups()
            if key in values:
                errors.append(f"line {index + 1}: duplicate permission {key}")
            values[key] = access
        blocks.append((indent, values))
    return blocks, errors


def permission_errors(sources: dict[str, str]) -> list[str]:
    errors: list[str] = []
    expected = {
        "labels.yml": [
            (0, {"contents": "read"}),
            (4, {"contents": "read", "pull-requests": "write"}),
        ],
        "on_publish.yml": [
            (0, {"contents": "read"}),
            (4, {"contents": "write"}),
        ],
        "on_push.yml": [(0, {"contents": "read"})],
        "pull_request.yml": [(0, {"contents": "read"})],
        "release.yml": [
            (0, {"contents": "read"}),
            (4, {"contents": "write", "pull-requests": "read"}),
        ],
    }
    for name, source in sources.items():
        blocks, parse_errors = permission_blocks(source)
        errors.extend(f"{name}: {error}" for error in parse_errors)
        if blocks != expected[name]:
            errors.append(f"{name}: expected exact permission blocks {expected[name]}, got {blocks}")
    return errors


def checkout_credential_errors(sources: dict[str, str]) -> list[str]:
    errors: list[str] = []
    for name, source in sources.items():
        lines = source.splitlines()
        for index, line in enumerate(lines):
            if "uses: actions/checkout@" not in line or line.lstrip().startswith("#"):
                continue
            indent = len(line) - len(line.lstrip())
            block: list[str] = []
            for following in lines[index + 1 :]:
                stripped = following.lstrip()
                following_indent = len(following) - len(stripped)
                if stripped.startswith("-") and following_indent < indent:
                    break
                block.append(following)
            if not any(re.match(r"^\s+persist-credentials:\s*false\s*$", item) for item in block):
                errors.append(f"{name}:{index + 1}: checkout credentials would persist")
    return errors


def release_concurrency_errors(sources: dict[str, str]) -> list[str]:
    errors: list[str] = []
    expected = {
        "on_publish.yml": (
            "concurrency:\n"
            "  group: android-release-assets\n"
            "  cancel-in-progress: false"
        ),
        "release.yml": (
            "concurrency:\n"
            "  group: android-google-play-internal\n"
            "  cancel-in-progress: false"
        ),
    }
    for name, snippet in expected.items():
        if snippet not in sources[name]:
            errors.append(f"{name}: missing non-cancelling release concurrency")
        if re.search(r"(?m)^\s*cancel-in-progress:\s*true\s*$", sources[name]):
            errors.append(f"{name}: a running release must never be cancelled")
    return errors


def release_boundary_errors(sources: dict[str, str]) -> list[str]:
    errors: list[str] = []
    publish = sources["on_publish.yml"]
    release = sources["release.yml"]
    if not re.search(r'(?m)^\s+types:\s*\["published"\]\s*$', publish):
        errors.append("on_publish.yml: release asset upload is not limited to published releases")
    if "      - develop\n      - main" not in release:
        errors.append("release.yml: push trigger is not limited to develop/main")

    publish_guards = Counter(
        match.group(1)
        for line in publish.splitlines()
        if (match := IF_RE.match(line))
    )
    expected_publish_guards = Counter({PUBLISHED_RELEASE_GUARD: 1})
    if publish_guards != expected_publish_guards:
        errors.append(
            "on_publish.yml: expected exact upstream published-tag guard "
            f"{expected_publish_guards}, got {publish_guards}"
        )

    release_guards = Counter(
        match.group(1)
        for line in release.splitlines()
        if (match := IF_RE.match(line))
    )
    expected_release_guards = Counter({PUSH_RELEASE_GUARD: 2})
    if release_guards != expected_release_guards:
        errors.append(
            "release.yml: expected exact upstream push/ref guards on both privileged jobs "
            f"{expected_release_guards}, got {release_guards}"
        )

    policy_step = (
        "      - name: Validate Actions policy\n"
        "        run: python3 .github/scripts/validate_actions_policy.py"
    )
    for name in ("on_publish.yml", "release.yml"):
        source = sources[name]
        policy_index = source.find(policy_step)
        secret_index = source.find("ENCRYPT_KEY: ${{ secrets.ENCRYPT_KEY }}")
        if policy_index < 0 or secret_index < 0 or policy_index > secret_index:
            errors.append(f"{name}: release policy must pass before protected secret input")
    return errors


def policy_execution_errors(sources: dict[str, str]) -> list[str]:
    errors: list[str] = []
    step = (
        "      - name: Validate Actions policy\n"
        "        run: python3 .github/scripts/validate_actions_policy.py"
    )
    for name in ("on_publish.yml", "on_push.yml", "pull_request.yml", "release.yml"):
        if step not in sources[name]:
            errors.append(f"{name}: policy regression script is not executed")
    return errors


def main() -> int:
    sources = workflow_sources()
    if set(sources) != EXPECTED_WORKFLOWS:
        print(
            f"workflow inventory changed: expected {sorted(EXPECTED_WORKFLOWS)}, "
            f"got {sorted(sources)}",
            file=sys.stderr,
        )
        return 1

    groups = {
        "immutable reviewed action refs": immutable_action_errors(sources),
        "explicit least token permissions": permission_errors(sources),
        "non-persistent checkout credentials": checkout_credential_errors(sources),
        "non-cancelling release concurrency": release_concurrency_errors(sources),
        "release event, repository, ref, and secret boundaries": release_boundary_errors(sources),
        "policy executes in CI and release workflows": policy_execution_errors(sources),
    }

    failures = 0
    for name, errors in groups.items():
        status = "PASS" if not errors else "FAIL"
        print(f"{status}: {name}")
        for error in errors:
            print(f"  - {error}")
        failures += bool(errors)

    print(f"tests {len(groups)}")
    print(f"pass {len(groups) - failures}")
    print(f"fail {failures}")
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())
