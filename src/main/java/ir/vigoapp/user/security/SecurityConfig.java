package ir.vigoapp.user.security;
import ir.vigoapp.user.api.finance.CoachFinanceController;
import ir.vigoapp.user.api.plan.SubscriptionAssessmentController;
import ir.vigoapp.user.api.plan.SubscriptionBasicInfoController;
import ir.vigoapp.user.api.plan.SubscriptionProgramUploadController;
import ir.vigoapp.user.domain.*;
import ir.vigoapp.user.dto.Envelope;
import ir.vigoapp.user.repository.UserRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import tools.jackson.databind.ObjectMapper;
import java.util.*;
import static org.springframework.http.HttpMethod.*;
@Configuration
@EnableMethodSecurity
public class SecurityConfig {
 private static final Logger log=LoggerFactory.getLogger(SecurityConfig.class);
 @Bean JwtDecoder jwtDecoder(@Value("${app.jwt.jwks-uri}") String jwks,@Value("${app.jwt.issuer}") String issuer,@Value("${app.jwt.audience}") String audience) {
  if(jwks.isBlank()||issuer.isBlank()||audience.isBlank())throw new IllegalStateException("JWT trust configuration required");
  NimbusJwtDecoder decoder=NimbusJwtDecoder.withJwkSetUri(jwks).jwsAlgorithm(SignatureAlgorithm.RS256).validateType(false).build();
  decoder.setJwtValidator(tokenValidator(issuer,audience));
  return decoder;
 }
 public static OAuth2TokenValidator<Jwt> tokenValidator(String issuer,String audience) {
  return JwtValidators.createDefaultWithValidators(List.of(
   new JwtIssuerValidator(issuer),new JwtTypeValidator("at+jwt"),claimsValidator(audience)));
 }
 private static OAuth2TokenValidator<Jwt> claimsValidator(String audience) {
  return jwt->{
   try {
    String subject=jwt.getSubject();
    long id=Long.parseLong(subject);
    if(id<=0||!Long.toString(id).equals(subject)||!"access".equals(jwt.getClaim("token_use")))throw new IllegalArgumentException();
    if(signedRoles(jwt).isEmpty())throw new IllegalArgumentException();
    if(!jwt.getAudience().contains(audience)||jwt.getExpiresAt()==null)throw new IllegalArgumentException();
    return OAuth2TokenValidatorResult.success();
   }catch(RuntimeException e){return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token","Invalid access token claims",null));}
  };
 }
 private static List<Role> signedRoles(Jwt jwt) {
  if(!(jwt.getClaim("roles") instanceof List<?> roles))throw new IllegalArgumentException();
  return roles.stream().map(role->Role.valueOf((String)role)).toList();
 }
 @Bean SecurityFilterChain apiSecurity(HttpSecurity http,UserRepository users,ObjectMapper json,Environment environment) throws Exception {
  http.csrf(c->c.disable()).sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
   .requestCache(c->c.disable()).formLogin(c->c.disable()).httpBasic(c->c.disable()).logout(c->c.disable())
   .authorizeHttpRequests(a->{
    if("true".equalsIgnoreCase(environment.getProperty("app.subscription-program-upload.enabled")))
     a.requestMatchers(POST,SubscriptionProgramUploadController.PATH,SubscriptionProgramUploadController.SHARED_PATH).hasRole("COACH");
    if ("true".equalsIgnoreCase(environment.getProperty("app.assessment.enabled"))) {
     a.requestMatchers(GET,SubscriptionAssessmentController.ATHLETE_PATH).hasRole("ATHLETE")
      .requestMatchers(PUT,SubscriptionAssessmentController.ATHLETE_PATH).hasRole("ATHLETE")
      .requestMatchers(GET,SubscriptionAssessmentController.COACH_PATH).hasRole("COACH");
    }
    if ("true".equalsIgnoreCase(environment.getProperty("app.dynamic-program.enabled"))) {
     a.requestMatchers("/api/v1/coaches/me/subscriptions/{subscription_id}/program",
        "/api/v1/coaches/me/subscriptions/{subscription_id}/program/**").hasRole("COACH")
      .requestMatchers("/api/v1/program-catalog/**").hasRole("COACH")
      .requestMatchers(GET,"/api/v1/users/me/subscriptions/{subscription_id}/program").hasRole("ATHLETE");
    }
    a
    .requestMatchers(GET,SubscriptionBasicInfoController.ATHLETE_PATH).hasRole("ATHLETE")
    .requestMatchers(PUT,SubscriptionBasicInfoController.ATHLETE_PATH).hasRole("ATHLETE")
    .requestMatchers(GET,SubscriptionBasicInfoController.COACH_PATH).hasRole("COACH")
    .requestMatchers(GET,SubscriptionBasicInfoController.COACH_HISTORY_PATH).hasRole("COACH")
    .requestMatchers(PUT,SubscriptionBasicInfoController.COACH_PATH).hasRole("COACH")
    .requestMatchers(GET,CoachFinanceController.PATH,CoachFinanceController.PATH+"/series").hasRole("COACH")
    .requestMatchers(POST,CoachFinanceController.PATH+"/manual",
     CoachFinanceController.PATH+"/manual/{receiptId}/reverse").hasRole("COACH")
    .requestMatchers(GET,"/api/v1/coaches/me/dashboard").hasRole("COACH")
    .requestMatchers(GET,"/api/v1/users/me/dashboard").hasRole("ATHLETE")
    .requestMatchers(GET,"/api/v1/admin/dashboard").hasRole("ADMIN")
    // Anonymous coach applications: the only intentionally unauthenticated write path.
    .requestMatchers(POST,"/api/v1/coaches/applications").permitAll()
    .requestMatchers(GET,"/api/v1/coaches/applications/{lookup_token}").permitAll()
    // Coach card: public and resolved through Storage server-side.
    .requestMatchers(GET,"/api/v1/coaches/{coach_id}/card").permitAll()
    .requestMatchers(PUT,"/api/v1/coaches/me/profile-image").hasRole("COACH")
    .requestMatchers(POST,"/api/v1/coaches/me/profile-image").hasRole("COACH")
    .requestMatchers(GET,"/api/v1/coaches/me/certificates/{file_id}/download-url").hasAnyRole("COACH","ADMIN")
    // Plan document: business authorization happens in PlanFileService.
    .requestMatchers(GET,"/api/v1/coaches/plans/{plan_id}/file/download-url").authenticated()
    .requestMatchers(PUT,"/api/v1/coaches/plans/{plan_id}/file").hasRole("COACH")
    .requestMatchers(DELETE,"/api/v1/coaches/plans/{plan_id}/file").hasRole("COACH")
    .requestMatchers(POST,"/api/v1/users/me/plans/{plan_id}/purchase").hasRole("ATHLETE")
    .requestMatchers(GET,"/api/v1/users/me/subscriptions").hasRole("ATHLETE")
    .requestMatchers(POST,"/api/v1/coaches/me/athletes/{athleteId}/subscriptions").hasRole("COACH")
    .requestMatchers(PATCH,"/api/v1/coaches/me/subscriptions/{id}",
     "/api/v1/coaches/me/subscriptions/{id}/cancel",
     "/api/v1/coaches/me/subscriptions/{id}/end").hasRole("COACH")
    .requestMatchers(GET,"/api/v1/coaches/me/subscriptions",
     "/api/v1/coaches/me/subscriptions/{id}", "/api/v1/coaches/me/athletes/{athleteId}/subscriptions",
     "/api/v1/coaches/me/athletes/{athleteId}/programs/latest",
     "/api/v1/coaches/me/subscriptions/{subscription_id}/program-files",
     "/api/v1/coaches/me/subscriptions/{subscription_id}/program-files/{file_id}/download-url").hasRole("COACH")
    .requestMatchers(DELETE,"/api/v1/coaches/me/subscriptions/{id}").hasRole("COACH")
    .requestMatchers(DELETE,"/api/v1/coaches/me/subscriptions/{subscription_id}/program-files/{file_id}").hasRole("COACH")
    .requestMatchers(PUT,"/api/v1/coaches/me/subscriptions/{subscription_id}/program").hasRole("COACH")
    .requestMatchers(GET,"/api/v1/users/me/subscriptions/{subscription_id}/program/download-url").hasRole("ATHLETE")
    .requestMatchers(GET,"/api/v1/admin/coaches/applications","/api/v1/admin/coaches/applications/{application_id}").hasRole("ADMIN")
    .requestMatchers(POST,"/api/v1/admin/coaches/applications/{application_id}/approve","/api/v1/admin/coaches/applications/{application_id}/reject").hasRole("ADMIN")
    .requestMatchers(GET,"/api/v1/coaches/me/athletes","/api/v1/coaches/me/athletes/{athleteId}",
     "/api/v1/coaches/me/athletes/{athleteId}/invitations","/api/v1/coaches/me/athlete-invitations",
     "/api/v1/coaches/me/athlete-invitations/{invitationId}").hasRole("COACH")
    .requestMatchers(POST,"/api/v1/coaches/me/athletes/lookup","/api/v1/coaches/me/athletes",
     "/api/v1/coaches/me/athletes/{athleteId}/restore","/api/v1/coaches/me/athletes/{athleteId}/invitations",
     "/api/v1/coaches/me/athlete-invitations/{invitationId}/resend",
     "/api/v1/coaches/me/athlete-invitations/{invitationId}/revoke").hasRole("COACH")
    .requestMatchers(PATCH,"/api/v1/coaches/me/athletes/{athleteId}").hasRole("COACH")
    .requestMatchers(DELETE,"/api/v1/coaches/me/athletes/{athleteId}").hasRole("COACH")
    // Coaches manage their own plans.
    .requestMatchers(GET,"/api/v1/coaches/me/plans","/api/v1/coaches/me/plan/form-options",
     "/api/v1/coaches/me/plan/form-options/features/{id}").authenticated()
    .requestMatchers(GET,"/api/v1/coaches/me/plan","/api/v1/coaches/me/plan/{plan_id}").hasRole("COACH")
    .requestMatchers(POST,"/api/v1/coaches/me/plans").hasRole("COACH")
    .requestMatchers(PATCH,"/api/v1/coaches/me/plans/{plan_id}").hasRole("COACH")
    .requestMatchers(PUT,"/api/v1/coaches/me/plans/{plan_id}/recommendation").hasRole("COACH")
    .requestMatchers(DELETE,"/api/v1/coaches/me/plans/{plan_id}/recommendation").hasRole("COACH")
    .requestMatchers(DELETE,"/api/v1/coaches/me/plans/{plan_id}").hasRole("COACH")
    .requestMatchers(POST,"/api/v1/coaches/me/plans/{plan_id}/unarchive").hasRole("COACH")
    .requestMatchers(GET,"/api/v1/users/me").authenticated()
    .requestMatchers(PUT,"/api/v1/users/me").authenticated()
    .requestMatchers(PUT,"/api/v1/users/me/2fa/enable","/api/v1/users/me/2fa/disable").hasAnyRole("COACH","ATHLETE")
    .requestMatchers(POST,"/api/v1/coaches/me/profile").hasRole("ATHLETE")
    .requestMatchers(GET,"/api/v1/coaches/me").hasAnyRole("ATHLETE","COACH")
    .requestMatchers(PUT,"/api/v1/coaches/me").hasAnyRole("ATHLETE","COACH")
    .requestMatchers(GET,"/api/v1/users","/api/v1/users/{id}").hasRole("ADMIN")
    .requestMatchers(PATCH,"/api/v1/users/{id}/status").hasRole("ADMIN")
    .requestMatchers(GET,"/api/v1/admin/coaches","/api/v1/admin/coaches/{id}").hasRole("ADMIN")
    .requestMatchers(POST,"/api/v1/admin/coaches/{id}/approve","/api/v1/admin/coaches/{id}/reject").hasRole("ADMIN")
    .requestMatchers(GET,"/api/v1/coaches","/api/v1/coaches/{id}",
     "/api/v1/coaches/{coach_id}/plan/{plan_id}").permitAll()
    .requestMatchers(GET,"/actuator/health").permitAll()
    .requestMatchers(GET,"/actuator/health/liveness","/actuator/health/readiness","/actuator/prometheus")
    .access((authentication,context)->new AuthorizationDecision(
     context.getRequest().getLocalPort()==environment.getProperty("local.management.port",Integer.class,-1)))
    .anyRequest().denyAll();
   })
   .exceptionHandling(e->e.authenticationEntryPoint((r,s,x)->write(json,r,s,401,x)).accessDeniedHandler((r,s,x)->write(json,r,s,403,x)))
   .oauth2ResourceServer(o->o.authenticationEntryPoint((r,s,x)->write(json,r,s,401,x)).jwt(j->j.jwtAuthenticationConverter(jwt->{
    String subject=jwt.getSubject();
    var result=users.findById(Long.parseLong(subject));
    var account=result.orElseThrow(()->new org.springframework.security.oauth2.core.OAuth2AuthenticationException("invalid_token"));
    if(account.getStatus()!=AccountStatus.ACTIVE)throw new org.springframework.security.oauth2.core.OAuth2AuthenticationException("invalid_token");
    // Signed role AND authoritative DB role required. Never read X-User-* headers.
    var authorities=signedRoles(jwt).contains(account.getRole())?List.of(new SimpleGrantedAuthority("ROLE_"+account.getRole().name())):List.<SimpleGrantedAuthority>of();
    return new JwtAuthenticationToken(jwt,authorities,subject);
   })));
  return http.build();
 }
 private static void write(ObjectMapper json,HttpServletRequest request,jakarta.servlet.http.HttpServletResponse response,int code,Exception failure) throws java.io.IOException {
  var event=log.atWarn().addKeyValue("event",code==401?"authentication_required":"access_denied").addKeyValue("result","REJECTED")
   .addKeyValue("status",code).addKeyValue("reason",failure.getClass().getSimpleName()).addKeyValue("http_method",request.getMethod())
   .addKeyValue("path",request.getRequestURI()).addKeyValue("ip_address",request.getRemoteAddr());
  var caller=request.getUserPrincipal();
  if(caller!=null)event.addKeyValue("actor_user_id",caller.getName());
  event.log(code==401?"User API request requires authentication.":"User API request access denied.");
  response.setStatus(code);response.setContentType("application/json");
  if(code==401)response.setHeader("WWW-Authenticate","Bearer");
  json.writeValue(response.getOutputStream(),Envelope.error(code==401?"UNAUTHORIZED":"FORBIDDEN",code==401?"Authentication required":"Access denied",code==401?"احراز هویت لازم است":"دسترسی مجاز نیست",null));
 }
}
