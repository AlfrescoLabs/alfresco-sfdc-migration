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
package com.hyland.alfresco.sfdcmigration.alfresco;

import feign.FeignException;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.alfresco.core.handler.NodesApi;
import org.alfresco.core.model.Node;
import org.alfresco.core.model.NodeBodyCreate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;

/**
 * Folders, nodes and properties go through the Alfresco Java SDK. Content uploads can instead
 * stream from the spool with RestClient, because the SDK's updateNodeContent takes the whole file
 * as a byte[]. Paths start at the repository root, which the REST API calls -root- (Company Home).
 */
@Component
public class SdkAlfrescoGateway implements AlfrescoGateway {

  static final String ROOT = "-root-";
  static final String ROOT_NAME = "Company Home";
  static final String RECORD_TYPE = "sfdc:record";
  static final String PROP_RECORD_ID = "sfdc:recordId";
  static final String PROP_ORG_ID = "sfdc:orgId";

  private final NodesApi nodes;
  private final RestClient rest;
  private final String username;
  private final String password;
  private final Map<String, String> pathCache = new ConcurrentHashMap<>();

  public SdkAlfrescoGateway(
      NodesApi nodes,
      @Value("${content.service.url}") String url,
      @Value("${content.service.path}") String path,
      @Value("${content.service.security.basicAuth.username:}") String username,
      @Value("${content.service.security.basicAuth.password:}") String password) {
    this.nodes = nodes;
    this.rest = RestClient.builder().baseUrl(url + path).build();
    this.username = username;
    this.password = password;
  }

  @Override
  public void checkAccess() {
    nodes.getNode(ROOT, null, null, null);
  }

  @Override
  public String ensureRecordFolder(
      String parentPath, String name, String recordId, String orgId, String description) {
    String parentId = ensurePath(parentPath);
    NodeInfo existing = findChild(parentId, name);
    if (existing != null) {
      if (existing.folder() && recordId.equals(existing.recordId())) {
        return existing.id();
      }
      throw new IllegalStateException(
          "'"
              + name
              + "' already exists under "
              + parentPath
              + " and is not the folder for record "
              + recordId);
    }
    Map<String, Object> props =
        Map.of(PROP_RECORD_ID, recordId, PROP_ORG_ID, orgId, "cm:description", description);
    NodeBodyCreate body = new NodeBodyCreate().name(name).nodeType(RECORD_TYPE).properties(props);
    return nodes
        .createNode(parentId, body, false, null, null, null, null)
        .getBody()
        .getEntry()
        .getId();
  }

  @Override
  public NodeInfo findChild(String folderId, String name) {
    try {
      Node node = nodes.getNode(folderId, List.of("properties"), name, null).getBody().getEntry();
      return toInfo(node);
    } catch (FeignException.NotFound e) {
      return null;
    }
  }

  /**
   * Multipart create-with-content. The SDK's createNode is JSON only, so this goes through
   * RestClient. The file is streamed from the spool, not read into memory.
   */
  @Override
  public NodeInfo createFile(String folderId, String name, Path file, String comment) {
    LinkedMultiValueMap<String, Object> parts = new LinkedMultiValueMap<>();
    // The part's file name picks the mime type; the spool file's own name is only an ID.
    parts.add(
        "filedata",
        new FileSystemResource(file) {
          @Override
          public String getFilename() {
            return name;
          }
        });
    parts.add("name", name);
    parts.add("nodeType", "cm:content");
    parts.add("autoRename", "true");
    parts.add("majorVersion", "true");
    parts.add("comment", comment);

    Map<String, Object> body =
        rest.post()
            .uri(
                u ->
                    u.path("/nodes/{id}/children")
                        .queryParam("versioningEnabled", true)
                        .build(folderId))
            .headers(h -> auth(h))
            .contentType(MediaType.MULTIPART_FORM_DATA)
            .body(parts)
            .retrieve()
            .body(new ParameterizedTypeReference<Map<String, Object>>() {});
    if (body == null
        || !(body.get("entry") instanceof Map<?, ?> entry)
        || entry.get("id") == null) {
      throw new IllegalStateException(
          "Alfresco did not return the created node for '" + name + "'");
    }
    long size =
        entry.get("content") instanceof Map<?, ?> c && c.get("sizeInBytes") instanceof Number n
            ? n.longValue()
            : 0L;
    return new NodeInfo(
        String.valueOf(entry.get("id")),
        String.valueOf(entry.get("name")),
        entry.get("parentId") == null ? folderId : String.valueOf(entry.get("parentId")),
        size,
        false,
        null);
  }

  @Override
  public void uploadContent(
      String nodeId, String fileName, Path file, String comment, boolean streaming) {
    try {
      if (!streaming) {
        nodes.updateNodeContent(nodeId, Files.readAllBytes(file), true, comment, null, null, null);
        return;
      }
      MediaType type =
          MediaTypeFactory.getMediaType(fileName).orElse(MediaType.APPLICATION_OCTET_STREAM);
      rest.put()
          .uri(
              u ->
                  u.path("/nodes/{id}/content")
                      .queryParam("majorVersion", true)
                      .queryParam("comment", "{c}")
                      .build(nodeId, comment))
          .headers(h -> auth(h))
          .contentType(type)
          .body(new FileSystemResource(file))
          .retrieve()
          .toBodilessEntity();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public NodeInfo getNode(String nodeId) {
    return toInfo(nodes.getNode(nodeId, List.of("properties"), null, null).getBody().getEntry());
  }

  @Override
  public long countFiles(String folderId) {
    var list =
        nodes
            .listNodeChildren(folderId, 0, 1, null, "(isFile=true)", null, null, null, null)
            .getBody()
            .getList();
    return list.getPagination().getTotalItems();
  }

  @Override
  public long downloadContent(String nodeId, OutputStream out) {
    Long n =
        rest.get()
            .uri("/nodes/{id}/content?attachment=true", nodeId)
            .headers(h -> auth(h))
            .exchange(
                (req, res) -> {
                  if (res.getStatusCode().isError()) {
                    throw new IllegalStateException(
                        "Alfresco returned " + res.getStatusCode() + " for node " + nodeId);
                  }
                  return res.getBody().transferTo(out);
                });
    return n == null ? 0L : n;
  }

  // ---- helpers ---------------------------------------------------------------------------

  /** Creates missing cm:folder segments under the root and returns the last one's node ID. */
  String ensurePath(String path) {
    return pathCache.computeIfAbsent(
        path,
        p -> {
          List<String> segments = new ArrayList<>(List.of(p.split("/")));
          segments.removeIf(String::isBlank);
          if (!segments.isEmpty() && segments.get(0).equals(ROOT_NAME)) {
            segments.remove(0);
          }
          String current = ROOT;
          for (String segment : segments) {
            NodeInfo child = findChild(current, segment);
            if (child == null) {
              NodeBodyCreate body = new NodeBodyCreate().name(segment).nodeType("cm:folder");
              current =
                  nodes
                      .createNode(current, body, false, null, null, null, null)
                      .getBody()
                      .getEntry()
                      .getId();
            } else if (child.folder()) {
              current = child.id();
            } else {
              throw new IllegalStateException(
                  "'" + segment + "' in " + p + " exists but is not a folder");
            }
          }
          return current;
        });
  }

  private void auth(org.springframework.http.HttpHeaders headers) {
    if (username != null && !username.isBlank()) {
      headers.setBasicAuth(username, password);
    }
  }

  private static NodeInfo toInfo(Node n) {
    long size =
        n.getContent() != null && n.getContent().getSizeInBytes() != null
            ? n.getContent().getSizeInBytes()
            : 0L;
    String recordId = null;
    if (n.getProperties() instanceof Map<?, ?> props && props.get(PROP_RECORD_ID) != null) {
      recordId = String.valueOf(props.get(PROP_RECORD_ID));
    }
    return new NodeInfo(
        n.getId(),
        n.getName(),
        n.getParentId(),
        size,
        Boolean.TRUE.equals(n.isIsFolder()),
        recordId);
  }
}
