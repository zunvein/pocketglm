# Diagnostics ("why did it break?")

## Problem

PocketGLM fails in ways the app cannot explain:

- A Z.AI account token stops working and the app only sees "Max retries exceeded".
- A farm visit produces tokens that Aliyun then refuses, and the app only sees
  "batch rejected" without the harvest/verify reason.
- The bridge's useful diagnostics are behind `--verbose`, which the Android
  service never passes, so `bridge.log` is mostly silent exactly when it matters.
- There is no single place that shows account expiry, pool age, the last mint
  attempt, the last captcha compute, and the last upstream 401 together.

## Outcome

After this ships, the owner can open **Debug** in the app and answer, without
adb or a laptop:

1. Is each saved Z.AI account still accepted by Z.AI, and when does its JWT expire?
2. Did the last farm visit fail at harvest, at Aliyun verification, or at the
   pool write? Which Log1 candidate sealed the token, and what was the skew?
3. Did the last chat request fail at session init, at captcha compute, at the
   upstream 401, or at the model call?
4. Can the bridge read/write its token DB, reach chat.z.ai, and compute one
   captcha payload (deep check, spends one token)?
5. Export one redacted bundle (state + events + bridge log + app events +
   crash log) that can be pasted into a bug report.

## Acceptance criteria

- A build based on `v0.3.7-alpha` (old five-tab shell) is produced by CI and
  published as a pre-release. The bridge keeps the v0.3.9 401 diagnostic.
- The app has a **Debug** destination that shows: bridge state, pool count/age,
  every configured account (fingerprint, expiry, accepted/rejected), the last
  mint attempt, the last compute attempt, and recent events.
- `GET /admin/debug/state` (owner auth) returns the same state as JSON.
- `GET /admin/debug/events?limit=&kind=&level=` (owner auth) returns recent
  structured events.
- `POST /admin/debug/doctor` (owner auth) runs DB read/write/schema/integrity,
  upstream reachability, per-account `GET /api/v1/auths/`, pool stats, and an
  optional deep captcha compute. Each check reports ok/detail/ms.
- `GET /admin/debug/export` (owner auth) returns a redacted JSON bundle.
- Every event and every exported string is redacted: no account JWT, API key,
  friend key, or device token. A test proves it.
- The event log is bounded (ring of 500 events, file capped at 512 KB) and
  never blocks or crashes the bridge.
- `go test ./internal/... ./cmd/...` passes, including new tests for redaction,
  ring cap, account state, doctor account checks, and mint events.
- The CI APK builds and the release notes name the exact APK SHA-256.

## Non-goals

- Fixing Z.AI's upstream behavior or guaranteeing that minting succeeds.
- Changing the minting algorithm, the token pool schema, or the account format.
- Redesigning the v0.3.7 UI beyond replacing the Logs tab with Debug.
- Adding new third-party dependencies.
- Running Android/Gradle builds on the VPS.

## Data

No schema change. The existing `tokens(id, token)` table is read and, in the
doctor write check, one sentinel row is inserted and deleted in a transaction.

Event record (JSONL, one object per line):

```json
{"ts":"2026-12-15T03:00:00.000Z","kind":"mint","level":"info","msg":"mint result","data":{"fp":"a1b2c3d4","n":60,"sessions":2,"session":1,"skewMs":4127,"verdict":"ok","genuine":"skipped","inserted":60,"tokenCount":72,"ms":1830}}
```

## API

All debug endpoints are under `/admin/` and use the existing owner key.

- `GET /admin/debug/state`
- `GET /admin/debug/events?limit=200&kind=mint&level=error`
- `POST /admin/debug/doctor` body `{"deep":false}` (GET with `?deep=1` also works)
- `GET /admin/debug/export`

Errors use the existing `{"error":"..."}` shape. Debug endpoints never return a
token or an API key.

## Edge cases

- Bridge down: the Debug screen shows the local app log and account store, and
  says the bridge is not running; export still works locally.
- Empty pool: state says 0; doctor's deep check fails with "pool empty".
- Expired account: state says `expired`; doctor's account check reports the
  upstream 401 body (redacted).
- DB write failure: doctor reports the exact SQLite error; the bridge keeps
  serving reads.
- Event file larger than the cap: rotate to `events.old.jsonl` once, then
  continue; a failed write is ignored.
- Deep check spends one device token: the switch is off by default and the
  button says so.

## Risks

- Secrets in logs. Mitigation: fingerprints only, a redaction pass on every
  string, and a test that fails if a JWT/API key/device token appears.
- Debug endpoints exposed to friends. Mitigation: `/admin/` is owner-only in
  `ownerOnlyPath`, plus the existing auth middleware.
- Doctor spending tokens. Mitigation: deep check is opt-in and labeled.
- Log growth. Mitigation: ring + file cap + rotation.
- Reverting the UI loses v0.3.8/v0.3.9 app changes. Mitigation: base on v0.3.7
  on purpose; keep only the 401 bridge fix (needed by the debugger).

## Verify

```sh
go vet ./...
go test ./internal/... ./cmd/...
# CI: push the debug branch, run build-apk, install the artifact, open Debug,
# run doctor with deep off, farm once, run doctor with deep on, export.
```
