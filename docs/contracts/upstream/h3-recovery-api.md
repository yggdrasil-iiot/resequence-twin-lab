# H3 governance event recovery API (v1)

## Status

- **File:** `docs/contracts/h3-recovery-api.md`
- **Version:** 1
- **Accepted:** 2026-12-16
- **Owner:** `hermod`
- **Consumers:** `resequence-twin-lab` (pins this contract for work item T3)
- **Companion contract:** `r01-execution-instance.md`

## Why

A consumer that missed MQTT `NDATA` (offline, sequence gap, more than 256 held messages, or restart) needs to read the committed governance events of one stream from Hermod in position order, along with a snapshot of the latest state per key, and then continue from MQTT.

The recovery API is read-only: a `GET` never starts a workflow, never calls a device, and never sends MQTT.

R01 (`r01-execution-instance.md`) left auth and per-stream permissions for the recovery API open and required them to be decided before H3; this document decides them.

## D1 Endpoints

**Decision:** Implemented in `authoring-api` by a new `GovernanceEventController`.

- `GET /api/governance/events?stream=<id>&after=<position>&limit=<n>`:
  - `after` defaults to `0`. `limit` defaults to `100` with range `1..500`.
  - Returns committed events of that stream with `position > after`, ascending by `position`.
  - Response: `{"stream": "...", "events": [ ... ], "nextPosition": <position of the last returned event, or the request's after when the page is empty>, "hasMore": <true when the page is full and more events exist>}`.
  - Each event is the stored event body as sent on MQTT (the `GovernanceEvent` JSON in the `governance_event` ledger), including `schemaVersion`, `eventId`, `position`, `executionInstanceId`, `runId`, `runGeneration`, `eventSequence`, `atMillis` (`occurredAt`), `type`, `status`, `compOutcome`, and `nodes`. `compOutcome` is returned as stored; nothing is synthesized for an event that does not carry it.
- `GET /api/governance/snapshot?stream=<id>`:
  - Returns the latest terminal event per logical key of the stream and `"position"`, the stream position the snapshot was read at.
  - The snapshot and `position` come from one repeatable-read transaction, so an event committed during the read is either in the snapshot (position at or below the returned `position`) or on the next events page (position above it).
- Events without a stream (scope `"-"`, runs before a stream registry entry) are not served by stream; they are not part of any stream's recovery.
- Reads only: a `GET` never starts a workflow, never calls a device, and never sends MQTT.

## D2 Authentication

**Decision:** Static bearer tokens, one or more per consumer, read at startup from a file named by the environment variable `HERMOD_RECOVERY_TOKENS`.

- The file format is JSON lines: `{"consumer": "...", "sha256": "<hex of the token>", "streams": ["line-1", ...]}`.
- The server stores only the SHA-256 of each token and compares in constant time.
- Tokens and the token file contents are never logged or returned.
- When `HERMOD_RECOVERY_TOKENS` is unset, the endpoints are disabled (`404`), so no deployment serves events without auth by accident.

**Why:** One operator, few consumers, and no identity provider in the stack; a hashed static token is enough to make access explicit and auditable, and can be replaced later without changing the endpoints.

## D3 Authorization per stream

**Decision:** A token lists the streams it may read.

- A request for a stream the token does not list returns `403`, even when the stream exists; the response body never names other streams or carries their events.
- The stream must be registered (`HERMOD_STREAM_REGISTRY`, R01 D2); an unknown stream returns `404`.

## D4 Errors

**Decision:** Error responses use body `{"error": "<code>", "message": "<text>"}` with the following status codes:

- `401`: missing or invalid token (with `WWW-Authenticate: Bearer`).
- `403`: stream not allowed.
- `404`: unknown stream or endpoints disabled.
- `400`: `after < 0`, a non-integer `after` or `limit`, or `limit` outside `1..500`.

## D5 Retention

**Decision:** `410 Gone` is not returned in v1. If retention is added later, a cursor older than the oldest kept position returns `410` with a pointer to `/api/governance/snapshot`; that will be v2 of this contract.

**Why:** R01 D8 keeps every event (no retention).

## D6 Cutover

**Decision:** Per R01 D9, events stored before R01 (table `emitted_event`) are not served. A stream's first position is its first `governance_event` row. A consumer starting from `after=0` reads the whole R01 history of the stream.

## Tests

- **H3-01:** Paging — 205 events returned as 100, 100, 5, with no duplicate or gap; an empty page keeps the cursor.
- **H3-02:** Snapshot and next page cover an event committed during the snapshot.
- **H3-03:** `400`, `401`, and `403` (two streams with the same logical key; a token for one stream gets `403` on the other and zero items of the other in its own responses), and `410` not applicable in v1 (D5).
- **H3-04:** Workflow starts and device calls are equal before and after `GET`s; no token or key material appears in responses or logs.

## Not decided here

- Deployment-wide policies for more than one stream per consumer process.
- Token rotation tooling.
- Mutual TLS.
