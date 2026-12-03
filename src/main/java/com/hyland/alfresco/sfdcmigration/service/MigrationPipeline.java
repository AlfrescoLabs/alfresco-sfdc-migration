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

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.hyland.alfresco.sfdcmigration.alfresco.AlfrescoGateway;
import com.hyland.alfresco.sfdcmigration.alfresco.AlfrescoGateway.NodeInfo;
import com.hyland.alfresco.sfdcmigration.config.MigrationProperties;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryService;
import com.hyland.alfresco.sfdcmigration.ledger.ItemState;
import com.hyland.alfresco.sfdcmigration.ledger.LedgerRepository;
import com.hyland.alfresco.sfdcmigration.ledger.LedgerRepository.LedgerFolder;
import com.hyland.alfresco.sfdcmigration.ledger.LedgerRepository.LedgerItem;
import com.hyland.alfresco.sfdcmigration.salesforce.SalesforceGateway;

/**
 * Moves discovered items from Salesforce to Alfresco. Every step is recorded in the ledger, so a run
 * can be stopped at any point and started again: items resume from their last durable state.
 * Items are processed one at a time, in an order that uploads each document's versions oldest first.
 */
@Service
public class MigrationPipeline {

    private static final Logger log = LoggerFactory.getLogger(MigrationPipeline.class);

    public record Summary(Map<ItemState, Long> counts, long failedFolders, boolean aborted) {
    }

    private final MigrationProperties props;
    private final LedgerRepository ledger;
    private final DiscoveryService discovery;
    private final SalesforceGateway salesforce;
    private final AlfrescoGateway alfresco;
    private final Path spool;

    public MigrationPipeline(MigrationProperties props, LedgerRepository ledger, DiscoveryService discovery,
            SalesforceGateway salesforce, AlfrescoGateway alfresco) {
        this.props = props;
        this.ledger = ledger;
        this.discovery = discovery;
        this.salesforce = salesforce;
        this.alfresco = alfresco;
        this.spool = Path.of(props.spoolDir());
    }

    /** Rediscover from Salesforce, then process everything that is not yet VERIFIED or SKIPPED. */
    public Summary run() {
        return execute("RUN", true);
    }

    /** Process what is already in the ledger, retrying failures, without rediscovering. */
    public Summary retryFailed() {
        return execute("RETRY_FAILED", false);
    }

    private Summary execute(String mode, boolean rediscover) {
        alfresco.checkAccess();
        int interrupted = ledger.markInterruptedRuns();
        if (interrupted > 0) {
            log.info("Marked {} earlier run(s) as INTERRUPTED", interrupted);
        }
        long runId = ledger.startRun(mode);
        boolean aborted;
        try {
            Files.createDirectories(spool);
            if (rediscover) {
                ledger.saveDiscovery(discovery.discover());
            }
            ledger.resetFailedFolders();
            ledger.resetFailedItems();
            sweepSpool();
            prepareFolders();
            aborted = processItems();
        }
        catch (IOException e) {
            ledger.finishRun(runId, "FAILED");
            throw new UncheckedIOException(e);
        }
        catch (RuntimeException e) {
            ledger.finishRun(runId, "FAILED");
            throw e;
        }
        ledger.finishRun(runId, aborted ? "FAILED" : "COMPLETED");
        return new Summary(ledger.countByState(), ledger.countFailedFolders(), aborted);
    }

    // ---- folders ---------------------------------------------------------------------------

    private void prepareFolders() {
        String orgId = null;
        String instanceUrl = null;
        for (LedgerFolder f : ledger.foldersToPrepare()) {
            try {
                if (orgId == null) {
                    orgId = salesforce.orgId();
                    instanceUrl = salesforce.instanceUrl();
                }
                int slash = f.folderPath().lastIndexOf('/');
                String nodeId = alfresco.ensureRecordFolder(f.folderPath().substring(0, slash), f.name(),
                        f.recordId(), orgId, instanceUrl + "/" + f.recordId());
                ledger.setFolderReady(f.recordId(), nodeId);
            }
            catch (RuntimeException e) {
                log.warn("Folder for record {} failed: {}", f.recordId(), e.toString());
                ledger.setFolderFailed(f.recordId(), truncate("FOLDER: " + e.getMessage()));
            }
        }
    }

    // ---- items -----------------------------------------------------------------------------

    /** Returns true if the run was aborted because too many items failed in a row. */
    private boolean processItems() {
        int consecutiveFailures = 0;
        for (LedgerItem item : ledger.workItems()) {
            try {
                process(item);
                consecutiveFailures = 0;
            }
            catch (Exception e) {
                log.warn("Item {} ({}, record {}) failed: {}", item.id(), item.sfId(), item.recordId(), e.toString());
                ledger.setState(item.id(), ItemState.FAILED, truncate(e.getMessage() == null ? e.toString() : e.getMessage()));
                if (++consecutiveFailures >= props.transfer().maxConsecutiveFailures()) {
                    log.error("Aborting run: {} items failed in a row", consecutiveFailures);
                    return true;
                }
            }
        }
        return false;
    }

    private void process(LedgerItem item) throws IOException {
        Path file = spoolFile(item.id());
        ItemState state = item.state();
        if (state == ItemState.DOWNLOADED && !Files.exists(file)) {
            state = ItemState.DISCOVERED; // spool was cleaned up; fetch again
        }
        if (ledger.earlierVersionPending(item)) {
            // Not a failure of this item: it waits until the earlier version is in Alfresco (see retry-failed).
            log.info("Item {} ({}) waits for an earlier version of its document", item.id(), item.sfId());
            return;
        }

        String md5 = item.localMd5();
        if (state == ItemState.DISCOVERED) {
            md5 = download(item, file);
            ledger.setDownloaded(item.id(), md5);
            state = ItemState.DOWNLOADED;
        }
        String nodeId = item.alfrescoNodeId();
        if (state == ItemState.DOWNLOADED) {
            nodeId = upload(item, file);
            ledger.setUploaded(item.id(), nodeId);
        }
        verify(item, nodeId, md5);
        Files.deleteIfExists(file);
    }

    private String download(LedgerItem item, Path file) throws IOException {
        boolean isFile = item.kind().equals("FILE");
        String sobject = isFile ? "ContentVersion" : "Attachment";
        String field = isFile ? "VersionData" : "Body";
        Path part = spool.resolve(item.id() + ".part");
        MessageDigest md = md5();
        try {
            long bytes;
            try (OutputStream out = new DigestOutputStream(new BufferedOutputStream(Files.newOutputStream(part)), md)) {
                bytes = salesforce.download(sobject, item.sfId(), field, out);
            }
            if (bytes != item.sizeBytes()) {
                throw new IllegalStateException("SIZE_MISMATCH: Salesforce reported " + item.sizeBytes() + " bytes, downloaded " + bytes);
            }
            String md5 = hex(md);
            if (item.sfChecksum() != null && !item.sfChecksum().isBlank() && !item.sfChecksum().equalsIgnoreCase(md5)) {
                throw new IllegalStateException("CHECKSUM_MISMATCH: Salesforce " + item.sfChecksum() + ", downloaded " + md5);
            }
            Files.move(part, file, StandardCopyOption.REPLACE_EXISTING);
            return md5;
        }
        finally {
            Files.deleteIfExists(part);
        }
    }

    private String upload(LedgerItem item, Path file) {
        String nodeId = item.alfrescoNodeId();
        if (nodeId == null) {
            nodeId = ledger.previousVersionNodeId(item);
        }
        String comment = "Migrated from Salesforce " + item.sfId();
        if (nodeId == null) {
            // First version of this document. A crash or timeout after Alfresco stored the file but before
            // the ledger was updated leaves a file we can adopt instead of uploading again.
            NodeInfo existing = alfresco.findChild(item.folderNodeId(), item.fileName());
            if (existing != null && !existing.folder() && existing.sizeBytes() == item.sizeBytes()
                    && !ledger.nodeIdUsed(existing.id())) {
                ledger.setNodeId(item.id(), existing.id());
                return existing.id();
            }
            // Created with its content in one request, so the first Alfresco version is the real content.
            nodeId = alfresco.createFile(item.folderNodeId(), item.fileName(), file, comment).id();
            ledger.setNodeId(item.id(), nodeId);
            return nodeId;
        }
        // A later version (or a retry onto a node we already own) is a new version of the existing node.
        ledger.setNodeId(item.id(), nodeId);
        alfresco.uploadContent(nodeId, item.fileName(), file, comment, props.transfer().streaming(item.sizeBytes()));
        return nodeId;
    }

    private void verify(LedgerItem item, String nodeId, String localMd5) {
        NodeInfo info = alfresco.getNode(nodeId);
        if (!item.folderNodeId().equals(info.parentId())) {
            throw new IllegalStateException("WRONG_PARENT: node " + nodeId + " is under " + info.parentId());
        }
        // The node only holds this item's content while no later version of the document is in Alfresco.
        boolean current = !ledger.laterVersionUploaded(item);
        if (current && info.sizeBytes() != item.sizeBytes()) {
            throw new IllegalStateException("SIZE_MISMATCH: Alfresco has " + info.sizeBytes() + " bytes, expected " + item.sizeBytes());
        }
        boolean deep = current && (props.verify().deep() || ThreadLocalRandom.current().nextDouble() < props.verify().sampleRate());
        if (deep) {
            MessageDigest md = md5();
            try (OutputStream out = new DigestOutputStream(OutputStream.nullOutputStream(), md)) {
                alfresco.downloadContent(nodeId, out);
            }
            catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            String actual = hex(md);
            if (!actual.equalsIgnoreCase(localMd5)) {
                throw new IllegalStateException("CONTENT_HASH_MISMATCH: Alfresco " + actual + ", expected " + localMd5);
            }
        }
        ledger.setVerified(item.id(), deep);
    }

    // ---- housekeeping ----------------------------------------------------------------------

    /** Removes partial downloads and spool files that belong to no unfinished item. */
    void sweepSpool() throws IOException {
        Set<Long> active = ledger.activeItemIds();
        try (Stream<Path> files = Files.list(spool)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                String name = p.getFileName().toString();
                if (name.endsWith(".part")) {
                    Files.deleteIfExists(p);
                }
                else if (name.endsWith(".bin")) {
                    try {
                        long id = Long.parseLong(name.substring(0, name.length() - 4));
                        if (!active.contains(id)) {
                            Files.deleteIfExists(p);
                        }
                    }
                    catch (NumberFormatException ignored) {
                        // not ours
                    }
                }
            }
        }
    }

    private Path spoolFile(long itemId) {
        return spool.resolve(itemId + ".bin");
    }

    private static MessageDigest md5() {
        try {
            return MessageDigest.getInstance("MD5");
        }
        catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(MessageDigest md) {
        return java.util.HexFormat.of().formatHex(md.digest());
    }

    private static String truncate(String s) {
        return s == null ? null : s.length() <= 500 ? s : s.substring(0, 500);
    }
}
