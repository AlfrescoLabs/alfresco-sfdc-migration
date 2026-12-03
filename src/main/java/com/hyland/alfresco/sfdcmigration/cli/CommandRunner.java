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
package com.hyland.alfresco.sfdcmigration.cli;

import java.util.List;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import com.hyland.alfresco.sfdcmigration.service.MigrationPipeline;
import com.hyland.alfresco.sfdcmigration.service.MigrationService;

/**
 * Dispatches the first non-option argument: status | dry-run | run | retry-failed | reconcile.
 */
@Component
public class CommandRunner implements ApplicationRunner {

    private final MigrationService migration;

    public CommandRunner(MigrationService migration) {
        this.migration = migration;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<String> commands = args.getNonOptionArgs();
        String command = commands.isEmpty() ? "status" : commands.get(0);
        switch (command) {
            case "status" -> printStatus();
            case "dry-run" -> printDryRun();
            case "reconcile" -> printReconciliation();
            case "run" -> printSummary(migration.run());
            case "retry-failed" -> printSummary(migration.retryFailed());
            default -> throw new IllegalArgumentException(
                    "Unknown command '" + command + "'. Use: status | dry-run | run | retry-failed | reconcile");
        }
    }

    private void printStatus() {
        migration.status().forEach((state, n) -> System.out.printf("%-11s %d%n", state, n));
        migration.statusBySource().forEach((source, counts) -> {
            System.out.printf("%nSource: %s%n", source);
            counts.forEach((state, n) -> {
                if (n > 0) {
                    System.out.printf("  %-11s %d%n", state, n);
                }
            });
        });
    }

    private void printReconciliation() {
        var result = migration.reconcile();
        result.counts().forEach((status, n) -> System.out.printf("%-32s %d%n", status, n));
        System.out.printf("Report: %s%n", result.report().toAbsolutePath());
        System.out.println(result.clean() ? "Everything reconciles." : "Differences found. See the report.");
    }

    private void printSummary(MigrationPipeline.Summary summary) {
        summary.counts().forEach((state, n) -> System.out.printf("%-11s %d%n", state, n));
        System.out.printf("Folders failed: %d%n", summary.failedFolders());
        if (summary.aborted()) {
            System.out.println("Run aborted: too many consecutive failures. See the log; fix the cause, then run retry-failed.");
        }
    }

    private void printDryRun() {
        MigrationService.DryRun dryRun = migration.dryRun();
        var r = dryRun.result();
        long skipped = r.items().size() - r.migratableItems();
        System.out.printf("Folders:        %d%n", r.folders().size());
        System.out.printf("Files to move:  %d%n", r.migratableItems());
        System.out.printf("Files skipped:  %d%n", skipped);
        System.out.printf("Records failed: %d%n", r.failures().size());
        System.out.printf("Records excluded by ID: %d%n", r.excludedRecordIds().size());
        System.out.printf("Report: %s%n", dryRun.report().toAbsolutePath());
    }
}
