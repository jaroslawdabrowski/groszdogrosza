package io.github.jaroslawdabrowski.groszdogrosza.collection.adapter.in.web;

import io.github.jaroslawdabrowski.groszdogrosza.collection.domain.Collection;
import io.github.jaroslawdabrowski.groszdogrosza.collection.domain.ContributionRequirement;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.AddStudentToCollectionUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.CancelCollectionUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.CreateCollectionUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.GetCollectionUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.GetCollectionUseCase.CollectionDetails;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.ListCollectionsUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.RecordManualContributionUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.RemoveStudentFromCollectionUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.PreviewSettlementUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.collection.port.in.SettleCollectionUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.ledger.domain.LedgerEventType;
import io.github.jaroslawdabrowski.groszdogrosza.ledger.port.in.GetFullLedgerUseCase;
import io.github.jaroslawdabrowski.groszdogrosza.platform.security.ClassContext;
import io.github.jaroslawdabrowski.groszdogrosza.student.port.in.ListStudentsUseCase;
import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@code list}/{@code get} are available to any authenticated parent, but {@code get}
 * returns a different, smaller shape for a non-treasurer caller - see
 * {@link CollectionProgressResponse}: a regular parent gets aggregate progress only (how
 * many students' families paid, how much is still owed in total, a percentage), never the
 * per-student breakdown {@link CollectionDetailsResponse} carries, since that would expose
 * every other family's payment status and amounts. Creating, recording a manual contribution
 * and settling are real money-moving/administrative actions and are treasurer-only - see
 * {@code AuthorizationSupport}. Roles are checked explicitly (not {@code @RolesAllowed})
 * because the source of truth is {@code Parent.role()}, not an identity-provider claim.
 */
@Path("/api/classes/{classId}/collections")
@Authenticated
@Produces(MediaType.APPLICATION_JSON)
public class CollectionResource {

    @Inject
    CreateCollectionUseCase createCollectionUseCase;

    @Inject
    GetCollectionUseCase getCollectionUseCase;

    @Inject
    ListCollectionsUseCase listCollectionsUseCase;

    @Inject
    RecordManualContributionUseCase recordManualContributionUseCase;

    @Inject
    SettleCollectionUseCase settleCollectionUseCase;

    @Inject
    PreviewSettlementUseCase previewSettlementUseCase;

    @Inject
    RemoveStudentFromCollectionUseCase removeStudentFromCollectionUseCase;

    @Inject
    AddStudentToCollectionUseCase addStudentToCollectionUseCase;

    @Inject
    CancelCollectionUseCase cancelCollectionUseCase;

    @Inject
    ListStudentsUseCase listStudentsUseCase;

    @Inject
    GetFullLedgerUseCase getFullLedgerUseCase;

    @Inject
    ClassContext classContext;

    /**
     * Every collection's summary, enriched with the caller's OWN child's status in it (see
     * {@link CollectionResponse}) - the one piece of per-student detail a
     * regular parent is allowed to see here, shown as a small indicator on the Dashboard's
     * cards. Costs one extra {@code getCollection} per collection (this app's usual "fine at
     * this scale" tradeoff, same as {@code PublicOverviewResource}), only when the caller
     * actually resolves to a Parent with a linked Student.
     */
    @GET
    public List<CollectionResponse> list() {
        String myStudentId = classContext.firstOwnStudentId();
        return listCollectionsUseCase.listCollections(classContext.classId()).stream()
                .map(collection -> forViewer(collection, myStudentId))
                .toList();
    }

    private CollectionResponse forViewer(Collection collection, String myStudentId) {
        if (myStudentId == null) {
            return CollectionResponse.from(collection);
        }
        List<ContributionRequirement> requirements = getCollectionUseCase.getCollection(classContext.classId(), collection.id())
                .map(CollectionDetails::requirements)
                .orElse(List.of());
        return CollectionResponse.forViewer(collection, requirements, myStudentId);
    }

    @POST
    public CollectionResponse create(CreateCollectionRequest request) {
        classContext.requireTreasurer();
        return CollectionResponse.from(createCollectionUseCase.createCollection(classContext.classId(),
                request.title(), request.description(), request.baseAmountPerStudent(), request.studentIds()));
    }

    @GET
    @Path("/{id}")
    public Object get(@PathParam("id") String id) {
        return collectionResponseFor(id);
    }

    @POST
    @Path("/{id}/contributions")
    public CollectionDetailsResponse recordContribution(@PathParam("id") String id, RecordContributionRequest request) {
        classContext.requireTreasurer();
        recordManualContributionUseCase.recordManualContribution(classContext.classId(), id, request.studentId(), request.amount());
        CollectionDetails details = getCollectionUseCase.getCollection(classContext.classId(), id)
                .orElseThrow(() -> new NotFoundException("No such collection: " + id));
        String myStudentId = classContext.firstOwnStudentId();
        return CollectionDetailsResponse.from(
                details, listStudentsUseCase.listStudents(classContext.classId()), myStudentId, removedStudentsCountFor(details));
    }

    /** Dry run of {@code settle} - nothing is saved. Treasurer-only, like settling itself. */
    @POST
    @Path("/{id}/settle-preview")
    public SettlementResultResponse previewSettle(@PathParam("id") String id, SettleCollectionRequest request) {
        classContext.requireTreasurer();
        return SettlementResultResponse.from(previewSettlementUseCase.previewSettlement(classContext.classId(), id, request.actualCostSpent()));
    }

    @POST
    @Path("/{id}/settle")
    public SettlementResultResponse settle(@PathParam("id") String id, SettleCollectionRequest request) {
        classContext.requireTreasurer();
        return SettlementResultResponse.from(settleCollectionUseCase.settleCollection(classContext.classId(), id, request.actualCostSpent()));
    }

    /**
     * Treasurer-only. Refunds everything paid into the collection to the students' piggy banks
     * and marks it CANCELLED - see {@link CancelCollectionUseCase}. 409 unless ACTIVE.
     */
    @POST
    @Path("/{id}/cancel")
    public Object cancel(@PathParam("id") String id) {
        classContext.requireTreasurer();
        cancelCollectionUseCase.cancelCollection(classContext.classId(), id);
        return collectionResponseFor(id);
    }

    /**
     * Treasurer-only for any student; a regular parent may also call this, but only for
     * their OWN child ({@code requireSelfOrTreasurerForStudent} - a 403 if {@code studentId}
     * isn't the caller's own linked student) - a parent needing to pull their sick/departing
     * child out of an ACTIVE collection without going through the treasurer. Returns the
     * same role-dependent shape {@code get} does: the full per-student breakdown for a
     * treasurer, aggregate-only progress for a regular parent (never another family's
     * amounts). Only legal on an ACTIVE collection either way -
     * {@code RemoveStudentFromCollectionUseCase} enforces that regardless of caller.
     */
    @DELETE
    @Path("/{id}/students/{studentId}")
    public Object removeStudent(@PathParam("id") String id, @PathParam("studentId") String studentId) {
        classContext.requireTreasurerOrGuardianOf(studentId);
        removeStudentFromCollectionUseCase.removeStudentFromCollection(classContext.classId(), id, studentId);
        return collectionResponseFor(id);
    }

    /** Same self-or-treasurer rule as {@link #removeStudent} - a parent opting their own
     *  child back into an ACTIVE collection they'd been left off or removed from. */
    @POST
    @Path("/{id}/students/{studentId}")
    public Object addStudent(@PathParam("id") String id, @PathParam("studentId") String studentId) {
        classContext.requireTreasurerOrGuardianOf(studentId);
        addStudentToCollectionUseCase.addStudentToCollection(classContext.classId(), id, studentId);
        return collectionResponseFor(id);
    }

    private Object collectionResponseFor(String id) {
        CollectionDetails details = getCollectionUseCase.getCollection(classContext.classId(), id)
                .orElseThrow(() -> new NotFoundException("No such collection: " + id));
        // Computed regardless of role - the treasurer is also a Parent, possibly with their
        // OWN linked Student, and gets the same join/leave affordance on their own page a
        // regular parent does (see CollectionResponse's javadoc).
        String myStudentId = classContext.firstOwnStudentId();
        if (classContext.isTreasurer()) {
            return CollectionDetailsResponse.from(
                    details, listStudentsUseCase.listStudents(classContext.classId()), myStudentId, removedStudentsCountFor(details));
        }
        return CollectionProgressResponse.from(details, myStudentId);
    }

    /**
     * See {@link CollectionDetailsResponse}'s own javadoc on {@code removedStudentsCount} for
     * why this has to come from the ledger rather than {@code CollectionDetails} itself.
     * Counts DISTINCT students, not raw ledger entries - a student added back after being
     * removed (see {@code AddStudentToCollectionUseCase}) writes no ledger entry of its own
     * to "undo" the earlier {@code REMOVED_FROM_COLLECTION} one, so a student removed, added
     * back, then removed again would otherwise be counted twice for what's really one
     * currently-excluded student. Excludes anyone who's back in {@code details.requirements()}
     * right now - a real bug hit in production: a student removed once then re-added still
     * had a stale REMOVED_FROM_COLLECTION entry, inflating the count past how many were
     * actually excluded at the moment this was viewed.
     */
    private int removedStudentsCountFor(CollectionDetails details) {
        Set<String> currentlyIncluded = details.requirements().stream()
                .map(requirement -> requirement.studentId())
                .collect(Collectors.toSet());
        return (int) getFullLedgerUseCase.getFullLedger(classContext.classId()).stream()
                .filter(entry -> entry.eventType() == LedgerEventType.REMOVED_FROM_COLLECTION)
                .filter(entry -> details.collection().id().equals(entry.params().get("collectionId")))
                .map(entry -> entry.studentId())
                .distinct()
                .filter(studentId -> !currentlyIncluded.contains(studentId))
                .count();
    }
}
