package com.hyland.alfresco.sfdcmigration.salesforce;

import org.junit.jupiter.api.Test;

import com.hyland.alfresco.sfdcmigration.config.MigrationProperties;

class SpringSalesforceGatewayTest {

    @Test
    void revokingBeforeAnyLoginDoesNothing() {
        var props = new MigrationProperties("l.db", "spool", "reports",
                new MigrationProperties.Salesforce(null, null, null, null), null, null, null, null, null, null);

        new SpringSalesforceGateway(props).revokeToken(); // no token held, so no Salesforce call and no exception
    }
}
