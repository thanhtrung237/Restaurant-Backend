package com.group.restaurant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.restaurant.configurations.jwt.JwtUtil;
import com.group.restaurant.enums.AccountStatus;
import com.group.restaurant.enums.RoleScope;
import com.group.restaurant.enums.TokenType;
import com.group.restaurant.models.Account;
import com.group.restaurant.models.Assignment;
import com.group.restaurant.models.Restaurant;
import com.group.restaurant.models.Role;
import com.group.restaurant.repositories.AccountRepository;
import com.group.restaurant.repositories.AssignmentRepository;
import com.group.restaurant.repositories.AuditLogRepository;
import com.group.restaurant.repositories.RefreshTokenRepository;
import com.group.restaurant.repositories.RestaurantRepository;
import com.group.restaurant.repositories.RoleRepository;
import jakarta.servlet.http.Cookie;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest
@AutoConfigureMockMvc
class AuthLifecycleIntegrationTest {
    private static final String USERNAME = "report-test";
    private static final String PASSWORD = "Secret123";
    private static final String AUTH = "/api/v1/auth";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private AccountRepository accounts;
    @Autowired private RestaurantRepository restaurants;
    @Autowired private RoleRepository roles;
    @Autowired private AssignmentRepository assignments;
    @Autowired private RefreshTokenRepository tokens;
    @Autowired private AuditLogRepository audit;
    @Autowired private PasswordEncoder passwords;
    @Autowired private JwtUtil jwt;

    private Restaurant restaurant;
    private Account account;

    @BeforeEach
    void createAccount() {
        restaurant = new Restaurant();
        restaurant.setCode("AUTH-" + UUID.randomUUID().toString().substring(0, 8));
        restaurant.setName("Nhà hàng kiểm thử đăng nhập");
        restaurant = restaurants.save(restaurant);
        account =
                accounts.save(
                        Account.builder()
                                .restaurant(restaurant)
                                .username(USERNAME)
                                .fullName("Nhân viên kiểm thử")
                                .employeeCode("AUTH01")
                                .passwordHash(passwords.encode(PASSWORD))
                                .build());
        var role =
                roles.save(
                        Role.builder()
                                .restaurant(restaurant)
                                .code("MANAGER")
                                .name("Quản trị nhà hàng")
                                .scope(RoleScope.RESTAURANT)
                                .build());
        assignments.save(Assignment.builder().account(account).role(role).build());
    }

    @Test
    void activeAccountReceivesSignedTokensAndLoginAudit() throws Exception {
        var response =
                login(restaurant.getCode(), PASSWORD)
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.accountId").value(account.getId()))
                        .andExpect(jsonPath("$.data.restaurantId").value(restaurant.getId()))
                        .andExpect(jsonPath("$.data.roles[0]").value("MANAGER"))
                        .andExpect(jsonPath("$.data.refreshToken").doesNotExist())
                        .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                        .andExpect(
                                header().string(HttpHeaders.SET_COOKIE, containsString("HttpOnly")))
                        .andExpect(
                                header().string(
                                                HttpHeaders.SET_COOKIE,
                                                containsString("SameSite=Lax")))
                        .andReturn()
                        .getResponse();

        String access =
                json.readTree(response.getContentAsByteArray()).at("/data/accessToken").asText();
        String refresh = response.getCookie("refreshToken").getValue();
        jwt.validateToken(access, TokenType.ACCESS_TOKEN);
        jwt.validateToken(refresh, TokenType.REFRESH_TOKEN);
        assertThat(tokens.findByToken(refresh).orElseThrow().getRevoked()).isFalse();
        assertThat(audit.findByPerformedByIdOrderByOccurredAtDesc(account.getId()))
                .anySatisfy(
                        entry -> {
                            assertThat(entry.getActionType()).isEqualTo("LOGIN");
                            assertThat(entry.getValueAfter())
                                    .contains("result=SUCCESS", USERNAME)
                                    .doesNotContain(PASSWORD);
                        });
    }

    @Test
    void wrongPasswordReturnsUnauthorizedAndRecordsFailure() throws Exception {
        login(restaurant.getCode(), "WrongPassword")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Sai tên đăng nhập hoặc mật khẩu"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        assertThat(audit.findByPerformedByIdOrderByOccurredAtDesc(account.getId()))
                .anySatisfy(
                        entry -> {
                            assertThat(entry.getActionType()).isEqualTo("LOGIN");
                            assertThat(entry.getValueAfter())
                                    .contains("result=FAILURE", USERNAME)
                                    .doesNotContain("WrongPassword");
                        });
    }

    @Test
    void credentialsFromAnotherRestaurantAreRejected() throws Exception {
        login("UNKNOWN-RESTAURANT", PASSWORD)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Sai tên đăng nhập hoặc mật khẩu"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
    }

    @Test
    void inactiveAccountCannotLogInWithTheRightPassword() throws Exception {
        account.setStatus(AccountStatus.INACTIVE);
        accounts.save(account);
        login(restaurant.getCode(), PASSWORD)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Tài khoản đã bị vô hiệu hóa"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
    }

    @Test
    void validRefreshCookieReturnsAValidAccessToken() throws Exception {
        Cookie cookie = loginCookie();
        var response =
                mvc.perform(authPost("/refresh-token").cookie(cookie))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.accountId").value(account.getId()))
                        .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                        .andReturn()
                        .getResponse();
        jwt.validateToken(
                json.readTree(response.getContentAsByteArray()).at("/data/accessToken").asText(),
                TokenType.ACCESS_TOKEN);
    }

    @Test
    void missingRefreshCookieReturnsUnauthorized() throws Exception {
        mvc.perform(authPost("/refresh-token"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Phiên đăng nhập đã hết hạn"));
    }

    @Test
    void logoutClearsCookieAndRevokesRefreshToken() throws Exception {
        Cookie cookie = loginCookie();
        mvc.perform(authPost("/logout").cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Max-Age=0")));
        assertThat(tokens.findByToken(cookie.getValue()).orElseThrow().getRevoked()).isTrue();
        mvc.perform(authPost("/refresh-token").cookie(cookie))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Phiên đăng nhập đã hết hạn"));
    }

    private Cookie loginCookie() throws Exception {
        return login(restaurant.getCode(), PASSWORD)
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getCookie("refreshToken");
    }

    private ResultActions login(String code, String password) throws Exception {
        return mvc.perform(
                authPost("/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                                json.writeValueAsBytes(
                                        Map.of(
                                                "restaurantCode",
                                                code,
                                                "username",
                                                USERNAME,
                                                "password",
                                                password))));
    }

    private MockHttpServletRequestBuilder authPost(String path) {
        return post(AUTH + path).header("X-Auth-Request", "1");
    }
}
