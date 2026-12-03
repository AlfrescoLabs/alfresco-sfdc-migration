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
package com.hyland.alfresco.sfdcmigration.report;

import com.hyland.alfresco.sfdcmigration.config.MigrationProperties;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryResult;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryResult.Folder;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryResult.Item;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * Writes the plan a run would execute as CSV, one row per file, record failure or excluded record.
 */
@Component
public class DryRunReportWriter {

  private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

  private final Path dir;

  public DryRunReportWriter(MigrationProperties props) {
    this.dir = Path.of(props.reportDir());
  }

  public Path write(DiscoveryResult result) {
    Map<String, Folder> folderByRecord =
        result.folders().stream()
            .collect(
                Collectors.toMap(
                    f -> f.source() + "|" + f.recordId(), Function.identity(), (a, b) -> a));

    List<String> lines = new ArrayList<>();
    lines.add(
        "action,reason,source,sobject,record_id,kind,folder_path,file_name,size_bytes,sf_id,"
            + "content_document_id,version");
    for (Item i : result.items()) {
      Folder f = folderByRecord.get(i.source() + "|" + i.recordId());
      lines.add(
          csv(
              i.skipped() ? "SKIP" : "MIGRATE",
              i.skipReason(),
              i.source(),
              f == null ? null : f.sobject(),
              i.recordId(),
              i.kind().name(),
              f == null ? null : f.folderPath(),
              i.fileName(),
              String.valueOf(i.sizeBytes()),
              i.sfId(),
              i.contentDocumentId(),
              String.valueOf(i.versionNumber())));
    }
    for (var f : result.failures()) {
      lines.add(
          csv(
              "FAIL",
              f.reason(),
              f.source(),
              f.sobject(),
              f.recordId(),
              null,
              null,
              null,
              null,
              null,
              null,
              null));
    }
    for (String id : result.excludedRecordIds()) {
      lines.add(
          csv("EXCLUDED", "EXCLUDE_IDS", null, null, id, null, null, null, null, null, null, null));
    }

    try {
      Files.createDirectories(dir);
      Path file = dir.resolve("dry-run-" + LocalDateTime.now().format(STAMP) + ".csv");
      Files.write(file, lines, StandardCharsets.UTF_8);
      return file;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String csv(String... values) {
    return Csv.row(values);
  }
}
