package ir.vigoapp.user;

import ir.vigoapp.user.api.plan.DynamicProgramController;
import ir.vigoapp.user.api.plan.ProgramCatalogController;
import ir.vigoapp.user.domain.AccountStatus;
import ir.vigoapp.user.domain.Role;
import ir.vigoapp.user.entity.UserAccount;
import ir.vigoapp.user.repository.ProgramCatalogRepository;
import ir.vigoapp.user.repository.UserRepository;
import ir.vigoapp.user.security.SecurityConfig;
import ir.vigoapp.user.service.plan.dynamic.DynamicProgramService;
import ir.vigoapp.user.service.plan.dynamic.ProgramDraftService;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {DynamicProgramController.class, ProgramCatalogController.class},
        properties = {"app.dynamic-program.enabled=false", "app.assessment.enabled=false"})
@Import(SecurityConfig.class)
class DynamicProgramDisabledSecurityTest {
    @Autowired MockMvc mvc;
    @Autowired ApplicationContext context;
    @MockitoBean UserRepository users;
    @MockitoBean JwtDecoder decoder;
    @MockitoBean DynamicProgramService programs;
    @MockitoBean ProgramDraftService drafts;
    @MockitoBean ProgramCatalogRepository catalog;

    @Test
    void disabledDynamicProgramDoesNotRegisterOrAuthorizeRoutes() throws Exception {
        assertThat(context.getBeansOfType(DynamicProgramController.class)).isEmpty();
        assertThat(context.getBeansOfType(ProgramCatalogController.class)).isEmpty();
        var account = new UserAccount();
        account.setRole(Role.COACH);
        account.setStatus(AccountStatus.ACTIVE);
        when(users.findById(1L)).thenReturn(Optional.of(account));
        when(decoder.decode("athlete")).thenReturn(jwt("athlete", "ATHLETE"));
        when(decoder.decode("coach")).thenReturn(jwt("coach", "COACH"));

        String coachProgram = "/api/v1/coaches/me/subscriptions/701/program";
        String athleteProgram = "/api/v1/users/me/subscriptions/701/program";
        mvc.perform(get(coachProgram)).andExpect(status().isUnauthorized());
        mvc.perform(get(coachProgram).header("Authorization", "Bearer athlete")).andExpect(status().isForbidden());
        mvc.perform(get(coachProgram + "/draft").header("Authorization", "Bearer athlete")).andExpect(status().isForbidden());
        mvc.perform(put(coachProgram + "/draft").header("Authorization", "Bearer athlete")).andExpect(status().isForbidden());
        mvc.perform(post(coachProgram + "/publish").header("Authorization", "Bearer athlete")).andExpect(status().isForbidden());
        mvc.perform(get(coachProgram + "/revisions").header("Authorization", "Bearer athlete")).andExpect(status().isForbidden());
        mvc.perform(get(athleteProgram).header("Authorization", "Bearer coach")).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/program-catalog/exercises").header("Authorization", "Bearer athlete")).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/program-catalog/foods").header("Authorization", "Bearer athlete")).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/program-catalog/supplements").header("Authorization", "Bearer athlete")).andExpect(status().isForbidden());

        account.setRole(Role.COACH);
        mvc.perform(get(coachProgram).header("Authorization", "Bearer athlete")).andExpect(status().isForbidden());
        mvc.perform(post(coachProgram + "/publish").header("Authorization", "Bearer athlete")).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/program-catalog/exercises").header("Authorization", "Bearer athlete")).andExpect(status().isForbidden());
        account.setRole(Role.ATHLETE);
        mvc.perform(get(athleteProgram).header("Authorization", "Bearer coach")).andExpect(status().isForbidden());
        mvc.perform(get(athleteProgram)).andExpect(status().isUnauthorized());
        account.setRole(Role.COACH);
        for (String type : List.of("exercises", "foods", "supplements")) {
            String url = "/api/v1/program-catalog/" + type;
            mvc.perform(post(url).header("Authorization", "Bearer coach")).andExpect(status().isForbidden());
            mvc.perform(patch(url + "/1").header("Authorization", "Bearer coach")).andExpect(status().isForbidden());
            mvc.perform(delete(url + "/1").header("Authorization", "Bearer coach")).andExpect(status().isForbidden());
        }
        verifyNoInteractions(programs, drafts, catalog);
    }

    private static Jwt jwt(String token, String role) {
        return Jwt.withTokenValue(token).header("alg", "RS256").subject("1")
                .claim("roles", List.of(role)).build();
    }
}
