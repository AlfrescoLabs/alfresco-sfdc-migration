package com.hyland.alfresco.sfdcmigration.salesforce;

import java.io.OutputStream;
import java.util.Map;
import java.util.function.Consumer;

/** The only Salesforce surface the migration needs; keeps the pipeline testable without a live org. */
public interface SalesforceGateway {

    /** 18-character ID of the connected org. */
    String orgId();

    /** Base URL records live under, e.g. https://mydomain.my.salesforce.com. */
    String instanceUrl();

    /** Runs a SOQL query, passing each row (field name to value) to the consumer, page by page. */
    void query(String soql, Consumer<Map<String, Object>> rows);

    /** Streams a blob field to the stream and returns the byte count. The caller closes the stream. */
    long download(String sobject, String id, String field, OutputStream out);
}
