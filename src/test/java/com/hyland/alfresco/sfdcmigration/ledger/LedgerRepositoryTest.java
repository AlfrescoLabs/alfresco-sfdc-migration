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

import static org.assertj.core.api.Assertions.assertThat;

import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryResult;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryResult.Failure;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryResult.Folder;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryResult.Item;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryResult.Kind;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

class LedgerRepositoryTest {

  @TempDir Path dir;

  private LedgerRepository newLedger() {
    var ds = new DriverManagerDataSource("jdbc:sqlite:" + dir.resolve("ledger.db"));
    new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
    return new LedgerRepository(
        JdbcClient.create(ds), new TransactionTemplate(new DataSourceTransactionManager(ds)));
  }

  private static DiscoveryResult discovery() {
    var r = new DiscoveryResult();
    r.folders().add(new Folder("accounts", "Account", "001A", "Acme", "/Company Home/x/Acme"));
    r.items()
        .add(
            new Item(
                "accounts", "001A", Kind.FILE, "068A", "069A", 1, "a", "pdf", 10, "md5", null));
    r.items()
        .add(
            new Item(
                "accounts",
                "001A",
                Kind.FILE,
                "068B",
                "069B",
                1,
                "b",
                "exe",
                5,
                "md5",
                "EXTENSION_EXCLUDED"));
    r.failures().add(new Failure("accounts", "Account", "001B", "PATH_RESOLUTION: no value"));
    return r;
  }

  @Test
  void savingDiscoveryTwiceDoesNotDuplicateOrResetProgress() {
    LedgerRepository ledger = newLedger();
    ledger.saveDiscovery(discovery());
    ledger.setFolderReady("001A", "node-1");
    long id = ledger.workItems().getFirst().id();
    ledger.setDownloaded(id, "abc");

    ledger.saveDiscovery(discovery());

    var counts = ledger.countByState();
    assertThat(counts.get(ItemState.DOWNLOADED)).isEqualTo(1L);
    assertThat(counts.get(ItemState.SKIPPED)).isEqualTo(1L);
    assertThat(counts.get(ItemState.DISCOVERED)).isZero();
    assertThat(ledger.workItems())
        .singleElement()
        .satisfies(
            i -> {
              assertThat(i.folderNodeId()).isEqualTo("node-1");
              assertThat(i.fileName()).isEqualTo("a.pdf");
            });
  }

  @Test
  void failedFoldersAndItemsCanBeReset() {
    LedgerRepository ledger = newLedger();
    ledger.saveDiscovery(discovery());
    assertThat(ledger.foldersToPrepare())
        .singleElement()
        .satisfies(f -> assertThat(f.folderPath()).isEqualTo("/Company Home/x/Acme"));
    assertThat(ledger.countFailedFolders()).isEqualTo(1L); // the path-resolution failure

    ledger.setFolderReady("001A", "node-1");
    long id = ledger.workItems().getFirst().id();
    ledger.setState(id, ItemState.FAILED, "boom");
    assertThat(ledger.countByState().get(ItemState.FAILED)).isEqualTo(1L);
    assertThat(ledger.countNonTerminal()).isEqualTo(1);

    assertThat(ledger.resetFailedItems()).isEqualTo(1);
    assertThat(ledger.countByState().get(ItemState.DISCOVERED)).isEqualTo(1L);
  }

  @Test
  void runsLeftRunningAreMarkedInterruptedButFinishedRunsAreNot() {
    var ds = new DriverManagerDataSource("jdbc:sqlite:" + dir.resolve("ledger.db"));
    new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
    var jdbc = JdbcClient.create(ds);
    var ledger =
        new LedgerRepository(jdbc, new TransactionTemplate(new DataSourceTransactionManager(ds)));
    long finished = ledger.startRun("RUN");
    ledger.finishRun(finished, "COMPLETED");
    long killed = ledger.startRun("RUN");

    assertThat(ledger.markInterruptedRuns()).isEqualTo(1);

    assertThat(
            jdbc.sql("SELECT status FROM run WHERE id = ?")
                .param(finished)
                .query(String.class)
                .single())
        .isEqualTo("COMPLETED");
    assertThat(
            jdbc.sql("SELECT status FROM run WHERE id = ?")
                .param(killed)
                .query(String.class)
                .single())
        .isEqualTo("INTERRUPTED");
    assertThat(
            jdbc.sql("SELECT finished_at FROM run WHERE id = ?")
                .param(killed)
                .query(String.class)
                .single())
        .isNotNull();
    assertThat(ledger.markInterruptedRuns()).isZero();
  }

  @Test
  void versionHelpersFollowDocumentOrder() {
    LedgerRepository ledger = newLedger();
    var r = new DiscoveryResult();
    r.folders().add(new Folder("s", "Account", "001A", "Acme", "/x/Acme"));
    r.items().add(new Item("s", "001A", Kind.FILE, "068A", "069A", 1, "a", "pdf", 1, null, null));
    r.items().add(new Item("s", "001A", Kind.FILE, "068B", "069A", 2, "a", "pdf", 2, null, null));
    ledger.saveDiscovery(r);
    ledger.setFolderReady("001A", "node-1");
    var items = ledger.workItems();
    var v1 = items.get(0);
    var v2 = items.get(1);

    assertThat(v1.versionNumber()).isEqualTo(1);
    assertThat(ledger.earlierVersionPending(v2)).isTrue();
    assertThat(ledger.previousVersionNodeId(v2)).isNull();

    ledger.setUploaded(v1.id(), "n1");

    assertThat(ledger.earlierVersionPending(v2)).isFalse();
    assertThat(ledger.previousVersionNodeId(v2)).isEqualTo("n1");
    assertThat(ledger.nodeIdUsed("n1")).isTrue();
    assertThat(ledger.laterVersionUploaded(v1)).isFalse();
  }
}
