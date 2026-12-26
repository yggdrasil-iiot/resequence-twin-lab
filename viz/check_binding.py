"""
check_binding.py — CLI: does a .usda scene still match the approved definitions it was authored against?

Usage::

    python -m viz.check_binding scene.usda --registry REGISTRY --scope-root line2 \\
        --head-trust head-trust.json --trusted-heads trusted-heads.json --out usd-binding-report.json

Exit codes: 0 match, 1 refused, 2 not verifiable (including an unreadable scene). The report is
written in every case. The judgement itself is in usd_binding.py; this module reads the scene.

--head-trust names the operator's trust file: ``{"authorizedKeys": "<path from this file>", "streams":
{"<stream>": {"publishers": [...], "approvers": [...]}}}``. --trusted-heads is kept by the checker.

What a scene carries (all ``custom uniform string``)::

    default prim   yggdrasil:bindingRuleVersion, yggdrasil:streamId, yggdrasil:equipmentHierarchyId,
                   yggdrasil:authoredRelease:id, :version, :sha256
    any prim       yggdrasil:equipmentInstanceId

Only a single self-contained .usda layer is accepted: with sublayers, references, payloads or
variants the scene bytes hashed here would not be all the bytes that decide the values.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys
from datetime import UTC, datetime
from pathlib import Path

from pxr import Sdf, Tf, Usd

from .bifrost_head import HeadTrust, ReleaseRef
from .usd_binding import REPORT_KIND, RULE_VERSION, UNVERIFIABLE, SceneBinding, judge

EQUIPMENT = "yggdrasil:equipmentInstanceId"
SCENE_VALUES = (
    "yggdrasil:bindingRuleVersion", "yggdrasil:streamId", "yggdrasil:equipmentHierarchyId",
    "yggdrasil:authoredRelease:id", "yggdrasil:authoredRelease:version", "yggdrasil:authoredRelease:sha256",
)


class SceneError(Exception):
    """The scene cannot be read as one self-contained layer carrying the binding attributes."""


def _set(prim: Usd.Prim, name: str, value: str) -> None:
    prim.CreateAttribute(name, Sdf.ValueTypeNames.String, custom=True, variability=Sdf.VariabilityUniform).Set(value)


def write_scene_values(prim: Usd.Prim, stream_id: str, hierarchy_id: str, release: ReleaseRef) -> None:
    """Records on the default prim what the scene is authored against."""
    values = (RULE_VERSION, stream_id, hierarchy_id, release.id, release.version, release.sha256)
    for name, value in zip(SCENE_VALUES, values, strict=True):
        _set(prim, name, value)


def bind_equipment(prim: Usd.Prim, equipment_id: str) -> None:
    _set(prim, EQUIPMENT, equipment_id)


def _string(prim: Usd.Prim, name: str) -> str:
    attribute = prim.GetAttribute(name)
    if not attribute or not attribute.HasAuthoredValue():
        raise SceneError(f"{prim.GetPath()} has no {name}")
    if attribute.GetTypeName() != Sdf.ValueTypeNames.String or attribute.GetVariability() != Sdf.VariabilityUniform:
        raise SceneError(f"{prim.GetPath()}.{name} is not a uniform string")
    if attribute.GetNumTimeSamples():
        raise SceneError(f"{prim.GetPath()}.{name} has time samples")
    return attribute.Get()


def _require_self_contained(layer: Sdf.Layer) -> None:
    if layer.GetCompositionAssetDependencies():
        raise SceneError("the scene depends on other layers")
    problems: list[str] = []

    def visit(path: Sdf.Path) -> None:
        if path.IsPrimVariantSelectionPath():
            problems.append(f"{path} is a variant")
        elif path.IsPrimPath():
            spec = layer.GetPrimAtPath(path)
            for field in ("references", "payload", "inheritPaths", "specializes", "variantSetNames"):
                if spec.HasInfo(field):
                    problems.append(f"{path} has {field}")

    layer.Traverse(Sdf.Path.absoluteRootPath, visit)
    if problems:
        raise SceneError("; ".join(sorted(problems)))


def read_scene(path: Path) -> SceneBinding:
    """Reads the bindings from exactly the bytes that are hashed."""
    try:
        raw = path.read_bytes()
        text = raw.decode("utf-8")
    except (OSError, UnicodeDecodeError) as e:
        raise SceneError(f"cannot read the scene as UTF-8 text: {type(e).__name__}") from e
    if not text.startswith("#usda "):
        raise SceneError("the scene is not a .usda text layer")
    layer = Sdf.Layer.CreateAnonymous(".usda")
    try:
        parsed = layer.ImportFromString(text)
    except Tf.ErrorException:
        parsed = False
    if not parsed:
        raise SceneError("the scene does not parse as .usda")
    _require_self_contained(layer)
    stage = Usd.Stage.Open(layer)
    root = stage.GetDefaultPrim()
    if not root:
        raise SceneError("the scene has no default prim")
    rule, stream, hierarchy, *release = (_string(root, name) for name in SCENE_VALUES)
    # TraverseAll: an inactive or undefined prim that carries an id must not disappear from the check.
    prims = tuple((str(p.GetPath()), _string(p, EQUIPMENT)) for p in stage.TraverseAll() if p.HasAttribute(EQUIPMENT))
    return SceneBinding(rule, stream, hierarchy, ReleaseRef(*release), prims, hashlib.sha256(raw).hexdigest())


def check(scene: Path, registry: Path, scope_root: str, trust: HeadTrust) -> dict:
    try:
        binding = read_scene(scene)
    except SceneError as e:
        finding = {"code": "usd-binding.scene-unreadable", "equipmentInstanceId": None, "primPaths": [], "detail": str(e)}
        sha = hashlib.sha256(scene.read_bytes()).hexdigest() if scene.is_file() else None
        return {"kind": REPORT_KIND, "ruleVersion": RULE_VERSION, "sceneSha256": sha, "streamId": None,
                "scopeRoot": scope_root, "authoredAgainst": None, "current": None, "head": None, "exitCode": UNVERIFIABLE,
                "findings": [finding], "equipment": []}
    return judge(binding, registry, scope_root, trust)


def main(argv: list[str] | None = None, now: datetime | None = None) -> int:
    parser = argparse.ArgumentParser(description="Check a .usda scene against approved Bifrost definitions")
    parser.add_argument("scene", type=Path)
    parser.add_argument("--registry", type=Path, required=True, help="Bifrost registry directory (holds mappings/)")
    parser.add_argument("--scope-root", required=True, help="equipment id whose subtree the scene must cover")
    parser.add_argument("--head-trust", type=Path, required=True, help="who may sign the stream's head, and their keys")
    parser.add_argument("--trusted-heads", type=Path, required=True,
                        help="highest head version trusted so far; created and updated by this command")
    parser.add_argument("--out", type=Path, default=Path("usd-binding-report.json"))
    args = parser.parse_args(argv)
    trust = HeadTrust(args.head_trust, args.trusted_heads, now or datetime.now(UTC))
    report = check(args.scene, args.registry, args.scope_root, trust)
    args.out.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8", newline="\n")
    for finding in report["findings"]:
        print(f'{finding["code"]} {finding["equipmentInstanceId"] or "-"}: {finding["detail"]}')
    print(f'{["match", "refused", "not verifiable"][report["exitCode"]]}: {len(report["equipment"])} equipment, report {args.out}')
    return report["exitCode"]


if __name__ == "__main__":
    sys.exit(main())
