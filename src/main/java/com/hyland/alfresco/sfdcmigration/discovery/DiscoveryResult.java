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
package com.hyland.alfresco.sfdcmigration.discovery;

import java.util.ArrayList;
import java.util.List;

/** Everything discovery found: what would be migrated, what is skipped, and what failed. */
public record DiscoveryResult(
        List<Folder> folders,
        List<Item> items,
        List<Failure> failures,
        List<String> excludedRecordIds) {

    public DiscoveryResult() {
        this(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
    }

    /** A parent record and the Alfresco folder it maps to. */
    public record Folder(String source, String sobject, String recordId, String name, String folderPath) {
    }

    /** One file version or attachment for one record. skipReason is null when it will be migrated. */
    public record Item(
            String source, String recordId, Kind kind, String sfId, String contentDocumentId,
            int versionNumber, String title, String extension, long sizeBytes, String sfChecksum, String skipReason) {

        /** The Alfresco file name: title plus extension, with characters Alfresco rejects replaced by '_'. */
        public String fileName() {
            String raw = extension == null || extension.isBlank() ? title : title + "." + extension;
            String name = NameSanitizer.sanitize(raw);
            return name == null ? sfId : name;
        }

        public boolean skipped() {
            return skipReason != null;
        }
    }

    public enum Kind {
        FILE, ATTACHMENT
    }

    /** A record that could not be placed (for example a bad path placeholder). */
    public record Failure(String source, String sobject, String recordId, String reason) {
    }

    public long migratableItems() {
        return items.stream().filter(i -> !i.skipped()).count();
    }
}
