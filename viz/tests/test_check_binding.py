"""check_binding end to end: real .usda files, the command line, and the report it writes."""

import hashlib
import json

import pytest
from pxr import Sdf, Usd, UsdGeom

from viz.check_binding import EQUIPMENT, bind_equipment, main, write_scene_values
from viz.tests.test_usd_binding import BASE, EQUIPMENT as IDS, NOW, codes, registry, write_trust

# The expected prim-to-equipment table lives here only: no approved document states it, so the
# checker neither reads it nor puts it in its report.
GOLDEN = {f"/World/Cell/{e}": e for e in IDS}


def build(path, bindings=GOLDEN, edit=None):
    stage = Usd.Stage.CreateInMemory()
    world = UsdGeom.Xform.Define(stage, "/World").GetPrim()
    stage.SetDefaultPrim(world)
    write_scene_values(world, "line2", "line2-plant", BASE)
    for prim, equipment_id in bindings.items():
        bind_equipment(UsdGeom.Cube.Define(stage, prim).GetPrim(), equipment_id)
    if edit:
        edit(stage)
    stage.GetRootLayer().Export(str(path))
    return path


def run(tmp_path, case="revised", scene=None, **kwargs):
    scene = scene or build(tmp_path / "scene.usda", **kwargs)
    out = tmp_path / "usd-binding-report.json"
    trust = write_trust(tmp_path / "trust")
    code = main([str(scene), "--registry", str(registry(case)), "--scope-root", "line2", "--out", str(out),
                 "--head-trust", str(trust.trust_file), "--trusted-heads", str(trust.state_file)], now=NOW)
    report = json.loads(out.read_text(encoding="utf-8"))
    assert report["exitCode"] == code
    return code, report


def test_only_nutrunner2_is_refused_after_the_revision(tmp_path):
    code, report = run(tmp_path)
    assert (code, codes(report)) == (1, [("definition-changed", "nutrunner2")])
    assert report["findings"][0]["primPaths"] == ["/World/Cell/nutrunner2"]
    assert report["sceneSha256"] == hashlib.sha256((tmp_path / "scene.usda").read_bytes()).hexdigest()


def test_the_same_scene_matches_a_release_that_changed_no_definition(tmp_path):
    assert run(tmp_path, "republished")[0] == 0


def test_the_attributes_are_custom_uniform_strings(tmp_path):
    text = build(tmp_path / "scene.usda").read_text(encoding="utf-8")
    assert 'custom uniform string yggdrasil:equipmentInstanceId = "nutrunner2"' in text
    assert f'custom uniform string yggdrasil:authoredRelease:sha256 = "{BASE.sha256}"' in text


def test_a_deactivated_prim_still_counts(tmp_path):
    def edit(stage):
        bind_equipment(stage.DefinePrim("/World/Hidden"), "station1")
        stage.GetPrimAtPath("/World/Hidden").SetActive(False)
    code, report = run(tmp_path, "republished", edit=edit)
    assert (code, codes(report)) == (1, [("equipment-duplicate", "station1")])


def test_swapped_ids_pass_the_checker_but_not_the_golden_table(tmp_path):
    """Known limit: invert the first assertion when prim-to-equipment pairs become an approved document."""
    swapped = {**GOLDEN, "/World/Cell/station2": "station3", "/World/Cell/station3": "station2"}
    code, report = run(tmp_path, "republished", bindings=swapped)
    assert code == 0
    found = {p: e["equipmentInstanceId"] for e in report["equipment"] for p in e["primPaths"]}
    assert found != GOLDEN


def _other(stage):
    return stage.DefinePrim("/World/Other")


def _variant(stage):
    variants = _other(stage).GetVariantSets().AddVariantSet("look")
    variants.AddVariant("a")


@pytest.mark.parametrize("edit", [
    lambda s: s.GetRootLayer().subLayerPaths.append("other.usda"),
    lambda s: _other(s).GetReferences().AddReference("other.usda"),
    lambda s: _other(s).GetReferences().AddInternalReference("/World/Cell"),
    lambda s: _other(s).GetPayloads().AddPayload("other.usda"),
    lambda s: _other(s).GetInherits().AddInherit("/World/Cell"),
    _variant,
    lambda s: s.ClearDefaultPrim(),
    lambda s: s.GetPrimAtPath("/World").RemoveProperty("yggdrasil:streamId"),
    lambda s: _other(s).CreateAttribute(EQUIPMENT, Sdf.ValueTypeNames.Int).Set(3),
    lambda s: s.GetPrimAtPath("/World/Cell/station1").GetAttribute(EQUIPMENT).Set("station2", 1.0),
], ids=["sublayer", "reference", "internal-reference", "payload", "inherit", "variant", "no-default-prim",
        "no-stream", "not-a-string", "time-sampled"])
def test_scenes_that_are_not_one_plain_layer_are_unverifiable(tmp_path, edit):
    code, report = run(tmp_path, "republished", edit=edit)
    assert (code, codes(report)) == (2, [("scene-unreadable", None)])


@pytest.mark.parametrize("raw", [b"", b"#usda 1.0\n(", b"PXR-USDC\x00\x01", b"#usda 1.0\n\xff"])
def test_bytes_that_are_not_a_scene_are_unverifiable(tmp_path, raw):
    scene = tmp_path / "bad.usda"
    scene.write_bytes(raw)
    assert run(tmp_path, scene=scene)[0] == 2


def test_a_missing_scene_is_unverifiable(tmp_path):
    code, report = run(tmp_path, scene=tmp_path / "absent.usda")
    assert (code, report["sceneSha256"]) == (2, None)
