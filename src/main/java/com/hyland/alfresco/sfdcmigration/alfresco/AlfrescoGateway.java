package com.hyland.alfresco.sfdcmigration.alfresco;

import java.io.OutputStream;
import java.nio.file.Path;

/** The only Alfresco surface the migration needs; keeps the pipeline testable without a repository. */
public interface AlfrescoGateway {

    /** A node as the pipeline needs to see it. recordId is the sfdc:recordId property, null if absent. */
    record NodeInfo(String id, String name, String parentId, long sizeBytes, boolean folder, String recordId) {
    }

    /** Fails fast if the repository is unreachable or the credentials are rejected. */
    void checkAccess();

    /**
     * Creates (or adopts) the sfdc:record folder for a Salesforce record under parentPath, creating missing
     * parent folders. An existing folder is adopted only if it already maps to the same record ID;
     * otherwise this throws. Returns the folder's node ID.
     */
    String ensureRecordFolder(String parentPath, String name, String recordId, String orgId, String description);

    /** Child of a folder by name, or null. */
    NodeInfo findChild(String folderId, String name);

    /**
     * Creates a file node with its content in a single request, so the node's first version (1.0) is the
     * real content. Creating an empty node and then uploading would leave an empty extra version.
     * Auto-renames on a name clash. Nothing is created if the request fails.
     */
    NodeInfo createFile(String folderId, String name, Path file, String comment);

    /**
     * Uploads content to an existing node as a new major version. Streaming reads from the file instead of
     * holding it in memory. fileName is the real file name, used to pick the mime type.
     */
    void uploadContent(String nodeId, String fileName, Path file, String comment, boolean streaming);

    NodeInfo getNode(String nodeId);

    /** Number of files (not folders) directly in a folder. */
    long countFiles(String folderId);

    /** Streams the node's current content to the stream and returns the byte count. */
    long downloadContent(String nodeId, OutputStream out);
}
