"""bifrost_head against heads Bifrost signed (the fixtures) and heads re-signed here with test keys.

Re-signing is what separates the checks: a changed field under a stale signature only ever proves
the signature check. Each re-signed case has two good signatures and exactly one thing wrong.
"""

import base64
import dataclasses
import hashlib
import json
import shutil
import time
from concurrent.futures import ThreadPoolExecutor
from datetime import timedelta

import pytest
from cryptography.hazmat.primitives.asymmetric.ec import SECP256R1, generate_private_key
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

from viz import bifrost_head, usd_binding
from viz.bifrost_head import PAYLOAD_TYPE, HeadError, RegistryError, trusted_head
from viz.check_binding import main
from viz.tests.test_check_binding import build
from viz.tests.test_usd_binding import NOW, codes, registry, scene, write_trust

ATTESTATION = "mappings/head-attestations/line2.dsse.json"
HEAD = "mappings/heads/line2.json"


def public(key):
    der = key.public_key().public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo)
    return base64.b64encode(der).decode()


class Site:
    """A copied registry whose head this test can sign again, and a trust file for the test keys."""

    def __init__(self, folder):
        self.registry = folder / "registry"
        shutil.copytree(registry("revised"), self.registry)
        self.trust = write_trust(folder / "trust")
        self.keys = {"proposer": Ed25519PrivateKey.generate(), "approver": Ed25519PrivateKey.generate()}
        self.register(self.keys.items())
        self.envelope = json.loads((self.registry / ATTESTATION).read_bytes())
        self.statement = json.loads(base64.b64decode(self.envelope["payload"]))
        self.sign()

    def register(self, entries):
        lines = [json.dumps({"principal": name, "publicKey": public(key)}) for name, key in entries]
        (self.trust.trust_file.parent / "keys.jsonl").write_text("\n".join(lines) + "\n", encoding="utf-8")

    def sign(self, signers=("proposer", "approver"), **predicate):
        self.statement["predicate"].update(predicate)
        body = json.dumps(self.statement).encode()
        pae = b"DSSEv1 %d %s %d %s" % (len(PAYLOAD_TYPE), PAYLOAD_TYPE.encode(), len(body), body)
        self.envelope = {"payloadType": PAYLOAD_TYPE, "payload": base64.b64encode(body).decode(), "signatures": [
            {"keyid": s, "sig": base64.b64encode(self.keys[s].sign(pae)).decode()} for s in signers]}
        self.write()

    def write(self):
        (self.registry / ATTESTATION).write_text(json.dumps(self.envelope), encoding="utf-8")

    def renew(self, version):
        release = self.statement["predicate"]["release"]
        self.sign(headVersion=version, cause="renew", previous={"headVersion": version - 1, "release": release})

    def head(self, **trust):
        return trusted_head(self.registry, "line2", dataclasses.replace(self.trust, **trust))

    def refused(self, rule, **trust):
        state = self.trust.state_file
        before = state.read_bytes() if state.exists() else None
        with pytest.raises(HeadError) as e:
            self.head(**trust)
        assert e.value.rule == rule
        assert (state.read_bytes() if state.exists() else None) == before, "a refused head must not move the state"


@pytest.fixture
def site(tmp_path):
    return Site(tmp_path)


@pytest.mark.parametrize("case", ["revised", "republished"])
def test_a_head_signed_by_bifrost_is_trusted(tmp_path, case):
    trust = write_trust(tmp_path)
    head = trusted_head(registry(case), "line2", trust)
    assert (head.head_version, head.published_by, head.approved_by) == (2, "proposer", "approver")
    assert head.previously_trusted is None
    raw = (registry(case) / HEAD).read_bytes()
    assert json.loads(trust.state_file.read_bytes())["streams"] == {
        "line2": {"headVersion": 2, "headSha256": hashlib.sha256(raw).hexdigest()}}
    assert trusted_head(registry(case), "line2", trust).previously_trusted == 2


def test_a_resigned_head_is_trusted(site):
    """The baseline of every refusal below."""
    assert site.head().head_version == 2


def test_the_registrys_own_keys_are_not_consulted(site):
    """The registry copy still holds Bifrost's keys, not the ones that signed this head."""
    site.head()
    shutil.copy(site.registry / "identity/authorized-keys.jsonl", site.trust.trust_file.parent / "keys.jsonl")
    site.refused("head-attestation-signature")


# Signatures

def test_an_absent_attestation_is_refused(site):
    (site.registry / ATTESTATION).unlink()
    site.refused("head-attestation-missing")


@pytest.mark.parametrize("signers", [(), ("proposer",), ("approver",), ("proposer", "proposer")])
def test_two_signatures_are_needed(site, signers):
    site.sign(signers)
    site.refused("head-attestation-signature")


def test_signature_order_and_url_safe_base64_do_not_matter(site):
    site.sign(("approver", "proposer"))
    for s in site.envelope["signatures"]:
        s["sig"] = s["sig"].replace("+", "-").replace("/", "_")
    site.write()
    assert site.head().head_version == 2


@pytest.mark.parametrize("extra", [{"sig": "!!!"}, {"sig": 1}, {}, "x", {"sig": "AAAA"}])
def test_an_unusable_extra_signature_does_not_spoil_two_good_ones(site, extra):
    site.envelope["signatures"].insert(0, extra)
    site.write()
    assert site.head().head_version == 2


def test_an_envelope_with_a_duplicate_key_or_deep_nesting_is_refused(site):
    file = site.registry / ATTESTATION
    text = file.read_text(encoding="utf-8")
    for raw in (text.replace("{", '{"payloadType":"application/json",', 1), "[" * 100_000 + "]" * 100_000):
        file.write_text(raw, encoding="utf-8")
        site.refused("head-attestation-missing")


def test_one_key_registered_for_both_principals_is_refused(site):
    site.keys["approver"] = site.keys["proposer"]
    site.register(site.keys.items())
    site.sign()
    site.refused("head-attestation-signature")


def test_a_rotated_principal_may_hold_two_keys(site):
    site.register([("proposer", Ed25519PrivateKey.generate()), *site.keys.items()])
    assert site.head().head_version == 2


def test_a_changed_payload_or_type_breaks_the_signature(site):
    body = base64.b64decode(site.envelope["payload"])
    good = dict(site.envelope)
    site.envelope["payload"] = base64.b64encode(body + b" ").decode()
    site.write()
    site.refused("head-attestation-signature")
    site.envelope = {**good, "payloadType": "application/json"}
    site.write()
    site.refused("head-attestation-signature")


def test_a_signature_over_the_bare_payload_is_refused(site):
    body = base64.b64decode(site.envelope["payload"])
    for s in site.envelope["signatures"]:
        s["sig"] = base64.b64encode(site.keys[s["keyid"]].sign(body)).decode()
    site.write()
    site.refused("head-attestation-signature")


@pytest.mark.parametrize("change", [
    lambda t: t.write_text("{", encoding="utf-8"),
    lambda t: t.unlink(),
    lambda t: (t.parent / "keys.jsonl").unlink(),
    lambda t: (t.parent / "keys.jsonl").write_text('{"principal":"proposer","publicKey":"AAAA"}', encoding="utf-8"),
    lambda t: (t.parent / "keys.jsonl").write_text(
        json.dumps({"principal": "proposer", "publicKey": public(generate_private_key(SECP256R1()))}), encoding="utf-8"),
    lambda t: t.write_text('{"authorizedKeys":"keys.jsonl","streams":{"line2":{"publishers":"proposer","approvers":"approver"}}}',
                           encoding="utf-8"),
    lambda t: t.write_text('{"authorizedKeys":"keys.jsonl","streams":{"line2":{"publishers":[{}],"approvers":["approver"]}}}',
                           encoding="utf-8"),
], ids=["not-json", "absent", "no-keys", "bad-key", "other-algorithm", "names-not-lists", "not-names"])
def test_an_unusable_trust_file_is_refused(site, change):
    change(site.trust.trust_file)
    site.refused("head-trust-unreadable")


@pytest.mark.parametrize("changes", [{"publishers": ["other"]}, {"approvers": ["other"]}, {"stream": "line3"},
                                     {"publishers": ["approver"], "approvers": ["proposer"]}])
def test_signers_must_be_trusted_for_their_role_on_the_stream(tmp_path, changes):
    trust = write_trust(tmp_path, **changes)
    with pytest.raises(HeadError) as e:
        trusted_head(registry("revised"), "line2", trust)
    assert e.value.rule == "head-signer-untrusted"


# Statement and subject, all with good signatures

@pytest.mark.parametrize("predicate", [
    {"streamId": "line3"}, {"headVersion": 0, "previous": {"headVersion": -1, "release": {}}},
    {"headVersion": True}, {"headVersion": 2.0}, {"headVersion": "2"},
    {"headVersion": 2**63, "previous": {"headVersion": 2**63 - 1, "release": {}}},
    {"cause": "other"}, {"approvalId": "approval-1.0.0"}, {"expires": "2026-12-26T08:44:06Z"},
    {"signedAt": "2026-12-26"}, {"expires": "2027-02-30T00:00:00Z"}, {"previous": None}, {"previous": "x"},
    {"previous": {"headVersion": 2, "release": {}}}, {"previous": {"headVersion": True, "release": {}}},
    {"headVersion": 1}, {"extra": 1},
], ids=lambda p: "-".join(f"{k}={v}" for k, v in p.items())[:40])
def test_a_malformed_statement_is_refused(site, predicate):
    site.sign(**predicate)
    site.refused("head-attestation-statement")


@pytest.mark.parametrize("field", ["_type", "predicateType"])
def test_another_statement_type_is_refused(site, field):
    site.statement[field] = "https://example.org/other"
    site.sign()
    site.refused("head-attestation-statement")


def test_the_statement_must_be_about_this_head_and_release(site):
    good = json.dumps(site.statement)
    for change in (lambda s: s["subject"][0]["digest"].update(sha256="0" * 64),
                   lambda s: s["subject"][1]["digest"].update(sha256="0" * 64),
                   lambda s: s["subject"].pop(),
                   lambda s: s["subject"].reverse(),
                   lambda s: s["predicate"]["release"].update(version="1.0.0")):
        site.statement = json.loads(good)
        change(site.statement)
        site.sign()
        site.refused("head-attestation-subject")


def test_a_head_rewritten_to_an_older_approved_release_is_refused(site):
    """Both releases are genuine; only the signature says which one is current."""
    older = site.statement["predicate"]["previous"]["release"]
    (site.registry / HEAD).write_text(json.dumps(older), encoding="utf-8")
    site.refused("head-attestation-statement")  # the statement carries the approval of 1.1.0


def test_the_same_head_in_other_bytes_is_refused(site):
    head = site.registry / HEAD
    head.write_bytes(head.read_bytes() + b"\n")
    site.refused("head-attestation-subject")


# Version and expiry

def test_a_lower_version_than_the_trusted_one_is_a_rollback(site):
    second = (site.registry / ATTESTATION).read_bytes()
    site.renew(3)
    assert site.head().head_version == 3
    (site.registry / ATTESTATION).write_bytes(second)
    site.refused("head-rollback")


def test_the_trusted_version_moves_up(site):
    second = (site.registry / ATTESTATION).read_bytes()
    assert site.head().previously_trusted is None
    site.renew(3)
    assert site.head().previously_trusted == 2
    (site.registry / ATTESTATION).write_bytes(second)
    site.refused("head-rollback")


def test_checkers_sharing_a_state_file_never_lower_the_version(tmp_path, monkeypatch):
    """Two valid heads, 3 and 4. The one that reads the state first is held until the other could write."""
    folders = tmp_path / "a", tmp_path / "b"
    sites = [Site(f) for f in folders]
    for s, version in zip(sites, (3, 4), strict=True):
        s.renew(version)
    state = tmp_path / "shared.json"
    write = bifrost_head._write_state

    def slow_write(path, value):
        if value["streams"]["line2"]["headVersion"] == 3:
            time.sleep(0.5)
        write(path, value)

    monkeypatch.setattr(bifrost_head, "_write_state", slow_write)
    with ThreadPoolExecutor(2) as pool:
        older = pool.submit(sites[0].head, state_file=state)
        time.sleep(0.1)
        newer = pool.submit(sites[1].head, state_file=state)
        assert (older.result().head_version, newer.result().head_version) == (3, 4)
    assert json.loads(state.read_bytes())["streams"]["line2"]["headVersion"] == 4


def test_two_heads_with_one_version_are_a_fork(tmp_path):
    """revised and republished are both version 2, signed by the same keys, naming different releases."""
    trust = write_trust(tmp_path)
    trusted_head(registry("revised"), "line2", trust)
    before = trust.state_file.read_bytes()
    with pytest.raises(HeadError) as e:
        trusted_head(registry("republished"), "line2", trust)
    assert e.value.rule == "head-fork" and trust.state_file.read_bytes() == before


def test_other_streams_in_the_state_are_kept(site):
    other = {"headVersion": 7, "headSha256": "0" * 64}
    site.trust.state_file.write_text(json.dumps({"kind": "trusted-heads", "streams": {"line3": other}}), encoding="utf-8")
    site.head()
    assert json.loads(site.trust.state_file.read_bytes())["streams"]["line3"] == other


@pytest.mark.parametrize("raw", ["", "{}", '{"streams":{"line2":{"headVersion":"1","headSha256":"x"}}}'])
def test_a_damaged_state_does_not_restart_from_nothing(site, raw):
    site.trust.state_file.write_text(raw, encoding="utf-8")
    site.refused("head-state-unusable")


def test_a_state_that_cannot_be_written_is_refused(site):
    site.refused("head-state-unusable", state_file=site.trust.state_file.parent / "absent" / "state.json")


def test_expiry_and_clock_bounds(site):
    signed, expires = NOW, NOW + timedelta(days=2)
    site.sign(signedAt=signed.strftime("%Y-%m-%dT%H:%M:%SZ"), expires=expires.strftime("%Y-%m-%dT%H:%M:%SZ"))
    second = timedelta(seconds=1)
    site.refused("head-expired", now=expires)
    site.refused("head-clock-behind", now=signed - timedelta(hours=24) - second)
    assert site.head(now=signed - timedelta(hours=24)).head_version == 2
    assert site.head(now=expires - second).head_version == 2


# Through the judgement and the command line

@pytest.mark.parametrize("raw", [b"[]", b"{", b'{"id":"line2-release"}', b'{"id":1,"version":"1.0.0","sha256":"x"}'])
def test_a_malformed_head_file_is_a_registry_error(site, raw):
    (site.registry / HEAD).write_bytes(raw)
    with pytest.raises(RegistryError):
        site.head()


def test_a_head_naming_an_altered_release_is_a_registry_error(site):
    file = site.registry / "mappings/releases/line2-release/1.1.0/release.json"
    file.write_bytes(file.read_bytes() + b" ")
    with pytest.raises(RegistryError):
        site.head()
    assert not site.trust.state_file.exists()


def test_an_untrusted_head_judges_no_equipment(site):
    trust = dataclasses.replace(site.trust, now=NOW + timedelta(days=365))
    report = usd_binding.judge(scene(), site.registry, "line2", trust)
    assert (report["exitCode"], codes(report)) == (2, [("head-expired", None)])
    assert (report["equipment"], report["current"], report["head"]) == ([], None, None)


def test_the_report_says_which_head_was_trusted_and_until_when(site):
    report = usd_binding.judge(scene(), site.registry, "line2", site.trust)
    assert report["head"] == {
        "headVersion": 2, "signedAt": "2026-12-26T08:44:06Z", "expires": "2027-03-26T08:44:06Z",
        "publishedBy": "proposer", "approvedBy": "approver", "previouslyTrustedVersion": None,
        "checkedAt": "2026-12-27T00:00:00Z"}


def test_the_command_uses_the_real_clock_by_default(tmp_path, site):
    """The re-signed head expired long ago, so the real clock refuses it."""
    site.sign(signedAt="2020-01-01T00:00:00Z", expires="2020-01-02T00:00:00Z")
    out = tmp_path / "report.json"
    code = main([str(build(tmp_path / "scene.usda")), "--registry", str(site.registry), "--scope-root", "line2",
                 "--head-trust", str(site.trust.trust_file), "--trusted-heads", str(site.trust.state_file), "--out", str(out)])
    assert (code, codes(json.loads(out.read_bytes()))) == (2, [("head-expired", None)])
