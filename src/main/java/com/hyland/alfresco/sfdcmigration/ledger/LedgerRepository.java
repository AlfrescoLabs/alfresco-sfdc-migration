package com.hyland.alfresco.sfdcmigration.ledger;

import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQLite-backed ledger: the single source of truth for what has been migrated. */
@Repository
public class LedgerRepository {

    private final JdbcClient jdbc;

    public LedgerRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Records a discovered item. Returns false if (sfId, recordId) is already in the ledger,
     * so repeated discovery never resets progress.
     */
    public boolean addDiscovered(String source, String recordId, String kind, String sfId,
            String contentDocumentId, String title, String extension, Long sizeBytes, String sfChecksum) {
        String now = Instant.now().toString();
        return jdbc.sql("""
                INSERT OR IGNORE INTO item
                  (source, record_id, kind, sf_id, content_document_id, title, extension,
                   size_bytes, sf_checksum, state, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'DISCOVERED', ?, ?)
                """)
                .params(source, recordId, kind, sfId, contentDocumentId, title, extension,
                        sizeBytes, sfChecksum, now, now)
                .update() > 0;
    }

    public void setState(long itemId, ItemState state, String error) {
        jdbc.sql("""
                UPDATE item
                   SET state = ?, last_error = ?, updated_at = ?,
                       attempts = attempts + CASE WHEN ? = 'FAILED' THEN 1 ELSE 0 END
                 WHERE id = ?
                """)
                .params(state.name(), error, Instant.now().toString(), state.name(), itemId)
                .update();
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

    /** Items that still need work (anything not VERIFIED or SKIPPED). */
    public int countNonTerminal() {
        return jdbc.sql("SELECT COUNT(*) FROM item WHERE state NOT IN ('VERIFIED','SKIPPED')")
                .query(Integer.class).single();
    }
}
