package ir.vigoapp.user.service.plan.dynamic;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.dto.plan.DynamicProgram.DraftSaved;
import ir.vigoapp.user.dto.plan.DynamicProgram.DraftView;
import ir.vigoapp.user.repository.PlanSubscriptionRepository;
import ir.vigoapp.user.repository.ProgramCatalogRepository;
import ir.vigoapp.user.repository.ProgramCatalogRepository.Lookup;
import ir.vigoapp.user.service.plan.SubscriptionProgramService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

/** Loads and atomically replaces the whole structured draft of one subscription (C2 / C3). */
@Service
public class ProgramDraftService {
    private final ObjectMapper json;
    private final PlanSubscriptionRepository subscriptions;
    private final ProgramCatalogRepository catalog;
    private final ProgramEntitlements entitlements;
    private final ProgramStore store;

    public ProgramDraftService(ObjectMapper json, PlanSubscriptionRepository subscriptions,
                               ProgramCatalogRepository catalog, ProgramEntitlements entitlements, ProgramStore store) {
        this.json = json;
        this.subscriptions = subscriptions;
        this.catalog = catalog;
        this.entitlements = entitlements;
        this.store = store;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public DraftView get(long coachId, long subscriptionId) {
        var subscription = subscriptions.findCoachDetail(coachId, subscriptionId).orElseThrow(ApiException::notFound);
        var allowed = entitlements.allowedKinds(subscriptionId, subscription.getPlanId());
        var header = store.draftHeader(subscriptionId);
        if (header.isEmpty()) return new DraftView(subscriptionId, 0, null, allowed, null, null);
        var content = store.loadDraft(subscriptionId);
        return new DraftView(subscriptionId, header.get().draftVersion(), header.get().updatedAt(),
                allowed, header.get().assessmentRevision(), content);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DraftSaved save(long coachId, long subscriptionId, int draftVersion, Integer assessmentRevision,
                           JsonNode content) {
        var subscription = subscriptions.findByIdAndCoachId(subscriptionId, coachId).orElseThrow(ApiException::notFound);
        SubscriptionProgramService.requireLive(subscription.getStatus(), subscription.getStartsAt(),
                subscription.getEndsAt(), Instant.now());
        var allowed = entitlements.allowedKinds(subscriptionId, subscription.getPlanId());
        String disallowed = ProgramDocumentCodec.disallowedKind(content, allowed);
        if (disallowed != null) throw ProgramProblem.conflict("PROGRAM_KIND_NOT_IN_PLAN", Map.of("kind", disallowed));
        if (assessmentRevision != null) {
            Integer currentAssessment = store.submittedAssessmentRevision(subscriptionId).orElse(null);
            if (!assessmentRevision.equals(currentAssessment)) {
                throw ProgramProblem.conflict("ASSESSMENT_REVISION_MISMATCH", null);
            }
        }
        int current = store.draftHeader(subscriptionId).map(ProgramStore.DraftHeader::draftVersion).orElse(0);
        if (draftVersion != current) {
            throw ProgramProblem.conflict("PROGRAM_DRAFT_CONFLICT", Map.of("draft_version", current));
        }
        var lookup = lookup(content, coachId);
        var parsed = ProgramDocumentCodec.parse(content, lookup);
        if (!parsed.valid()) throw ProgramProblem.validation(parsed.issues());

        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        if (current == 0) {
            store.insertDraftHeader(subscriptionId, coachId, assessmentRevision, now);
        } else if (store.bumpDraftHeader(subscriptionId, current, assessmentRevision, now) != 1) {
            throw ProgramProblem.conflict("PROGRAM_DRAFT_CONFLICT", Map.of("draft_version", current));
        }
        store.replaceDraftContent(subscriptionId, parsed.document());
        var summary = ProgramDocumentCodec.summary(parsed.document(), lookup);
        return new DraftSaved(subscriptionId, current + 1, now, allowed, assessmentRevision,
                parsed.document(), summary);
    }

    private Lookup lookup(JsonNode content, long coachId) {
        var refs = ProgramDocumentCodec.references(content);
        return catalog.lookup(refs.exercises(), refs.foods(), refs.supplements(), coachId);
    }

    /** Kept for symmetry with the controller's strict JSON reader. */
    public ObjectMapper json() { return json; }
}
