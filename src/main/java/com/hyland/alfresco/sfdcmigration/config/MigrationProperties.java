package com.hyland.alfresco.sfdcmigration.config;

import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The migration plan: what to select, where to place it, and how to verify it.
 */
@ConfigurationProperties(prefix = "migration")
public record MigrationProperties(
        @DefaultValue("ledger.db") String ledgerFile,
        @DefaultValue("spool") String spoolDir,
        @DefaultValue("reports") String reportDir,
        @DefaultValue Salesforce salesforce,
        @DefaultValue Verify verify,
        @DefaultValue Exclusions exclusions,
        @DefaultValue Map<String, String> variables,
        @DefaultValue Map<String, Rule> rules,
        @DefaultValue List<Source> sources) {

    public record Salesforce(String clientId, String clientSecret, String tokenUrl, String scope) {
    }

    public record Verify(@DefaultValue("0.05") double sampleRate, @DefaultValue("false") boolean deep) {
    }

    public record Exclusions(
            @DefaultValue List<String> extensions,
            @DefaultValue("0") long maxFileSizeBytes,
            @DefaultValue List<String> contentDocumentIds) {
    }

    public enum ContentKind {
        FILES, ATTACHMENTS
    }

    /** One Salesforce selection. Explicit exclusions always win over includes. */
    public record Source(
            String name,
            String sobject,
            String where,
            @DefaultValue List<String> includeIds,
            @DefaultValue List<String> excludeIds,
            String excludeWhere,
            @DefaultValue({"FILES", "ATTACHMENTS"}) List<ContentKind> content,
            String modifiedSince) {
    }

    /** Placement rule for one sObject type. nameField defaults to Name when blank. */
    public record Rule(String parentPath, String nameField) {

        public String effectiveNameField() {
            return nameField == null || nameField.isBlank() ? "Name" : nameField;
        }
    }
}
