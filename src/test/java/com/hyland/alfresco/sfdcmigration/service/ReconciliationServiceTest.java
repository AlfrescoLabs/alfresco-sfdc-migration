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

import static org.assertj.core.api.Assertions.assertThat;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import com.hyland.alfresco.sfdcmigration.alfresco.AlfrescoGateway;
import com.hyland.alfresco.sfdcmigration.config.MigrationProperties;
import com.hyland.alfresco.sfdcmigration.config.MigrationProperties.Exclusions;
import com.hyland.alfresco.sfdcmigration.config.MigrationProperties.Transfer;
import com.hyland.alfresco.sfdcmigration.config.MigrationProperties.TransferMode;
import com.hyland.alfresco.sfdcmigration.config.MigrationProperties.Verify;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryResult;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryResult.Folder;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryResult.Item;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryResult.Kind;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryService;
import com.hyland.alfresco.sfdcmigration.ledger.ItemState;
import com.hyland.alfresco.sfdcmigration.ledger.LedgerRepository;
import com.hyland.alfresco.sfdcmigration.service.ReconciliationService.Status;

class ReconciliationServiceTest {

    @TempDir
    Path dir;

    private static Item item(String record, String sfId, String doc) {
        return new Item("s", record, Kind.FILE, sfId, doc, 1, "f", "pdf", 1, null, null);
    }

    private static Folder folder(String record) {
        return new Folder("s", "Account", record, record, "/x/" + record);
    }

    /** Alfresco stub that only answers file counts per folder node. */
    static class CountingAlfresco implements AlfrescoGateway {
        final Map<String, Long> counts;

        CountingAlfresco(Map<String, Long> counts) { this.counts = counts; }

        public long countFiles(String folderId) { return counts.get(folderId); }
        public void checkAccess() { throw new UnsupportedOperationException(); }
        public String ensureRecordFolder(String a, String b, String c, String d, String e) { throw new UnsupportedOperationException(); }
        public NodeInfo findChild(String f, String n) { throw new UnsupportedOperationException(); }
        public NodeInfo createFile(String f, String n, Path p, String c) { throw new UnsupportedOperationException(); }
        public void uploadContent(String n, String f, Path p, String c, boolean s) { throw new UnsupportedOperationException(); }
        public NodeInfo getNode(String n) { throw new UnsupportedOperationException(); }
        public long downloadContent(String n, OutputStream o) { throw new UnsupportedOperationException(); }
    }

    @Test
    void classifiesEachRecordByWhatDiffers() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:sqlite:" + dir.resolve("ledger.db"));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        var ledger = new LedgerRepository(JdbcClient.create(ds), new TransactionTemplate(new DataSourceTransactionManager(ds)));

        // What the ledger recorded: A ok, B has an extra file in Alfresco, C gone from Salesforce, E failed.
        var recorded = new DiscoveryResult();
        for (String r : List.of("001A", "001B", "001C", "001E")) {
            recorded.folders().add(folder(r));
            recorded.items().add(item(r, "068" + r, "069" + r));
        }
        ledger.saveDiscovery(recorded);
        for (String r : List.of("001A", "001B", "001C", "001E")) {
            ledger.setFolderReady(r, "folder-" + r);
        }
        for (var i : ledger.workItems()) {
            if (i.recordId().equals("001E")) {
                ledger.setState(i.id(), ItemState.FAILED, "boom");
            }
            else {
                ledger.setUploaded(i.id(), "node-" + i.recordId());
                ledger.setVerified(i.id(), false);
            }
        }

        // What Salesforce has now: A, B, E as before; D is new; C is gone.
        var now = new DiscoveryResult();
        for (String r : List.of("001A", "001B", "001D", "001E")) {
            now.folders().add(folder(r));
            now.items().add(item(r, "068" + r, "069" + r));
        }
        var discovery = new DiscoveryService(null, null) {
            @Override
            public DiscoveryResult discover() {
                return now;
            }
        };
        var props = new MigrationProperties("ledger.db", "spool", dir.resolve("reports").toString(),
                new MigrationProperties.Salesforce(null, null, null, null), new Verify(0, false),
                new Transfer(TransferMode.AUTO, 1024, 25), new Exclusions(List.of(), 0, List.of()),
                Map.of(), Map.of(), List.of());
        var alfresco = new CountingAlfresco(Map.of("folder-001A", 1L, "folder-001B", 2L));

        var result = new ReconciliationService(ledger, discovery, alfresco, props).reconcile();

        Map<String, Status> byRecord = new java.util.HashMap<>();
        result.rows().forEach(r -> byRecord.put(r.recordId(), r.status()));
        assertThat(byRecord).containsExactlyInAnyOrderEntriesOf(Map.of(
                "001A", Status.OK,
                "001B", Status.ALFRESCO_MISMATCH,
                "001C", Status.NOT_IN_SALESFORCE,
                "001D", Status.NOT_MIGRATED,
                "001E", Status.HAS_FAILURES));
        assertThat(result.clean()).isFalse();
        assertThat(result.counts().get(Status.OK)).isEqualTo(1L);
        assertThat(Files.readAllLines(result.report())).hasSize(6) // header + 5 records
                .first().asString().startsWith("status,record_id");
    }
}
