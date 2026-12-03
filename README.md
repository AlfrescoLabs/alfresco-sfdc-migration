# Alfresco SFDC Migration

A command-line tool that migrates Salesforce files into Alfresco. It copies Lightning Files (all versions) and legacy Attachments into one Alfresco folder for each Salesforce record, and it verifies every file it copies.

The tool never modifies Salesforce. It can be stopped and started again at any point, because a local ledger records every step.

This document explains how to build and use the tool. For how it works internally, see [DESIGN.md](DESIGN.md).

*__NOTE:__ This is not a supported utility. You assume all risk if you use it.*

## Contents

- [How It Works](#how-it-works)
- [Prerequisites](#prerequisites)
- [Building](#building)
- [Preparing Salesforce](#preparing-salesforce)
- [Preparing Alfresco](#preparing-alfresco)
- [Configuring the Migration](#configuring-the-migration)
- [Running the Migration](#running-the-migration)
- [Understanding the Results](#understanding-the-results)
- [Troubleshooting](#troubleshooting)
- [Limitations](#limitations)
- [Development](#development)

## How It Works

For each Salesforce record that the plan selects, the tool:

1. Creates a record folder in Alfresco (type `sfdc:record`) at a path built from your rules.
2. Downloads each file from Salesforce to a local spool directory and checks its size and checksum.
3. Uploads the file to the record folder. A document with N Salesforce versions gets N Alfresco versions.
4. Verifies the upload, and for a sample of files downloads the content from Alfresco again to compare it.
5. Deletes the spool file.

The folder layout follows the Alfresco Content Connector for Salesforce, so the connector can adopt the migrated folders.

## Prerequisites

| Requirement | Detail |
| --- | --- |
| Java | JDK 21 or later. |
| Maven | Maven 3.9 or later. |
| Salesforce | An org with an External Client App or Connected App that uses the client credentials flow. See [Preparing Salesforce](#preparing-salesforce). |
| Alfresco | A repository with the Salesforce connector's repository module installed (it defines the `sfdc:record` type), an existing site or target folder, and a service account. See [Preparing Alfresco](#preparing-alfresco). |
| `spring-salesforce` | Version 3.1.0, resolvable by Maven. See [Building](#building). |

## Building

To build the tool:

1. Clone the repository and change to its directory.
2. Run the build and the tests:

   ```
   mvn test
   ```

3. Package the application:

   ```
   mvn package
   ```

   The executable archive is `target/alfresco-sfdc-migration-0.1.0-SNAPSHOT.jar`.

### Resolving the spring-salesforce Dependency

The project depends on `org.springframework:spring-salesforce:3.1.0`. If Maven reports that it cannot find this artifact in your configured repositories, install it into your local Maven repository.

To install `spring-salesforce` locally:

1. Clone `https://github.com/jottley/spring-salesforce`.
2. Check out the release tag:

   ```
   git fetch --tags
   git checkout v3.1.0
   ```

3. Install it:

   ```
   mvn clean install
   ```

4. Return to this project and run `mvn -U test`. The `-U` option makes Maven retry artifacts that it previously failed to find.

## Preparing Salesforce

The tool signs in with the OAuth 2.0 client credentials flow. No user signs in interactively.

To prepare Salesforce:

1. In Setup, create an External Client App (or a Connected App).
2. Enable OAuth. Enter any well-formed callback URL, for example `https://localhost/callback`. The client credentials flow never uses it.
3. Add the `api` OAuth scope.
4. Enable the client credentials flow, and set the run-as user in the app's policies.
5. Give the run-as user API access and read access to the objects you migrate, `ContentVersion`, `ContentDocumentLink` and `Attachment`.
6. Record the consumer key, the consumer secret, and your My Domain URL.

The token URL is your My Domain URL followed by `/services/oauth2/token`, for example `https://mydomain.my.salesforce.com/services/oauth2/token`. The flow does not work on `login.salesforce.com` or `test.salesforce.com`.

## Preparing Alfresco

To prepare Alfresco:

1. Install the Alfresco Content Connector for Salesforce repository module. It defines the `sfdc:record` type, `sfdc:recordId` and `sfdc:orgId`. Folder creation fails without it.
2. Create the Alfresco site (or the folder) that your path rules point to. The tool creates missing sub-folders but not sites.
3. Create a service account. In `alfresco-global.properties`, map an existing user to the collaborator role, and restart the repository:

   ```
   serviceaccount.role.<username>=COLLABORATOR_SERVICE_ACCOUNT
   ```

   `COLLABORATOR_SERVICE_ACCOUNT` is the least role that works. `EDITOR_SERVICE_ACCOUNT` cannot create folders. The collaborator role applies to the whole repository and cannot delete content.
4. Confirm that the Alfresco REST API is reachable at `<ALFRESCO_URL>/alfresco/api/-default-/public/alfresco/versions/1`.

## Configuring the Migration

### Environment Variables

Credentials come from environment variables. They never belong in a configuration file.

| Variable | Description |
| --- | --- |
| `ALFRESCO_URL` | Base URL of Alfresco, without the `/alfresco` context path. For example `http://localhost:8080` or `https://alfresco.example.com`. The default is `http://localhost:8080`. |
| `ALFRESCO_USERNAME` | The Alfresco service account user name. |
| `ALFRESCO_PASSWORD` | The service account password. |
| `SFDC_CLIENT_ID` | The Salesforce app's consumer key. |
| `SFDC_CLIENT_SECRET` | The Salesforce app's consumer secret. |
| `SFDC_TOKEN_URL` | The My Domain token URL. |

### The Plan File

Defaults are in `src/main/resources/application.yml`. Put your plan in a separate file named `application-local.yml` in the directory where you run the tool, and activate it with the profile `local`. Git ignores this file.

The following example migrates the files of four accounts:

```yaml
migration:
  ledger-file: ledger.db
  spool-dir: spool
  report-dir: reports

  variables:
    site: swsdp                      # short name of an existing Alfresco site

  rules:
    Account:
      parent-path: /Company Home/Sites/{site}/documentLibrary/{objectFolder}
    Case:
      parent-path: /Company Home/Sites/{site}/documentLibrary/{objectFolder}
      name-field: CaseNumber

  sources:
    - name: test-accounts
      sobject: Account
      include-ids:
        - 001000000000001AAA
        - 001000000000002AAA
      content: [FILES, ATTACHMENTS]
```

### Sources

A source selects parent records of one Salesforce object.

| Key | Required | Description |
| --- | --- | --- |
| `name` | Yes | Names the source in the ledger and in reports. |
| `sobject` | Yes | API name of the parent object, for example `Account` or `Project__c`. A rule for this object must exist. |
| `where` | No | A SOQL condition that records must meet, for example `Type = 'Customer'`. |
| `include-ids` | No | Record IDs (15 or 18 characters). When set, only these records are selected. `where` still applies. |
| `exclude-ids` | No | Record IDs that are never migrated. This overrides everything else. |
| `exclude-where` | No | A SOQL condition. Matching records are left out. |
| `content` | No | `FILES`, `ATTACHMENTS`, or both. The default is both. |
| `modified-since` | No | Not applied yet. |

### Rules

A rule exists for each object that a source uses. It sets where record folders go and what they are named.

| Key | Required | Description |
| --- | --- | --- |
| `parent-path` | Yes | The folder path under which record folders are created. It starts at the repository root, and a leading `Company Home` refers to the root. |
| `name-field` | No | The field that names the record folder. The default is `Name`. Use `CaseNumber`, `ContractNumber`, `SolutionNumber` or `OrderNumber` for Case, Contract, Solution and Order. |

A path can contain these placeholders:

| Placeholder | Value |
| --- | --- |
| `{objectFolder}` | The object name without the `__c` suffix. |
| `{objectApiName}` | The object API name. |
| `{orgId}` | The Salesforce organization ID. |
| `{variableName}` | An entry under `migration.variables`, for example `{site}`. |
| `{Object.Field}` | A field of the record, for example `{Account.Industry}`. Only the source's own object is allowed. |

If a placeholder has no value or an illegal value, that record fails with `PATH_RESOLUTION`. The other records continue. Illegal characters in record folder and file names are replaced with `_`. Records that share a name receive the suffix ` 1`, ` 2` and so on.

### Other Settings

| Key | Default | Description |
| --- | --- | --- |
| `migration.ledger-file` | `ledger.db` | Path of the SQLite ledger. |
| `migration.spool-dir` | `spool` | Directory for files in transit. |
| `migration.report-dir` | `reports` | Directory for CSV reports. |
| `migration.salesforce.scope` | Not set | OAuth scopes to request. Leave unset to use the app's scopes. |
| `migration.exclusions.extensions` | None | File extensions to skip, without the dot. The match ignores case. |
| `migration.exclusions.max-file-size-bytes` | `0` | Skips larger files. `0` means no limit. |
| `migration.exclusions.content-document-ids` | None | ContentDocument IDs to skip. |
| `migration.verify.sample-rate` | `0.05` | Fraction of items that are downloaded again from Alfresco and compared. |
| `migration.verify.deep` | `false` | When `true`, every item is compared. This is slower and the most thorough. |
| `migration.transfer.mode` | `AUTO` | How later versions are uploaded: `AUTO`, `STREAMING` or `IN_MEMORY`. |
| `migration.transfer.in-memory-max-bytes` | `10485760` | In `AUTO` mode, larger files stream. |
| `migration.transfer.max-consecutive-failures` | `25` | A run aborts after this many failures in a row. |

`STREAMING` reads files from the spool and uses no heap for content. `IN_MEMORY` reads each file into memory, so heap size limits the largest file. First versions of every file always stream.

### Trusting a Private Certificate

If Alfresco uses a self-signed or private-CA certificate, the tool fails with `PKIX path building failed`. A JVM truststore setting replaces the default truststore, so the new truststore must also contain the public CAs that the Salesforce connection needs.

To trust the certificate:

1. Save the certificate that Alfresco presents. Replace `localhost:443` with your host and port:

   ```
   openssl s_client -connect localhost:443 </dev/null 2>/dev/null | openssl x509 -outform PEM > alfresco.pem
   ```

   If a private CA issued the certificate, import the CA's root certificate instead.
2. Copy the JDK truststore and add the certificate:

   ```
   cp "$(/usr/libexec/java_home)/lib/security/cacerts" ~/sfdc-truststore.jks
   keytool -importcert -alias alfresco -file alfresco.pem \
     -keystore ~/sfdc-truststore.jks -storepass changeit -noprompt
   ```

   On Linux, the default truststore is `$JAVA_HOME/lib/security/cacerts`.
3. Start the tool with these options (see [Running the Migration](#running-the-migration)):

   ```
   -Djavax.net.ssl.trustStore=$HOME/sfdc-truststore.jks -Djavax.net.ssl.trustStorePassword=changeit
   ```

## Running the Migration

### Commands

Give the command as the first argument. With no argument, the tool runs `status`.

| Command | Description |
| --- | --- |
| `status` | Prints the item counts by state, in total and for each source. Needs no credentials. |
| `dry-run` | Resolves the plan against Salesforce and writes a CSV of what a run would do. Changes nothing in Alfresco or the ledger. Needs Salesforce credentials. |
| `run` | Discovers records and files, creates folders, and migrates everything that is not yet verified. Needs Salesforce and Alfresco credentials. |
| `retry-failed` | Retries failed items and folders from the ledger without discovering again. Needs Salesforce and Alfresco credentials. |
| `reconcile` | Compares Salesforce, the ledger and Alfresco for every record, and writes a CSV. Changes nothing. Needs Salesforce and Alfresco credentials. |

### Starting the Tool

Export the [environment variables](#environment-variables), and then start the tool from the directory that contains `application-local.yml`.

With Maven:

```
mvn spring-boot:run -Dspring-boot.run.profiles=local -Dspring-boot.run.arguments=dry-run
```

With the packaged archive:

```
java -jar target/alfresco-sfdc-migration-0.1.0-SNAPSHOT.jar dry-run --spring.profiles.active=local
```

To pass JVM options such as the truststore, add them with `-Dspring-boot.run.jvmArguments="..."` for Maven, or before `-jar` for the archive.

### Recommended Workflow

To run a migration:

1. Run `status`. The tool creates the ledger and prints zero counts.
2. Run `dry-run`. Open the CSV in the `reports` directory. Check the folder paths, the skipped files, and any `FAIL` rows.
3. Run `run`. The tool prints the item counts when it finishes.
4. Run `status` to review the counts.
5. Run `reconcile`. Every record is `OK` when the migration is complete.
6. If items failed, fix the cause, and then run `retry-failed`.

Start with a small plan, for example a few records selected with `include-ids`. Widen the plan after the first run verifies cleanly.

### Stopping and Resuming

Press Ctrl+C at any time. The ledger keeps every finished step. The next `run` or `retry-failed` removes partial downloads, marks the stopped run as `INTERRUPTED`, and continues where the previous run stopped.

### Starting Over

To discard all progress, delete the ledger file. Deleting the ledger does not delete content from Alfresco. Remove migrated folders from Alfresco first, or the next run sees files that no ledger entry owns. The ledger schema can change between versions of the tool. Delete the ledger after you update the tool during testing.

## Understanding the Results

### Item States

| State | Meaning |
| --- | --- |
| `DISCOVERED` | Found in Salesforce. Not downloaded yet, or the download is not finished. |
| `DOWNLOADED` | In the spool and checked against Salesforce. Not uploaded yet. |
| `UPLOADED` | In Alfresco. Not verified yet. |
| `VERIFIED` | Uploaded and verified. This state is final. |
| `FAILED` | A step failed. `retry-failed` tries again. |
| `SKIPPED` | Excluded by an extension, size or ContentDocument rule. This state is final. |

A version of a document waits in `DISCOVERED` until the earlier versions are in Alfresco.

### Reports

Both commands write CSV files to the `reports` directory.

The `dry-run` report has one row for each file, failed record and excluded record:

| Column | Description |
| --- | --- |
| `action` | `MIGRATE`, `SKIP`, `FAIL` or `EXCLUDED`. |
| `reason` | Why the row is skipped, failed or excluded. |
| `source`, `sobject`, `record_id` | The plan source and the parent record. |
| `kind` | `FILE` or `ATTACHMENT`. |
| `folder_path` | The Alfresco record folder. |
| `file_name` | The Alfresco file name. |
| `size_bytes`, `sf_id` | The size and the Salesforce ID. |
| `content_document_id`, `version` | Identify versions of the same document. |

The `reconcile` report has one row for each record. The `status` column is one of the following:

| Status | Meaning |
| --- | --- |
| `OK` | Salesforce, the ledger and Alfresco agree. |
| `NOT_MIGRATED` | In the plan's scope but not in the ledger. |
| `NOT_IN_SALESFORCE` | In the ledger but no longer selected or no longer in Salesforce. |
| `FOLDER_FAILED` | The record folder could not be created. |
| `HAS_FAILURES` | One or more items failed. |
| `INCOMPLETE` | Items or the folder are still pending. |
| `LEDGER_DIFFERS_FROM_SALESFORCE` | Salesforce now holds a different number of files for the record. |
| `ALFRESCO_MISMATCH` | The Alfresco folder holds a different number of files than the ledger created, or the folder cannot be read. |

`reconcile` compares counts. Content is covered by the checks during the run and the sampled comparison. A file that someone adds to a record folder by hand appears as `ALFRESCO_MISMATCH`.

## Troubleshooting

| Symptom | Cause and action |
| --- | --- |
| `PKIX path building failed` | Alfresco's certificate is not trusted. See [Trusting a Private Certificate](#trusting-a-private-certificate). |
| A 404 for a URL containing `/alfresco/alfresco/` | `ALFRESCO_URL` includes the `/alfresco` context path. Remove it. |
| `Salesforce token request failed` | The message includes Salesforce's response. Check the consumer key and secret, that the client credentials flow is enabled, that a run-as user is set, and that the token URL is your My Domain URL. |
| Folder creation fails with an unknown type or `sfdc:record` error | The Salesforce connector's repository module is not installed in Alfresco. |
| `FAILED` with `PATH_RESOLUTION` | A placeholder in `parent-path` has no value or an illegal value for that record. Correct the rule or the data, and run `run` again. |
| `FOLDER:` error: a folder exists for a different record | A folder with the same name already exists and does not map to this record. Rename or remove it. |
| `SIZE_MISMATCH` or `CHECKSUM_MISMATCH` on download | The downloaded file differs from what Salesforce reported. Run `retry-failed`. |
| `CONTENT_HASH_MISMATCH` | The content in Alfresco differs from the download. Run `retry-failed`, and review the Alfresco logs if it repeats. |
| 502, 503 or 504 on upload | A proxy or Alfresco is not responding. Fix the cause, and run `retry-failed`. A retry reuses a file that Alfresco already stored. |
| The run stops with "too many consecutive failures" | A connection problem is failing every item. Fix it, and run `retry-failed`. |
| Maven cannot find `spring-salesforce` | See [Resolving the spring-salesforce Dependency](#resolving-the-spring-salesforce-dependency). |

## Limitations

- Items are processed one at a time, so large migrations are slow.
- Each `run` rediscovers everything. The ledger skips finished work, but discovery still queries Salesforce for all selected records.
- A file linked to several records is copied into each record's folder.
- The tool does not delete anything in Salesforce or Alfresco.
- Failed uploads are retried only by running `retry-failed`.

## Development

The code is organized in layers. The command-line runner calls `MigrationService`, which a future REST API or UI can call as well. Salesforce and Alfresco sit behind the `SalesforceGateway` and `AlfrescoGateway` interfaces, so the tests run without live systems.

To run the tests:

```
mvn test
```

The tests use fake gateways and a temporary SQLite ledger. They cover discovery and path resolution, the pipeline (versions, retries, adoption, aborting), reconciliation, and the ledger.

Java code follows Google Java Format, enforced by Spotless. `mvn verify` fails if a file is not formatted. To format all files:

```
mvn spotless:apply
```

## License

Licensed under the [Apache License, Version 2.0](LICENSE). Copyright Hyland Software, Inc. and its affiliates. Every source file carries the license header. The Apache RAT plugin checks this during `mvn verify` and fails the build if a header is missing. To run only the check:

```
mvn apache-rat:check
```
