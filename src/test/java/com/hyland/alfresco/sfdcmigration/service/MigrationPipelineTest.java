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

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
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
import com.hyland.alfresco.sfdcmigration.ledger.ItemState;
import com.hyland.alfresco.sfdcmigration.ledger.LedgerRepository;
import com.hyland.alfresco.sfdcmigration.salesforce.SalesforceGateway;

class MigrationPipelineTest {

    @TempDir
    Path dir;

    LedgerRepository ledger;
    FakeSalesforce sf = new FakeSalesforce();
    FakeAlfresco alfresco = new FakeAlfresco();

    @BeforeEach
    void setUp() {
        var ds = new DriverManagerDataSource("jdbc:sqlite:" + dir.resolve("ledger.db"));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        ledger = new LedgerRepository(JdbcClient.create(ds), new TransactionTemplate(new DataSourceTransactionManager(ds)));
    }

    private MigrationPipeline pipeline(int maxConsecutiveFailures) {
        var props = new MigrationProperties("ledger.db", dir.resolve("spool").toString(), "reports",
                new MigrationProperties.Salesforce(null, null, null, null),
                new Verify(0, true), // deep-verify every item
                new Transfer(TransferMode.AUTO, 3, maxConsecutiveFailures), // 3 bytes: forces both upload paths
                new Exclusions(List.of(), 0, List.of()), Map.of(), Map.of(), List.of());
        return new MigrationPipeline(props, ledger, null, sf, alfresco);
    }

    private static String md5(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    private void discover(String v1Checksum) throws Exception {
        sf.content.put("068A", "abc");
        sf.content.put("068B", "abcd");
        sf.content.put("00PA", "xy");
        var r = new DiscoveryResult();
        r.folders().add(new Folder("s", "Account", "001A", "Acme", "/Company Home/Sites/x/Acme"));
        r.items().add(new Item("s", "001A", Kind.FILE, "068A", "069A", 1, "Contract", "pdf", 3, v1Checksum, null));
        r.items().add(new Item("s", "001A", Kind.FILE, "068B", "069A", 2, "Contract", "pdf", 4, md5("abcd"), null));
        r.items().add(new Item("s", "001A", Kind.ATTACHMENT, "00PA", null, 1, "notes", "txt", 2, null, null));
        ledger.saveDiscovery(r);
    }

    private long spoolFiles() throws IOException {
        Path spool = dir.resolve("spool");
        if (!Files.exists(spool)) {
            return 0;
        }
        try (Stream<Path> s = Files.list(spool)) {
            return s.count();
        }
    }

    @Test
    void migratesVersionsToOneNodeAndVerifiesEverything() throws Exception {
        discover(md5("abc"));

        var summary = pipeline(25).retryFailed();

        assertThat(summary.aborted()).isFalse();
        assertThat(summary.counts().get(ItemState.VERIFIED)).isEqualTo(3L);
        assertThat(alfresco.folders).containsExactly("/Company Home/Sites/x|Acme|001A|00D0|https://sf.example/001A");
        assertThat(alfresco.nodes).hasSize(2); // one node for both versions of the document, one for the attachment
        // Items run attachment first (no document ID), then the document's versions oldest first.
        // The first version of each file is created together with its content; only the document's second
        // version is an update. Transfer max is 3 bytes, so that 4-byte update streams.
        assertThat(alfresco.uploads).extracting(u -> u.fileName() + ":" + u.how())
                .containsExactly("notes.txt:create", "Contract.pdf:create", "Contract.pdf:stream");
        assertThat(alfresco.uploads.get(1).nodeId()).isEqualTo(alfresco.uploads.get(2).nodeId());
        // Two Salesforce versions give exactly two Alfresco versions: no empty version in front.
        assertThat(alfresco.versions.values()).containsExactlyInAnyOrder(1, 2);
        assertThat(spoolFiles()).isZero();
    }

    @Test
    void checksumMismatchFailsTheItemAndLeavesNoSpoolFile() throws Exception {
        discover(md5("not-the-content"));

        var summary = pipeline(25).retryFailed();

        var counts = summary.counts();
        assertThat(counts.get(ItemState.FAILED)).isEqualTo(1L);   // v1 fails checksum
        assertThat(counts.get(ItemState.DISCOVERED)).isEqualTo(1L); // v2 waits: earlier version not in Alfresco
        assertThat(counts.get(ItemState.VERIFIED)).isEqualTo(1L);  // the attachment is unaffected
        assertThat(alfresco.uploads).hasSize(1);
        assertThat(spoolFiles()).isZero();
    }

    @Test
    void failedItemsAreRetriedAndLeaveNoEmptyOrDuplicateNodes() throws Exception {
        discover(md5("abc"));
        alfresco.failUploads = true;
        var first = pipeline(25).retryFailed();
        assertThat(first.counts().get(ItemState.FAILED)).isEqualTo(2L);    // attachment and v1
        assertThat(first.counts().get(ItemState.DISCOVERED)).isEqualTo(1L); // v2 waits for v1
        assertThat(alfresco.nodes).isEmpty(); // a failed create leaves nothing behind

        alfresco.failUploads = false;
        var second = pipeline(25).retryFailed();

        assertThat(second.counts().get(ItemState.VERIFIED)).isEqualTo(3L);
        assertThat(alfresco.nodes).hasSize(2);
        assertThat(alfresco.versions.values()).containsExactlyInAnyOrder(1, 2);
    }

    @Test
    void aFileAlreadyStoredByAnEarlierAttemptIsAdoptedNotUploadedAgain() throws Exception {
        discover(md5("abc"));
        // Simulate Alfresco having stored v1 while the client never saw the response (for example a timeout).
        alfresco.nodes.put("node-orphan", new AlfrescoGateway.NodeInfo("node-orphan", "Contract.pdf", "folder-001A", 3, false, null));
        alfresco.versions.put("node-orphan", 1);
        alfresco.bytes.put("node-orphan", "abc".getBytes(StandardCharsets.UTF_8));

        var summary = pipeline(25).retryFailed();

        assertThat(summary.counts().get(ItemState.VERIFIED)).isEqualTo(3L);
        // v1 adopted the existing node; v2 added a version to it, so the document has two versions, not three
        assertThat(alfresco.versions.get("node-orphan")).isEqualTo(2);
        assertThat(alfresco.uploads).extracting(u -> u.fileName() + ":" + u.how())
                .containsExactly("notes.txt:create", "Contract.pdf:stream");
    }

    @Test
    void abortsAfterTooManyConsecutiveFailures() throws Exception {
        discover(md5("abc"));
        alfresco.failUploads = true;

        var summary = pipeline(1).retryFailed();

        assertThat(summary.aborted()).isTrue();
        assertThat(summary.counts().get(ItemState.FAILED)).isEqualTo(1L);
        assertThat(summary.counts().get(ItemState.VERIFIED)).isZero();
    }

    @Test
    void foldersThatConflictFailWithoutStoppingTheRun() throws Exception {
        discover(md5("abc"));
        alfresco.conflictingFolder = true;

        var summary = pipeline(25).retryFailed();

        assertThat(summary.failedFolders()).isEqualTo(1L);
        assertThat(summary.counts().get(ItemState.VERIFIED)).isZero();
        assertThat(summary.counts().get(ItemState.DISCOVERED)).isEqualTo(3L);
    }

    // ---- fakes -----------------------------------------------------------------------------

    static class FakeSalesforce implements SalesforceGateway {
        final Map<String, String> content = new HashMap<>();
        final List<String> downloads = new ArrayList<>();

        public String orgId() { return "00D0"; }
        public String instanceUrl() { return "https://sf.example"; }
        public void query(String soql, Consumer<Map<String, Object>> rows) { throw new UnsupportedOperationException(); }

        public long download(String sobject, String id, String field, OutputStream out) {
            downloads.add(id);
            try {
                byte[] bytes = content.get(id).getBytes(StandardCharsets.UTF_8);
                out.write(bytes);
                return bytes.length;
            }
            catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
    }

    /** how is "create" (first version, with content), "stream" or "memory" (new version of an existing node). */
    record Upload(String nodeId, String fileName, String how) {
    }

    static class FakeAlfresco implements AlfrescoGateway {
        final List<String> folders = new ArrayList<>();
        final Map<String, NodeInfo> nodes = new HashMap<>();
        final Map<String, byte[]> bytes = new HashMap<>();
        final Map<String, Integer> versions = new HashMap<>();
        final List<Upload> uploads = new ArrayList<>();
        boolean failUploads;
        boolean conflictingFolder;

        public void checkAccess() { }

        public String ensureRecordFolder(String parentPath, String name, String recordId, String orgId, String description) {
            if (conflictingFolder) {
                throw new IllegalStateException("exists for a different record");
            }
            folders.add(parentPath + "|" + name + "|" + recordId + "|" + orgId + "|" + description);
            return "folder-" + recordId;
        }

        public NodeInfo findChild(String folderId, String name) {
            return nodes.values().stream().filter(n -> n.parentId().equals(folderId) && n.name().equals(name)).findFirst().orElse(null);
        }

        public NodeInfo createFile(String folderId, String name, Path file, String comment) {
            if (failUploads) {
                throw new IllegalStateException("alfresco down"); // nothing is created
            }
            try {
                byte[] b = Files.readAllBytes(file);
                String id = "node-" + (nodes.size() + 1);
                var info = new NodeInfo(id, name, folderId, b.length, false, null);
                nodes.put(id, info);
                bytes.put(id, b);
                versions.put(id, 1);
                uploads.add(new Upload(id, name, "create"));
                return info;
            }
            catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        public void uploadContent(String nodeId, String fileName, Path file, String comment, boolean streaming) {
            if (failUploads) {
                throw new IllegalStateException("alfresco down");
            }
            try {
                byte[] b = Files.readAllBytes(file);
                bytes.put(nodeId, b);
                var old = nodes.get(nodeId);
                nodes.put(nodeId, new NodeInfo(nodeId, old.name(), old.parentId(), b.length, false, null));
                versions.merge(nodeId, 1, Integer::sum);
                uploads.add(new Upload(nodeId, fileName, streaming ? "stream" : "memory"));
            }
            catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        public NodeInfo getNode(String nodeId) { return nodes.get(nodeId); }

        public long countFiles(String folderId) {
            return nodes.values().stream().filter(n -> n.parentId().equals(folderId)).count();
        }

        public long downloadContent(String nodeId, OutputStream out) {
            try {
                out.write(bytes.get(nodeId));
                return bytes.get(nodeId).length;
            }
            catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
    }
}
