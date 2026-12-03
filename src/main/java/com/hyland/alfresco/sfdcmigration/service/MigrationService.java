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
package com.hyland.alfresco.sfdcmigration.service;

import java.nio.file.Path;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryResult;
import com.hyland.alfresco.sfdcmigration.discovery.DiscoveryService;
import com.hyland.alfresco.sfdcmigration.ledger.ItemState;
import com.hyland.alfresco.sfdcmigration.ledger.LedgerRepository;
import com.hyland.alfresco.sfdcmigration.report.DryRunReportWriter;

/**
 * The migration's entry points. The CLI today, and REST or a UI later, are thin callers of this class.
 */
@Service
public class MigrationService {

    public record DryRun(DiscoveryResult result, Path report) {
    }

    private final DiscoveryService discovery;
    private final DryRunReportWriter reportWriter;
    private final LedgerRepository ledger;
    private final MigrationPipeline pipeline;
    private final ReconciliationService reconciliation;

    public MigrationService(DiscoveryService discovery, DryRunReportWriter reportWriter, LedgerRepository ledger,
            MigrationPipeline pipeline, ReconciliationService reconciliation) {
        this.discovery = discovery;
        this.reportWriter = reportWriter;
        this.ledger = ledger;
        this.pipeline = pipeline;
        this.reconciliation = reconciliation;
    }

    /** Compares Salesforce, the ledger and Alfresco per record and writes a CSV. Read-only. */
    public ReconciliationService.Result reconcile() {
        return reconciliation.reconcile();
    }

    public Map<String, Map<ItemState, Long>> statusBySource() {
        return ledger.countBySourceAndState();
    }

    /** Discovers from Salesforce and migrates everything not yet verified. */
    public MigrationPipeline.Summary run() {
        return pipeline.run();
    }

    /** Retries failed items and folders from the ledger without rediscovering. */
    public MigrationPipeline.Summary retryFailed() {
        return pipeline.retryFailed();
    }

    /** Resolves the plan and writes a CSV of what a run would do. Changes nothing in Salesforce, Alfresco or the ledger. */
    public DryRun dryRun() {
        DiscoveryResult result = discovery.discover();
        return new DryRun(result, reportWriter.write(result));
    }

    public Map<ItemState, Long> status() {
        return ledger.countByState();
    }
}
