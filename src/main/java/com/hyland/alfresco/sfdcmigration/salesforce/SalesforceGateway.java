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
