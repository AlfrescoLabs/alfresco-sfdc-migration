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
package com.hyland.alfresco.sfdcmigration.ledger;

import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryResult;
import com.hyland.alfresco.sfdcmigration.discovery.NameSanitizer;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

/** SQLite-backed ledger: the single source of truth for what has been migrated. */
@Repository
public class LedgerRepository {

  /** A record folder that still has to be created or adopted in Alfresco. */
  public record LedgerFolder(String recordId, String sobject, String name, String folderPath) {}

  /** An item ready for the pipeline, with the Alfresco folder it belongs in. */
  public record LedgerItem(
      long id,
      String recordId,
      String kind,
      String sfId,
      String contentDocumentId,
      int versionNumber,
      String title,
      String extension,
      long sizeBytes,
      String sfChecksum,
      String localMd5,
      String alfrescoNodeId,
      ItemState state,
      String folderNodeId) {

    /**
     * The Alfresco file name: title plus extension, with characters Alfresco rejects replaced by
     * '_'.
     */
    public String fileName() {
      String raw = extension == null || extension.isBlank() ? title : title + "." + extension;
      String name = NameSanitizer.sanitize(raw);
      return name == null ? sfId : name;
    }
  }

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;

  public LedgerRepository(JdbcClient jdbc, TransactionTemplate tx) {
    this.jdbc = jdbc;
    this.tx = tx;
  }

  // ---- discovery -------------------------------------------------------------------------

  /**
   * Stores discovery output. Safe to repeat: existing items keep their state, records that are
   * already FOLDER_READY stay so, and previously FAILED records are retried.
   */
  public void saveDiscovery(DiscoveryResult result) {
    String now = Instant.now().toString();
    tx.executeWithoutResult(
        status -> {
          for (var f : result.folders()) {
            jdbc.sql(
                    """
                        INSERT INTO source_record (record_id, source, sobject, name, folder_path, status)
                        VALUES (?, ?, ?, ?, ?, 'DISCOVERED')
                        ON CONFLICT(record_id) DO UPDATE SET
                          name = excluded.name,
                          folder_path = CASE WHEN status = 'FOLDER_READY' THEN folder_path ELSE excluded.folder_path END,
                          status = CASE WHEN status = 'FAILED' THEN 'DISCOVERED' ELSE status END,
                          error = CASE WHEN status = 'FAILED' THEN NULL ELSE error END
                        """)
                .params(f.recordId(), f.source(), f.sobject(), f.name(), f.folderPath())
                .update();
          }
          for (var f : result.failures()) {
            jdbc.sql(
                    """
                        INSERT INTO source_record (record_id, source, sobject, status, error)
                        VALUES (?, ?, ?, 'FAILED', ?)
                        ON CONFLICT(record_id) DO UPDATE SET error = excluded.error
                          WHERE status IN ('FAILED', 'DISCOVERED')
                        """)
                .params(f.recordId(), f.source(), f.sobject(), f.reason())
                .update();
          }
          for (var i : result.items()) {
            jdbc.sql(
                    """
                        INSERT OR IGNORE INTO item
                          (source, record_id, kind, sf_id, content_document_id, version_number, title, extension,
                           size_bytes, sf_checksum, state, skip_reason, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)
                .params(
                    i.source(),
                    i.recordId(),
                    i.kind().name(),
                    i.sfId(),
                    i.contentDocumentId(),
                    i.versionNumber(),
                    i.title(),
                    i.extension(),
                    i.sizeBytes(),
                    i.sfChecksum(),
                    i.skipped() ? ItemState.SKIPPED.name() : ItemState.DISCOVERED.name(),
                    i.skipReason(),
                    now,
                    now)
                .update();
          }
        });
  }

  // ---- folders ---------------------------------------------------------------------------

  public List<LedgerFolder> foldersToPrepare() {
    return jdbc.sql(
            "SELECT record_id, sobject, name, folder_path FROM source_record WHERE status = 'DISCOVERED' ORDER BY record_id")
        .query(
            (rs, n) ->
                new LedgerFolder(
                    rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)))
        .list();
  }

  public void setFolderReady(String recordId, String nodeId) {
    jdbc.sql(
            "UPDATE source_record SET status = 'FOLDER_READY', folder_node_id = ?, error = NULL WHERE record_id = ?")
        .params(nodeId, recordId)
        .update();
  }

  public void setFolderFailed(String recordId, String error) {
    jdbc.sql("UPDATE source_record SET status = 'FAILED', error = ? WHERE record_id = ?")
        .params(error, recordId)
        .update();
  }

  public int resetFailedFolders() {
    return jdbc.sql(
            "UPDATE source_record SET status = 'DISCOVERED', error = NULL WHERE status = 'FAILED' AND folder_path IS NOT NULL")
        .update();
  }

  public long countFailedFolders() {
    return jdbc.sql("SELECT COUNT(*) FROM source_record WHERE status = 'FAILED'")
        .query(Long.class)
        .single();
  }

  // ---- items -----------------------------------------------------------------------------

  /** Items that still need work, in an order that uploads each document's versions oldest first. */
  public List<LedgerItem> workItems() {
    return jdbc.sql(
            """
                SELECT i.id, i.record_id, i.kind, i.sf_id, i.content_document_id, i.version_number, i.title,
                       i.extension, i.size_bytes, i.sf_checksum, i.local_md5, i.alfresco_node_id, i.state, r.folder_node_id
                  FROM item i JOIN source_record r ON r.record_id = i.record_id
                 WHERE r.status = 'FOLDER_READY' AND i.state IN ('DISCOVERED', 'DOWNLOADED', 'UPLOADED')
                 ORDER BY i.record_id, i.content_document_id, i.version_number, i.id
                """)
        .query(
            (rs, n) ->
                new LedgerItem(
                    rs.getLong(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getInt(6),
                    rs.getString(7),
                    rs.getString(8),
                    rs.getLong(9),
                    rs.getString(10),
                    rs.getString(11),
                    rs.getString(12),
                    ItemState.valueOf(rs.getString(13)),
                    rs.getString(14)))
        .list();
  }

  public void setState(long itemId, ItemState state, String error) {
    jdbc.sql(
            """
                UPDATE item
                   SET state = ?, last_error = ?, updated_at = ?,
                       attempts = attempts + CASE WHEN ? = 'FAILED' THEN 1 ELSE 0 END
                 WHERE id = ?
                """)
        .params(state.name(), error, Instant.now().toString(), state.name(), itemId)
        .update();
  }

  public void setDownloaded(long itemId, String localMd5) {
    jdbc.sql(
            "UPDATE item SET state = 'DOWNLOADED', local_md5 = ?, last_error = NULL, updated_at = ? WHERE id = ?")
        .params(localMd5, Instant.now().toString(), itemId)
        .update();
  }

  /** Remembered as soon as the Alfresco node exists, so a restart reuses it. */
  public void setNodeId(long itemId, String nodeId) {
    jdbc.sql("UPDATE item SET alfresco_node_id = ?, updated_at = ? WHERE id = ?")
        .params(nodeId, Instant.now().toString(), itemId)
        .update();
  }

  public void setUploaded(long itemId, String nodeId) {
    jdbc.sql(
            "UPDATE item SET state = 'UPLOADED', alfresco_node_id = ?, last_error = NULL, updated_at = ? WHERE id = ?")
        .params(nodeId, Instant.now().toString(), itemId)
        .update();
  }

  public void setVerified(long itemId, boolean deep) {
    jdbc.sql(
            "UPDATE item SET state = 'VERIFIED', deep_verified = ?, last_error = NULL, updated_at = ? WHERE id = ?")
        .params(deep ? 1 : 0, Instant.now().toString(), itemId)
        .update();
  }

  /** Node of the nearest earlier version of the same document in the same record, if any. */
  public String previousVersionNodeId(LedgerItem item) {
    if (item.contentDocumentId() == null) {
      return null;
    }
    return jdbc.sql(
            """
                SELECT alfresco_node_id FROM item
                 WHERE record_id = ? AND content_document_id = ? AND version_number < ? AND alfresco_node_id IS NOT NULL
                 ORDER BY version_number DESC LIMIT 1
                """)
        .params(item.recordId(), item.contentDocumentId(), item.versionNumber())
        .query(String.class)
        .optional()
        .orElse(null);
  }

  /** True if an earlier version of this document has not reached Alfresco yet. */
  public boolean earlierVersionPending(LedgerItem item) {
    if (item.contentDocumentId() == null) {
      return false;
    }
    return jdbc.sql(
                """
                SELECT COUNT(*) FROM item
                 WHERE record_id = ? AND content_document_id = ? AND version_number < ?
                   AND state NOT IN ('UPLOADED', 'VERIFIED', 'SKIPPED')
                """)
            .params(item.recordId(), item.contentDocumentId(), item.versionNumber())
            .query(Long.class)
            .single()
        > 0;
  }

  /**
   * True if a later version of this document is already in Alfresco (so the node no longer holds
   * this version).
   */
  public boolean laterVersionUploaded(LedgerItem item) {
    if (item.contentDocumentId() == null) {
      return false;
    }
    return jdbc.sql(
                """
                SELECT COUNT(*) FROM item
                 WHERE record_id = ? AND content_document_id = ? AND version_number > ?
                   AND state IN ('UPLOADED', 'VERIFIED')
                """)
            .params(item.recordId(), item.contentDocumentId(), item.versionNumber())
            .query(Long.class)
            .single()
        > 0;
  }

  public boolean nodeIdUsed(String nodeId) {
    return jdbc.sql("SELECT COUNT(*) FROM item WHERE alfresco_node_id = ?")
            .params(nodeId)
            .query(Long.class)
            .single()
        > 0;
  }

  /** Failed items go back to DISCOVERED so the next pass downloads and uploads them again. */
  public int resetFailedItems() {
    return jdbc.sql("UPDATE item SET state = 'DISCOVERED', updated_at = ? WHERE state = 'FAILED'")
        .params(Instant.now().toString())
        .update();
  }

  /** IDs of items whose spool file may still be needed. */
  public Set<Long> activeItemIds() {
    return jdbc
        .sql("SELECT id FROM item WHERE state IN ('DISCOVERED', 'DOWNLOADED', 'UPLOADED')")
        .query(Long.class)
        .list()
        .stream()
        .collect(Collectors.toSet());
  }

  /** Item counts by state; states with no items are reported as zero. */
  public Map<ItemState, Long> countByState() {
    Map<ItemState, Long> counts = new EnumMap<>(ItemState.class);
    for (ItemState s : ItemState.values()) {
      counts.put(s, 0L);
    }
    jdbc.sql("SELECT state, COUNT(*) AS n FROM item GROUP BY state")
        .query((rs, i) -> Map.entry(ItemState.valueOf(rs.getString("state")), rs.getLong("n")))
        .list()
        .forEach(e -> counts.put(e.getKey(), e.getValue()));
    return counts;
  }

  /** Item counts by state for each plan source. */
  public Map<String, Map<ItemState, Long>> countBySourceAndState() {
    Map<String, Map<ItemState, Long>> out = new TreeMap<>();
    jdbc.sql("SELECT source, state, COUNT(*) FROM item GROUP BY source, state ORDER BY source")
        .query((rs, i) -> new Object[] {rs.getString(1), rs.getString(2), rs.getLong(3)})
        .list()
        .forEach(
            r ->
                out.computeIfAbsent(
                        (String) r[0],
                        k -> {
                          Map<ItemState, Long> m = new EnumMap<>(ItemState.class);
                          for (ItemState s : ItemState.values()) {
                            m.put(s, 0L);
                          }
                          return m;
                        })
                    .put(ItemState.valueOf((String) r[1]), (Long) r[2]));
    return out;
  }

  /** Per-record ledger totals used by reconciliation. */
  public record RecordStats(
      String recordId,
      String sobject,
      String folderPath,
      String folderNodeId,
      String folderStatus,
      long items,
      long verified,
      long failed,
      long pending,
      long distinctNodes) {}

  /**
   * One row per record in the ledger; items excludes SKIPPED, distinctNodes counts Alfresco nodes
   * created.
   */
  public List<RecordStats> recordStats() {
    return jdbc.sql(
            """
                SELECT r.record_id, r.sobject, r.folder_path, r.folder_node_id, r.status,
                       COALESCE(SUM(CASE WHEN i.state != 'SKIPPED' THEN 1 ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN i.state = 'VERIFIED' THEN 1 ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN i.state = 'FAILED' THEN 1 ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN i.state IN ('DISCOVERED', 'DOWNLOADED', 'UPLOADED') THEN 1 ELSE 0 END), 0),
                       COUNT(DISTINCT i.alfresco_node_id)
                  FROM source_record r LEFT JOIN item i ON i.record_id = r.record_id
                 GROUP BY r.record_id
                 ORDER BY r.record_id
                """)
        .query(
            (rs, n) ->
                new RecordStats(
                    rs.getString(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getLong(6),
                    rs.getLong(7),
                    rs.getLong(8),
                    rs.getLong(9),
                    rs.getLong(10)))
        .list();
  }

  /** Items that still need work (anything not VERIFIED or SKIPPED). */
  public int countNonTerminal() {
    return jdbc.sql("SELECT COUNT(*) FROM item WHERE state NOT IN ('VERIFIED','SKIPPED')")
        .query(Integer.class)
        .single();
  }

  // ---- runs ------------------------------------------------------------------------------

  /**
   * Marks runs still RUNNING as INTERRUPTED. Call before starting a run: a run that is still
   * RUNNING at that point was killed (for example with Ctrl+C) and could not record its own end.
   * Assumes only one run at a time.
   */
  public int markInterruptedRuns() {
    return jdbc.sql(
            "UPDATE run SET status = 'INTERRUPTED', finished_at = ? WHERE status = 'RUNNING'")
        .params(Instant.now().toString())
        .update();
  }

  public long startRun(String mode) {
    return jdbc.sql(
            "INSERT INTO run (mode, status, started_at) VALUES (?, 'RUNNING', ?) RETURNING id")
        .params(mode, Instant.now().toString())
        .query(Long.class)
        .single();
  }

  public void finishRun(long runId, String status) {
    jdbc.sql("UPDATE run SET status = ?, finished_at = ? WHERE id = ?")
        .params(status, Instant.now().toString(), runId)
        .update();
  }
}
