"""Reads the current head of a Bifrost mapping stream and decides whether to trust it.

A head says which release is current. Bifrost signs it with two keys (DSSE envelope, in-toto
Statement v1) and gives it a version that only goes up and an expiry. This module follows the steps
Bifrost's docs/MAPPING-PUBLICATION.md lists for an outside verifier and uses no Bifrost code.

The keys, and who may sign which stream, come from a trust file the operator of this checker keeps.
The registry's own identity/ is not read: whoever can replace a head there can replace the keys too.
The highest version trusted so far is kept in a state file and moves up after each verified head.
On the first run there is no state, and the version found is taken as the starting point.
"""

from __future__ import annotations

import base64
import hashlib
import json
import os
import re
from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any

from cryptography.exceptions import InvalidSignature, UnsupportedAlgorithm
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
from cryptography.hazmat.primitives.serialization import load_der_public_key

PAYLOAD_TYPE = "application/vnd.in-toto+json"
STATEMENT = "https://in-toto.io/Statement/v1"
PREDICATE = "https://github.com/yggdrasil-iiot/bifrost/attestation/mapping-head/v1"
MAX_HEAD_VERSION = 2**63 - 1  # a Java long in Bifrost
CLOCK_SKEW = timedelta(hours=24)  # the same allowance as Bifrost's verify-head

_FIELDS = {"streamId", "headVersion", "expires", "signedAt", "cause", "release", "previous", "approvalId",
           "publishedBy", "approvedBy"}
_ID = re.compile(r"[a-z][a-z0-9._-]{0,127}")
_VERSION = re.compile(r"(0|[1-9][0-9]*)(\.(0|[1-9][0-9]*)){2}")
_SHA256 = re.compile(r"[0-9a-f]{64}")
_INSTANT = re.compile(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z")


class RegistryError(Exception):
    """A published file is missing, altered or not what its pin says."""


class HeadError(Exception):
    """The head is not trusted. ``rule`` names the check that failed."""

    def __init__(self, rule: str, detail: str):
        super().__init__(detail)
        self.rule = rule


@dataclass(frozen=True)
class ReleaseRef:
    id: str
    version: str
    sha256: str

    def validate(self) -> None:
        for value, pattern in ((self.id, _ID), (self.version, _VERSION), (self.sha256, _SHA256)):
            if not isinstance(value, str) or not pattern.fullmatch(value):
                raise RegistryError("invalid release reference")

    @property
    def folder(self) -> str:
        return f"releases/{self.id}/{self.version}"


@dataclass(frozen=True)
class HeadTrust:
    """``trust_file`` is written by the operator, ``state_file`` by this module; ``now`` is the clock."""

    trust_file: Path
    state_file: Path
    now: datetime


@dataclass(frozen=True)
class TrustedHead:
    release: ReleaseRef
    head_version: int
    signed_at: str
    expires: str
    published_by: str
    approved_by: str
    previously_trusted: int | None

    def report(self, now: datetime) -> dict:
        return {"headVersion": self.head_version, "signedAt": self.signed_at, "expires": self.expires,
                "publishedBy": self.published_by, "approvedBy": self.approved_by,
                "previouslyTrustedVersion": self.previously_trusted,
                "checkedAt": now.astimezone(UTC).strftime("%Y-%m-%dT%H:%M:%SZ")}


def read_file(root: Path, relative: str) -> bytes:
    parts = relative.split("/")
    if any(p in ("", ".", "..") or "\\" in p or ":" in p for p in parts):
        raise RegistryError(f"unsafe path {relative}")
    try:
        return root.joinpath(*parts).read_bytes()
    except OSError as e:
        raise RegistryError(f"cannot read {relative}") from e


def _unique(pairs: list[tuple[str, Any]]) -> dict:
    value = dict(pairs)
    if len(value) != len(pairs):
        raise ValueError("duplicate key")
    return value


def parse_json(raw: bytes | str) -> Any:
    """Like Bifrost, refuses duplicate keys. Every failure is a ValueError, too deep nesting included."""
    try:
        return json.loads(raw, object_pairs_hook=_unique)
    except RecursionError as e:
        raise ValueError("nested too deeply") from e


def parse_object(raw: bytes, what: str) -> dict:
    try:
        value = parse_json(raw)
    except ValueError as e:
        raise RegistryError(f"{what} is not JSON") from e
    if not isinstance(value, dict):
        raise RegistryError(f"{what} is not a JSON object")
    return value


def pinned(raw: bytes, sha256: str, what: str) -> bytes:
    if hashlib.sha256(raw).hexdigest() != sha256:
        raise RegistryError(f"{what} does not hash to its pin")
    return raw


def _require(condition: bool, rule: str, detail: str) -> None:
    if not condition:
        raise HeadError(rule, detail)


def _signers(trust_file: Path, stream_id: str) -> tuple[dict[str, list[Ed25519PublicKey]], set[str], set[str]]:
    """Every registered key per principal, and who may publish and approve this stream.

    A key's validity window limits what it may sign, not what it signed earlier, so it is not applied
    here (as in Bifrost). To stop trusting a key, remove its line from the operator's copy.
    """
    try:
        trust = parse_json(trust_file.read_bytes())
        stream = trust["streams"].get(stream_id)
        lines = (trust_file.parent / trust["authorizedKeys"]).read_text(encoding="utf-8").splitlines()
        keys: dict[str, list[Ed25519PublicKey]] = {}
        for entry in (parse_json(line) for line in lines if line.strip()):
            key = load_der_public_key(base64.b64decode(entry["publicKey"], validate=True))
            if not isinstance(key, Ed25519PublicKey):
                raise ValueError("a registered key is not Ed25519")
            keys.setdefault(entry["principal"], []).append(key)
        if stream is not None:
            publishers, approvers = stream["publishers"], stream["approvers"]
            if not all(isinstance(names, list) and all(isinstance(n, str) for n in names)
                       for names in (publishers, approvers)):
                raise ValueError("publishers and approvers must be lists of names")
    except (OSError, ValueError, KeyError, TypeError, AttributeError, UnsupportedAlgorithm) as e:
        raise HeadError("head-trust-unreadable", f"cannot use the trust file: {e!r}") from e
    _require(stream is not None, "head-signer-untrusted", f"the trust file does not list stream {stream_id}")
    return keys, set(publishers), set(approvers)


@contextmanager
def _locked(state_file: Path) -> Iterator[None]:
    """One checker at a time from reading the state to writing it, or a slower one could lower the version."""
    try:
        with open(state_file.with_name(state_file.name + ".lock"), "a+b") as lock:
            if os.name == "nt":
                import msvcrt
                lock.seek(0)
                msvcrt.locking(lock.fileno(), msvcrt.LK_LOCK, 1)  # gives up after about 10 seconds
                try:
                    yield
                finally:
                    lock.seek(0)
                    msvcrt.locking(lock.fileno(), msvcrt.LK_UNLCK, 1)
            else:
                import fcntl
                fcntl.flock(lock, fcntl.LOCK_EX)
                yield
    except OSError as e:
        raise HeadError("head-state-unusable", f"cannot lock the trusted-heads file: {e!r}") from e


def _read_state(state_file: Path) -> dict:
    """An absent file is a first run. A damaged one is refused, or damaging it would reset the version."""
    try:
        state = parse_json(state_file.read_bytes())
        for entry in state["streams"].values():
            if not _is_version(entry["headVersion"]) or not _SHA256.fullmatch(entry["headSha256"]):
                raise ValueError("malformed entry")
        return state
    except FileNotFoundError:
        return {"kind": "trusted-heads", "streams": {}}
    except (OSError, ValueError, KeyError, TypeError, AttributeError) as e:
        raise HeadError("head-state-unusable", f"cannot use the trusted-heads file: {e!r}") from e


def _write_state(state_file: Path, state: dict) -> None:
    pending = state_file.with_name(state_file.name + ".pending")
    try:
        pending.write_text(json.dumps(state, indent=2) + "\n", encoding="utf-8", newline="\n")
        os.replace(pending, state_file)
    except OSError as e:
        raise HeadError("head-state-unusable", f"cannot write the trusted-heads file: {e!r}") from e


def _is_version(value: object) -> bool:
    return type(value) is int and 1 <= value <= MAX_HEAD_VERSION


def _decode(value: str) -> bytes:
    """DSSE allows standard and URL-safe Base64."""
    return base64.b64decode(value.replace("-", "+").replace("_", "/"), validate=True)


def _signing_key(keys: list[Ed25519PublicKey], signatures: list, message: bytes) -> bytes | None:
    """Which of the keys signed the message. An unusable signature entry does not spoil the others."""
    for key in keys:
        for signature in signatures:
            try:
                key.verify(_decode(signature["sig"]), message)
            except (InvalidSignature, KeyError, TypeError, ValueError, AttributeError):
                continue
            return key.public_bytes_raw()
    return None


def _verified_payload(envelope: dict, keys: dict[str, list[Ed25519PublicKey]]) -> dict:
    """The statement, once the two principals it names have signed these very bytes with different keys."""
    try:
        payload_type, body = envelope["payloadType"], _decode(envelope["payload"])
        signatures = list(envelope["signatures"])
        statement = parse_json(body)
        names = statement["predicate"]["publishedBy"], statement["predicate"]["approvedBy"]
        if not all(isinstance(n, str) for n in names):
            raise ValueError("a signer name is not a string")
    except (KeyError, TypeError, ValueError, AttributeError) as e:
        raise HeadError("head-attestation-statement", f"the head attestation is malformed: {e!r}") from e
    _require(payload_type == PAYLOAD_TYPE, "head-attestation-signature", "unexpected payload type")
    # DSSE signs PAE(type, body), never the bare payload.
    message = f"DSSEv1 {len(PAYLOAD_TYPE)} {PAYLOAD_TYPE} {len(body)} ".encode() + body
    used = [_signing_key(keys.get(name, []), signatures, message) for name in names]
    for name, key in zip(names, used, strict=True):
        _require(key is not None, "head-attestation-signature", f"no signature verifies for {name}")
    _require(used[0] != used[1], "head-attestation-signature", "both signatures come from one key")
    return statement


def _instant(value: object) -> datetime:
    if not isinstance(value, str) or not _INSTANT.fullmatch(value):
        raise ValueError(f"not a UTC second: {value!r}")
    return datetime.strptime(value, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=UTC)


def _check_statement(statement: dict, stream_id: str, head: dict, head_sha256: str, approval_id: object) -> dict:
    """The predicate, after checking that it describes exactly this head file and its release."""
    predicate = statement["predicate"]
    try:
        version, previous = predicate["headVersion"], predicate["previous"]
        well_formed = (
            statement.keys() == {"_type", "subject", "predicateType", "predicate"}
            and (statement["_type"], statement["predicateType"]) == (STATEMENT, PREDICATE)
            and predicate.keys() == _FIELDS and predicate["streamId"] == stream_id
            and _is_version(version)
            and predicate["cause"] in ("publish", "renew", "migrate")
            and predicate["approvalId"] == approval_id
            and _instant(predicate["signedAt"]) < _instant(predicate["expires"])
            # Version 1 starts the chain; every later one names the version it replaced.
            and (previous is None if version == 1 else
                 previous.keys() == {"headVersion", "release"} and type(previous["headVersion"]) is int
                 and previous["headVersion"] == version - 1 and isinstance(previous["release"], dict)))
    except (KeyError, TypeError, ValueError, AttributeError) as e:
        raise HeadError("head-attestation-statement", f"the head statement is malformed: {e!r}") from e
    _require(well_formed, "head-attestation-statement", "the head statement is malformed or names another approval")
    ref = ReleaseRef(**head)
    subject = [{"name": f"heads/{stream_id}.json", "digest": {"sha256": head_sha256}},
               {"name": f"{ref.folder}/release.json", "digest": {"sha256": ref.sha256}}]
    _require(predicate["release"] == head and statement["subject"] == subject, "head-attestation-subject",
             "the head attestation is for another head or release")
    return predicate


def trusted_head(registry: Path, stream_id: str, trust: HeadTrust) -> TrustedHead:
    """Verifies the stream's head and records its version, or raises HeadError or RegistryError."""
    if not _ID.fullmatch(stream_id):
        raise RegistryError("invalid stream id")
    raw = read_file(registry, f"mappings/heads/{stream_id}.json")
    head = parse_object(raw, "head")
    if head.keys() != {"id", "version", "sha256"}:
        raise RegistryError("head does not hold exactly id, version and sha256")
    ref = ReleaseRef(**head)
    ref.validate()
    release = parse_object(
        pinned(read_file(registry, f"mappings/{ref.folder}/release.json"), ref.sha256, "release.json"), "release.json")
    try:
        approval_id = release["approval"]["payload"]["approvalId"]
    except (KeyError, TypeError) as e:
        raise RegistryError("release.json names no approval") from e

    keys, publishers, approvers = _signers(trust.trust_file, stream_id)
    try:
        envelope = parse_object(read_file(registry, f"mappings/head-attestations/{stream_id}.dsse.json"), "attestation")
    except RegistryError as e:
        raise HeadError("head-attestation-missing", str(e)) from e
    head_sha256 = hashlib.sha256(raw).hexdigest()
    predicate = _check_statement(_verified_payload(envelope, keys), stream_id, head, head_sha256, approval_id)
    published_by, approved_by = predicate["publishedBy"], predicate["approvedBy"]
    _require(published_by in publishers and approved_by in approvers, "head-signer-untrusted",
             f"{published_by} and {approved_by} are not a trusted publisher and approver of {stream_id}")

    _require(_instant(predicate["signedAt"]) <= trust.now + CLOCK_SKEW, "head-clock-behind",
             f"signed at {predicate['signedAt']}, more than 24 hours after this clock")
    _require(trust.now < _instant(predicate["expires"]), "head-expired", f"the head expired at {predicate['expires']}")
    version = predicate["headVersion"]
    with _locked(trust.state_file):
        state = _read_state(trust.state_file)
        seen = state["streams"].get(stream_id)
        if seen:
            _require(version >= seen["headVersion"], "head-rollback",
                     f"head version {version} is below {seen['headVersion']}, already trusted")
            _require(version > seen["headVersion"] or head_sha256 == seen["headSha256"], "head-fork",
                     f"another head was already trusted as version {version}")
        # Recorded before the release payload is read: once a newer head is known to be signed, an
        # older one stays refused even if the newer release turns out to be damaged on this disk.
        if not seen or version > seen["headVersion"]:
            state["streams"][stream_id] = {"headVersion": version, "headSha256": head_sha256}
            _write_state(trust.state_file, state)
    return TrustedHead(ref, version, predicate["signedAt"], predicate["expires"], published_by, approved_by,
                       seen["headVersion"] if seen else None)
