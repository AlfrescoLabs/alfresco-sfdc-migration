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
import jakarta.annotation.PreDestroy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.salesforce.api.InvalidAuthorizationException;
import org.springframework.salesforce.api.QueryResult;
import org.springframework.salesforce.api.ResultItem;
import org.springframework.salesforce.api.Salesforce;
import org.springframework.salesforce.connect.AccessGrant;
import org.springframework.salesforce.connect.SalesforceServiceProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;

import com.hyland.alfresco.sfdcmigration.config.MigrationProperties;

/**
 * spring-salesforce backed gateway using the OAuth 2.0 client credentials flow.
 * Authenticates lazily, so commands that never touch Salesforce (status) need no credentials,
 * and re-authenticates once when a call is rejected as unauthorized.
 */
@Component
public class SpringSalesforceGateway implements SalesforceGateway {

    private final MigrationProperties.Salesforce config;

    private static final Logger log = LoggerFactory.getLogger(SpringSalesforceGateway.class);

    private SalesforceServiceProvider provider;
    private Salesforce api;
    private String accessToken;
    private String instanceUrl;
    private String orgId;

    public SpringSalesforceGateway(MigrationProperties properties) {
        this.config = properties.salesforce();
    }

    /**
     * Revokes the access token when the application shuts down, so a finished run leaves no live token behind.
     * Failures are logged, not thrown: the token expires on its own anyway.
     */
    @PreDestroy
    synchronized void revokeToken() {
        if (accessToken == null) {
            return;
        }
        try {
            provider.getOAuth2Client().revokeToken(accessToken);
        }
        catch (RuntimeException e) {
            log.warn("Could not revoke the Salesforce access token (it will expire on its own): {}", e.toString());
        }
        finally {
            accessToken = null;
            api = null;
        }
    }

    @Override
    public synchronized String orgId() {
        if (orgId == null) {
            query("SELECT Id FROM Organization LIMIT 1", row -> orgId = String.valueOf(row.get("Id")));
        }
        return orgId;
    }

    @Override
    public synchronized String instanceUrl() {
        api(); // ensures authentication has populated the instance URL
        return instanceUrl;
    }

    @Override
    public void query(String soql, Consumer<Map<String, Object>> rows) {
        QueryResult page = withReauth(() -> api().queryOperations().query(soql));
        while (true) {
            if (page.getRecords() != null) {
                for (ResultItem item : page.getRecords()) {
                    rows.accept(toRow(item));
                }
            }
            String next = page.getNextRecordsUrl();
            if (next == null || next.isBlank()) {
                return;
            }
            page = withReauth(() -> api().queryOperations().nextPage(next));
        }
    }

    @Override
    public long download(String sobject, String id, String field, OutputStream out) {
        return withReauth(() -> api().sObjectsOperations().downloadBlob(sobject, id, field, out));
    }

    private static Map<String, Object> toRow(ResultItem item) {
        Map<String, Object> row = new LinkedHashMap<>();
        Map<?, ?> attributes = item.getAttributes();
        attributes.forEach((k, v) -> row.put(String.valueOf(k), v));
        return row;
    }

    private synchronized Salesforce api() {
        if (api == null) {
            authenticate();
        }
        return api;
    }

    private synchronized void authenticate() {
        if (config.tokenUrl() == null || config.tokenUrl().isBlank()) {
            throw new IllegalStateException("migration.salesforce.token-url is not configured");
        }
        String authorizeUrl = config.tokenUrl().replace(
                SalesforceServiceProvider.TOKEN_PATH, SalesforceServiceProvider.AUTHORIZE_PATH);
        provider = new SalesforceServiceProvider(config.clientId(), config.clientSecret(), authorizeUrl, config.tokenUrl());
        AccessGrant grant;
        try {
            grant = provider.getOAuth2Client().clientCredentialsAccess(
                    config.scope() == null || config.scope().isBlank() ? null : config.scope());
        }
        catch (HttpStatusCodeException e) {
            // Token endpoint errors use Spring's default handling; surface Salesforce's own explanation.
            throw new IllegalStateException("Salesforce token request failed (" + e.getStatusCode() + "): "
                    + e.getResponseBodyAsString(), e);
        }
        accessToken = grant.getAccessToken();
        instanceUrl = grant.getInstanceUrl();
        // Pass the instance URL explicitly rather than relying on the OAuth client's shared mutable one.
        api = provider.getApi(accessToken, instanceUrl);
    }

    private <T> T withReauth(Supplier<T> call) {
        try {
            return call.get();
        }
        catch (InvalidAuthorizationException e) {
            authenticate();
            return call.get();
        }
    }
}
