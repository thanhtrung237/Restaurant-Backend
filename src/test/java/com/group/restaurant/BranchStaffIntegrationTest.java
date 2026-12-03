package com.group.restaurant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.group.restaurant.configurations.jwt.AccountUserDetails;
import com.group.restaurant.configurations.jwt.JwtUtil;
import com.group.restaurant.enums.AccountStatus;
import com.group.restaurant.enums.RoleScope;
import com.group.restaurant.models.Account;
import com.group.restaurant.models.Assignment;
import com.group.restaurant.models.Branch;
import com.group.restaurant.models.RefreshToken;
import com.group.restaurant.models.Restaurant;
import com.group.restaurant.models.Role;
import com.group.restaurant.repositories.AccountRepository;
import com.group.restaurant.repositories.AssignmentRepository;
import com.group.restaurant.repositories.RefreshTokenRepository;
import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class BranchStaffIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired EntityManager entities;
    @Autowired AccountRepository accounts;
    @Autowired AssignmentRepository assignments;
    @Autowired RefreshTokenRepository refreshTokens;
    @Autowired JwtUtil jwt;

    @Test
    void createsAndReassignsStaffWithinManagedBranch() throws Exception {
        Restaurant restaurant = restaurant("STAFF-LOCAL");
        Branch local = branch(restaurant, "STAFF-01");
        Branch outside = branch(restaurant, "STAFF-02");
        Branch foreign = branch(restaurant("STAFF-FOREIGN"), "STAFF-03");
        Role manager = role(restaurant, "BRANCH_MANAGER", RoleScope.BRANCH);
        Role waiter = role(restaurant, "WAITER", RoleScope.BRANCH);
        role(restaurant, "CASHIER", RoleScope.BRANCH);
        Role owner = role(restaurant, "MANAGER", RoleScope.RESTAURANT);
        Account actor = account(restaurant, "manager", manager, local);
        Account remoteEmployee = account(restaurant, "remote", waiter, outside);
        Account protectedEmployee = account(restaurant, "owner", owner, null);
        assign(protectedEmployee, waiter, local);
        var auth = auth(actor);
        entities.flush();
        String path = "/api/v1/branches/{branchId}/staff";
        String create =
                """
                {"fullName":"Nhân viên mới","username":"new_staff","password":"Start789!","roles":["WAITER"],
                 "phone":"0321234567","hireDate":"2026-11-25"}
                """;

        mvc.perform(get(path, outside.getId()).with(authentication(auth)))
                .andExpect(status().isForbidden());
        mvc.perform(get(path, foreign.getId()).with(authentication(auth)))
                .andExpect(status().isForbidden());
        mvc.perform(get(path, outside.getId()).with(authentication(auth(remoteEmployee))))
                .andExpect(status().isForbidden());
        mvc.perform(
                        post(path, outside.getId())
                                .with(authentication(auth))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(create))
                .andExpect(status().isForbidden());
        mvc.perform(
                        post(path, local.getId())
                                .with(authentication(auth))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(create.replace("WAITER", "MANAGER")))
                .andExpect(status().isBadRequest());
        assertThat(accounts.findByRestaurantIdAndUsername(restaurant.getId(), "new_staff"))
                .isEmpty();

        mvc.perform(
                        post(path, local.getId())
                                .with(authentication(auth))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(create))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.roles[0]").value("WAITER"))
                .andExpect(jsonPath("$.data.editable").value(true));
        Account created =
                accounts.findByRestaurantIdAndUsername(restaurant.getId(), "new_staff")
                        .orElseThrow();
        assertThat(new BCryptPasswordEncoder().matches("Start789!", created.getPasswordHash()))
                .isTrue();
        assertThat(created.getPhone()).isEqualTo("0321234567");
        assertThat(created.getHireDate()).isEqualTo(java.time.LocalDate.of(2026, 11, 25));
        String detailPath = path + "/{accountId}";
        mvc.perform(get(detailPath, local.getId(), created.getId()).with(authentication(auth)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.employee.roles[0]").value("WAITER"))
                .andExpect(jsonPath("$.data.phone").value("0321234567"))
                .andExpect(jsonPath("$.data.hireDate").value("2026-11-25"))
                .andExpect(jsonPath("$.data.employee.passwordHash").doesNotExist());
        mvc.perform(get(detailPath, local.getId(), actor.getId()).with(authentication(auth)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.employee.editable").value(false));
        mvc.perform(
                        get(detailPath, local.getId(), remoteEmployee.getId())
                                .with(authentication(auth)))
                .andExpect(status().isForbidden());
        mvc.perform(
                        get(detailPath, local.getId(), protectedEmployee.getId())
                                .with(authentication(auth)))
                .andExpect(status().isForbidden());
        mvc.perform(
                        post(path, local.getId())
                                .with(authentication(auth))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(create.replace("new_staff", "duplicate_phone")))
                .andExpect(status().isConflict());
        mvc.perform(
                        post(path, local.getId())
                                .with(authentication(auth))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        create.replace("new_staff", "invalid_phone")
                                                .replace("0321234567", "0401234567")))
                .andExpect(status().isBadRequest());
        assertThat(assignments.findByAccountId(created.getId()))
                .singleElement()
                .satisfies(
                        assignment ->
                                assertThat(assignment.getBranch().getId())
                                        .isEqualTo(local.getId()));
        String profilePath = detailPath + "/profile";
        String profile =
                """
                {"fullName":"Updated Employee","phone":"0981234567",
                 "email":"employee@example.com","hireDate":"2026-11-26"}
                """;
        for (var target : java.util.List.of(actor, remoteEmployee, protectedEmployee)) {
            mvc.perform(
                            put(profilePath, local.getId(), target.getId())
                                    .with(authentication(auth))
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(profile))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(
                        put(profilePath, local.getId(), created.getId())
                                .with(authentication(auth))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(profile))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.employee.fullName").value("Updated Employee"))
                .andExpect(jsonPath("$.data.employee.username").value("new_staff"))
                .andExpect(jsonPath("$.data.phone").value("0981234567"))
                .andExpect(jsonPath("$.data.email").value("employee@example.com"))
                .andExpect(jsonPath("$.data.hireDate").value("2026-11-26"));
        assign(created, waiter, outside);
        entities.flush();
        mvc.perform(
                        put(profilePath, local.getId(), created.getId())
                                .with(authentication(auth))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(profile))
                .andExpect(status().isForbidden());

        String update = "{\"expected\":[\"WAITER\"],\"roles\":[\"CASHIER\"]}";
        mvc.perform(
                        put(path + "/{accountId}/roles", local.getId(), remoteEmployee.getId())
                                .with(authentication(auth))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(update))
                .andExpect(status().isForbidden());
        mvc.perform(
                        put(path + "/{accountId}/roles", local.getId(), protectedEmployee.getId())
                                .with(authentication(auth))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(update))
                .andExpect(status().isForbidden());
        mvc.perform(
                        put(path + "/{accountId}/roles", local.getId(), created.getId())
                                .with(authentication(auth))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(update))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.roles[0]").value("CASHIER"));
        mvc.perform(
                        put(path + "/{accountId}/roles", local.getId(), created.getId())
                                .with(authentication(auth))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(update))
                .andExpect(status().isConflict());
        mvc.perform(get(path, local.getId()).with(authentication(auth)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3));

        entities.flush();
        assertThat(assignments.findByAccountId(created.getId()))
                .extracting(a -> a.getBranch().getCode() + ":" + a.getRole().getCode())
                .containsExactlyInAnyOrder("STAFF-01:CASHIER", "STAFF-02:WAITER");
        assertThat(
                        entities.createQuery(
                                        """
                select count(log) from AuditLog log
                where log.entityType = 'BranchStaffAssignment' and log.entityId = :id and log.branch.id = :branchId
                """,
                                        Long.class)
                                .setParameter("id", created.getId())
                                .setParameter("branchId", local.getId())
                                .getSingleResult())
                .isEqualTo(2L);
    }

    @Test
    void managerCanResetPasswordAndRemoveAssignmentsWhileRetainingAccountHistory()
            throws Exception {
        var restaurant = restaurant("STAFF-OPS");
        var local = branch(restaurant, "OPS-01");
        var outside = branch(restaurant, "OPS-02");
        var manager = role(restaurant, "BRANCH_MANAGER", RoleScope.BRANCH);
        var waiter = role(restaurant, "WAITER", RoleScope.BRANCH);
        var actor = account(restaurant, "manager", manager, local);
        var employee = account(restaurant, "employee", waiter, local);
        var shared = account(restaurant, "shared", waiter, local);
        assign(shared, waiter, outside);
        var protectedEmployee = account(restaurant, "protected", waiter, local);
        assign(protectedEmployee, manager, outside);
        entities.flush();

        var auth = auth(actor);
        String path = "/api/v1/branches/{branchId}/staff/{accountId}";
        String password = "{\"password\":\"New789Password!\"}";
        String employeePath = "/api/v1/accounts/{id}";
        String oldToken = "Bearer " + jwt.generateAccessToken(employee);
        String refreshToken = jwt.generateRefreshToken(employee);
        refreshTokens.save(
                RefreshToken.builder()
                        .account(employee)
                        .token(refreshToken)
                        .expiryDate(LocalDate.now().plusDays(1))
                        .build());
        mvc.perform(get(employeePath, employee.getId()).header("Authorization", oldToken))
                .andExpect(status().isOk());

        for (var target : java.util.List.of(actor, shared, protectedEmployee)) {
            mvc.perform(
                            put(path + "/password", local.getId(), target.getId())
                                    .with(authentication(auth))
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(password))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(
                        delete(path, local.getId(), protectedEmployee.getId())
                                .with(authentication(auth)))
                .andExpect(status().isForbidden());

        mvc.perform(
                        put(path + "/password", local.getId(), employee.getId())
                                .with(authentication(auth))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(password))
                .andExpect(status().isOk());
        assertThat(
                        new BCryptPasswordEncoder()
                                .matches("New789Password!", employee.getPasswordHash()))
                .isTrue();
        assertThat(refreshTokens.findByToken(refreshToken)).isEmpty();
        mvc.perform(get(employeePath, employee.getId()).header("Authorization", oldToken))
                .andExpect(status().isOk());

        mvc.perform(delete(path, local.getId(), shared.getId()).with(authentication(auth)))
                .andExpect(status().isNoContent());
        assertThat(shared.getStatus()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(assignments.findByAccountId(shared.getId()))
                .extracting(a -> a.getBranch().getId())
                .containsExactly(outside.getId());
        mvc.perform(delete(path, local.getId(), employee.getId()).with(authentication(auth)))
                .andExpect(status().isNoContent());
        assertThat(accounts.findById(employee.getId())).isPresent();
        assertThat(employee.getStatus()).isEqualTo(AccountStatus.INACTIVE);
        assertThat(assignments.findByAccountId(employee.getId())).isEmpty();
        mvc.perform(get(employeePath, employee.getId()).header("Authorization", oldToken))
                .andExpect(status().isUnauthorized());
        assertThat(
                        entities.createQuery(
                                        """
                        select log.valueAfter from AuditLog log
                        where log.entityType = 'Account' and log.entityId = :id and log.branch.id = :branch
                        """,
                                        String.class)
                                .setParameter("id", employee.getId())
                                .setParameter("branch", local.getId())
                                .getResultList())
                .containsExactlyInAnyOrder("passwordReset=true", "status=INACTIVE");
    }

    private Restaurant restaurant(String code) {
        var restaurant = new Restaurant();
        restaurant.setCode(code);
        restaurant.setName(code);
        entities.persist(restaurant);
        return restaurant;
    }

    private Branch branch(Restaurant restaurant, String code) {
        var branch = new Branch();
        branch.setRestaurant(restaurant);
        branch.setCode(code);
        branch.setName(code);
        entities.persist(branch);
        return branch;
    }

    private Role role(Restaurant restaurant, String code, RoleScope scope) {
        var result =
                Role.builder().restaurant(restaurant).code(code).name(code).scope(scope).build();
        entities.persist(result);
        return result;
    }

    private Account account(Restaurant restaurant, String username, Role role, Branch branch) {
        var account =
                Account.builder()
                        .restaurant(restaurant)
                        .username(username)
                        .employeeCode(username)
                        .fullName(username)
                        .passwordHash("test")
                        .build();
        entities.persist(account);
        assign(account, role, branch);
        return account;
    }

    private void assign(Account account, Role role, Branch branch) {
        var assignment = Assignment.builder().account(account).branch(branch).role(role).build();
        entities.persist(assignment);
        account.getAssignments().add(assignment);
    }

    private UsernamePasswordAuthenticationToken auth(Account account) {
        var principal = new AccountUserDetails(account);
        return new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
    }
}
