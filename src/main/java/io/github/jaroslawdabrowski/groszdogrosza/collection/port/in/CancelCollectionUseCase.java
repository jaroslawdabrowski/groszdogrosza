package io.github.jaroslawdabrowski.groszdogrosza.collection.port.in;

/**
 * Calls off an ACTIVE collection as a whole - the "created it by mistake" case (wrong
 * amount, wrong students), where creating it already swept piggy bank money into it. For
 * every student in it: deletes their requirement and contributions and refunds what they
 * paid to their piggy bank (same as {@link RemoveStudentFromCollectionUseCase}, but with a
 * {@code COLLECTION_CANCELLED} ledger entry), then marks the collection CANCELLED and
 * sweeps each refunded balance into the student's other ACTIVE collections - so a
 * corrected collection created before the wrong one was cancelled still gets paid from the
 * piggy bank. Only legal on an ACTIVE collection.
 */
public interface CancelCollectionUseCase {

    void cancelCollection(String classId, String collectionId);
}
