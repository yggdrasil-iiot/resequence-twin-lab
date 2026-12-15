# R01: execution instance, generation and ledger preservation (v1)

## Status

- **File:** `docs/contracts/r01-execution-instance.md`
- **Version:** 1
- **Accepted:** 2026-12-16
- **Owner:** `hermod` (producer of governance events)
- **Consumers:** `resequence-twin-lab` (subscribes to governance events and will call the recovery API)
- **Companion contract:** `r02-command-tracking.md`

Consumers keep a copy of this file and record its SHA-256 next to the tests that implement it. Any change to this contract is a new version.

## Why

The Yggdrasil implementation plan (work items H2, H3, T2, and T3; review item R01) needs every governance event and every compensation record to name the execution it belongs to. Today, an engine run id can be reused, so a later run can overwrite or erase the record of an earlier one.

## Today

Facts from the current `hermod` code:

- `POST /workflows/{name}/{version}/run` takes an optional `runId`; if omitted, it generates a random UUID. The engine-effective `workflowId` is recorded in `run_index`, whose primary key is `run_id`.
- Under Temporal, `POST /runs/{runId}/retry` re-attempts a `PARKED` node inside the same workflow (resume).
- Under Conductor, retry re-runs the whole workflow under the same `workflowId` (`ConductorStarter.rerunFromStart` via `rerunWorkflow`), and `ConductorEnginePort.signalRetry` first calls `ledger.clearForWorkflow(workflowId)`, deleting the earlier attempt's compensation rows.
- `comp_ledger` has primary key `(workflow_id, node_id)`. Rows are appended with `ON CONFLICT DO NOTHING`, and compensation targets are read with `NOT compensated`. Removing only the delete would cause a re-run's rows to silently not be recorded.
- `emitted_event` has primary key `(run_id, event_type)`, so a second execution under the same run id cannot emit its own terminal event.
- The retry request body carries only `nodeId`; there is no request id.
- Hermod has no notion of equipment or stream. The staged setpoint list used for events is global, and one emit session uses one Sparkplug group and edge (`HERMOD_EMIT_GROUP`, `HERMOD_EMIT_EDGE`).
- The authoring API has no authentication or authorization code.

## Decisions

**D1. Two identifiers.** `executionInstanceId` is a UUID that Hermod issues; it is the primary key for every ledger (governance events, compensation, and command attempts). `runGeneration` is a per-stream counter recorded on the same row. In v1, one execution instance belongs to exactly one stream, so `(stream, runGeneration)` and `executionInstanceId` identify the same thing. Ledgers store `executionInstanceId`.

**D2. Stream registry.** A Hermod deployment serves streams listed in a registry file owned by `hermod`; v1 allows exactly one stream per deployment. Each entry has `streamId`, Sparkplug group, Sparkplug edge, and `equipmentRef`. Governance events, the recovery API, and the twin's mapping all use the same entry. The twin keeps a copy of the registry file and its SHA-256. Serving two equipment means two deployments (two streams).

**D3. Issue time and concurrency.** `executionInstanceId` and `runGeneration` are issued and stored in one transaction, with the stream counter row locked, before the engine is asked to start or re-run. A row in state `PENDING_START` links them to the request id so a crash between the database write and the engine call can be recovered with the same request id. In v1, one non-terminal execution is allowed per stream; a start request while one is active is refused with `409`. With that rule, a larger generation is always the later execution.

**D4. Resume versus full re-run.** A resume (Temporal retry of a `PARKED` node) keeps `executionInstanceId` and `runGeneration`. A full re-run (Conductor `rerunWorkflow`) gets a new `executionInstanceId` and a new `runGeneration`. Abort issues nothing new.

**D5. Request id.** `POST /workflows/{name}/{version}/run` and `POST /runs/{runId}/retry` require the `Idempotency-Key` header; a request without it is refused with `400`. The key is unique per stream. A repeated key returns the execution instance already linked to it and does not start or re-run again.

**D6. Terminal uniqueness.** Each execution instance has at most one `RECONCILING` event and at most one terminal event (`CONFIRMED` or `RECON_FAILED`), enforced by a unique constraint on `(executionInstanceId, terminal flag)`. Hermod never emits two different terminal events for one instance; conflicting terminal events exist only as legacy input and in the twin's defensive tests.

**D7. New metrics.** Existing metrics keep their names and types (`Governance/LastRunId`, `Governance/LastEventTimestamp`, `Setpoint/*`, and the others). The following new metrics are declared in `NBIRTH` and sent in `NDATA`:

| Metric | Type | Notes |
| --- | --- | --- |
| `Governance/Stream` | `String` | |
| `Governance/EventId` | `String` | |
| `Governance/ExecutionInstanceId` | `String` | |
| `Governance/RunGeneration` | `Int64` | |
| `Governance/EventSequence` | `Int32` | |
| `Governance/Position` | `Int64` | |
| `Governance/SchemaVersion` | `Int32` | Value `2` |

Sparkplug `seq` stays transport order only.

**D8. Position and event id.** `position` is a gapless per-stream counter assigned in the same transaction as the event row, with the counter row locked so a rollback leaves no gap. `eventId` is a UUID issued when the event is first stored; it is never derived from `position` and is reused for every redelivery. Events are kept without a retention limit in v1, so the recovery API's `410` (cursor too old) cannot occur in the default configuration. A retention limit, if added, is a new version of this contract.

**D9. Legacy rows.** Existing `emitted_event` and `comp_ledger` rows are kept as they are and are not re-emitted. Legacy `comp_ledger` rows get `executionInstanceId` `"legacy:" + workflow_id` and are excluded from every new execution. The cutover position and a snapshot of per-key state at cutover are recorded once.

**D10. One release for the ledger change.** The following changes ship together in one release, and none of them ships alone:

- Removing `clearForWorkflow`.
- Migrating `comp_ledger` to `(executionInstanceId, node_id)`.
- Passing `executionInstanceId` into Conductor's re-run input (`workflowInput.executionInstanceId`), checked against the stored value before `rerunWorkflow` is sent.

**D11. Conflict resolution in the twin.** When the twin isolates a key as `CONFLICT`, the isolation is lifted only by a resolution record with `conflictId`, `resolvedBy` (principal), `resolvedAt`, chosen outcome, the `eventIds` used as evidence, and a note. The twin stores this record; Hermod does not.

## Consumers

The twin (`resequence-twin-lab`) applies the following rules:

- Compare `runGeneration` per key and stream before anything else.
- Ignore events from a smaller generation.
- Apply events at most once per `eventId`.
- Keep `(stream, position)` as its recovery cursor.

A consumer that does not know `schemaVersion` 2 keeps reading the old metrics unchanged.

## Tests that hold this contract

Implementation plan test IDs that hold this contract: `H2-01`, `H2-03`, `H2-05`, `H2-06`, `T2-05`, `T3-04`, `H3-01` to `H3-03`, `E07`, and `E08`.

Specifically, these tests verify that:

- Sending the same `Idempotency-Key` twice gives one execution instance and one `rerunWorkflow` request.
- A re-run carries the new `executionInstanceId` through the stored row, the `rerunWorkflow` input, and the first worker task.
- Two executions with the same `workflowId` and `nodeId` keep separate compensation rows.
- A missing or stale `executionInstanceId` stops `rerunWorkflow` from being sent.

## Not decided here

The following items are left to later versions or other documents:

- Authentication and the per-stream permission model of the recovery API (needed before H3; `H3-03`'s `401` and `403` depend on it).
- More than one stream per deployment.
- Executions that span two equipment.
- Event retention limits.
- R02 command tracking (see `r02-command-tracking.md`).
