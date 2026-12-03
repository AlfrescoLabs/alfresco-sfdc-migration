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
        @DefaultValue Transfer transfer,
        @DefaultValue Exclusions exclusions,
        @DefaultValue Map<String, String> variables,
        @DefaultValue Map<String, Rule> rules,
        @DefaultValue List<Source> sources) {

    public record Salesforce(String clientId, String clientSecret, String tokenUrl, String scope) {
    }

    public record Verify(@DefaultValue("0.05") double sampleRate, @DefaultValue("false") boolean deep) {
    }

    public enum TransferMode {
        /** Small files through the SDK (byte[]), larger ones streamed. */
        AUTO,
        /** Always stream from the spool with RestClient. */
        STREAMING,
        /** Always use the SDK (whole file in memory). */
        IN_MEMORY
    }

    /** How content reaches Alfresco, and when to stop a run that is clearly broken. */
    public record Transfer(
            @DefaultValue("AUTO") TransferMode mode,
            @DefaultValue("10485760") long inMemoryMaxBytes,
            @DefaultValue("25") int maxConsecutiveFailures) {

        public boolean streaming(long sizeBytes) {
            return switch (mode) {
                case STREAMING -> true;
                case IN_MEMORY -> false;
                case AUTO -> sizeBytes > inMemoryMaxBytes;
            };
        }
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
