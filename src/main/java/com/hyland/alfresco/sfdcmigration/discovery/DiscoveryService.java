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

import com.hyland.alfresco.sfdcmigration.config.MigrationProperties;
import com.hyland.alfresco.sfdcmigration.config.MigrationProperties.ContentKind;
import com.hyland.alfresco.sfdcmigration.config.MigrationProperties.Rule;
import com.hyland.alfresco.sfdcmigration.config.MigrationProperties.Source;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryResult.Failure;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryResult.Folder;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryResult.Item;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryResult.Kind;
import com.hyland.alfresco.sfdcmigration.salesforce.SalesforceGateway;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * Resolves the plan against Salesforce: which parent records are in scope, which folder each maps
 * to, and which files/attachments belong in each. Read-only; writes nothing to Alfresco or the
 * ledger.
 */
@Service
public class DiscoveryService {

  static final int BATCH = 200;
  static final int MAX_NAME_COLLISIONS = 50;
  private static final Set<String> BUILT_INS = Set.of("objectFolder", "objectApiName", "orgId");

  private final MigrationProperties props;
  private final SalesforceGateway salesforce;

  public DiscoveryService(MigrationProperties props, SalesforceGateway salesforce) {
    this.props = props;
    this.salesforce = salesforce;
  }

  public DiscoveryResult discover() {
    validatePlan();
    DiscoveryResult result = new DiscoveryResult();
    for (Source source : props.sources()) {
      discoverSource(source, result);
    }
    return result;
  }

  // ---- plan validation -------------------------------------------------------------------

  void validatePlan() {
    if (props.sources().isEmpty()) {
      throw new IllegalStateException("No sources configured under migration.sources");
    }
    for (Source s : props.sources()) {
      if (s.name() == null || s.name().isBlank()) {
        throw new IllegalStateException("Every source needs a name");
      }
      Soql.identifier(s.sobject());
      Rule rule = props.rules().get(s.sobject());
      if (rule == null) {
        throw new IllegalStateException(
            "Source '" + s.name() + "': no rule for sobject " + s.sobject());
      }
      Soql.identifier(rule.effectiveNameField());
      for (String placeholder : new PathTemplate(rule.parentPath()).placeholders()) {
        checkPlaceholder(s, placeholder);
      }
      s.includeIds().forEach(Soql::id);
      s.excludeIds().forEach(Soql::id);
    }
  }

  private void checkPlaceholder(Source s, String placeholder) {
    if (BUILT_INS.contains(placeholder) || props.variables().containsKey(placeholder)) {
      return;
    }
    int dot = placeholder.indexOf('.');
    if (dot > 0 && placeholder.substring(0, dot).equals(s.sobject())) {
      Soql.identifier(placeholder.substring(dot + 1));
      return;
    }
    throw new IllegalStateException(
        "Source '"
            + s.name()
            + "': unknown placeholder {"
            + placeholder
            + "}. Use a built-in (objectFolder, objectApiName, orgId), a migration.variables entry, or {"
            + s.sobject()
            + ".<Field>}");
  }

  // ---- per source ------------------------------------------------------------------------

  private void discoverSource(Source source, DiscoveryResult result) {
    Rule rule = props.rules().get(source.sobject());
    PathTemplate template = new PathTemplate(rule.parentPath());
    String nameField = rule.effectiveNameField();

    Set<String> fields = new LinkedHashSet<>();
    fields.add("Id");
    fields.add(nameField);
    for (String p : template.placeholders()) {
      int dot = p.indexOf('.');
      if (dot > 0) {
        fields.add(p.substring(dot + 1));
      }
    }

    Set<String> excluded =
        source.excludeIds().stream().map(Soql::normalize).collect(Collectors.toSet());
    List<Map<String, Object>> parents = new ArrayList<>();
    for (String soql : parentQueries(source, fields)) {
      salesforce.query(soql, parents::add);
    }

    List<Folder> folders = new ArrayList<>();
    Set<String> seen = new LinkedHashSet<>();
    for (Map<String, Object> row : parents) {
      String id = str(row.get("Id"));
      if (!seen.add(id)) {
        continue;
      }
      if (excluded.contains(Soql.normalize(id))) {
        result.excludedRecordIds().add(id);
        continue;
      }
      try {
        String name = NameSanitizer.sanitize(str(row.get(nameField)));
        String parentPath = template.resolve(lookup(source, row));
        folders.add(
            new Folder(source.name(), source.sobject(), id, name == null ? id : name, parentPath));
      } catch (PathResolutionException e) {
        result
            .failures()
            .add(
                new Failure(
                    source.name(), source.sobject(), id, "PATH_RESOLUTION: " + e.getMessage()));
      }
    }

    List<Folder> placed = applyCollisionSuffixes(folders, result.failures());
    result.folders().addAll(placed);

    List<String> ids = placed.stream().map(Folder::recordId).toList();
    for (List<String> batch : Soql.chunks(ids, BATCH)) {
      if (source.content().contains(ContentKind.FILES)) {
        discoverFiles(source, batch, result);
      }
      if (source.content().contains(ContentKind.ATTACHMENTS)) {
        discoverAttachments(source, batch, result);
      }
    }
  }

  private List<String> parentQueries(Source s, Set<String> fields) {
    String select = "SELECT " + String.join(", ", fields) + " FROM " + Soql.identifier(s.sobject());
    List<String> conditions = new ArrayList<>();
    if (notBlank(s.where())) {
      conditions.add("(" + s.where() + ")");
    }
    if (notBlank(s.excludeWhere())) {
      conditions.add("NOT (" + s.excludeWhere() + ")");
    }
    if (s.includeIds().isEmpty()) {
      return List.of(withWhere(select, conditions));
    }
    List<String> queries = new ArrayList<>();
    for (List<String> batch : Soql.chunks(s.includeIds(), BATCH)) {
      List<String> withIds = new ArrayList<>(conditions);
      withIds.add("Id IN (" + Soql.idList(batch) + ")");
      queries.add(withWhere(select, withIds));
    }
    return queries;
  }

  private static String withWhere(String select, List<String> conditions) {
    return conditions.isEmpty() ? select : select + " WHERE " + String.join(" AND ", conditions);
  }

  private Function<String, String> lookup(Source source, Map<String, Object> row) {
    return key -> {
      if (key.equals("objectFolder")) {
        return objectFolder(source.sobject());
      }
      if (key.equals("objectApiName")) {
        return source.sobject();
      }
      if (key.equals("orgId")) {
        return salesforce.orgId();
      }
      int dot = key.indexOf('.');
      if (dot > 0) {
        return str(row.get(key.substring(dot + 1)));
      }
      return props.variables().get(key);
    };
  }

  /** API name without the custom-object suffix, as the Alfresco connector names type folders. */
  static String objectFolder(String sobject) {
    return sobject.endsWith("__c") ? sobject.substring(0, sobject.length() - 3) : sobject;
  }

  /**
   * Same-named folders under one parent get " 1", " 2", ... by record ID order; beyond 50 they
   * fail.
   */
  static List<Folder> applyCollisionSuffixes(List<Folder> folders, List<Failure> failures) {
    Map<String, List<Folder>> byPath = new LinkedHashMap<>();
    for (Folder f : folders) {
      byPath
          .computeIfAbsent(
              (f.folderPath() + "/" + f.name()).toLowerCase(Locale.ROOT), k -> new ArrayList<>())
          .add(f);
    }
    List<Folder> out = new ArrayList<>();
    for (List<Folder> group : byPath.values()) {
      group.sort((a, b) -> a.recordId().compareTo(b.recordId()));
      for (int i = 0; i < group.size(); i++) {
        Folder f = group.get(i);
        if (i >= MAX_NAME_COLLISIONS) {
          failures.add(
              new Failure(
                  f.source(),
                  f.sobject(),
                  f.recordId(),
                  "NAME_COLLISION: more than "
                      + MAX_NAME_COLLISIONS
                      + " records named '"
                      + f.name()
                      + "'"));
          continue;
        }
        String name = i == 0 ? f.name() : f.name() + " " + i;
        out.add(
            new Folder(f.source(), f.sobject(), f.recordId(), name, f.folderPath() + "/" + name));
      }
    }
    return out;
  }

  // ---- files and attachments -------------------------------------------------------------

  private void discoverFiles(Source source, List<String> recordIds, DiscoveryResult result) {
    Map<String, Set<String>> recordsByDoc = new LinkedHashMap<>();
    salesforce.query(
        "SELECT ContentDocumentId, LinkedEntityId FROM ContentDocumentLink WHERE LinkedEntityId IN ("
            + Soql.idList(recordIds)
            + ")",
        row ->
            recordsByDoc
                .computeIfAbsent(str(row.get("ContentDocumentId")), k -> new LinkedHashSet<>())
                .add(str(row.get("LinkedEntityId"))));

    for (List<String> docs : Soql.chunks(new ArrayList<>(recordsByDoc.keySet()), BATCH)) {
      salesforce.query(
          "SELECT Id, ContentDocumentId, VersionNumber, Title, FileExtension, ContentSize, Checksum "
              + "FROM ContentVersion WHERE ContentDocumentId IN ("
              + Soql.idList(docs)
              + ")",
          row -> {
            String docId = str(row.get("ContentDocumentId"));
            String title = str(row.get("Title"));
            String ext = str(row.get("FileExtension"));
            long size = number(row.get("ContentSize"));
            int version = (int) Math.max(1, parseLong(str(row.get("VersionNumber"))));
            for (String recordId : recordsByDoc.get(docId)) {
              result
                  .items()
                  .add(
                      new Item(
                          source.name(),
                          recordId,
                          Kind.FILE,
                          str(row.get("Id")),
                          docId,
                          version,
                          title,
                          ext,
                          size,
                          str(row.get("Checksum")),
                          skipReason(docId, ext, size)));
            }
          });
    }
  }

  private void discoverAttachments(Source source, List<String> recordIds, DiscoveryResult result) {
    salesforce.query(
        "SELECT Id, ParentId, Name, BodyLength FROM Attachment WHERE ParentId IN ("
            + Soql.idList(recordIds)
            + ")",
        row -> {
          String name = str(row.get("Name"));
          int dot = name == null ? -1 : name.lastIndexOf('.');
          String title = dot > 0 ? name.substring(0, dot) : name;
          String ext = dot > 0 ? name.substring(dot + 1) : null;
          long size = number(row.get("BodyLength"));
          result
              .items()
              .add(
                  new Item(
                      source.name(),
                      str(row.get("ParentId")),
                      Kind.ATTACHMENT,
                      str(row.get("Id")),
                      null,
                      1,
                      title,
                      ext,
                      size,
                      null,
                      skipReason(null, ext, size)));
        });
  }

  private String skipReason(String contentDocumentId, String extension, long size) {
    MigrationProperties.Exclusions ex = props.exclusions();
    if (contentDocumentId != null && ex.contentDocumentIds().contains(contentDocumentId)) {
      return "CONTENT_DOCUMENT_EXCLUDED";
    }
    if (extension != null
        && ex.extensions().stream().anyMatch(e -> e.equalsIgnoreCase(extension))) {
      return "EXTENSION_EXCLUDED";
    }
    if (ex.maxFileSizeBytes() > 0 && size > ex.maxFileSizeBytes()) {
      return "MAX_SIZE_EXCEEDED";
    }
    return null;
  }

  // ---- helpers ---------------------------------------------------------------------------

  private static String str(Object o) {
    return o == null ? null : String.valueOf(o);
  }

  private static long number(Object o) {
    return o instanceof Number n ? n.longValue() : 0L;
  }

  private static long parseLong(String s) {
    try {
      return s == null ? 0L : Long.parseLong(s.trim());
    } catch (NumberFormatException e) {
      return 0L;
    }
  }

  private static boolean notBlank(String s) {
    return s != null && !s.isBlank();
  }
}
