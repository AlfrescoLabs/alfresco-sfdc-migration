# Alfresco SFDC Migration: Design (draft 1)

Spring Boot 4.1.2 app that copies Salesforce files into Alfresco, using `spring-salesforce` for Salesforce and the Alfresco Java SDK for Alfresco. Salesforce data is never modified. Alfresco layout follows the Alfresco Content Connector for Salesforce model, so the connector can adopt migrated folders.

## 1. Record selection

A migration plan (YAML) lists `sources`. Each source has:

| Key | Purpose |
| --- | --- |
| `sobject` | Parent object API name (`Account`, `Case`, `Project__c`) |
| `where` | Optional SOQL filter |
| `includeIds` | Explicit record IDs. If set, only these are migrated (still subject to `where`) |
| `excludeIds` | Record IDs never migrated (wins over everything) |
| `excludeWhere` | Optional SOQL predicate, ANDed as `NOT (...)` |
| `content` | `files` (ContentDocument/Version) and/or `attachments` |
| `modifiedSince` | Starting watermark for delta runs |

Global file-level exclusions: `excludeExtensions`, `maxFileSizeBytes`, `excludeContentDocumentIds`. A file linked to several selected records is downloaded once and placed once per record (see 7).

Everything excluded is recorded in the ledger as `SKIPPED` with a reason, so the exclusion is auditable.

## 2. Placement in Alfresco

Rules per object type. Each rule defines:

- `parentPath` template, e.g. `/Company Home/Salesforce/{objectFolder}` (`{objectFolder}` = API name minus `__c`, as the connector does).
- Record folder name from the name field (default `Name`). Overrides, taken from the connector model:

| Object | Name field |
| --- | --- |
| Case | `CaseNumber` |
| Contract | `ContractNumber` |
| Solution | `SolutionNumber` |
| Order | `OrderNumber` |

  Other objects without `Name` need an entry in config. Fallback is the record ID. Names are sanitized for Alfresco; collisions get a numeric suffix (`Acme 1`).
- Record folder is type `sfdc:record` with `sfdc:recordId` (18-char ID) and `sfdc:orgId`; `cm:description` = `<instanceUrl>/<recordId>` (absolute URL).
- Files go directly in the record folder with their original title and extension (name collisions get a suffix).
- Phase 1 sets no other properties and no custom aspects. A later iteration can add a migration aspect and mapped properties.

Because phase 1 puts nothing on the file nodes, the ledger carries the idempotency burden (see 4).

## 3. Temporary storage

Download to a spool directory, bounded worker pool, size cap. MD5 is computed while downloading. The file is deleted once the item is `VERIFIED`.

### Content transfer modes
Library limits found: `spring-salesforce` `getBlob` and the Alfresco SDK `updateNodeContent` both hold the whole file as a `byte[]`, and the SDK's `createNode` has no multipart upload. Both modes are supported behind a `ContentStore` interface, selected by `migration.transfer.mode`:

- `STREAMING`: Alfresco content is PUT from the spool with a Spring `RestClient`, no heap limit.
- `IN_MEMORY`: the SDK `createNode` + `updateNodeContent` with the file read into memory. Simple, but bounded by heap.
- `AUTO` (default): files at or below `migration.transfer.in-memory-max-bytes` use `IN_MEMORY`; larger files use `STREAMING`.

The mode applies to the Alfresco upload only. Salesforce downloads always stream to the spool with `downloadBlob(...)` (new in `spring-salesforce`), because the spool is on disk anyway and `getBlob` would only add a memory copy. `getBlob` remains available in the library. The SDK is still used for folders, node lookup and properties in every mode.

### Pipeline behaviour
- Items are processed one at a time (concurrency is a later optimization), ordered so each document's versions upload oldest first. A version waits, without failing, until its earlier versions are in Alfresco.
- Download: size must equal the Salesforce size, and MD5 must equal `ContentVersion.Checksum` for files. Failures leave no spool file.
- Upload: the first version of a document is created together with its content in one multipart request (`POST /nodes/{id}/children`, through RestClient, streamed from the spool), so Alfresco version 1.0 is the real content. Creating an empty node first and then uploading would leave an extra empty version, so that is not done. Nothing is created if the request fails. Later versions are PUT to the same node as new major versions, so N Salesforce versions give N Alfresco versions. `transfer.mode` therefore only chooses how those later-version PUTs are sent (SDK byte[] or streamed). After a crash or timeout, an existing same-named file of the same size that no ledger item owns is adopted instead of uploaded again. This can wrongly adopt an unrelated pre-existing file with the same name and size in a record folder.
- Verify: parent folder, and size when no later version is in Alfresco yet. A sample (`verify.sample-rate`, or all with `verify.deep`) is re-downloaded and its MD5 compared with the downloaded file.
- A run aborts after `transfer.max-consecutive-failures` failures in a row (default 25), so a broken connection doesn't mark everything failed.
- Intermediate path folders are created as plain `cm:folder`. Alfresco sites (e.g. `/Company Home/Sites/x`) must already exist.
- `run` rediscovers then processes everything not VERIFIED/SKIPPED. `retry-failed` skips rediscovery.

## 4. Ledger and restart (SQLite)

Tables: `run`, `source_record` (parent record, resolved folder path/nodeId), `item`.

`item` state machine: `DISCOVERED → DOWNLOADED → UPLOADED → VERIFIED`, plus `FAILED` and `SKIPPED`. Columns include sfdc version ID, document ID, parent record ID, title, extension, size, SFDC checksum, local MD5, Alfresco nodeId, attempts, last error, timestamps.

Restart: on startup, in-flight items return to their last durable state. Crash window between upload and ledger update: before uploading, check the target folder for a node with the same name and matching size and adopt it. This is weaker than the aspect-based approach, which is why the aspect is the likely first iteration.

Folder creation is idempotent: look up folder by `sfdc:recordId` under the type folder before creating.

## 5. Cleanup

Spool file removed on `VERIFIED`. Failed items keep spool files for N days. Startup sweep removes files with no matching ledger row. Optional later: `cleanup` command to delete Salesforce files after verification (off by default, explicit confirmation).

## 6. Tracking

`status` command: counts per state, per source, with top errors. Reruns process anything not `VERIFIED`/`SKIPPED`. Delta discovery uses the per-source watermark.

## 7. Verification

- Per item: Salesforce `ContentVersion.Checksum` (MD5) vs local MD5 of the spooled file, then size, name, parent folder and mime type read back from Alfresco. Alfresco exposes no content hash, so the stronger check is either an optional sampled re-download-and-hash mode, or adding hash exposure to Alfresco (open question).
- Per run: reconciliation report (CSV) comparing Salesforce counts, ledger counts and an Alfresco query by folder.
- Reconciliation (`reconcile` command, read-only): a fresh Salesforce discovery, the ledger and a file count of each Alfresco record folder are compared per record. One CSV row per record with a status: `OK`, `NOT_MIGRATED` (in Salesforce scope, not in the ledger), `NOT_IN_SALESFORCE` (in the ledger, no longer selected), `FOLDER_FAILED`, `HAS_FAILURES`, `INCOMPLETE`, `LEDGER_DIFFERS_FROM_SALESFORCE`, `ALFRESCO_MISMATCH` (folder file count differs from nodes the ledger created, or the folder could not be read). It compares counts, not contents; content is covered by per-item and sampled verification. Files added to a record folder by hand show as `ALFRESCO_MISMATCH`.
- Dry run: discovery plus path/name resolution, no downloads or writes.
- Legacy Attachments have no checksum from Salesforce, so we only compare the downloaded byte count and local MD5 against Alfresco size.

## Decisions (resolved)

- Multi-linked files: one copy per linked record folder for now. Later option: use the connector's associated-file feature (multi-parented nodes) so one node has several parents.
- Path root: `parentPath` templates start at the repository root (e.g. `/Company Home/Sites/{site}/documentLibrary/{objectFolder}`). Placeholders available in templates: `{objectFolder}`, `{objectApiName}`, `{orgId}`, plus fields of the parent record (`{Account.Industry}`, etc.) and config-defined variables (`{site}`). Missing intermediate folders are created.
- Hash verification: sampled re-download-and-hash. Config: `verify.sampleRate` (0.0-1.0, default 0.05) and `verify.deep=true` for 100%. Sampled items are re-downloaded from Alfresco, hashed (MD5) and compared with the Salesforce checksum (files) or the local MD5 (attachments). Extending the Alfresco repo to expose a hash is deferred.

- Bad path placeholders: if a placeholder resolves to null/blank or yields an illegal path segment, log the record ID, rule, placeholder and value, mark all items for that record `FAILED` (reason `PATH_RESOLUTION`), and continue with other records. No fallback folder. Fixed config/rule problems are retried with `retry-failed`.

## Authentication

### Alfresco
Dedicated service account (an existing Alfresco user mapped in `alfresco-global.properties`, e.g. `serviceaccount.role.<username>=COLLABORATOR_SERVICE_ACCOUNT`, then restart the repository). Credentials come from environment/secret config, never the plan file.

Role needed: `COLLABORATOR_SERVICE_ACCOUNT` (read/write plus create children, which covers creating folders, uploading files and reading back for verification). `EDITOR_SERVICE_ACCOUNT` is not enough. `ADMIN_SERVICE_ACCOUNT` is more than we need. Caveat: these are repository-wide authorities, not site roles, so they apply to every target path. Confirm that is acceptable for the environment.

The app should check access at startup (create/delete a probe node, or at least read the root path) and fail fast.

### Salesforce
OAuth 2.0 preferred. Current state of `spring-salesforce`: `SalesforceOAuth2Client` implements `authorization_code` and `refresh_token` only. Options:

1. OAuth 2.0 client credentials flow (Salesforce External Client App/Connected App with a run-as user). Best fit for an unattended batch job, but needs a small addition to `spring-salesforce` (`grant_type=client_credentials` on the token URL).
2. Authorization code once, then store the refresh token. Works today but needs an interactive bootstrap and secure refresh-token storage.
3. JWT bearer. Also headless, but more setup (certificate) and also a library addition.

Recommendation: option 1, adding client credentials to `spring-salesforce`. The app must refresh/re-acquire the token on 401 and during long runs. The run-as user needs read access to the selected sObjects, ContentVersion/ContentDocumentLink and Attachment, plus API enabled.

Decisions: Salesforce uses the OAuth 2.0 client credentials flow. The `grant_type=client_credentials` support and streaming `downloadBlob` we contributed to `spring-salesforce` are released in 3.1.0, which this project depends on. Alfresco uses a repository-wide `COLLABORATOR_SERVICE_ACCOUNT` (accepted).

The access token is revoked when the application exits (failures are logged and ignored), so a finished run leaves no live token. Query page size is left to Salesforce; configurable batch size exists in `spring-salesforce` `develop` (after 3.1.0) and can be added once a release includes it.

## Open questions

None outstanding. Next step: project skeleton (Maven, config model, SQLite ledger schema) and the `spring-salesforce` client credentials change.
