package ir.vigoapp.user.api;
import ir.vigoapp.user.api.plan.CoachPlanManagementController;
import ir.vigoapp.user.dto.Envelope;
import ir.vigoapp.user.dto.FieldIssue;
import ir.vigoapp.user.logging.SafeFailureDiagnostics;
import ir.vigoapp.user.service.storage.StorageClient.StorageUnavailableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.method.annotation.*;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.web.servlet.HandlerMapping;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.dao.DataIntegrityViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import java.util.*;
@RestControllerAdvice
public class Errors {
 private static final Logger log=LoggerFactory.getLogger(Errors.class);
 @ExceptionHandler(StorageUnavailableException.class)
 ResponseEntity<Envelope<Void>> storageError(StorageUnavailableException failure) {
  String persian = switch (failure.status()) {
   case 400 -> "فایل یا شناسهٔ آن نامعتبر است";
   case 404 -> "فایل یافت نشد";
   case 409 -> "فایل برای این عملیات قابل استفاده نیست";
   case 413 -> "حجم فایل بیش از حد مجاز است";
   case 415 -> "نوع فایل پشتیبانی نمی‌شود";
   default -> "سرویس ذخیره‌سازی موقتاً در دسترس نیست";
  };
  return ResponseEntity.status(failure.status()).cacheControl(CacheControl.noStore())
    .body(Envelope.error(failure.code(),failure.getMessage(),persian,null));
 }
 @ExceptionHandler(ApiException.class) ResponseEntity<?> api(ApiException e,HttpServletRequest request) {
  if(e.status==403||e.status==409||e.status==429||"SELF_ACTION_NOT_ALLOWED".equals(e.code)){
   var event=log.atWarn().addKeyValue("event","user_request_rejected").addKeyValue("result","REJECTED")
    .addKeyValue("status",e.status).addKeyValue("error_code",e.code).addKeyValue("http_method",request.getMethod())
    .addKeyValue("path",request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
   actor(event,request);
   event.log("User API request rejected by an account or coach policy.");
  }
  var data=e instanceof ir.vigoapp.user.service.athlete.DuplicateAthlete duplicate
    ? Map.of("athleteId",duplicate.athleteId) : null;
  return ResponseEntity.status(e.status).body(Envelope.error(e.code,e.getMessage(),e.persian,data));
 }
 @ExceptionHandler(MethodArgumentNotValidException.class) ResponseEntity<?> validation(MethodArgumentNotValidException e,HttpServletRequest request) {
  var issues=e.getBindingResult().getFieldErrors().stream().map(f->new FieldIssue(f.getField(),"INVALID_FORMAT","Invalid field value","مقدار فیلد نامعتبر است")).toList();
  invalidRequest(request,"FIELD_VALIDATION_FAILED").addKeyValue("validation_issue_count",issues.size())
   .log("User API request failed field validation.");
  return ResponseEntity.badRequest().body(Envelope.error("VALIDATION_FAILED","Validation failed","اعتبارسنجی ناموفق بود",issues));
 }
 @ExceptionHandler({HttpMessageNotReadableException.class,MethodArgumentTypeMismatchException.class,HandlerMethodValidationException.class,ConstraintViolationException.class,IllegalArgumentException.class,org.springframework.web.bind.MissingServletRequestParameterException.class})
 ResponseEntity<?> bad(Exception e,HttpServletRequest request) {
  invalidRequest(request,e instanceof HttpMessageNotReadableException ? "UNREADABLE_REQUEST_BODY" : "INVALID_REQUEST_ARGUMENT")
   .addKeyValue("exception_type",e.getClass().getSimpleName()).log("User API request could not be read or validated.");
  if(e instanceof MethodArgumentTypeMismatchException || e instanceof HandlerMethodValidationException || e instanceof ConstraintViolationException)
   logPlanInputRejection(request,"INVALID_REQUEST_ARGUMENT");
  return ResponseEntity.badRequest().body(Envelope.error("VALIDATION_FAILED","Invalid request","درخواست نامعتبر است",null));
 }
 @ExceptionHandler(DataIntegrityViolationException.class) ResponseEntity<?> conflict(DataIntegrityViolationException e,HttpServletRequest request) {
  var event=log.atWarn().addKeyValue("event","user_request_conflict").addKeyValue("result","FAILURE")
   .addKeyValue("status",409).addKeyValue("error_code","INVALID_STATE").addKeyValue("http_method",request.getMethod())
   .addKeyValue("path",request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE))
   .addKeyValue("reason","DATA_INTEGRITY_VIOLATION");
  SafeFailureDiagnostics.add(event,e);
  actor(event,request);
  event.log("User API request conflicted with stored data.");
  return ResponseEntity.status(409).body(Envelope.error("INVALID_STATE","Operation conflicts with current state","عملیات با وضعیت فعلی سازگار نیست",null));
 }
 @ExceptionHandler(NoResourceFoundException.class) ResponseEntity<?> missing() { return ResponseEntity.status(404).body(Envelope.error("NOT_FOUND","Resource not found","منبع یافت نشد",null)); }
 @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class) ResponseEntity<?> method() { return ResponseEntity.status(405).body(Envelope.error("METHOD_NOT_ALLOWED","Method not allowed","روش مجاز نیست",null)); }
 // Delegate method-security denials to the configured security filter handler.
 @ExceptionHandler(AccessDeniedException.class) void denied(AccessDeniedException e) { throw e; }
 @ExceptionHandler(Exception.class) ResponseEntity<?> unexpected(Exception e,HttpServletRequest request) {
  var event=log.atError().addKeyValue("event","user_request_failed").addKeyValue("result","FAILURE")
   .addKeyValue("status",500).addKeyValue("error_code","INTERNAL_SERVER_ERROR").addKeyValue("reason",e.getClass().getSimpleName())
   .addKeyValue("http_method",request.getMethod()).addKeyValue("path",request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
  actor(event,request);
  SafeFailureDiagnostics.add(event,e);
  event.log("User API request could not be completed.");
  return ResponseEntity.internalServerError().body(Envelope.error("INTERNAL_SERVER_ERROR","Internal server error","خطای داخلی سرور",null));
 }

 /** Record plan requests rejected by MVC before the controller can log the write. */
 public static void logPlanInputRejection(HttpServletRequest request, String reason) {
  if (!(request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE) instanceof HandlerMethod handler)) return;
  if (!CoachPlanManagementController.class.isAssignableFrom(handler.getBeanType()) || handler.hasMethodAnnotation(GetMapping.class)) return;

  var event = log.atWarn().addKeyValue("event", "coach_plan_write_completed")
   .addKeyValue("operation", handler.getMethod().getName())
   .addKeyValue("result", "REJECTED").addKeyValue("stage", "request_binding")
   .addKeyValue("error_code", "VALIDATION_FAILED").addKeyValue("status", 400).addKeyValue("reason", reason)
   .addKeyValue("http_method", request.getMethod())
   .addKeyValue("path", request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
  var principal = request.getUserPrincipal();
  if (principal != null) {
   Long actorId = numericId(principal.getName());
   if (actorId != null) event.addKeyValue("actor_user_id", actorId).addKeyValue("coach_id", actorId);
  }
  if (request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) instanceof Map<?, ?> variables) {
   Long planId = numericId(variables.get("plan_id"));
   if (planId != null) event.addKeyValue("plan_id", planId);
  }
  event.log("Coach plan request could not be read.");
 }

 private static Long numericId(Object value) {
  if (!(value instanceof String text)) return null;
  try { return Long.valueOf(text); }
  catch (NumberFormatException ignored) { return null; }
 }

 private static LoggingEventBuilder invalidRequest(HttpServletRequest request,String reason) {
  var event=log.atWarn().addKeyValue("event","user_request_rejected").addKeyValue("result","REJECTED")
   .addKeyValue("status",400).addKeyValue("error_code","VALIDATION_FAILED").addKeyValue("reason",reason)
   .addKeyValue("http_method",request.getMethod()).addKeyValue("path",request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
  actor(event,request);
  return event;
 }

 private static void actor(LoggingEventBuilder event,HttpServletRequest request) {
  var principal=request.getUserPrincipal();
  if(principal!=null){Long id=numericId(principal.getName());if(id!=null)event.addKeyValue("actor_user_id",id);}
 }
}
