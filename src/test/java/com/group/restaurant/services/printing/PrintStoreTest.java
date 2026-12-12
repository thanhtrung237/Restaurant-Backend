package com.group.restaurant.services.printing;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

class PrintStoreTest {
    private PrintStore store;
    private TransactionTemplate transaction;
    private ObjectMapper json;

    @BeforeEach
    void setup() throws Exception {
        var dataSource =
                new DriverManagerDataSource(
                        "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                        "sa",
                        "");
        var jdbc = JdbcClient.create(dataSource);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        jdbc.sql(
                        "create table branch(id bigint primary key, restaurant_id bigint, is_deleted boolean)")
                .update();
        jdbc.sql(
                        "create table category(id bigint primary key, restaurant_id bigint, is_deleted boolean)")
                .update();
        jdbc.sql("insert into branch values (1,10,false), (2,20,false)").update();
        for (String statement :
                Files.readString(Path.of("docs/sql/2026-12-10-print-management.sql"))
                        .replace(" ENGINE=InnoDB", "")
                        .split(";")) if (!statement.isBlank()) jdbc.sql(statement).update();
        json = new ObjectMapper();
        store = new PrintStore(jdbc, json);
    }

    @Test
    void queuesOnlyOnceAndOnlyAssignedAgentCanClaimAndReport() {
        var device = store.register(1, "Counter");
        var other = store.register(2, "Another branch");
        var agent = store.authenticate(device.token());
        store.report(agent, "1.0.0", json.createObjectNode().put("simulated", true));
        assertTrue(store.devices(1).getFirst().online());
        assertFalse(store.devices(2).getFirst().online());
        var config = config(device, "WINDOWS", "Queue");
        var printer = transaction.execute(s -> store.save(1, null, config));
        var first = store.queue(1, printer, config, PrintStore.Ticket.BANK, "paid:42", "Phiếu");
        assertEquals(
                first, store.queue(1, printer, config, PrintStore.Ticket.BANK, "paid:42", "Phiếu"));
        assertNull(transaction.execute(s -> store.claim(store.authenticate(other.token()))));
        var work = transaction.execute(s -> store.claim(agent));
        assertEquals(first, work.id());
        assertNull(transaction.execute(s -> store.claim(agent)));
        assertThrows(
                ResponseStatusException.class,
                () ->
                        store.finish(
                                store.authenticate(other.token()),
                                UUID.fromString(first),
                                "SUBMITTED",
                                null));
        store.finish(agent, UUID.fromString(first), "SIMULATED", "Test transport");
        store.finish(agent, UUID.fromString(first), "SIMULATED", "Test transport");
        assertEquals("SIMULATED", store.history(1).getFirst().status());
        assertTrue(store.history(2).isEmpty());
        transaction.executeWithoutResult(s -> store.revoke(1, UUID.fromString(device.deviceId())));
        assertThrows(ResponseStatusException.class, () -> store.authenticate(device.token()));
    }

    @Test
    void preservesLayoutAndPlainTextWhenClaimingAndReprinting() {
        var device = store.register(1, "Counter");
        var agent = store.authenticate(device.token());
        var config = config(device, "WINDOWS", "Queue");
        var printer = transaction.execute(s -> store.save(1, null, config));
        var layout =
                new PrintLayout(
                        List.of(new PrintLayout.Row("prices", List.of("60.000đ", "2", "120.000đ"))),
                        null,
                        1);
        var id =
                store.queue(
                        1,
                        printer,
                        config,
                        PrintStore.Ticket.RECEIPT,
                        "manual:1",
                        "Hóa đơn",
                        layout);
        var first = transaction.execute(s -> store.claim(agent));
        assertEquals("Hóa đơn", first.content());
        assertEquals(layout, first.layout());
        store.finish(agent, UUID.fromString(id), "SUBMITTED", null);
        var retry = transaction.execute(s -> store.reprint(1, UUID.fromString(id)));
        var second = transaction.execute(s -> store.claim(agent));
        assertEquals(retry, second.id());
        assertEquals(layout, second.layout());
    }

    @Test
    void rejectsInvalidLanAndForeignDeviceAssignments() {
        var device = store.register(1, "Counter");
        assertThrows(
                ResponseStatusException.class,
                () -> store.validate(1, config(device, "LAN", "192.168.0.400")));
        assertThrows(
                ResponseStatusException.class,
                () -> store.validate(1, config(device, "LAN", "8.8.8.8")));
        assertThrows(
                ResponseStatusException.class,
                () -> store.validate(2, config(device, "WINDOWS", "Queue")));
        assertDoesNotThrow(() -> store.validate(1, config(device, "LAN", "192.168.0.23")));
    }

    @Test
    void updatesAndDeletesOnlyWithinTheBranch() {
        var device = store.register(1, "Counter");
        var printerId =
                UUID.fromString(
                        transaction.execute(
                                s -> store.save(1, null, config(device, "WINDOWS", "Queue A"))));
        transaction.executeWithoutResult(
                s -> store.save(1, printerId, config(device, "WINDOWS", "Queue B")));
        assertEquals("Queue B", store.printers(1).getFirst().config().target());
        assertThrows(
                ResponseStatusException.class,
                () -> transaction.executeWithoutResult(s -> store.delete(2, printerId)));
        transaction.executeWithoutResult(s -> store.delete(1, printerId));
        assertTrue(store.printers(1).isEmpty());
    }

    private PrintConfiguration config(PrintStore.Pairing device, String transport, String target) {
        return new PrintConfiguration(
                UUID.fromString(device.deviceId()),
                "Printer",
                PrintConfiguration.Kind.RECEIPT,
                PrintConfiguration.Transport.valueOf(transport),
                target,
                9100,
                80,
                1,
                true,
                true,
                true,
                false,
                false,
                false,
                false,
                null,
                null,
                false,
                false);
    }
}
