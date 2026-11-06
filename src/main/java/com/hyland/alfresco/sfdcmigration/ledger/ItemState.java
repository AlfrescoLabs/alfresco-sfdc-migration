package com.hyland.alfresco.sfdcmigration.ledger;

/** Lifecycle of one ledger item. VERIFIED and SKIPPED are terminal. */
public enum ItemState {
    DISCOVERED, DOWNLOADED, UPLOADED, VERIFIED, FAILED, SKIPPED;

    public boolean isTerminal() {
        return this == VERIFIED || this == SKIPPED;
    }
}
