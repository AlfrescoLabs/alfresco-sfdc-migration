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

import com.hyland.alfresco.sfdcmigration.config.MigrationProperties;
import org.junit.jupiter.api.Test;

class SpringSalesforceGatewayTest {

  @Test
  void revokingBeforeAnyLoginDoesNothing() {
    var props =
        new MigrationProperties(
            "l.db",
            "spool",
            "reports",
            new MigrationProperties.Salesforce(null, null, null, null),
            null,
            null,
            null,
            null,
            null,
            null);

    new SpringSalesforceGateway(props)
        .revokeToken(); // no token held, so no Salesforce call and no exception
  }
}
