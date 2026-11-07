package com.hyland.alfresco.sfdcmigration.cli;

import java.util.List;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import com.hyland.alfresco.sfdcmigration.service.MigrationPipeline;
import com.hyland.alfresco.sfdcmigration.service.MigrationService;

/**
 * Dispatches the first non-option argument: status | dry-run | run | retry-failed.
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
            case "run" -> printSummary(migration.run());
            case "retry-failed" -> printSummary(migration.retryFailed());
            default -> throw new IllegalArgumentException(
                    "Unknown command '" + command + "'. Use: status | dry-run | run | retry-failed");
        }
    }

    private void printStatus() {
        migration.status().forEach((state, n) -> System.out.printf("%-11s %d%n", state, n));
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
