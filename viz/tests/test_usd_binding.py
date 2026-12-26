"""usd_binding against two signed Bifrost registries copied into tests/fixtures/definition-revision.

``revised`` changes one definition (tool-model, used by nutrunner2 only); ``republished`` publishes
a new release without changing any definition. No USD library is needed.
"""

import dataclasses
import hashlib
import json
import shutil
from datetime import UTC, datetime
from pathlib import Path

import pytest

from viz import usd_binding
from viz.bifrost_head import HeadTrust, ReleaseRef
from viz.usd_binding import SceneBinding

FIXTURES = Path(__file__).parent / "fixtures" / "definition-revision"
SUMMARY = json.loads((FIXTURES / "summary.json").read_text(encoding="utf-8"))
BASE = ReleaseRef(**SUMMARY["cases"]["base"]["head"])
EQUIPMENT = ("nutrunner1", "nutrunner2", "station1", "station2", "station3")
BASE_DIR = "mappings/releases/line2-release/1.0.0"
# Inside the signed window of the fixtures. They expire on 2027-03-26, so no test reads the real clock.
NOW = datetime(2026, 12, 27, tzinfo=UTC)


def write_trust(folder, publishers=("proposer",), approvers=("approver",), stream="line2"):
    """The operator's own copy of the keys, outside the registry under test."""
    folder.mkdir(parents=True, exist_ok=True)
    shutil.copy(FIXTURES / "revised/registry/identity/authorized-keys.jsonl", folder / "keys.jsonl")
    document = {"authorizedKeys": "keys.jsonl", "streams": {stream: {"publishers": publishers, "approvers": approvers}}}
    (folder / "head-trust.json").write_text(json.dumps(document), encoding="utf-8")
    return HeadTrust(folder / "head-trust.json", folder / "trusted-heads.json", NOW)


@pytest.fixture
def judge(tmp_path):
    trust = write_trust(tmp_path / "trust")
    return lambda scene, registry, root: usd_binding.judge(scene, registry, root, trust)


def scene(prims=None, **changes):
    prims = tuple((f"/World/Line/{e}", e) for e in EQUIPMENT) if prims is None else tuple(prims)
    return dataclasses.replace(SceneBinding("1.0.0", "line2", "line2-plant", BASE, prims, "0" * 64), **changes)


def registry(case):
    return FIXTURES / case / "registry"


@pytest.fixture
def copied(tmp_path):
    shutil.copytree(registry("revised"), tmp_path / "registry")
    return tmp_path / "registry"


def codes(report):
    return [(f["code"].removeprefix("usd-binding."), f["equipmentInstanceId"]) for f in report["findings"]]


def statuses(report):
    return {e["equipmentInstanceId"]: e["status"] for e in report["equipment"]}


def test_fixture_bytes_equal_their_pins():
    lines = (FIXTURES / "SHA256SUMS").read_text(encoding="utf-8").splitlines()
    pins = {name.lstrip("*"): sha for sha, name in (line.split(None, 1) for line in lines)}
    files = {p.relative_to(FIXTURES).as_posix(): p for c in ("revised", "republished")
             for p in (FIXTURES / c).rglob("*") if p.is_file()}
    assert files.keys() == pins.keys()
    assert {n: hashlib.sha256(p.read_bytes()).hexdigest() for n, p in files.items()} == pins


def test_only_the_equipment_whose_definition_changed_is_reported(judge):
    report = judge(scene(), registry("revised"), "line2")
    assert (report["exitCode"], codes(report)) == (1, [("definition-changed", "nutrunner2")])
    assert statuses(report) == {**dict.fromkeys(EQUIPMENT, "match"), "nutrunner2": "definition-changed"}
    assert report["findings"][0]["primPaths"] == ["/World/Line/nutrunner2"]
    row, = [e for e in report["equipment"] if e["equipmentInstanceId"] == "nutrunner2"]
    assert [d["version"] for d in row["authoredDefinitions"] + row["currentDefinitions"]] == ["1.0.0", "1.1.0"]


def test_a_new_release_without_a_definition_change_matches(judge):
    report = judge(scene(), registry("republished"), "line2")
    assert (report["exitCode"], report["findings"]) == (0, [])
    assert report["current"]["version"] == "1.0.1"


def test_a_scene_authored_against_the_current_release_matches(judge):
    current = ReleaseRef(**SUMMARY["cases"]["revised"]["head"])
    assert judge(scene(authored_against=current), registry("revised"), "line2")["exitCode"] == 0


def test_removing_an_id_or_prim_is_reported_as_missing(judge):
    prims = [p for p in scene().prims if p[1] != "nutrunner2"]
    report = judge(scene(prims), registry("revised"), "line2")
    assert (report["exitCode"], codes(report)) == (1, [("equipment-missing", "nutrunner2")])


def test_scope_limits_the_required_equipment(judge):
    prims = [p for p in scene().prims if p[1] in ("station1", "nutrunner1", "nutrunner2")]
    assert judge(scene(prims), registry("republished"), "station1")["exitCode"] == 0


@pytest.mark.parametrize("root", ["no-such-equipment", ""])
def test_an_empty_scope_is_refused(judge, root):
    report = judge(scene(), registry("republished"), root)
    assert (report["exitCode"], codes(report)) == (1, [("scope-empty", None)])


def test_unknown_and_duplicate_ids_are_reported(judge):
    prims = [*scene().prims, ("/World/Extra", "press9"), ("/World/Copy", "station3")]
    report = judge(scene(prims), registry("republished"), "line2")
    assert codes(report) == [("equipment-unresolved", "press9"), ("equipment-duplicate", "station3")]


def test_equipment_without_a_target_instance_is_not_called_a_match(judge):
    report = judge(scene([*scene().prims, ("/World/Line", "line2")]), registry("republished"), "line2")
    assert report["exitCode"] == 0 and statuses(report)["line2"] == "no-definition"


def test_swapped_ids_pass_known_limit(judge):
    """station2 and station3 share a definition. No approved document says which prim is which
    equipment, so the checker cannot see the swap. Invert this when such a document exists."""
    swap = {"station2": "station3", "station3": "station2"}
    prims = [(path, swap.get(e, e)) for path, e in scene().prims]
    assert judge(scene(prims), registry("republished"), "line2")["exitCode"] == 0


def test_an_unreadable_authored_release_never_yields_a_match(judge, copied):
    shutil.rmtree(copied / BASE_DIR)
    report = judge(scene(scene().prims[1:]), copied, "line2")
    assert report["exitCode"] == 2
    assert codes(report) == [("authored-release-unreadable", None), ("equipment-missing", "nutrunner1")]
    assert set(statuses(report).values()) == {"missing", "unverifiable"}


@pytest.mark.parametrize("path", ["release.json", "payload/semantics/tool.json", "payload/data/manual-line2.txt"])
def test_an_altered_file_of_the_authored_release_is_unverifiable(judge, copied, path):
    file = copied / BASE_DIR / path
    file.write_bytes(file.read_bytes() + b" ")
    report = judge(scene(), copied, "line2")
    assert (report["exitCode"], codes(report)) == (2, [("authored-release-unreadable", None)])


def test_an_altered_current_release_is_unverifiable(judge, copied):
    file = copied / "mappings/releases/line2-release/1.1.0/payload/targets/station1.json"
    file.write_bytes(file.read_bytes().replace(b"Station 1", b"Station 9"))
    report = judge(scene(), copied, "line2")
    assert (report["exitCode"], codes(report), report["equipment"]) == (2, [("current-release-unreadable", None)], [])


@pytest.mark.parametrize("change", [
    {"stream_id": "../heads/line2"}, {"stream_id": "other"}, {"hierarchy_id": "other"}, {"rule_version": "2.0.0"},
    {"authored_against": dataclasses.replace(BASE, version="../1.0.0")},
    {"authored_against": dataclasses.replace(BASE, sha256="0" * 64)},
])
def test_scene_values_that_do_not_resolve_are_unverifiable(judge, change):
    assert judge(scene(**change), registry("republished"), "line2")["exitCode"] == 2


def test_the_report_is_json(judge):
    report = judge(scene(), registry("revised"), "line2")
    assert json.loads(json.dumps(report)) == report
