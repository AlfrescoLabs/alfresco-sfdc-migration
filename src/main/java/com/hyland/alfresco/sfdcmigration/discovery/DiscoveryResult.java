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

        public String fileName() {
            return extension == null || extension.isBlank() ? title : title + "." + extension;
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
