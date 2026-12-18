package ir.vigoapp.user;

import ir.vigoapp.user.api.plan.SubscriptionAssessmentController;
import ir.vigoapp.user.domain.AccountStatus;
import ir.vigoapp.user.domain.Role;
import ir.vigoapp.user.entity.UserAccount;
import ir.vigoapp.user.repository.UserRepository;
import ir.vigoapp.user.security.SecurityConfig;
import ir.vigoapp.user.service.plan.assessment.SubscriptionAssessmentService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = SubscriptionAssessmentController.class, properties = "app.assessment.enabled=false")
@Import(SecurityConfig.class)
class AssessmentDisabledSecurityTest {
    @Autowired MockMvc mvc;
    @Autowired ApplicationContext context;
    @MockitoBean UserRepository users;
    @MockitoBean JwtDecoder decoder;
    @MockitoBean SubscriptionAssessmentService assessments;

    @Test
    void disabledAssessmentDoesNotRegisterOrAuthorizeRoutes() throws Exception {
        assertThat(context.getBeansOfType(SubscriptionAssessmentController.class)).isEmpty();
        var user = new UserAccount();
        user.setRole(Role.ATHLETE);
        user.setStatus(AccountStatus.ACTIVE);
        when(users.findById(1L)).thenReturn(Optional.of(user));
        when(decoder.decode("athlete")).thenReturn(jwt("athlete", "ATHLETE"));
        when(decoder.decode("coach")).thenReturn(jwt("coach", "COACH"));

        String mine = "/api/v1/users/me/subscriptions/701/assessment";
        String review = "/api/v1/coaches/me/subscriptions/701/assessment";
        mvc.perform(get(mine)).andExpect(status().isUnauthorized());
        mvc.perform(get(mine).header("Authorization", "Bearer athlete")).andExpect(status().isForbidden());
        mvc.perform(put(mine).header("Authorization", "Bearer athlete")).andExpect(status().isForbidden());
        user.setRole(Role.COACH);
        mvc.perform(get(review).header("Authorization", "Bearer coach")).andExpect(status().isForbidden());
        verifyNoInteractions(assessments);
    }

    private static Jwt jwt(String token, String role) {
        return Jwt.withTokenValue(token).header("alg", "RS256").subject("1")
                .claim("roles", List.of(role)).build();
    }
}
