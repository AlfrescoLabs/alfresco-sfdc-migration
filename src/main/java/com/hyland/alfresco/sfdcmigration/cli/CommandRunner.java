package com.hyland.alfresco.sfdcmigration.cli;

import java.util.List;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import com.hyland.alfresco.sfdcmigration.ledger.LedgerRepository;

/**
 * Dispatches the first non-option argument: status | dry-run | run | retry-failed.
 * Only status is implemented so far.
 */
@Component
public class CommandRunner implements ApplicationRunner {

    private final LedgerRepository ledger;

    public CommandRunner(LedgerRepository ledger) {
        this.ledger = ledger;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<String> commands = args.getNonOptionArgs();
        String command = commands.isEmpty() ? "status" : commands.get(0);
        switch (command) {
            case "status" -> printStatus();
            case "dry-run", "run", "retry-failed" ->
                    throw new UnsupportedOperationException("'" + command + "' is not implemented yet");
            default -> throw new IllegalArgumentException(
                    "Unknown command '" + command + "'. Use: status | dry-run | run | retry-failed");
        }
    }

    private void printStatus() {
        ledger.countByState().forEach((state, n) -> System.out.printf("%-11s %d%n", state, n));
    }
}
