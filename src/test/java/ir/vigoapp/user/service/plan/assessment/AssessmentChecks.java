package ir.vigoapp.user.service.plan.assessment;

import java.time.Instant;
import java.util.*;
import static ir.vigoapp.user.service.plan.assessment.AssessmentV1.*;

/** Synthetic, dependency-free test cases, also called from JUnit. */
public final class AssessmentChecks {
    private static final Instant T = Instant.parse("2026-12-17T12:00:00Z");
    private static final Map<String,Object> BASIC = Map.of(
            "primaryGoal","STRENGTH","experience","BEGINNER","limitations","SKIP");
    private static int count;

    private static void check(boolean condition, String scenario) {
        if (!condition) throw new AssertionError(scenario);
        count++;
    }
    private static void fails(int status, String code, Runnable fn) {
        try {
            fn.run();
            throw new AssertionError("Expected " + code);
        } catch (Problem p) {
            check(p.status == status && (p.getMessage().equals(code) ||
                    p.issues.stream().anyMatch(i -> code.equals(i.code()))), code);
        }
    }
    public static Map<String,Object> with(Map<String,Object> a, String key, Object value) {
        var b = new LinkedHashMap<>(a);
        b.put(key,value);
        return b;
    }
    public static Map<String,Object> request(int rev, boolean submit, Map<String,Object> answers) {
        return Map.of("formVersion",1,"expectedRevision",rev,"shareWithCoach",submit,
                "action",submit ? "SUBMIT" : "SAVE_DRAFT","answers",answers);
    }
    public static void main(String[] args) {
        count = 0;
        var features = List.of("HOME_WORKOUT_ADAPTATION", "PROGRESS_TRACKING");
        var gym = questions(List.of("WORKOUT"), List.of());
        var home = questions(List.of("WORKOUT"), features);
        var diet = questions(List.of("NUTRITION"), features);
        check(home.size()==6 && gym.size()==4, "Workout and home equipment");
        check(diet.stream().noneMatch(q -> q.code().equals("homeEquipment")), "No exercise question on diet");
        check(diet.stream().anyMatch(q -> q.code().equals("dietPattern")), "Diet");
        check(questions(List.of("CHAT_SUPPORT"),List.of("DIRECT_CONSULTATION")).size()==4,"No duplicate");
        check(questions(List.of("SUPPLEMENT"),List.of("X")).size()==4,"Supplement");
        check(questions(List.of("WORKOUT"),List.of("UNMAPPED")).equals(gym),"Unknown feature cannot add a question");
        fails(409,"ASSESSMENT_SCOPE_UNAVAILABLE",()->questions(List.of(),features));
        var empty = view(44,home,0,null,Map.of());
        check(empty.status().equals("NOT_STARTED") && empty.requiredCount()==5, "Ready");
        fails(404,"NOT_FOUND",()->forCoach(empty));
        var draft = apply(empty,request(0,false,BASIC),T);
        check(draft.status().equals("DRAFT") && draft.answeredRequiredCount()==3, "Partial draft");
        fails(404,"NOT_FOUND",()->forCoach(draft));
        fails(400,"REQUIRED",()->apply(draft,request(1,true,BASIC),T));
        fails(400,"INVALID_CHOICE",()->apply(empty,request(0,false,with(BASIC,"limitations","free text")),T));
        fails(400,"QUESTION_NOT_ALLOWED",()->apply(empty,request(0,false,with(BASIC,"dietPattern","VEGAN")),T));
        fails(400,"QUESTION_NOT_ALLOWED",()->apply(empty,request(0,false,Map.of("coachId",999)),T));
        for (Object x : List.of("3",3.5,0,8,true,List.of(3),Map.of("value",3)))
            fails(400,"INTEGER_OUT_OF_RANGE",()->apply(empty,request(0,false,with(BASIC,"trainingDays",x)),T));
        var full = with(with(BASIC,"trainingDays",3),"homeEquipment","BASIC");
        var send = request(1,true,full);
        fails(400,"CONSENT_REQUIRED",()->apply(draft,with(send,"shareWithCoach",false),T));
        fails(400,"DRAFT_IS_PRIVATE",()->apply(draft,with(send,"action","SAVE_DRAFT"),T));
        fails(409,"FORM_VERSION_CONFLICT",()->apply(draft,with(send,"formVersion",2),T));
        fails(400,"INVALID_FIELDS",()->apply(draft,with(send,"athleteId",2),T));
        fails(400,"INVALID_REVISION",()->apply(draft,with(send,"expectedRevision",-1),T));
        fails(400,"INVALID_ACTION",()->apply(draft,with(send,"action","APPROVED"),T));
        fails(400,"INVALID_TYPE",()->apply(draft,with(send,"answers",List.of()),T));
        fails(409,"ASSESSMENT_REVISION_CONFLICT",()->apply(draft,request(0,true,full),T));
        var ready = apply(empty,request(0,false,full),T);
        check(ready.answeredRequiredCount()==5 && ready.submittedAt()==null, "Full draft remains private");
        fails(404,"NOT_FOUND",()->forCoach(ready));
        var submitted = apply(draft,send,T);
        check(submitted.status().equals("SUBMITTED") && submitted.revision()==2 && T.equals(submitted.submittedAt()), "Submission");
        check(forCoach(submitted).answers().equals(full),"Coach reads final only");
        check(apply(submitted,send,T.plusSeconds(3))==submitted,"Lost reply retry");
        fails(409,"ALREADY_SUBMITTED",()->apply(submitted,request(2,false,BASIC),T));
        var edit = apply(submitted,request(2,true,with(full,"trainingDays",7)),T.plusSeconds(60));
        check(edit.revision()==3 && edit.answers().get("trainingDays").equals(7), "Edit and resubmit");
        fails(409,"ASSESSMENT_REVISION_CONFLICT",()->apply(edit,send,T));
        check(draft.answers().equals(BASIC) && !submitted.toString().contains("STRENGTH"),"No mutation or raw answers in toString");
        System.out.println("PASS " + count + " domain checks");
    }
}
