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
package com.hyland.alfresco.sfdcmigration.discovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hyland.alfresco.sfdcmigration.config.MigrationProperties;
import com.hyland.alfresco.sfdcmigration.config.MigrationProperties.ContentKind;
import com.hyland.alfresco.sfdcmigration.config.MigrationProperties.Exclusions;
import com.hyland.alfresco.sfdcmigration.config.MigrationProperties.Rule;
import com.hyland.alfresco.sfdcmigration.config.MigrationProperties.Source;
import com.hyland.alfresco.sfdcmigration.config.MigrationProperties.Verify;
import com.hyland.alfresco.sfdcmigration.salesforce.SalesforceGateway;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class DiscoveryServiceTest {

  static final String A1 = "001000000000001AAA";
  static final String A2 = "001000000000002AAA";
  static final String A3 = "001000000000003AAA";
  static final String A4 = "001000000000004AAA";

  /** Canned Salesforce: answers by the object named in the query. */
  static class FakeSalesforce implements SalesforceGateway {
    final List<String> queries = new ArrayList<>();
    List<Map<String, Object>> accounts =
        List.of(
            Map.of("Id", A1, "Name", "Acme"),
            Map.of("Id", A2, "Name", "Acme"),
            Map.of("Id", A3, "Name", "East/West"),
            Map.of("Id", A4, "Name", "Excluded Co"));

    public String orgId() {
      return "00D000000000001EAA";
    }

    public String instanceUrl() {
      return "https://x.my.salesforce.com";
    }

    public long download(String s, String i, String f, OutputStream o) {
      throw new UnsupportedOperationException();
    }

    public void query(String soql, Consumer<Map<String, Object>> rows) {
      queries.add(soql);
      if (soql.contains("FROM Account")) {
        accounts.forEach(rows);
      } else if (soql.contains("FROM ContentDocumentLink")) {
        rows.accept(Map.of("ContentDocumentId", "069000000000001AAA", "LinkedEntityId", A1));
        rows.accept(Map.of("ContentDocumentId", "069000000000001AAA", "LinkedEntityId", A2));
      } else if (soql.contains("FROM ContentVersion")) {
        rows.accept(
            Map.of(
                "Id",
                "068000000000001AAA",
                "ContentDocumentId",
                "069000000000001AAA",
                "Title",
                "Contract",
                "FileExtension",
                "pdf",
                "ContentSize",
                100,
                "Checksum",
                "abc"));
        rows.accept(
            Map.of(
                "Id",
                "068000000000002AAA",
                "ContentDocumentId",
                "069000000000001AAA",
                "Title",
                "Setup",
                "FileExtension",
                "EXE",
                "ContentSize",
                5,
                "Checksum",
                "def"));
      } else if (soql.contains("FROM Attachment")) {
        rows.accept(
            Map.of(
                "Id",
                "00P000000000001AAA",
                "ParentId",
                A3,
                "Name",
                "notes.v2.txt",
                "BodyLength",
                7));
      }
    }
  }

  private static MigrationProperties props(Map<String, Rule> rules, Source... sources) {
    return new MigrationProperties(
        "ledger.db",
        "spool",
        "reports",
        new MigrationProperties.Salesforce(null, null, null, null),
        new Verify(0.05, false),
        new MigrationProperties.Transfer(MigrationProperties.TransferMode.AUTO, 1024, 25),
        new Exclusions(List.of("exe"), 0, List.of()),
        Map.of("site", "salesforce"),
        rules,
        List.of(sources));
  }

  private static Source accounts(List<String> exclude) {
    return new Source(
        "accounts",
        "Account",
        "Type = 'Customer'",
        List.of(),
        exclude,
        null,
        List.of(ContentKind.FILES, ContentKind.ATTACHMENTS),
        null);
  }

  private static final Map<String, Rule> RULES =
      Map.of(
          "Account", new Rule("/Company Home/Sites/{site}/documentLibrary/{objectFolder}", null));

  @Test
  void resolvesFoldersFilesAttachmentsAndExclusions() {
    var sf = new FakeSalesforce();
    var result = new DiscoveryService(props(RULES, accounts(List.of(A4))), sf).discover();

    assertThat(result.folders())
        .extracting(DiscoveryResult.Folder::folderPath)
        .containsExactlyInAnyOrder(
            "/Company Home/Sites/salesforce/documentLibrary/Account/Acme",
            "/Company Home/Sites/salesforce/documentLibrary/Account/Acme 1",
            "/Company Home/Sites/salesforce/documentLibrary/Account/East_West");
    assertThat(result.excludedRecordIds()).containsExactly(A4);
    assertThat(result.failures()).isEmpty();

    // one file linked to two records -> one item per record; .exe skipped by extension
    assertThat(
            result.items().stream()
                .filter(i -> i.kind() == DiscoveryResult.Kind.FILE && !i.skipped()))
        .hasSize(2);
    assertThat(result.items().stream().filter(DiscoveryResult.Item::skipped))
        .extracting(DiscoveryResult.Item::skipReason)
        .containsOnly("EXTENSION_EXCLUDED");
    assertThat(result.items())
        .filteredOn(i -> i.kind() == DiscoveryResult.Kind.ATTACHMENT)
        .singleElement()
        .satisfies(i -> assertThat(i.fileName()).isEqualTo("notes.v2.txt"));

    assertThat(sf.queries.getFirst())
        .isEqualTo("SELECT Id, Name FROM Account WHERE (Type = 'Customer')");
  }

  @Test
  void recordWithMissingPlaceholderFieldFailsAndOthersContinue() {
    var sf = new FakeSalesforce();
    sf.accounts =
        List.of(
            Map.of("Id", A1, "Name", "Acme", "Industry", "Tech"),
            java.util.Collections.unmodifiableMap(
                new java.util.HashMap<String, Object>() {
                  {
                    put("Id", A2);
                    put("Name", "NoIndustry");
                    put("Industry", null);
                  }
                }));
    var rules = Map.of("Account", new Rule("/x/{Account.Industry}", null));

    var result = new DiscoveryService(props(rules, accounts(List.of())), sf).discover();

    assertThat(result.folders())
        .extracting(DiscoveryResult.Folder::folderPath)
        .containsExactly("/x/Tech/Acme");
    assertThat(result.failures())
        .singleElement()
        .satisfies(
            f -> {
              assertThat(f.recordId()).isEqualTo(A2);
              assertThat(f.reason()).startsWith("PATH_RESOLUTION");
            });
    assertThat(sf.queries.getFirst()).startsWith("SELECT Id, Name, Industry FROM Account");
  }

  @Test
  void usesConfiguredNameFieldAndIncludeIds() {
    var sf = new FakeSalesforce();
    sf.accounts = List.of(Map.of("Id", A1, "CaseNumber", "00001234"));
    var rules = Map.of("Account", new Rule("/c", "CaseNumber"));
    var source = new Source("s", "Account", null, List.of(A1), List.of(), null, List.of(), null);

    var result = new DiscoveryService(props(rules, source), sf).discover();

    assertThat(result.folders())
        .singleElement()
        .satisfies(f -> assertThat(f.folderPath()).isEqualTo("/c/00001234"));
    assertThat(sf.queries.getFirst())
        .isEqualTo("SELECT Id, CaseNumber FROM Account WHERE Id IN ('" + A1 + "')");
  }

  @Test
  void invalidPlanFailsBeforeAnyQuery() {
    var sf = new FakeSalesforce();
    var rules = Map.of("Account", new Rule("/x/{Contact.Name}", null));

    assertThatThrownBy(() -> new DiscoveryService(props(rules, accounts(List.of())), sf).discover())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("unknown placeholder");
    assertThatThrownBy(
            () -> new DiscoveryService(props(Map.of(), accounts(List.of())), sf).discover())
        .hasMessageContaining("no rule for sobject");
    assertThat(sf.queries).isEmpty();
  }
}
