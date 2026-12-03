# Alfresco SFDC Migration: Design

This document explains how the migration tool works and why. For build and usage instructions, see [README.md](README.md).

## Overview

The tool copies Salesforce files (Lightning Files and legacy Attachments) into Alfresco. It is a Spring Boot command-line application. It reads Salesforce through the `spring-salesforce` library and writes to Alfresco through the Alfresco Java SDK and the Alfresco REST API.

Design goals:

- **Never modify Salesforce.** The tool only reads.
- **Resume after any interruption.** A SQLite ledger records every step.
- **Prove the content is correct.** Each item is checked at download, after upload, and by a sampled hash comparison.
- **Match the Alfresco Content Connector for Salesforce.** The folder layout and the `sfdc:record` type are the connector's, so the connector can adopt the migrated folders.

### Technology

| Item | Choice | Reason |
| --- | --- | --- |
| Spring Boot | 4.0.10 | The Alfresco Java SDK 7.3.3 is built on Spring Boot 4.0.x. Spring Boot 4.1.x is not used until the SDK supports it. |
| Java | 21 | The `spring-salesforce` library requires 17 or later. |
| Ledger | SQLite | One file, no server. A single writer is enough for a sequential pipeline. |
| Salesforce access | `spring-salesforce` 3.1.0 | Contains the client credentials flow and streaming blob download that this project contributed. |
| Alfresco access | Alfresco Java SDK for folders and lookups, `RestClient` for content | The SDK cannot stream uploads (see [Content Upload](#content-upload)). |

### Layers

The command-line runner is a thin caller of `MigrationService`. A future REST API or UI calls the same service.

| Package | Responsibility |
| --- | --- |
| `cli` | `CommandRunner` parses the command and prints results. |
| `service` | `MigrationService` (entry points), `MigrationPipeline` (download, upload, verify), `ReconciliationService`. |
| `discovery` | `DiscoveryService` resolves the plan against Salesforce. `PathTemplate`, `NameSanitizer` and `Soql` support it. |
| `salesforce` | `SalesforceGateway` interface and its `spring-salesforce` implementation. |
| `alfresco` | `AlfrescoGateway` interface and its SDK and `RestClient` implementation. |
| `ledger` | `LedgerRepository` and the item states. |
| `report` | CSV writers for the dry-run report. |
| `config` | `MigrationProperties`, the bound plan. |

The two gateway interfaces keep the pipeline testable without a live Salesforce org or Alfresco repository.

## Record Selection

The plan lists `sources`. Each source selects parent records of one Salesforce object and the content to migrate.

| Key | Purpose |
| --- | --- |
| `name` | Identifies the source in the ledger and reports. |
| `sobject` | Parent object API name, for example `Account`, `Case` or `Project__c`. |
| `where` | SOQL condition that records must meet. |
| `include-ids` | Explicit record IDs. When set, only these records are selected, and `where` still applies. |
| `exclude-ids` | Record IDs that are never migrated. This wins over everything else. |
| `exclude-where` | SOQL condition, applied as `NOT (...)`. |
| `content` | `FILES` (Lightning Files, all versions), `ATTACHMENTS` (legacy Attachments), or both. |
| `modified-since` | Reserved for incremental discovery. Not applied yet. |

Global file exclusions apply to every source: extensions, a maximum size, and ContentDocument IDs. An excluded file is stored in the ledger as `SKIPPED` with a reason, so exclusions are auditable.

Discovery validates the plan before it sends any query. It rejects a source with no placement rule, an unknown placeholder, or an invalid identifier or ID. Salesforce IDs and field names that discovery puts into SOQL are validated first. The `where` and `exclude-where` text comes from the plan and is used as written.

A file that links to several selected records produces one item per record and is downloaded and placed once for each record.

## Placement in Alfresco

A placement rule exists for each parent object. The rule defines where record folders go and what they are called.

### Path Templates

`parent-path` is a path that starts at the repository root. A leading `Company Home` segment refers to the root node. Placeholders:

| Placeholder | Value |
| --- | --- |
| `{objectFolder}` | Object API name without the `__c` suffix, as the connector names type folders. |
| `{objectApiName}` | Object API name. |
| `{orgId}` | The 18-character Salesforce organization ID. |
| `{variableName}` | An entry under `migration.variables`. |
| `{Object.Field}` | A field of the parent record. The object must be the source's own object. |

A placeholder that resolves to nothing, or to a value that is not a legal folder name (including one that contains `/`), fails that record. The record is stored as `FAILED` with reason `PATH_RESOLUTION`, and discovery does not look for its files. There is no fallback folder. A corrected plan clears the failure on the next `run`.

Missing parent folders are created as plain `cm:folder`. Alfresco sites must already exist.

### Record Folders

- The folder is type `sfdc:record` with `sfdc:recordId` (the 18-character ID) and `sfdc:orgId`.
- `cm:description` holds the absolute record URL: `<instance URL>/<record ID>`.
- The folder name comes from the rule's name field, which defaults to `Name`. The connector uses `CaseNumber`, `ContractNumber`, `SolutionNumber` and `OrderNumber` for Case, Contract, Solution and Order. Other objects without a `Name` field need an explicit `name-field`. A record with no name uses its ID.
- Illegal characters in a name are replaced with `_`. Records that share a name under one parent get ` 1`, ` 2` and so on, ordered by record ID, up to 50. Beyond that, the extra records fail with `NAME_COLLISION`.
- An existing folder is adopted only if its `sfdc:recordId` matches. A same-named folder for a different record fails that record.

### Files

Files go directly in the record folder. The Alfresco name is the title plus extension, with illegal characters replaced by `_`. A name with nothing usable falls back to the Salesforce ID. Alfresco renames on a clash by adding a suffix. The tool sets no other properties and no aspects on file nodes.

## Pipeline

`run` discovers, saves the result to the ledger, creates folders, and then processes items. `retry-failed` skips discovery. Both reset failed items and failed folders first, remove spool leftovers, and abort when too many items fail in a row.

Items are processed one at a time. They are ordered by record, then document, then version, so each document uploads oldest version first. A version whose earlier version is not in Alfresco yet waits and is not marked as failed.

### Item States

```
DISCOVERED -> DOWNLOADED -> UPLOADED -> VERIFIED
                    any state -> FAILED
                    excluded  -> SKIPPED
```

`VERIFIED` and `SKIPPED` are final. The ledger stores the state after every step, so an interrupted run resumes from the last stored state.

### Download

Each file streams from Salesforce into the spool directory as `<item id>.part` while an MD5 is computed. The tool then checks the byte count against the Salesforce size, and for Lightning Files the MD5 against `ContentVersion.Checksum`. A mismatch fails the item and leaves no spool file. A passing file is renamed to `<item id>.bin`.

Legacy Attachments have no Salesforce checksum, so only the byte count is checked at this point.

### Content Upload

The Alfresco Java SDK has two limits: `createNode` accepts only JSON, and `updateNodeContent` takes the whole file as a `byte[]`. Creating an empty node and then uploading would also leave an empty first version, so a Salesforce document with two versions would show three in Alfresco. The tool avoids both problems:

- **First version.** The file node is created together with its content in one `multipart/form-data` request to `POST /nodes/{folderId}/children`. The tool sends it through `RestClient` and streams it from the spool. Alfresco version 1.0 is the real content, and a failed request creates nothing.
- **Later versions.** The content is sent to the same node as a new major version, so N Salesforce versions give N Alfresco versions.

`transfer.mode` controls how later-version uploads are sent:

| Mode | Behavior |
| --- | --- |
| `AUTO` | Files up to `in-memory-max-bytes` use the SDK with the file in memory. Larger files stream. This is the default. |
| `STREAMING` | Always stream with `RestClient`. |
| `IN_MEMORY` | Always use the SDK. Heap size limits the largest file. |

First versions always stream. Salesforce downloads always stream to the spool.

### Adoption After a Failure

If Alfresco stores a first version but the tool never receives the response (a timeout or a crash), the file exists with no ledger entry. Before it creates a first version, the tool looks in the record folder for a file with the same name and size that no ledger item owns. If it finds one, it adopts that file. This can wrongly adopt an unrelated file with the same name and size that was already in a record folder.

### Verification

| Check | When | What it proves |
| --- | --- | --- |
| Size and checksum at download | Every item | The download is complete and matches Salesforce. |
| Parent folder | Every item | The file is in the right record folder. |
| Alfresco size | Every item, unless a later version of the document is already in Alfresco | The stored content has the expected size. |
| Hash comparison | A sample set by `verify.sample-rate`, or every item with `verify.deep: true` | The content in Alfresco is byte-identical to the downloaded file. |

Alfresco exposes no content hash through the REST API. The hash comparison therefore downloads the content again from Alfresco and compares its MD5. Adding hash exposure to Alfresco is a possible later change.

### Safety Stops

The run aborts after `transfer.max-consecutive-failures` failures in a row, with a default of 25. This prevents an outage from marking every remaining item as failed. The next `run` or `retry-failed` marks any run left in `RUNNING` (for example after Ctrl+C) as `INTERRUPTED`.

## Ledger

The ledger is a SQLite file, `ledger.db` by default. Delete it to start over. It has these tables:

| Table | Content |
| --- | --- |
| `source_record` | One row per parent record: resolved folder path, folder node ID, state (`DISCOVERED`, `FOLDER_READY`, `FAILED`), error. |
| `item` | One row per file version (or Attachment) per record: Salesforce IDs, version number, name, size, Salesforce checksum, local MD5, Alfresco node ID, state, attempts, last error, skip reason. |
| `run` | One row per `run` or `retry-failed`: mode, state (`RUNNING`, `COMPLETED`, `FAILED`, `INTERRUPTED`), start and end times. |
| `watermark` | Reserved for incremental discovery. Not used yet. |

Saving discovery results is idempotent. Existing items keep their state, `FOLDER_READY` records stay ready, and records that failed earlier are retried.

The connection pool has one connection, which keeps ledger writes serialized.

## Reconciliation

`reconcile` is read-only. For each record it compares three views:

- Salesforce now, from a fresh discovery.
- What the ledger recorded.
- The number of files in the Alfresco record folder.

It writes one CSV row per record with a status:

| Status | Meaning |
| --- | --- |
| `OK` | The three views agree. |
| `NOT_MIGRATED` | In Salesforce scope but not in the ledger. |
| `NOT_IN_SALESFORCE` | In the ledger but no longer selected by the plan or no longer in Salesforce. |
| `FOLDER_FAILED` | The record folder could not be created. |
| `HAS_FAILURES` | One or more items failed. |
| `INCOMPLETE` | Items or the folder are still pending. |
| `LEDGER_DIFFERS_FROM_SALESFORCE` | Salesforce now has a different number of files for the record than the ledger recorded. |
| `ALFRESCO_MISMATCH` | The folder holds a different number of files than the ledger created, or the folder cannot be read. |

Reconciliation compares counts, not content. Per-item and sampled verification cover content. A file added to a record folder by hand appears as `ALFRESCO_MISMATCH`.

## Authentication

### Alfresco

The tool authenticates with basic authentication as a dedicated service account. An existing Alfresco user becomes a service account through a mapping in `alfresco-global.properties`, for example `serviceaccount.role.<username>=COLLABORATOR_SERVICE_ACCOUNT`, followed by a repository restart. Credentials come from environment variables, never from the plan file.

`COLLABORATOR_SERVICE_ACCOUNT` is the least role that works. It reads and writes content and creates children, which covers folders, uploads and the verification reads. `EDITOR_SERVICE_ACCOUNT` cannot create children. `ADMIN_SERVICE_ACCOUNT` grants more than the tool needs. These roles are repository-wide authorities and are not limited by site membership.

At startup the pipeline reads the root node and fails immediately if the repository is unreachable or the credentials are rejected.

### Salesforce

The tool uses the OAuth 2.0 client credentials flow, which suits an unattended batch job. An External Client App or Connected App with the flow enabled and a run-as user provides the credentials. The token URL must be the org's My Domain URL. The run-as user needs API access and read access to the selected objects, `ContentVersion`, `ContentDocumentLink` and `Attachment`.

The gateway signs in on first use, so commands that never read Salesforce (`status`) need no credentials. It signs in again once if a call is rejected as unauthorized. It revokes the access token when the application exits. A failed revocation is logged and ignored.

## Planned: Concurrency and API Limits

This section describes work that is decided but not built. Today the pipeline processes one item at a time and does not check Salesforce API limits.

### Why One Process

Running several instances against one ledger is unsafe. Each instance reads the whole to-do list and nothing claims an item, so two instances can create the same file twice. A second instance also deletes the first one's partial downloads during its startup cleanup, marks the first one's run as `INTERRUPTED`, and races to create the same folders. Parallelism therefore lives inside one process, and a lock stops a second instance on the same ledger (see [Single-Instance Lock](#single-instance-lock)).

### Work Units and Workers

- A **unit** is one document in one record, with all its versions. A worker processes a unit's versions in order. Each Attachment is a unit of one.
- Different units run in parallel on a fixed pool of `migration.concurrency.workers` threads. The default is 4.
- One dispatcher thread reads the to-do list and submits units. A single dispatcher replaces any need to claim items in the database.
- Record folders are still created first and one at a time, which avoids folder creation races.
- The consecutive-failure counter is shared across workers. When it reaches the limit, the dispatcher stops submitting units, and the workers finish the units already running.
- On Ctrl+C, the dispatcher stops, in-flight units get a bounded time to finish, and unfinished items keep their stored state.
- When a call is rejected as unauthorized, one thread signs in again and the others reuse the new token. Today each failing thread would request its own token.

Configuration:

```yaml
migration:
  concurrency:
    workers: 4                  # units processed in parallel
    salesforce-downloads: 4     # at most this many Salesforce downloads at once (not above workers)
  salesforce:
    api:
      warn-at-percent: 75       # log a warning at this share of the daily API limit
      stop-at-percent: 90       # stop cleanly at this share
      min-remaining: 0          # optional floor: stop when fewer calls than this remain
```

### Ledger and Spool

The connection pool stays at one connection. Each ledger write is short compared with a transfer, so workers wait briefly. Enabling SQLite WAL mode and a busy timeout protects against lock errors. Spool files are named by item ID, so workers never share one. Spool usage grows to about the number of workers times the largest file, so an optional free-space check is planned.

### Single-Instance Lock

A lock file next to the ledger (`<ledger-file>.lock`) is held for the life of `run` and `retry-failed`. A second instance on the same ledger stops at once with a message. Instances on different ledgers, spool directories and report directories remain safe, provided their records do not overlap and their shared parent folders already exist.

### Salesforce API Limits

Two limits matter. The **daily API request limit** counts every call. The **concurrent long-running request limit** is about 25 per org, and a download that takes more than 20 seconds counts against it.

1. **Estimate.** After discovery, `dry-run` and `run` estimate the calls needed: the discovery queries plus one download per item still to migrate. They read `/limits` once and print the estimate next to the remaining daily requests. `run` refuses to start when the estimate does not fit within the remaining requests, unless the plan is narrowed.
2. **Guard.** Before each Salesforce call, the tool reads daily usage from the `Sforce-Limit-Info` header that `spring-salesforce` records on every response. It costs no extra call. At `warn-at-percent` it logs a warning. At `stop-at-percent`, or when fewer than `min-remaining` calls remain, the run stops cleanly: workers finish in-flight units, the run is marked `STOPPED_API_LIMIT`, and the next `run` continues from the ledger.
3. **Limit responses.** On `RateLimitExceededException` (HTTP 429, 503 or `REQUEST_LIMIT_EXCEEDED`), the tool reads `/limits` again.
   - If the daily limit is nearly used up, the run stops as in step 2.
   - Otherwise the cause is the concurrent request limit or a temporary condition. All workers pause with an exponential backoff and jitter, the working concurrency is reduced, and the item is retried. The item is not marked `FAILED` while retries remain.
4. **Separate download cap.** `salesforce-downloads` limits parallel Salesforce downloads independently of the worker count.
5. **Usage report.** The run summary prints the number of Salesforce calls used.

### Alfresco Retries

Alfresco has no published request limit. A 502, 503 or 504 response, or a connection error, is retried with the same backoff code before the item is marked `FAILED`. A retried first-version upload is safe because of [adoption](#adoption-after-a-failure).

### Build Order

1. Make the pipeline thread-safe: a per-unit processing method, the single-instance lock, single sign-in on 401, WAL mode.
2. Add the worker pool, the shared failure breaker and graceful shutdown.
3. Add the API-limit estimate, guard and backoff, and the `STOPPED_API_LIMIT` run state.
4. Add Alfresco transient-error retry.
5. Add tests, update the README, and measure throughput at 1, 2, 4 and 8 workers against a sandbox.

Tests use fake gateways with latches to prove parallelism and per-document ordering. They also cover the abort and stop paths, the limit guard, backoff and the single sign-in.

### Risks

| Risk | Mitigation |
| --- | --- |
| Many files created at once in one Alfresco folder can cause database contention. | Measure with the sandbox. If it appears, add an option to make one record folder the unit instead of one document. |
| `Sforce-Limit-Info` reports usage after the fact, so several in-flight calls can overshoot the stop threshold slightly. | The stop threshold sits below the true limit, and `min-remaining` adds a floor. |
| The ledger is still a single-writer SQLite file. | Short writes, WAL mode and a busy timeout. A different store is a later option. |

## Known Limitations and Future Work

| Item | Detail |
| --- | --- |
| Sequential processing | Items run one at a time. Concurrency, with API limit checks, is planned. See [Planned: Concurrency and API Limits](#planned-concurrency-and-api-limits). |
| No API limit checks | The tool does not read Salesforce limits today. It stops only when Salesforce rejects calls. |
| Incremental discovery | `modified-since` and the `watermark` table exist but are not applied. Each `run` rediscovers everything. The ledger makes this safe. |
| Query page size | Page size is left to Salesforce. A configurable batch size exists in `spring-salesforce` `develop` and needs a release that includes it. |
| Transient errors | A 502, 503 or 504 on upload fails the item, and `retry-failed` recovers it. Automatic retry with backoff is not implemented. |
| Multi-parent nodes | A file linked to several records is copied into each record folder. The connector's associated-file feature (one node with several parents) is a later option. |
| Deletion | The tool never deletes from Salesforce or Alfresco. A cleanup command for Salesforce is a possible later feature. |
| Custom model | No migration aspect or property mapping exists on file nodes. A migration aspect would also remove the ambiguity in adoption. |
| Artifact publishing | `spring-salesforce` 3.1.0 must be reachable from the build's Maven repositories, or installed locally. |
| REST and UI | The service layer is ready for them. None exist yet. |
