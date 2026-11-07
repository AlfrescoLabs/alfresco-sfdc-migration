package com.hyland.alfresco.sfdcmigration.salesforce;

import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.springframework.salesforce.api.InvalidAuthorizationException;
import org.springframework.salesforce.api.QueryResult;
import org.springframework.salesforce.api.ResultItem;
import org.springframework.salesforce.api.Salesforce;
import org.springframework.salesforce.connect.AccessGrant;
import org.springframework.salesforce.connect.SalesforceServiceProvider;
import org.springframework.stereotype.Component;

import com.hyland.alfresco.sfdcmigration.config.MigrationProperties;

/**
 * spring-salesforce backed gateway using the OAuth 2.0 client credentials flow.
 * Authenticates lazily, so commands that never touch Salesforce (status) need no credentials,
 * and re-authenticates once when a call is rejected as unauthorized.
 */
@Component
public class SpringSalesforceGateway implements SalesforceGateway {

    private final MigrationProperties.Salesforce config;

    private SalesforceServiceProvider provider;
    private Salesforce api;
    private String orgId;

    public SpringSalesforceGateway(MigrationProperties properties) {
        this.config = properties.salesforce();
    }

    @Override
    public synchronized String orgId() {
        if (orgId == null) {
            query("SELECT Id FROM Organization LIMIT 1", row -> orgId = String.valueOf(row.get("Id")));
        }
        return orgId;
    }

    @Override
    public String instanceUrl() {
        api(); // ensures authentication has populated the instance URL
        return provider.getOAuth2Client().getInstanceUrl();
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
        AccessGrant grant = provider.getOAuth2Client().clientCredentialsAccess(
                config.scope() == null || config.scope().isBlank() ? null : config.scope());
        api = provider.getApi(grant.getAccessToken());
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
