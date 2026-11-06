package com.hyland.alfresco.sfdcmigration.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.core.io.ClassPathResource;

class LedgerRepositoryTest {

    @TempDir
    Path dir;

    private LedgerRepository newLedger() {
        var ds = new DriverManagerDataSource("jdbc:sqlite:" + dir.resolve("ledger.db"));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        return new LedgerRepository(JdbcClient.create(ds));
    }

    @Test
    void discoveryIsIdempotentAndCountedByState() {
        LedgerRepository ledger = newLedger();

        assertThat(ledger.addDiscovered("accounts", "001A", "FILE", "068A", "069A", "a", "pdf", 10L, "md5"))
                .isTrue();
        assertThat(ledger.addDiscovered("accounts", "001A", "FILE", "068A", "069A", "a", "pdf", 10L, "md5"))
                .isFalse();

        assertThat(ledger.countByState().get(ItemState.DISCOVERED)).isEqualTo(1L);
        assertThat(ledger.countByState().get(ItemState.VERIFIED)).isZero();
    }

    @Test
    void failedStateIncrementsAttempts() {
        LedgerRepository ledger = newLedger();
        ledger.addDiscovered("accounts", "001A", "FILE", "068A", null, "a", "pdf", 1L, null);

        ledger.setState(1, ItemState.FAILED, "boom");

        assertThat(ledger.countByState().get(ItemState.FAILED)).isEqualTo(1L);
        assertThat(ledger.countNonTerminal()).isEqualTo(1);
    }
}
