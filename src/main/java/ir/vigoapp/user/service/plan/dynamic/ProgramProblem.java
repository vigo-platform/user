package ir.vigoapp.user.service.plan.dynamic;

import ir.vigoapp.user.dto.plan.DynamicProgram.Issue;

import java.util.List;
import java.util.Map;

/** Typed dynamic-program failure carrying an HTTP status, a stable code and optional data. */
public final class ProgramProblem extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private static final Map<String, String> EN = Map.ofEntries(
            Map.entry("VALIDATION_FAILED", "Validation failed"),
            Map.entry("PROGRAM_TOO_LARGE", "Program document exceeds the size limit"),
            Map.entry("PROGRAM_KIND_NOT_IN_PLAN", "A program kind is not included in this plan"),
            Map.entry("PROGRAM_DRAFT_CONFLICT", "The draft was changed by another save"),
            Map.entry("PROGRAM_DRAFT_CHANGED", "The draft changed after it was loaded"),
            Map.entry("PROGRAM_DRAFT_NOT_FOUND", "No draft exists for this subscription"),
            Map.entry("PROGRAM_EMPTY", "The draft has no publishable content"),
            Map.entry("PROGRAM_REVISION_CONFLICT", "A newer program revision exists"),
            Map.entry("PROGRAM_NOT_ASSIGNED", "No program has been assigned"),
            Map.entry("PROGRAM_SOURCE_NOT_FILE", "The current program is delivered in the app, not as a file"),
            Map.entry("ASSESSMENT_REVISION_MISMATCH", "The submitted assessment revision changed"),
            Map.entry("CATALOG_NAME_CONFLICT", "An active personal catalogue item already has this name"),
            Map.entry("NOT_FOUND", "Resource not found"));
    private static final Map<String, String> FA = Map.ofEntries(
            Map.entry("VALIDATION_FAILED", "اعتبارسنجی برنامه ناموفق بود"),
            Map.entry("PROGRAM_TOO_LARGE", "حجم برنامه بیش از حد مجاز است"),
            Map.entry("PROGRAM_KIND_NOT_IN_PLAN", "این بخش در پلن خریداری‌شده وجود ندارد"),
            Map.entry("PROGRAM_DRAFT_CONFLICT", "پیش‌نویس همزمان تغییر کرده است؛ ابتدا نسخهٔ تازه را بارگذاری کنید"),
            Map.entry("PROGRAM_DRAFT_CHANGED", "پیش‌نویس بعد از بارگذاری تغییر کرده است"),
            Map.entry("PROGRAM_DRAFT_NOT_FOUND", "برای این اشتراک پیش‌نویسی وجود ندارد"),
            Map.entry("PROGRAM_EMPTY", "پیش‌نویس محتوای قابل انتشار ندارد"),
            Map.entry("PROGRAM_REVISION_CONFLICT", "نسخهٔ جدیدتری از برنامه منتشر شده است"),
            Map.entry("PROGRAM_NOT_ASSIGNED", "هنوز برنامه‌ای اختصاص داده نشده است"),
            Map.entry("PROGRAM_SOURCE_NOT_FILE", "برنامهٔ فعلی درون برنامه ارائه می‌شود، نه به‌صورت فایل"),
            Map.entry("ASSESSMENT_REVISION_MISMATCH", "نسخهٔ ارزیابی ارسال‌شده تغییر کرده است"),
            Map.entry("CATALOG_NAME_CONFLICT", "آیتم فعال دیگری با این نام در بانک شخصی وجود دارد"),
            Map.entry("NOT_FOUND", "منبع یافت نشد"));

    public final int status;
    public final String code;
    public final transient List<Issue> issues;
    public final transient Object data;

    private ProgramProblem(int status, String code, List<Issue> issues, Object data) {
        super(EN.getOrDefault(code, code));
        this.status = status;
        this.code = code;
        this.issues = List.copyOf(issues);
        this.data = data;
    }

    public String persian() {
        return FA.getOrDefault(code, "عملیات با وضعیت فعلی سازگار نیست");
    }

    public static ProgramProblem validation(List<Issue> issues) {
        return new ProgramProblem(400, "VALIDATION_FAILED", issues, issues);
    }

    public static ProgramProblem tooLarge() {
        return new ProgramProblem(413, "PROGRAM_TOO_LARGE", List.of(), null);
    }

    public static ProgramProblem conflict(String code, Object data) {
        return new ProgramProblem(409, code, List.of(), data);
    }

    public static ProgramProblem notFound(String code) {
        return new ProgramProblem(404, code, List.of(), null);
    }
}
