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
package com.hyland.alfresco.sfdcmigration.service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.stereotype.Service;

import com.hyland.alfresco.sfdcmigration.alfresco.AlfrescoGateway;
import com.hyland.alfresco.sfdcmigration.config.MigrationProperties;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryResult;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryService;
import com.hyland.alfresco.sfdcmigration.ledger.LedgerRepository;
import com.hyland.alfresco.sfdcmigration.ledger.LedgerRepository.RecordStats;
import com.hyland.alfresco.sfdcmigration.report.Csv;

/**
 * Compares three views of each record: what Salesforce has now (a fresh read-only discovery), what the
 * ledger believes, and what is actually in the Alfresco record folder. Writes one CSV row per record.
 */
@Service
public class ReconciliationService {

    public enum Status {
        OK,
        /** In Salesforce scope but not in the ledger yet (new since the last run, or never run). */
        NOT_MIGRATED,
        /** In the ledger but no longer selected by the plan or no longer in Salesforce. */
        NOT_IN_SALESFORCE,
        FOLDER_FAILED,
        HAS_FAILURES,
        INCOMPLETE,
        /** Salesforce now has a different number of files for the record than the ledger recorded. */
        LEDGER_DIFFERS_FROM_SALESFORCE,
        /** The folder holds a different number of files than the ledger created, or could not be read. */
        ALFRESCO_MISMATCH
    }

    public record Row(String recordId, String sobject, String folderPath, long salesforceItems, long ledgerItems,
            long verified, long failed, long pending, Long alfrescoFiles, long expectedAlfrescoFiles, Status status) {
    }

    public record Result(List<Row> rows, Path report) {

        public Map<Status, Long> counts() {
            Map<Status, Long> counts = new EnumMap<>(Status.class);
            for (Status s : Status.values()) {
                counts.put(s, 0L);
            }
            rows.forEach(r -> counts.merge(r.status(), 1L, Long::sum));
            return counts;
        }

        public boolean clean() {
            return rows.stream().allMatch(r -> r.status() == Status.OK);
        }
    }

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final LedgerRepository ledger;
    private final DiscoveryService discovery;
    private final AlfrescoGateway alfresco;
    private final Path reportDir;

    public ReconciliationService(LedgerRepository ledger, DiscoveryService discovery, AlfrescoGateway alfresco,
            MigrationProperties props) {
        this.ledger = ledger;
        this.discovery = discovery;
        this.alfresco = alfresco;
        this.reportDir = Path.of(props.reportDir());
    }

    public Result reconcile() {
        DiscoveryResult fresh = discovery.discover();
        Set<String> inSalesforce = new HashSet<>();
        fresh.folders().forEach(f -> inSalesforce.add(f.recordId()));
        Map<String, Long> salesforceItems = new HashMap<>();
        fresh.items().stream().filter(i -> !i.skipped()).forEach(i -> salesforceItems.merge(i.recordId(), 1L, Long::sum));

        Map<String, RecordStats> stats = new HashMap<>();
        ledger.recordStats().forEach(s -> stats.put(s.recordId(), s));

        Set<String> ids = new TreeSet<>(stats.keySet());
        ids.addAll(inSalesforce);

        List<Row> rows = new ArrayList<>();
        for (String id : ids) {
            rows.add(row(id, stats.get(id), inSalesforce.contains(id), salesforceItems.getOrDefault(id, 0L), fresh));
        }
        return new Result(rows, write(rows));
    }

    private Row row(String id, RecordStats s, boolean inSalesforce, long sfItems, DiscoveryResult fresh) {
        if (s == null) {
            String sobject = fresh.folders().stream().filter(f -> f.recordId().equals(id)).map(f -> f.sobject()).findFirst().orElse(null);
            String path = fresh.folders().stream().filter(f -> f.recordId().equals(id)).map(f -> f.folderPath()).findFirst().orElse(null);
            return new Row(id, sobject, path, sfItems, 0, 0, 0, 0, null, 0, Status.NOT_MIGRATED);
        }
        Status status = Status.OK;
        Long files = null;
        if (!inSalesforce) {
            status = Status.NOT_IN_SALESFORCE;
        }
        else if (s.folderStatus().equals("FAILED")) {
            status = Status.FOLDER_FAILED;
        }
        else if (s.failed() > 0) {
            status = Status.HAS_FAILURES;
        }
        else if (s.pending() > 0 || !s.folderStatus().equals("FOLDER_READY")) {
            status = Status.INCOMPLETE;
        }
        else if (s.items() != sfItems) {
            status = Status.LEDGER_DIFFERS_FROM_SALESFORCE;
        }
        else if (s.folderNodeId() != null) {
            try {
                files = alfresco.countFiles(s.folderNodeId());
                if (files != s.distinctNodes()) {
                    status = Status.ALFRESCO_MISMATCH;
                }
            }
            catch (RuntimeException e) {
                status = Status.ALFRESCO_MISMATCH;
            }
        }
        return new Row(id, s.sobject(), s.folderPath(), sfItems, s.items(), s.verified(), s.failed(), s.pending(),
                files, s.distinctNodes(), status);
    }

    private Path write(List<Row> rows) {
        List<String> lines = new ArrayList<>();
        lines.add("status,record_id,sobject,folder_path,salesforce_items,ledger_items,verified,failed,pending,"
                + "alfresco_files,expected_alfresco_files");
        for (Row r : rows) {
            lines.add(Csv.row(r.status().name(), r.recordId(), r.sobject(), r.folderPath(),
                    String.valueOf(r.salesforceItems()), String.valueOf(r.ledgerItems()), String.valueOf(r.verified()),
                    String.valueOf(r.failed()), String.valueOf(r.pending()),
                    r.alfrescoFiles() == null ? null : String.valueOf(r.alfrescoFiles()),
                    String.valueOf(r.expectedAlfrescoFiles())));
        }
        try {
            Files.createDirectories(reportDir);
            Path file = reportDir.resolve("reconcile-" + LocalDateTime.now().format(STAMP) + ".csv");
            Files.write(file, lines, StandardCharsets.UTF_8);
            return file;
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
