/*
 * Copyright 2026 Hyland Software, Inc. and its affiliates.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
CREATE TABLE IF NOT EXISTS run (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    mode        TEXT NOT NULL,              -- RUN | DRY_RUN | RETRY_FAILED
    status      TEXT NOT NULL,              -- RUNNING | COMPLETED | FAILED
    started_at  TEXT NOT NULL,
    finished_at TEXT
);

-- Salesforce parent record and the Alfresco folder it maps to
CREATE TABLE IF NOT EXISTS source_record (
    record_id      TEXT PRIMARY KEY,        -- 18-char Salesforce ID
    source         TEXT NOT NULL,           -- plan source name
    sobject        TEXT NOT NULL,
    name           TEXT,
    folder_path    TEXT,
    folder_node_id TEXT,
    status         TEXT NOT NULL,           -- DISCOVERED | FOLDER_READY | FAILED | SKIPPED
    error          TEXT,
    last_modified  TEXT
);

-- One file version (or attachment) placed in one record folder
CREATE TABLE IF NOT EXISTS item (
    id                  INTEGER PRIMARY KEY AUTOINCREMENT,
    source              TEXT NOT NULL,
    record_id           TEXT NOT NULL,
    kind                TEXT NOT NULL,      -- FILE | ATTACHMENT
    sf_id               TEXT NOT NULL,      -- ContentVersion or Attachment ID
    content_document_id TEXT,
    version_number      INTEGER NOT NULL DEFAULT 1,
    title              TEXT,
    extension           TEXT,
    size_bytes          INTEGER,
    sf_checksum         TEXT,               -- ContentVersion.Checksum (MD5); null for attachments
    local_md5           TEXT,
    alfresco_node_id    TEXT,
    state               TEXT NOT NULL,      -- DISCOVERED | DOWNLOADED | UPLOADED | VERIFIED | FAILED | SKIPPED
    attempts            INTEGER NOT NULL DEFAULT 0,
    last_error          TEXT,
    skip_reason          TEXT,
    deep_verified       INTEGER NOT NULL DEFAULT 0,
    created_at          TEXT NOT NULL,
    updated_at          TEXT NOT NULL,
    UNIQUE (sf_id, record_id)
);

CREATE INDEX IF NOT EXISTS idx_item_state ON item (state);
CREATE INDEX IF NOT EXISTS idx_item_record ON item (record_id);

-- Delta discovery watermark per plan source
CREATE TABLE IF NOT EXISTS watermark (
    source TEXT PRIMARY KEY,
    value  TEXT NOT NULL
);
