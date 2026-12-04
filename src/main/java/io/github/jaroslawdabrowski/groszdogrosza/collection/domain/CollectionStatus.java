package io.github.jaroslawdabrowski.groszdogrosza.collection.domain;

public enum CollectionStatus {
    /** Created but not yet opened for contributions - requirements not computed yet. */
    DRAFT,
    /** Open for contributions; requirements are fixed and contributions are being tracked. */
    ACTIVE,
    /** Settled: actual cost recorded, SettlementPolicy applied, leftovers credited to piggy banks. */
    SETTLED,
    /** Called off before settling (e.g. created by mistake, with the wrong amount): every
     *  student's payments were refunded to their piggy bank and the requirements removed. */
    CANCELLED
}
