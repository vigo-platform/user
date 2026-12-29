package ir.vigoapp.user.api;
import lombok.RequiredArgsConstructor;
import ir.vigoapp.user.domain.*;
import ir.vigoapp.user.dto.Envelope;
import ir.vigoapp.user.dto.Requests;
import ir.vigoapp.user.dto.Views;
import ir.vigoapp.user.service.ProfileService;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.Authentication;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.Map;
@RestController @RequestMapping("/api/v1")
@RequiredArgsConstructor
public class UserController {
 private static final Logger log=LoggerFactory.getLogger(UserController.class);
 private final ProfileService service;
 private long id(Authentication a){return Long.parseLong(a.getName());}
 @GetMapping("/users/me") public Envelope<?> me(Authentication a){return Envelope.ok(service.get(id(a)));}
 @PutMapping("/users/me") public Envelope<?> update(Authentication a,@Valid @RequestBody Requests.Profile r){return Envelope.ok(service.update(id(a),r));}
 @PutMapping("/users/me/2fa/enable") public Envelope<Views.TwoFactor> enableTwoFactor(Authentication a){return Envelope.ok(service.setTwoFactor(id(a),true));}
 @PutMapping("/users/me/2fa/disable") public Envelope<Views.TwoFactor> disableTwoFactor(Authentication a){return Envelope.ok(service.setTwoFactor(id(a),false));}
 @GetMapping("/users") public Envelope<?> users(@RequestParam(defaultValue="0") @Min(0) int page,@RequestParam(defaultValue="20") @Min(1) @Max(100) int size,@RequestParam(required=false) Role role,@RequestParam(required=false) AccountStatus status,@RequestParam(required=false) @Size(max=100) String q){return Envelope.ok(service.list(page,size,role,status,q));}
 @GetMapping("/users/{user_id}") public Envelope<?> user(@PathVariable @Positive long user_id){return Envelope.ok(service.get(user_id));}
 @PatchMapping("/users/{user_id}/status") public Envelope<?> status(Authentication a,@PathVariable @Positive long user_id,@Valid @RequestBody Requests.Status r){return Envelope.ok(service.status(id(a),user_id,r));}
 @PostMapping("/coaches/me/profile") @ResponseStatus(org.springframework.http.HttpStatus.CREATED) public Envelope<?> apply(Authentication a,@Valid @RequestBody Requests.Coach r){
  long userId=id(a);var profile=service.apply(userId,r);
  log.atInfo().addKeyValue("event","coach_application_submitted").addKeyValue("result","SUCCESS").addKeyValue("coach_id",userId)
   .log("Coach application submitted for review.");
  return Envelope.ok(profile);
 }
 @GetMapping("/coaches/me") public Envelope<?> own(Authentication a){return Envelope.ok(service.own(id(a)));}
 @PutMapping("/coaches/me") public Envelope<?> updateCoach(Authentication a,@Valid @RequestBody Requests.Coach r){return Envelope.ok(service.updateCoach(id(a),r));}
 @GetMapping("/coaches")
 public Envelope<Views.Paged<Map<String,Object>>> publicCoaches(
  @RequestParam(defaultValue="0") @Min(0) int page,
  @RequestParam(defaultValue="20") @Min(1) @Max(100) int size){
  return Envelope.ok(service.listPublicCoaches(page,size));
 }
 @GetMapping("/coaches/{coach_id}") public Envelope<?> coach(@PathVariable @Positive long coach_id){return Envelope.ok(service.publicCoach(coach_id));}
 @GetMapping("/admin/coaches") public Envelope<?> applications(@RequestParam(defaultValue="0") @Min(0) int page,@RequestParam(defaultValue="20") @Min(1) @Max(100) int size,@RequestParam(required=false) CoachStatus status){return Envelope.ok(service.listCoaches(page,size,status));}
 @GetMapping("/admin/coaches/{coach_id}") public Envelope<?> application(@PathVariable @Positive long coach_id){return Envelope.ok(service.adminCoach(coach_id));}
 @PostMapping("/admin/coaches/{coach_id}/approve") public Envelope<?> approve(Authentication a,@PathVariable @Positive long coach_id){
  long actor=id(a);var profile=service.decide(actor,coach_id,true,null);
  log.atInfo().addKeyValue("event","coach_application_approved").addKeyValue("result","SUCCESS")
   .addKeyValue("coach_id",coach_id).addKeyValue("actor_user_id",actor).log("Coach application approved and coach role granted.");
  return Envelope.ok(profile);
 }
 @PostMapping("/admin/coaches/{coach_id}/reject") public Envelope<?> reject(Authentication a,@PathVariable @Positive long coach_id,@Valid @RequestBody Requests.Rejection r){
  long actor=id(a);var profile=service.decide(actor,coach_id,false,r.reason());
  log.atInfo().addKeyValue("event","coach_application_rejected").addKeyValue("result","SUCCESS")
   .addKeyValue("coach_id",coach_id).addKeyValue("actor_user_id",actor).log("Coach application rejected.");
  return Envelope.ok(profile);
 }
}
