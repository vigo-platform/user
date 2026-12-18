package ir.vigoapp.user.service.plan.assessment;

import java.time.Instant;
import java.util.*;

/** Stable rules for a PURCHASE snapshot. Changing these rules requires a new version. */
public final class AssessmentV1 {
    private AssessmentV1() {}
    public static final int VERSION = 1;

    public record Option(String code, String labelFa, String labelEn) {}
    public record Question(String code, String labelFa, String labelEn, String type,
                           boolean required, List<Option> options, Integer min, Integer max) {}
    public record Issue(String field, String code) {}
    public record View(long subscriptionId, int formVersion, String status, int revision,
                       Instant submittedAt, int requiredCount, int answeredRequiredCount,
                       List<Question> questions, Map<String,Object> answers) {
        @Override public String toString() { return "AssessmentView[redacted]"; }
    }
    public static final class Problem extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public final int status;
        public final transient List<Issue> issues;
        private Problem(int status, String code, List<Issue> issues) {
            super(code);
            this.status = status;
            this.issues = List.copyOf(issues);
        }
    }
    public static Problem conflict(String code) { return new Problem(409, code, List.of()); }
    public static Problem notFound() { return new Problem(404, "NOT_FOUND", List.of()); }

    private static Question pick(String code, String fa, String en, boolean required, Option... options) {
        return new Question(code, fa, en, "SINGLE_SELECT", required, List.of(options), null, null);
    }

    public static List<Question> questions(Collection<String> services, Collection<String> features) {
        if (services.isEmpty()) throw conflict("ASSESSMENT_SCOPE_UNAVAILABLE");
        List<Question> q = new ArrayList<>();
        q.add(pick("primaryGoal", "هدف اصلی‌ات چیست؟", "What is your main goal?", true,
                new Option("GENERAL_FITNESS", "آمادگی عمومی", "General fitness"),
                new Option("STRENGTH", "افزایش قدرت", "Strength"),
                new Option("MUSCLE_GAIN", "افزایش عضله", "Muscle gain"),
                new Option("FAT_LOSS", "کاهش چربی", "Fat loss"),
                new Option("OTHER", "هدف دیگری دارم", "Other")));
        q.add(pick("experience", "تجربهٔ تمرینت چقدر است؟", "How experienced are you?", true,
                new Option("BEGINNER", "تازه‌کار", "Beginner"),
                new Option("INTERMEDIATE", "متوسط", "Intermediate"),
                new Option("ADVANCED", "پیشرفته", "Advanced")));
        q.add(pick("limitations", "برای محدودیت‌های جسمی یا سلامتی نیاز به هماهنگی داری؟",
                "Would you like to discuss any health or physical restrictions?", true,
                new Option("NO", "خیر", "No"),
                new Option("DISCUSS_PRIVATELY", "بله، خصوصی با مربی صحبت می‌کنم", "Discuss privately"),
                new Option("SKIP", "ترجیح می‌دهم پاسخ ندهم", "Prefer not to answer")));
        if (services.contains("WORKOUT")) {
            q.add(new Question("trainingDays", "چند روز در هفته می‌توانی تمرین کنی؟",
                    "How many days a week can you train?", "INTEGER", true, List.of(), 1, 7));
            if (features.contains("HOME_WORKOUT_ADAPTATION"))
                q.add(pick("homeEquipment", "در خانه چه تجهیزاتی داری؟", "What equipment do you have at home?", true,
                        new Option("NONE", "بدون تجهیزات", "None"),
                        new Option("BASIC", "تجهیزات پایه", "Basic equipment"),
                        new Option("ADVANCED", "تجهیزات کامل", "Full equipment")));
        }
        if (services.contains("NUTRITION"))
            q.add(pick("dietPattern", "کدام الگوی غذایی را ترجیح می‌دهی؟", "Which eating pattern do you prefer?", true,
                    new Option("NO_PREFERENCE", "ترجیح خاصی ندارم", "No preference"),
                    new Option("VEGETARIAN", "گیاه‌خواری", "Vegetarian"),
                    new Option("VEGAN", "وگان", "Vegan"),
                    new Option("DISCUSS_PRIVATELY", "با مربی هماهنگ می‌کنم", "Discuss privately")));
        if (services.contains("SUPPLEMENT"))
            q.add(pick("supplementInterest", "مایلی دربارهٔ مکمل‌ها با مربی صحبت کنی؟",
                    "Would you like to discuss supplements with your coach?", false,
                    new Option("YES", "بله", "Yes"), new Option("NO", "خیر", "No")));
        if (features.contains("PROGRESS_TRACKING"))
            q.add(pick("progressFocus", "برای پیگیری پیشرفت چه چیزی برایت مهم‌تر است؟",
                    "What would you like to track?", false,
                    new Option("CONSISTENCY", "استمرار", "Consistency"),
                    new Option("PERFORMANCE", "عملکرد", "Performance"),
                    new Option("WELLBEING", "حس و حال عمومی", "Wellbeing")));
        if (services.contains("CHAT_SUPPORT") || features.contains("DIRECT_CONSULTATION"))
            q.add(pick("contactWindow", "چه زمانی برای هماهنگی راحت‌تری؟", "When do you prefer to connect?", false,
                    new Option("MORNING", "صبح", "Morning"),
                    new Option("AFTERNOON", "بعدازظهر", "Afternoon"),
                    new Option("EVENING", "شب", "Evening")));
        return List.copyOf(q);
    }

    public static View view(long id, List<Question> qs, int revision, Instant submitted, Map<String,Object> answers) {
        int required = 0, answered = 0;
        for (var q : qs) {
            if (q.required()) {
                required++;
                if (answers.containsKey(q.code())) answered++;
            }
        }
        String status = revision == 0 ? "NOT_STARTED" : submitted == null ? "DRAFT" : "SUBMITTED";
        return new View(id, VERSION, status, revision, submitted, required, answered,
                List.copyOf(qs), Map.copyOf(answers));
    }

    public static View forCoach(View current) {
        if (current.submittedAt() == null) throw notFound();
        return current;
    }

    private static Problem invalid(String field, String code) {
        return new Problem(400, "VALIDATION_FAILED", List.of(new Issue(field, code)));
    }

    /** A PUT replaces all answers. Reject unknown fields and never echo supplied raw data in an error. */
    public static View apply(View current, Map<String,Object> body, Instant now) {
        if (body == null || !body.keySet().equals(Set.of(
                "formVersion","expectedRevision","action","shareWithCoach","answers")))
            throw invalid("body","INVALID_FIELDS");
        if (!(body.get("formVersion") instanceof Integer version)) throw invalid("formVersion","INVALID_TYPE");
        if (version != current.formVersion()) throw conflict("FORM_VERSION_CONFLICT");
        if (!(body.get("expectedRevision") instanceof Integer revision) || revision < 0)
            throw invalid("expectedRevision","INVALID_REVISION");
        boolean submit = "SUBMIT".equals(body.get("action"));
        if (!submit && !"SAVE_DRAFT".equals(body.get("action"))) throw invalid("action","INVALID_ACTION");
        if (!Boolean.valueOf(submit).equals(body.get("shareWithCoach")))
            throw invalid("shareWithCoach", submit ? "CONSENT_REQUIRED" : "DRAFT_IS_PRIVATE");
        if (!(body.get("answers") instanceof Map<?,?> input)) throw invalid("answers","INVALID_TYPE");
        if (current.submittedAt() != null && !submit) throw conflict("ALREADY_SUBMITTED");

        Map<String,Object> clean = new LinkedHashMap<>();
        List<Issue> problems = new ArrayList<>();
        int seen = 0;
        for (var q : current.questions()) {
            String field = "answers." + q.code();
            if (!input.containsKey(q.code())) {
                if (submit && q.required()) problems.add(new Issue(field, "REQUIRED"));
                continue;
            }
            seen++;
            Object value = input.get(q.code());
            if ("INTEGER".equals(q.type())) {
                if (!(value instanceof Integer n) || n < q.min() || n > q.max())
                    problems.add(new Issue(field, "INTEGER_OUT_OF_RANGE"));
            } else if (!(value instanceof String str) || q.options().stream().noneMatch(o -> o.code().equals(str))) {
                problems.add(new Issue(field, "INVALID_CHOICE"));
            }
            clean.put(q.code(),value);
        }
        if (seen != input.size()) problems.add(new Issue("answers", "QUESTION_NOT_ALLOWED"));
        if (!problems.isEmpty()) throw new Problem(400, "VALIDATION_FAILED", problems);

        // One lost response may be retried. All other stale updates must reload.
        boolean same = current.revision() > 0 && submit == (current.submittedAt() != null)
                && clean.equals(current.answers());
        if (same && (revision == current.revision() || revision == current.revision()-1)) return current;
        if (revision != current.revision()) throw conflict("ASSESSMENT_REVISION_CONFLICT");
        return view(current.subscriptionId(), current.questions(), Math.incrementExact(revision),
                submit ? Objects.requireNonNull(now) : null, clean);
    }
}
