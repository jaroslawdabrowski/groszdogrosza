package io.github.jaroslawdabrowski.groszdogrosza.collection.application;

import io.github.jaroslawdabrowski.groszdogrosza.bankstatement.domain.ContributionAllocationPolicy;
import io.github.jaroslawdabrowski.groszdogrosza.collection.domain.Collection;
import io.github.jaroslawdabrowski.groszdogrosza.collection.domain.CollectionNotActiveException;
import io.github.jaroslawdabrowski.groszdogrosza.collection.domain.CollectionStatus;
import io.github.jaroslawdabrowski.groszdogrosza.collection.domain.NewCollectionPolicy;
import io.github.jaroslawdabrowski.groszdogrosza.collection.domain.Contribution;
import io.github.jaroslawdabrowski.groszdogrosza.collection.domain.ContributionRequirement;
import io.github.jaroslawdabrowski.groszdogrosza.collection.domain.ContributionRequirementStatus;
import io.github.jaroslawdabrowski.groszdogrosza.collection.domain.ContributionSource;
import io.github.jaroslawdabrowski.groszdogrosza.collection.domain.SettlementPolicy;
import io.github.jaroslawdabrowski.groszdogrosza.collection.domain.SettlementResult;
import io.github.jaroslawdabrowski.groszdogrosza.collection.domain.StudentAlreadyInCollectionException;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.AddStudentToCollectionUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.CancelCollectionUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.ApplyAutomaticContributionUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.CreateCollectionUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.GetActiveRequirementsForStudentUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.GetCollectionUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.ListCollectionsUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.RecordManualContributionUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.RemoveStudentFromCollectionUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.PreviewSettlementUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.SettleCollectionUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.SweepPiggyBankIntoActiveCollectionsUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.out.CollectionRepositoryPort;
import io.github.jaroslawdabrowski.groszdogrosza.ledger.domain.LedgerAmounts;
import io.github.jaroslawdabrowski.groszdogrosza.ledger.domain.LedgerEventType;
import io.github.jaroslawdabrowski.groszdogrosza.ledger.port.in.RecordLedgerEntryUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.student.domain.Student;
import io.github.jaroslawdabrowski.groszdogrosza.student.port.in.CreditStudentPiggyBankUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.student.port.in.DebitStudentPiggyBankUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.student.port.in.GetStudentUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.student.port.in.ListStudentsUseCase;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@ApplicationScoped
public class CollectionService implements CreateCollectionUseCase, GetCollectionUseCase, ListCollectionsUseCase,
        RecordManualContributionUseCase, ApplyAutomaticContributionUseCase, GetActiveRequirementsForStudentUseCase,
        SettleCollectionUseCase, RemoveStudentFromCollectionUseCase, AddStudentToCollectionUseCase,
        SweepPiggyBankIntoActiveCollectionsUseCase, PreviewSettlementUseCase, CancelCollectionUseCase {

    @Inject
    CollectionRepositoryPort collectionRepository;

    @Inject
    ListStudentsUseCase listStudentsUseCase;

    @Inject
    GetStudentUseCase getStudentUseCase;

    @Inject
    CreditStudentPiggyBankUseCase creditStudentPiggyBankUseCase;

    @Inject
    DebitStudentPiggyBankUseCase debitStudentPiggyBankUseCase;

    @Inject
    RecordLedgerEntryUseCase recordLedgerEntryUseCase;

    @Override
    public Collection createCollection(
            String classId, String title, String description, BigDecimal baseAmountPerStudent,
            List<String> includedStudentIds) {
        NewCollectionPolicy.validate(title, baseAmountPerStudent, includedStudentIds);
        Collection collection = new Collection(UUID.randomUUID().toString(), classId, title.trim(), description,
                CollectionStatus.ACTIVE, baseAmountPerStudent, Instant.now());
        collection = collectionRepository.saveCollection(collection);

        Set<String> included = Set.copyOf(includedStudentIds);

        // Snapshot each INCLUDED student's piggy bank balance NOW and fix the requirement at
        // the collection's nominal per-student amount - see ContributionRequirement's javadoc
        // for why requiredAmount is the nominal amount (not discounted) and why that's
        // deliberately not recomputed later. A student left unchecked on the "who's in this
        // collection" checklist gets no requirement at all, not a zero one - see
        // CreateCollectionUseCase's javadoc for why (an "everyone owes money" collection and
        // a "whoever's coming on the trip owes money" collection are both real cases here) -
        // and, critically, no piggy bank debit either: addRequirementForStudent never runs
        // for them.
        for (Student student : listStudentsUseCase.listStudents(classId)) {
            if (included.contains(student.id())) {
                addRequirementForStudent(collection, student);
            }
        }

        return collection;
    }

    @Override
    public void addStudentToCollection(String classId, String collectionId, String studentId) {
        Collection collection = collectionRepository.findCollectionById(classId, collectionId)
                .orElseThrow(() -> new NoSuchElementException("No such collection: " + collectionId));
        if (collection.status() != CollectionStatus.ACTIVE) {
            // Same reasoning as removeStudentFromCollection's guard - a settled collection's
            // numbers are already final.
            throw new CollectionNotActiveException(collectionId, collection.status());
        }
        if (collectionRepository.findRequirement(collectionId, studentId).isPresent()) {
            throw new StudentAlreadyInCollectionException(collectionId, studentId);
        }
        Student student = getStudentUseCase.getStudent(classId, studentId)
                .orElseThrow(() -> new NoSuchElementException("No such student: " + studentId));
        addRequirementForStudent(collection, student);
    }

    /**
     * Adds a requirement for one student on one collection and immediately sweeps in
     * whatever their CURRENT piggy bank balance can cover - the shared "landing spot" logic
     * both {@code createCollection} (once per included student) and
     * {@code addStudentToCollection} (putting a student back in, e.g. after they were
     * removed by mistake or a trip participant confirms after all) need. See
     * {@code createCollection}'s own comment for why this is a real piggy-bank debit, ledger
     * entry and Contribution, not a silent discount.
     */
    private void addRequirementForStudent(Collection collection, Student student) {
        ContributionRequirement requirement = new ContributionRequirement(
                UUID.randomUUID().toString(), collection.id(), student.id(), collection.baseAmountPerStudent(),
                BigDecimal.ZERO, ContributionRequirementStatus.PENDING);
        collectionRepository.saveRequirement(requirement);

        BigDecimal covered = student.piggyBankBalance().min(collection.baseAmountPerStudent());
        if (covered.signum() > 0) {
            debitStudentPiggyBankUseCase.debitPiggyBank(collection.classId(), student.id(), covered);
            // Same params shape as BankStatementProcessingService.bookMatchedTransaction's
            // identical call for the real-payment case - collectionId, amount, no title
            // (the i18n string for this event type doesn't use one).
            recordLedgerEntryUseCase.record(collection.classId(), student.id(), LedgerEventType.PIGGY_BANK_APPLIED_TO_COLLECTION,
                    java.util.Map.of(
                            "collectionId", collection.id(),
                            "amount", LedgerAmounts.format(covered)));
            applyContribution(collection.classId(), collection.id(), student.id(), covered, ContributionSource.PIGGY_BANK_APPLIED, null);
        }
    }

    @Override
    public Optional<CollectionDetails> getCollection(String classId, String collectionId) {
        return collectionRepository.findCollectionById(classId, collectionId).map(collection -> new CollectionDetails(
                collection,
                collectionRepository.findRequirementsByCollectionId(collectionId),
                collectionRepository.findContributionsByCollectionId(collectionId)));
    }

    @Override
    public List<Collection> listCollections(String classId) {
        return collectionRepository.findAllCollections(classId);
    }

    @Override
    public Contribution recordManualContribution(String classId, String collectionId, String studentId, BigDecimal amount) {
        return bookContribution(classId, collectionId, studentId, amount, ContributionSource.MANUAL, null);
    }

    @Override
    public Contribution applyContribution(
            String classId, String collectionId, String studentId, BigDecimal amount, ContributionSource source,
            String bankTransactionReference) {
        return bookContribution(classId, collectionId, studentId, amount, source, bankTransactionReference);
    }

    private Contribution bookContribution(
            String classId, String collectionId, String studentId, BigDecimal amount, ContributionSource source,
            String bankTransactionReference) {
        Collection collection = collectionRepository.findCollectionById(classId, collectionId)
                .orElseThrow(() -> new NoSuchElementException("No such collection: " + collectionId));
        // The student must be in the same class as the collection - otherwise a treasurer could
        // book money (and write log entries) for another class's child.
        getStudentUseCase.getStudent(classId, studentId)
                .orElseThrow(() -> new NoSuchElementException("No such student: " + studentId));

        Contribution contribution = new Contribution(UUID.randomUUID().toString(), collectionId, studentId, amount,
                source, bankTransactionReference, Instant.now());
        contribution = collectionRepository.saveContribution(contribution);

        collectionRepository.findRequirement(collectionId, studentId).ifPresent(requirement ->
                collectionRepository.saveRequirement(requirement.withAdditionalPayment(amount)));

        recordLedgerEntryUseCase.record(classId, studentId, LedgerEventType.CONTRIBUTION_RECEIVED, java.util.Map.of(
                "collectionId", collectionId,
                "collectionTitle", collection.title(),
                "amount", LedgerAmounts.format(amount)));

        return contribution;
    }

    @Override
    public List<ContributionRequirement> getActivePendingRequirements(String classId, String studentId) {
        return collectionRepository.findActivePendingRequirementsForStudent(classId, studentId);
    }

    /**
     * See {@link SweepPiggyBankIntoActiveCollectionsUseCase}'s own javadoc for why this
     * exists - the manual-credit gap it fixes. Reuses {@code ContributionAllocationPolicy}
     * with {@code incomingAmount} zero, since by the time this runs the balance has already
     * been updated by the caller - there's nothing "incoming" left to add on top of it,
     * unlike {@code BankStatementProcessingService.bookMatchedTransaction}'s use of the same
     * policy, where crediting and allocating happen as two separate steps against the
     * balance as it stood BEFORE that step's own credit.
     */
    @Override
    public void sweep(String classId, String studentId) {
        Student student = getStudentUseCase.getStudent(classId, studentId)
                .orElseThrow(() -> new NoSuchElementException("No such student: " + studentId));
        List<ContributionRequirement> activeRequirements = getActivePendingRequirements(classId, studentId);
        ContributionAllocationPolicy.AllocationResult allocation = ContributionAllocationPolicy.allocate(
                BigDecimal.ZERO, student.piggyBankBalance(), activeRequirements);

        for (ContributionAllocationPolicy.RequirementAllocation requirementAllocation : allocation.allocations()) {
            debitStudentPiggyBankUseCase.debitPiggyBank(classId, studentId, requirementAllocation.amountApplied());
            recordLedgerEntryUseCase.record(classId, studentId, LedgerEventType.PIGGY_BANK_APPLIED_TO_COLLECTION,
                    java.util.Map.of(
                            "collectionId", requirementAllocation.collectionId(),
                            "amount", LedgerAmounts.format(requirementAllocation.amountApplied())));
            applyContribution(classId, requirementAllocation.collectionId(), studentId, requirementAllocation.amountApplied(),
                    ContributionSource.PIGGY_BANK_APPLIED, null);
        }
    }

    @Override
    public SettlementResult previewSettlement(String classId, String collectionId, BigDecimal actualCostSpent) {
        Collection collection = collectionRepository.findCollectionById(classId, collectionId)
                .orElseThrow(() -> new NoSuchElementException("No such collection: " + collectionId));
        if (collection.status() != CollectionStatus.ACTIVE) {
            throw new CollectionNotActiveException(collectionId, collection.status());
        }
        return SettlementPolicy.settle(collectionRepository.findContributionsByCollectionId(collectionId), actualCostSpent);
    }

    @Override
    public SettlementResult settleCollection(String classId, String collectionId, BigDecimal actualCostSpent) {
        Collection collection = collectionRepository.findCollectionById(classId, collectionId)
                .orElseThrow(() -> new NoSuchElementException("No such collection: " + collectionId));
        if (collection.status() != CollectionStatus.ACTIVE) {
            // Not just a defensive check: without it, a double-clicked "Settle" button or a
            // client retry after a timeout re-runs the block below and credits every
            // contributing student's leftover a second time for money they were never owed.
            throw new CollectionNotActiveException(collectionId, collection.status());
        }

        List<Contribution> contributions = collectionRepository.findContributionsByCollectionId(collectionId);
        SettlementResult result = SettlementPolicy.settle(contributions, actualCostSpent);

        for (SettlementResult.StudentSettlement settlement : result.studentSettlements()) {
            if (settlement.leftoverToCredit().signum() > 0) {
                creditStudentPiggyBankUseCase.creditPiggyBank(classId, settlement.studentId(), settlement.leftoverToCredit());
                recordLedgerEntryUseCase.record(classId, settlement.studentId(), LedgerEventType.PIGGY_BANK_CREDITED,
                        java.util.Map.of("amount", LedgerAmounts.format(settlement.leftoverToCredit())));
            }
            recordLedgerEntryUseCase.record(classId, settlement.studentId(), LedgerEventType.COLLECTION_SETTLED,
                    java.util.Map.of(
                            "collectionId", collectionId,
                            "collectionTitle", collection.title(),
                            "leftoverAmount", LedgerAmounts.format(settlement.leftoverToCredit())));
        }

        collectionRepository.saveCollection(collection.withStatus(CollectionStatus.SETTLED));
        return result;
    }

    @Override
    public void removeStudentFromCollection(String classId, String collectionId, String studentId) {
        Collection collection = collectionRepository.findCollectionById(classId, collectionId)
                .orElseThrow(() -> new NoSuchElementException("No such collection: " + collectionId));
        if (collection.status() != CollectionStatus.ACTIVE) {
            // Same reasoning as settleCollection's guard: a settled collection's numbers are
            // already final and baked into everyone's piggy bank leftover - pulling a
            // student out of it after the fact would need to unwind that settlement, not
            // just delete a requirement.
            throw new CollectionNotActiveException(collectionId, collection.status());
        }
        collectionRepository.findRequirement(collectionId, studentId)
                .orElseThrow(() -> new NoSuchElementException(
                        "Student " + studentId + " is not part of collection " + collectionId));

        refundAndRemoveStudent(collection, studentId,
                collectionRepository.findContributionsByCollectionId(collectionId), LedgerEventType.REMOVED_FROM_COLLECTION);
    }

    @Override
    public void cancelCollection(String classId, String collectionId) {
        Collection collection = collectionRepository.findCollectionById(classId, collectionId)
                .orElseThrow(() -> new NoSuchElementException("No such collection: " + collectionId));
        if (collection.status() != CollectionStatus.ACTIVE) {
            // A settled collection's leftovers are already in piggy banks; cancelling it would
            // need to unwind the settlement. A cancelled one has nothing left to refund.
            throw new CollectionNotActiveException(collectionId, collection.status());
        }
        List<Contribution> contributions = collectionRepository.findContributionsByCollectionId(collectionId);
        // Everyone with a requirement, plus anyone who has money in it without one (a manual
        // contribution can be booked for a student who isn't in the collection) - nobody's
        // payment may stay behind in a cancelled collection.
        List<String> studentIds = java.util.stream.Stream.concat(
                        collectionRepository.findRequirementsByCollectionId(collectionId).stream()
                                .map(ContributionRequirement::studentId),
                        contributions.stream().map(Contribution::studentId))
                .distinct()
                .toList();
        for (String studentId : studentIds) {
            refundAndRemoveStudent(collection, studentId, contributions, LedgerEventType.COLLECTION_CANCELLED);
        }
        collectionRepository.saveCollection(collection.withStatus(CollectionStatus.CANCELLED));

        // Only after the status change (and with this collection's requirements already gone),
        // so the refunded money can only land in the student's OTHER active collections - e.g.
        // the corrected collection the treasurer created before cancelling the wrong one.
        for (String studentId : studentIds) {
            sweep(classId, studentId);
        }
    }

    /**
     * Deletes one student's requirement and every contribution they made to this collection,
     * refunds the sum to their piggy bank and records {@code eventType} in their ledger (even
     * for a 0 zł refund, for the audit trail). Delete, not zero out - the student must vanish
     * from this collection's breakdown entirely, and their contributions must not still be
     * counted if the collection is later settled (see SettlementPolicy, which sums every
     * Contribution it's handed).
     */
    private void refundAndRemoveStudent(
            Collection collection, String studentId, List<Contribution> collectionContributions, LedgerEventType eventType) {
        List<Contribution> contributions = collectionContributions.stream()
                .filter(contribution -> contribution.studentId().equals(studentId))
                .toList();
        BigDecimal refunded = contributions.stream().map(Contribution::amount).reduce(BigDecimal.ZERO, BigDecimal::add);

        for (Contribution contribution : contributions) {
            collectionRepository.deleteContribution(collection.id(), contribution.id());
        }
        collectionRepository.deleteRequirement(collection.id(), studentId);

        if (refunded.signum() > 0) {
            creditStudentPiggyBankUseCase.creditPiggyBank(collection.classId(), studentId, refunded);
        }
        recordLedgerEntryUseCase.record(collection.classId(), studentId, eventType, java.util.Map.of(
                "collectionId", collection.id(),
                "collectionTitle", collection.title(),
                "refundedAmount", LedgerAmounts.format(refunded)));
    }
}
