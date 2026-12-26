"""Judges whether a scene still matches the approved definitions it was authored against.

A scene names, per prim, one equipment (``yggdrasil:equipmentInstanceId``) and, once, the Bifrost
mapping release it was authored against. This module compares that release with the current head of
the registry: an equipment whose semantic definitions differ is reported, the others are not.

It reads published files only (head, release.json, payload), recomputes every SHA-256 on the way,
and uses no Bifrost code. It takes the scene's bindings as plain values and does not open USD.
Whether the head itself is trusted (signatures, version, expiry) is decided in bifrost_head.py; when
it is not, no equipment is judged.

Not covered here: two valid ids swapped between two prims, because nothing approved says which prim
stands for which equipment.
"""

from __future__ import annotations

from collections import defaultdict
from dataclasses import dataclass
from pathlib import Path

from .bifrost_head import (HeadError, HeadTrust, RegistryError, ReleaseRef, TrustedHead, parse_json, parse_object,
                           pinned, read_file, trusted_head)

RULE_VERSION = "1.0.0"
REPORT_KIND = "usd-binding-report"

MATCH, REFUSED, UNVERIFIABLE = 0, 1, 2


@dataclass(frozen=True)
class SceneBinding:
    """What a scene says about itself: scene-wide values, and (prim path, equipment id) pairs."""

    rule_version: str
    stream_id: str
    hierarchy_id: str
    authored_against: ReleaseRef
    prims: tuple[tuple[str, str], ...]
    scene_sha256: str


@dataclass(frozen=True)
class Release:
    ref: ReleaseRef
    parents: dict[str, str | None]
    definitions: dict[str, frozenset[tuple[str, str, str]]]


def read_release(registry: Path, ref: ReleaseRef, stream_id: str, hierarchy_id: str) -> Release:
    """Reads one release through its hash chain: ref -> release.json -> every file it lists."""
    ref.validate()
    folder = f"mappings/{ref.folder}"
    release = parse_object(
        pinned(read_file(registry, f"{folder}/release.json"), ref.sha256, "release.json"), "release.json")
    try:
        if (release["id"], release["version"], release["streamId"]) != (ref.id, ref.version, stream_id):
            raise RegistryError("release.json names another release or stream")
        targets, semantics, hierarchies = [], {}, []
        for entry in release["files"]:
            path = entry["path"]
            raw = pinned(read_file(registry, f"{folder}/{path}"), entry["sha256"], path)
            document = parse_json(raw) if path.endswith(".json") else None
            kind = document.get("kind") if isinstance(document, dict) else None
            if kind == "target-instance":
                targets.append(document)
            elif kind == "semantic-definition":
                semantics[document["id"], document["version"]] = entry["sha256"]
            elif kind == "equipment-hierarchy" and document["id"] == hierarchy_id:
                hierarchies.append(document)
        if len(hierarchies) != 1:
            raise RegistryError(f"release holds {len(hierarchies)} hierarchies named {hierarchy_id}")
        parents = {n["equipmentInstanceId"]: n["parentEquipmentInstanceId"] for n in hierarchies[0]["nodes"]}
        definitions = defaultdict(set)
        for target in targets:
            pin = target["semanticDefinitionRef"]
            key = pin["id"], pin["version"]
            definitions[target["equipmentInstanceId"]].add((*key, semantics[key]))
    except (KeyError, TypeError, AttributeError, ValueError) as e:
        raise RegistryError(f"release {ref.id}@{ref.version} is malformed: {e!r}") from e
    return Release(ref, parents, {k: frozenset(v) for k, v in definitions.items()})


def _under(parents: dict[str, str | None], equipment: str, root: str) -> bool:
    seen = set()
    current: str | None = equipment
    while current is not None and current not in seen:
        if current == root:
            return True
        seen.add(current)
        current = parents.get(current)
    return False


def _listed(definitions: frozenset[tuple[str, str, str]]) -> list[dict]:
    return [{"id": i, "version": v, "sha256": s} for i, v, s in sorted(definitions)]


def judge(scene: SceneBinding, registry: Path, scope_root: str, trust: HeadTrust) -> dict:
    """Returns the report. ``exitCode``: 0 match, 1 refused, 2 not verifiable (takes precedence).

    ``scope_root`` comes from the caller, not from the scene: every equipment under it that has a
    target instance in the current release must be bound by exactly one prim.
    """
    findings: list[dict] = []
    equipment: list[dict] = []
    unverifiable = False

    def find(code: str, detail: str, equipment_id: str | None = None, prims: list[str] | None = None) -> None:
        findings.append({"code": f"usd-binding.{code}", "equipmentInstanceId": equipment_id,
                         "primPaths": prims or [], "detail": detail})

    def report(head: TrustedHead | None) -> dict:
        code = UNVERIFIABLE if unverifiable else REFUSED if findings else MATCH
        return {
            "kind": REPORT_KIND, "ruleVersion": RULE_VERSION, "sceneSha256": scene.scene_sha256,
            "streamId": scene.stream_id, "scopeRoot": scope_root,
            "authoredAgainst": vars(scene.authored_against), "current": vars(head.release) if head else None,
            "head": head.report(trust.now) if head else None,
            "exitCode": code, "findings": findings, "equipment": equipment,
        }

    if scene.rule_version != RULE_VERSION:
        unverifiable = True
        find("rule-version", f"scene uses rule {scene.rule_version}, this checker implements {RULE_VERSION}")
        return report(None)
    try:
        head = trusted_head(registry, scene.stream_id, trust)
        current = read_release(registry, head.release, scene.stream_id, scene.hierarchy_id)
    except HeadError as e:
        unverifiable = True
        find(e.rule, str(e))
        return report(None)
    except RegistryError as e:
        unverifiable = True
        find("current-release-unreadable", str(e))
        return report(None)
    try:
        basis = read_release(registry, scene.authored_against, scene.stream_id, scene.hierarchy_id)
    except RegistryError as e:
        basis = None
        unverifiable = True
        find("authored-release-unreadable", str(e))

    bound: dict[str, list[str]] = defaultdict(list)
    for prim, equipment_id in scene.prims:
        bound[equipment_id].append(prim)
    required = {e for e in current.definitions if _under(current.parents, e, scope_root)}
    if not required:
        find("scope-empty", f"no equipment with a target instance under {scope_root}")

    for equipment_id in sorted(required | bound.keys()):
        prims = sorted(bound.get(equipment_id, []))
        before = basis.definitions.get(equipment_id, frozenset()) if basis else None
        now = current.definitions.get(equipment_id, frozenset())
        if equipment_id not in current.parents:
            status = "unresolved"
            find("equipment-unresolved", "not in the current equipment hierarchy", equipment_id, prims)
        elif not prims:
            status = "missing"
            find("equipment-missing", "required equipment has no prim", equipment_id)
        elif before is None:
            status = "unverifiable"
        elif before != now:
            status = "definition-changed"
            find("definition-changed", "definitions differ from the authored release", equipment_id, prims)
        else:
            status = "match" if now else "no-definition"
        if len(prims) > 1:
            find("equipment-duplicate", f"{len(prims)} prims carry this id", equipment_id, prims)
        equipment.append({
            "equipmentInstanceId": equipment_id, "primPaths": prims, "status": status,
            "authoredDefinitions": None if before is None else _listed(before), "currentDefinitions": _listed(now),
        })
    return report(head)
