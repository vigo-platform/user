package ir.vigoapp.user.service.plan.dynamic;

import ir.vigoapp.user.notification.NotificationCommands;
import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.domain.plan.subscription.SubscriptionLifecycle;
import ir.vigoapp.user.dto.plan.DynamicProgram.AthleteDelivery;
import ir.vigoapp.user.dto.plan.DynamicProgram.AthleteProgram;
import ir.vigoapp.user.dto.plan.DynamicProgram.AssessmentInfo;
import ir.vigoapp.user.dto.plan.DynamicProgram.DeliveryInfo;
import ir.vigoapp.user.dto.plan.DynamicProgram.DraftDocument;
import ir.vigoapp.user.dto.plan.DynamicProgram.DraftInfo;
import ir.vigoapp.user.dto.plan.DynamicProgram.Overview;
import ir.vigoapp.user.dto.plan.DynamicProgram.PublishResult;
import ir.vigoapp.user.dto.plan.DynamicProgram.RevisionDetail;
import ir.vigoapp.user.dto.plan.DynamicProgram.RevisionFile;
import ir.vigoapp.user.dto.plan.DynamicProgram.RevisionItem;
import ir.vigoapp.user.dto.plan.DynamicProgram.RevisionList;
import ir.vigoapp.user.dto.plan.DynamicProgram.ServiceDelivery;
import ir.vigoapp.user.repository.PlanSubscriptionRepository;
import ir.vigoapp.user.repository.ProgramCatalogRepository;
import ir.vigoapp.user.repository.ProgramDeliveryRepository;
import ir.vigoapp.user.repository.ProgramDeliveryRepository.LatestDelivery;
import ir.vigoapp.user.service.plan.SubscriptionProgramService;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Overview (C1), publish (C4), revisions (C5 / C6) and the athlete read (A1). */
@Service
public class DynamicProgramService {
    private final ObjectMapper json;
    private final PlanSubscriptionRepository subscriptions;
    private final ProgramDeliveryRepository deliveries;
    private final ProgramCatalogRepository catalog;
    private final ProgramEntitlements entitlements;
    private final ProgramStore store;
    private final NotificationCommands notifications;
    private final SubscriptionProgramService subscriptionPrograms;

    public DynamicProgramService(ObjectMapper json, PlanSubscriptionRepository subscriptions,
                                 ProgramDeliveryRepository deliveries, ProgramCatalogRepository catalog,
                                 ProgramEntitlements entitlements, ProgramStore store, NotificationCommands notifications,
                                 SubscriptionProgramService subscriptionPrograms) {
        this.json = json;
        this.subscriptions = subscriptions;
        this.deliveries = deliveries;
        this.catalog = catalog;
        this.entitlements = entitlements;
        this.store = store;
        this.notifications = notifications;
        this.subscriptionPrograms = subscriptionPrograms;
    }

    // ------------------------------------------------------------------ C1 overview

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Overview overview(long coachId, long subscriptionId) {
        var subscription = subscriptions.findCoachDetail(coachId, subscriptionId).orElseThrow(ApiException::notFound);
        Instant now = Instant.now();
        var lifecycle = SubscriptionLifecycle.of(subscription.getStatus(), subscription.getStartsAt(),
                subscription.getEndsAt(), subscription.getScheduledEndsAt(), now);
        var allowed = entitlements.allowedKinds(subscriptionId, subscription.getPlanId());

        var assessmentRow = store.assessment(subscriptionId);
        boolean available = "SUBMITTED".equals(subscription.getAssessmentStatus())
                && assessmentRow.isPresent() && assessmentRow.get().submittedAt() != null;
        var assessment = new AssessmentInfo(available, available ? assessmentRow.get().revision() : null,
                available ? assessmentRow.get().submittedAt() : null);

        int revision = subscription.getProgramRevision() == null ? 0 : subscription.getProgramRevision();
        var services = deliveries.current(subscriptionId).stream()
                .map(row -> new ServiceDelivery(row.service(), row.source(), row.revision(), row.publishedAt()))
                .toList();
        var delivery = new DeliveryInfo(subscription.getDelivered() ? "DELIVERED" : "WAITING_FOR_PROGRAM",
                revision == 0 ? null : subscription.getProgramSource(), revision,
                revision == 0 ? null : subscription.getProgramAssignedAt(), services);

        var header = store.draftHeader(subscriptionId);
        int draftVersion = header.map(ProgramStore.DraftHeader::draftVersion).orElse(0);
        boolean exists = draftVersion > 0;
        List<String> unpublishedKinds = List.of();
        if (exists) {
            var publishedVersions = store.publishedDraftVersions(subscriptionId);
            unpublishedKinds = allowed.stream()
                    .filter(kind -> header.get().changedVersion(kind) != null
                            && header.get().changedVersion(kind) > publishedVersions.getOrDefault(kind, 0))
                    .toList();
        }
        var draft = new DraftInfo(exists, draftVersion, exists ? header.get().updatedAt() : null,
                !unpublishedKinds.isEmpty(), unpublishedKinds);

        return new Overview(subscription.getSubscriptionId(), subscription.getPlanId(), subscription.getAthleteId(),
                subscription.getAthleteDisplayName(), subscription.getPlanTitle(), lifecycle.status(),
                subscription.getStartsAt(), subscription.getEndsAt(), allowed, assessment, delivery, draft,
                subscription.getBasicInfoStatus(), subscription.getBasicInfoResponder(),
                lifecycle.scheduledEndsAt(), lifecycle.endedAt(), lifecycle.endReason(), lifecycle.canEnd());
    }

    // ------------------------------------------------------------------ C4 publish

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PublishResult publish(long coachId, long subscriptionId, int expectedRevision, int draftVersion,
                                 List<String> selectedKinds) {
        var subscription = subscriptions.findByIdAndCoachId(subscriptionId, coachId).orElseThrow(ApiException::notFound);
        SubscriptionProgramService.requireLive(subscription.getStatus(), subscription.getStartsAt(),
                subscription.getEndsAt(), Instant.now());
        // A private draft is allowed before assessment, but no publication (including a
        // selected kind) may bypass the same prerequisite used by file delivery.
        // The owned subscription is write-locked, just as in assessment submission.
        subscriptionPrograms.requireProgramPrerequisites(subscriptionId);
        var latest = deliveries.latest(subscriptionId);
        int current = latest.map(LatestDelivery::revision).orElse(0);
        if (expectedRevision != current) {
            throw ProgramProblem.conflict("PROGRAM_REVISION_CONFLICT", revisionConflict(current, latest));
        }
        var header = store.draftHeader(subscriptionId)
                .orElseThrow(() -> ProgramProblem.notFound("PROGRAM_DRAFT_NOT_FOUND"));
        if (header.draftVersion() != draftVersion) {
            throw ProgramProblem.conflict("PROGRAM_DRAFT_CHANGED", Map.of("draft_version", header.draftVersion()));
        }
        var allowed = entitlements.allowedKinds(subscriptionId, subscription.getPlanId());
        var document = store.loadDraft(subscriptionId);
        if (selectedKinds != null) {
            var nonEmpty = ProgramDocumentCodec.nonEmptyKinds(document);
            for (String kind : selectedKinds) {
                if (!allowed.contains(kind)) {
                    throw ProgramProblem.conflict("PROGRAM_KIND_NOT_IN_PLAN", Map.of("kind", kind));
                }
                if (!nonEmpty.contains(kind)) {
                    throw ProgramProblem.conflict("PROGRAM_EMPTY", Map.of("kind", kind));
                }
            }
            // Validate and resolve catalogue references only for the selected sections.
            // Unselected draft content stays private and cannot block this publication.
            document = new DraftDocument(
                    selectedKinds.contains("WORKOUT") ? document.workout() : null,
                    selectedKinds.contains("NUTRITION") ? document.nutrition() : null,
                    selectedKinds.contains("SUPPLEMENT") ? document.supplement() : null);
        }
        for (String kind : ProgramDocumentCodec.KIND_ORDER) {
            if (sectionPresent(document, kind) && !allowed.contains(kind)) {
                throw ProgramProblem.conflict("PROGRAM_KIND_NOT_IN_PLAN", Map.of("kind", kind));
            }
        }
        var refs = ProgramDocumentCodec.references(document);
        var lookup = catalog.lookup(refs.exercises(), refs.foods(), refs.supplements(), coachId);
        JsonNode contentNode = ProgramDocumentCodec.toJson(json, document);
        var parsed = ProgramDocumentCodec.parse(contentNode, lookup);
        if (!parsed.valid()) throw ProgramProblem.validation(parsed.issues());
        var kinds = ProgramDocumentCodec.nonEmptyKinds(parsed.document());
        if (kinds.isEmpty()) throw ProgramProblem.conflict("PROGRAM_EMPTY", null);

        var snapshot = ProgramDocumentCodec.snapshot(json, parsed.document(), kinds, lookup);
        String serialized = json.writeValueAsString(snapshot);
        if (serialized.getBytes(StandardCharsets.UTF_8).length > ProgramDocumentCodec.MAX_SNAPSHOT_BYTES) {
            throw ProgramProblem.tooLarge();
        }
        int revision = current + 1;
        Instant publishedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        try {
            store.insertRevision(subscriptionId, revision, header.draftVersion(), coachId,
                    header.assessmentRevision(), serialized, publishedAt);
            store.insertRevisionServices(subscriptionId, revision, kinds);
        } catch (DataIntegrityViolationException race) {
            // The cross-source trigger is the last line of defence behind the subscription row lock.
            throw ProgramProblem.conflict("PROGRAM_REVISION_CONFLICT", revisionConflict(current, latest));
        }
        notifications.programPublished(subscription.getAthleteId(), revision, kinds);
        return new PublishResult(subscriptionId, revision, "DYNAMIC", kinds, publishedAt, header.assessmentRevision());
    }

    private static boolean sectionPresent(DraftDocument document, String kind) {
        return switch (kind) {
            case "WORKOUT" -> document.workout() != null;
            case "NUTRITION" -> document.nutrition() != null;
            case "SUPPLEMENT" -> document.supplement() != null;
            default -> false;
        };
    }

    private static Map<String, Object> revisionConflict(int current, java.util.Optional<LatestDelivery> latest) {
        var data = new LinkedHashMap<String, Object>();
        data.put("program_revision", current);
        latest.ifPresent(value -> data.put("source", value.source()));
        return data;
    }

    // ------------------------------------------------------------------ C5 / C6 revisions

    @Transactional(readOnly = true)
    public RevisionList revisions(long coachId, long subscriptionId) {
        subscriptions.findProgramAccessByIdAndCoachIdAndDeletedAtIsNull(subscriptionId, coachId).orElseThrow(ApiException::notFound);
        int current = deliveries.latest(subscriptionId).map(LatestDelivery::revision).orElse(0);
        var byRevision = new TreeMap<Integer, RevisionItem>(Comparator.reverseOrder());
        for (var row : store.dynamicRevisions(subscriptionId)) {
            byRevision.put(row.revision(), new RevisionItem(row.revision(), "DYNAMIC", row.publishedAt(),
                    store.revisionKinds(subscriptionId, row.revision()), row.assessmentRevision(),
                    row.draftVersion(), null, List.of()));
        }
        var fileRevisions = new TreeMap<Integer, List<ProgramStore.FileRevisionRow>>(Comparator.reverseOrder());
        for (var row : store.fileRevisions(subscriptionId)) {
            fileRevisions.computeIfAbsent(row.revision(), key -> new ArrayList<>()).add(row);
        }
        for (var entry : fileRevisions.entrySet()) {
            if (byRevision.containsKey(entry.getKey())) continue;
            var files = entry.getValue().stream()
                    .map(f -> new RevisionFile(f.service(), f.fileId())).toList();
            var kinds = entry.getValue().stream().map(ProgramStore.FileRevisionRow::service)
                    .distinct().sorted().toList();
            Instant publishedAt = entry.getValue().stream().map(ProgramStore.FileRevisionRow::assignedAt)
                    .filter(java.util.Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);
            byRevision.put(entry.getKey(), new RevisionItem(entry.getKey(), "FILE", publishedAt, kinds, null, null,
                    files.size() == 1 ? files.getFirst().fileId() : null, files));
        }
        return new RevisionList(subscriptionId, current, List.copyOf(byRevision.values()));
    }

    @Transactional(readOnly = true)
    public RevisionDetail revision(long coachId, long subscriptionId, int revision) {
        subscriptions.findProgramAccessByIdAndCoachIdAndDeletedAtIsNull(subscriptionId, coachId).orElseThrow(ApiException::notFound);
        var dynamic = store.dynamicRevision(subscriptionId, revision);
        if (dynamic.isPresent()) {
            var row = dynamic.get();
            return new RevisionDetail(revision, "DYNAMIC", row.publishedAt(), row.draftVersion(),
                    row.assessmentRevision(), store.revisionKinds(subscriptionId, revision), List.of(),
                    json.readTree(row.content()));
        }
        var files = store.fileRevisions(subscriptionId, revision);
        if (files.isEmpty()) throw ApiException.notFound();
        var list = files.stream().map(f -> new RevisionFile(f.service(), f.fileId())).toList();
        var kinds = files.stream().map(ProgramStore.FileRevisionRow::service).distinct().sorted().toList();
        Instant publishedAt = files.stream().map(ProgramStore.FileRevisionRow::assignedAt)
                .filter(java.util.Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);
        return new RevisionDetail(revision, "FILE", publishedAt, null, null, kinds, list, null);
    }

    // ------------------------------------------------------------------ A1 athlete read

    @Transactional(readOnly = true)
    public AthleteProgram athlete(long athleteId, long subscriptionId) {
        var access = subscriptions.findProgramAccessByIdAndAthleteIdAndDeletedAtIsNull(subscriptionId, athleteId)
                .orElseThrow(ApiException::notFound);
        SubscriptionProgramService.requireLive(access.getStatus(), access.getStartsAt(), access.getEndsAt(), Instant.now());
        var latest = deliveries.latest(subscriptionId).orElseThrow(DynamicProgramService::notAssigned);
        var current = deliveries.current(subscriptionId);
        boolean latestDynamic = "DYNAMIC".equals(latest.source());
        JsonNode latestContent = latestDynamic
                ? json.readTree(store.dynamicRevision(subscriptionId, latest.revision())
                        .orElseThrow(DynamicProgramService::notAssigned).content())
                : null;
        List<String> latestKinds = latestDynamic ? store.revisionKinds(subscriptionId, latest.revision()) : List.of();

        var snapshots = new HashMap<Integer, JsonNode>();
        var ordered = new ArrayList<>(current);
        ordered.sort(Comparator.comparingInt((ProgramDeliveryRepository.ServiceDelivery row) -> kindRank(row.service()))
                .thenComparing(ProgramDeliveryRepository.ServiceDelivery::service));
        var list = new ArrayList<AthleteDelivery>();
        for (var row : ordered) {
            JsonNode section = null;
            if ("DYNAMIC".equals(row.source())) {
                JsonNode snapshot = snapshots.computeIfAbsent(row.revision(), rev -> json.readTree(
                        store.dynamicRevision(subscriptionId, rev)
                                .orElseThrow(DynamicProgramService::notAssigned).content()));
                section = section(snapshot, row.service());
            }
            list.add(new AthleteDelivery(row.service(), row.source(), row.revision(), row.publishedAt(), section));
        }
        return new AthleteProgram(subscriptionId, latest.revision(), latest.source(), latest.publishedAt(),
                latestKinds, latestContent, list);
    }

    private static int kindRank(String service) {
        int index = ProgramDocumentCodec.KIND_ORDER.indexOf(service);
        return index < 0 ? ProgramDocumentCodec.KIND_ORDER.size() : index;
    }

    private static JsonNode section(JsonNode snapshot, String service) {
        if (snapshot == null) return null;
        return switch (service) {
            case "WORKOUT" -> snapshot.get("workout");
            case "NUTRITION" -> snapshot.get("nutrition");
            case "SUPPLEMENT" -> snapshot.get("supplement");
            default -> null;
        };
    }

    private static ApiException notAssigned() {
        return new ApiException(404, "PROGRAM_NOT_ASSIGNED", "No program has been assigned",
                "برنامه‌ای اختصاص داده نشده است");
    }
}
