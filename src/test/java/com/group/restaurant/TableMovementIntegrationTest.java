package com.group.restaurant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.restaurant.configurations.jwt.AccountUserDetails;
import com.group.restaurant.enums.DiningTableStatus;
import com.group.restaurant.enums.RoleScope;
import com.group.restaurant.enums.TableSessionStatus;
import com.group.restaurant.models.Account;
import com.group.restaurant.models.Assignment;
import com.group.restaurant.models.Branch;
import com.group.restaurant.models.DiningTable;
import com.group.restaurant.models.Order;
import com.group.restaurant.models.Restaurant;
import com.group.restaurant.models.Role;
import com.group.restaurant.models.TableSession;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class TableMovementIntegrationTest {
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private EntityManager entities;

    private Branch branch;
    private UsernamePasswordAuthenticationToken staff;

    @BeforeEach
    void createBranchAndStaff() {
        var restaurant = new Restaurant();
        restaurant.setCode("TABLE-MOVEMENT");
        restaurant.setName("Nhà hàng kiểm thử chuyển bàn");
        entities.persist(restaurant);
        branch = new Branch();
        branch.setRestaurant(restaurant);
        branch.setCode("MOVEMENT");
        branch.setName("Chi nhánh kiểm thử");
        entities.persist(branch);

        var account =
                Account.builder().id(904L).username("movement-test").restaurant(restaurant).build();
        var role = Role.builder().code("BRANCH_MANAGER").scope(RoleScope.BRANCH).build();
        account.setAssignments(
                List.of(Assignment.builder().account(account).branch(branch).role(role).build()));
        var principal = new AccountUserDetails(account);
        staff =
                new UsernamePasswordAuthenticationToken(
                        principal, null, principal.getAuthorities());
    }

    @Test
    void transfersActiveSessionToAnAvailableTable() throws Exception {
        var source = table("A1", DiningTableStatus.OCCUPIED);
        var target = table("A2", DiningTableStatus.AVAILABLE);
        var session = session(source, 2, "10");
        var order = Order.builder().tableSession(session).build();
        entities.persist(order);

        call("/" + session.getId() + "/transfer", Map.of("targetTableId", target.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(session.getId()))
                .andExpect(jsonPath("$.data.tableId").value(target.getId()));
        entities.flush();
        entities.clear();

        assertThat(entities.find(DiningTable.class, source.getId()).getStatus())
                .isEqualTo(DiningTableStatus.AVAILABLE);
        assertThat(entities.find(DiningTable.class, target.getId()).getStatus())
                .isEqualTo(DiningTableStatus.OCCUPIED);
        assertThat(entities.find(Order.class, order.getId()).getTableSession().getId())
                .isEqualTo(session.getId());
    }

    @Test
    void mergeMovesOrdersAndAddsGuestCounts() throws Exception {
        var sourceTable = table("A1", DiningTableStatus.OCCUPIED);
        var source = session(sourceTable, 2, "10");
        var target = session(table("A2", DiningTableStatus.OCCUPIED), 3, "10");
        var order = Order.builder().tableSession(source).build();
        entities.persist(order);

        merge(source, target)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(target.getId()))
                .andExpect(jsonPath("$.data.guestCount").value(5));
        entities.flush();
        entities.clear();

        var merged = entities.find(TableSession.class, source.getId());
        assertThat(merged.getStatus()).isEqualTo(TableSessionStatus.MERGED);
        assertThat(merged.getMergedIntoSession().getId()).isEqualTo(target.getId());
        assertThat(entities.find(Order.class, order.getId()).getTableSession().getId())
                .isEqualTo(target.getId());
        assertThat(entities.find(DiningTable.class, sourceTable.getId()).getStatus())
                .isEqualTo(DiningTableStatus.AVAILABLE);
    }

    @Test
    void mergeRejectsDifferentVatSnapshots() throws Exception {
        var source = session(table("A1", DiningTableStatus.OCCUPIED), 2, "8");
        var target = session(table("A2", DiningTableStatus.OCCUPIED), 3, "10");

        merge(source, target).andExpect(status().isConflict());
        assertThat(source.getStatus()).isEqualTo(TableSessionStatus.SERVING);
        assertThat(target.getGuestCount()).isEqualTo(3);
    }

    private DiningTable table(String name, DiningTableStatus status) {
        var table = DiningTable.builder().branch(branch).name(name).status(status).build();
        entities.persist(table);
        return table;
    }

    private TableSession session(DiningTable table, int guests, String vat) {
        var session =
                TableSession.builder()
                        .branch(branch)
                        .table(table)
                        .guestCount(guests)
                        .vatRateAtOpen(new BigDecimal(vat))
                        .status(TableSessionStatus.SERVING)
                        .build();
        entities.persist(session);
        return session;
    }

    private ResultActions merge(TableSession source, TableSession target) throws Exception {
        return call(
                "/merge",
                Map.of("sourceSessionId", source.getId(), "targetSessionId", target.getId()));
    }

    private ResultActions call(String path, Map<String, Long> body) throws Exception {
        return mvc.perform(
                post("/api/v1/table-sessions" + path)
                        .with(authentication(staff))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(body)));
    }
}
