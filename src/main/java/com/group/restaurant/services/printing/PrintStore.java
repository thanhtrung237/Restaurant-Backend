package com.group.restaurant.services.printing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@RequiredArgsConstructor
public class PrintStore {
    public enum Ticket {
        TEST,
        CHECK,
        CASH,
        BANK,
        PREBILL,
        RECEIPT,
        KITCHEN,
        CANCEL,
        TRANSFER
    }

    public record Agent(String id, long branchId, String name) {}

    public record Pairing(String deviceId, String token) {}

    public record Device(
            String id,
            String name,
            String version,
            Instant seenAt,
            boolean online,
            JsonNode inventory) {}

    public record Printer(String id, PrintConfiguration config) {}

    public record Work(
            String id,
            String kind,
            String transport,
            String target,
            int port,
            int widthMm,
            int copies,
            boolean cutPaper,
            String content,
            PrintLayout layout) {}

    private record StoredPrint(String content, PrintLayout layout) {}

    private static final String LAYOUT_PREFIX = "TTPOS-LAYOUT-1\n";

    public record History(
            String id,
            String printerName,
            String kind,
            String status,
            String detail,
            Instant createdAt,
            Instant finishedAt) {}

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final SecureRandom random = new SecureRandom();

    public Pairing register(long branch, String name) {
        String id = uuid();
        String token = HexFormat.of().formatHex(random.generateSeed(32));
        jdbc.sql("insert into pos_print_device(id,branch_id,name,token_hash) values (?,?,?,?)")
                .params(id, branch, name.strip(), hash(token))
                .update();
        return new Pairing(id, token);
    }

    public Agent authenticate(String token) {
        if (token == null || !token.matches("[0-9a-f]{64}")) throw unauthorized();
        return jdbc.sql(
                        """
                select d.id,d.branch_id,d.name from pos_print_device d
                                join branch b on b.id=d.branch_id where token_hash=? and b.is_deleted=false and d.revoked=false
                """)
                .param(hash(token))
                .query(Agent.class)
                .optional()
                .orElseThrow(this::unauthorized);
    }

    public List<Device> devices(long branch) {
        return jdbc.sql(
                        "select id,name,version,seen_at,inventory from pos_print_device where branch_id=? and revoked=false order by name")
                .param(branch)
                .query(
                        (rs, n) -> {
                            var seen = rs.getTimestamp("seen_at");
                            var time = seen == null ? null : seen.toInstant();
                            return new Device(
                                    rs.getString("id"),
                                    rs.getString("name"),
                                    rs.getString("version"),
                                    time,
                                    time != null && time.isAfter(Instant.now().minusSeconds(45)),
                                    readInventory(rs.getString("inventory")));
                        })
                .list();
    }

    @Transactional
    public void revoke(long branch, UUID id) {
        lockBranch(branch);
        jdbc.sql("update pos_print_device set revoked=true where branch_id=? and id=?")
                .params(branch, id.toString())
                .update();
        jdbc.sql("update pos_printer set enabled=false where branch_id=? and device_id=?")
                .params(branch, id.toString())
                .update();
        jdbc.sql(
                        """
                update pos_print_job set status='FAILED',detail='Máy quầy đã bị ngắt đăng ký',finished_at=CURRENT_TIMESTAMP
                where branch_id=? and device_id=? and status='QUEUED'
                """)
                .params(branch, id.toString())
                .update();
    }

    public void report(Agent agent, String version, JsonNode inventory) {
        if (!inventory.isObject() || inventory.toString().length() > 12000)
            throw bad("Danh sách thiết bị không hợp lệ.");
        int changed =
                jdbc.sql("update pos_print_device set version=?,seen_at=?,inventory=? where id=?")
                        .params(
                                version,
                                Timestamp.from(Instant.now()),
                                inventory.toString(),
                                agent.id())
                        .update();
        if (changed != 1) throw unauthorized();
    }

    public List<Printer> printers(long branch) {
        return jdbc.sql("select * from pos_printer where branch_id=? order by preferred desc,name")
                .param(branch)
                .query(
                        (rs, n) -> {
                            var rules = Arrays.asList(rs.getString("rules").split(","));
                            return new Printer(
                                    rs.getString("id"),
                                    new PrintConfiguration(
                                            UUID.fromString(rs.getString("device_id")),
                                            rs.getString("name"),
                                            PrintConfiguration.Kind.valueOf(rs.getString("kind")),
                                            PrintConfiguration.Transport.valueOf(
                                                    rs.getString("transport")),
                                            rs.getString("target"),
                                            rs.getInt("port"),
                                            rs.getInt("width_mm"),
                                            rs.getInt("copies"),
                                            rs.getBoolean("enabled"),
                                            rs.getBoolean("preferred"),
                                            rules.contains("BANK"),
                                            rules.contains("CASH"),
                                            rules.contains("KITCHEN"),
                                            rules.contains("CANCEL"),
                                            rules.contains("TRANSFER"),
                                            rs.getObject("category_id", Long.class),
                                            rs.getString("station"),
                                            rs.getBoolean("separate_items"),
                                            rs.getBoolean("cut_paper")));
                        })
                .list();
    }

    @Transactional
    public String save(long branch, UUID id, PrintConfiguration config) {
        lockBranch(branch);
        validate(branch, config);
        String printer = id == null ? uuid() : id.toString();
        if (id != null) requirePrinter(branch, printer);
        if (config.preferred())
            jdbc.sql("update pos_printer set preferred=false where branch_id=? and kind=?")
                    .params(branch, config.kind().name())
                    .update();
        var parameters =
                Arrays.asList(
                        config.deviceId().toString(),
                        config.name().strip(),
                        config.kind().name(),
                        config.transport().name(),
                        config.target().strip(),
                        config.port(),
                        config.widthMm(),
                        config.copies(),
                        config.enabled(),
                        config.preferred(),
                        rules(config),
                        config.categoryId(),
                        config.station(),
                        config.separateItems(),
                        config.cutPaper(),
                        printer,
                        branch);
        if (id == null) {
            jdbc.sql(
                            """
                    insert into pos_printer(device_id,name,kind,transport,target,port,width_mm,copies,enabled,preferred,
                        rules,category_id,station,separate_items,cut_paper,id,branch_id)
                    values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """)
                    .params(parameters)
                    .update();
        } else {
            jdbc.sql(
                            """
                    update pos_printer set device_id=?,name=?,kind=?,transport=?,target=?,port=?,width_mm=?,copies=?,
                        enabled=?,preferred=?,rules=?,category_id=?,station=?,separate_items=?,cut_paper=?
                    where id=? and branch_id=?
                    """)
                    .params(parameters)
                    .update();
        }
        return printer;
    }

    @Transactional
    public void delete(long branch, UUID id) {
        lockBranch(branch);
        requirePrinter(branch, id.toString());
        jdbc.sql(
                        "update pos_print_job set status='FAILED',detail='Máy in đã bị xóa',finished_at=CURRENT_TIMESTAMP where branch_id=? and printer_id=? and status='QUEUED'")
                .params(branch, id.toString())
                .update();
        jdbc.sql("delete from pos_printer where branch_id=? and id=?")
                .params(branch, id.toString())
                .update();
    }

    private void lockBranch(long branch) {
        jdbc.sql("select id from branch where id=? for update")
                .param(branch)
                .query(Long.class)
                .single();
    }

    public void validate(long branch, PrintConfiguration c) {
        if (!jdbc.sql(
                        "select count(*) from pos_print_device where branch_id=? and id=? and revoked=false")
                .params(branch, c.deviceId().toString())
                .query(Integer.class)
                .single()
                .equals(1)) throw bad("Máy quầy chưa đăng ký ở chi nhánh này.");
        if (c.transport() == PrintConfiguration.Transport.LAN && !privateIpv4(c.target().strip()))
            throw bad("Nhập địa chỉ IPv4 nội bộ hợp lệ của máy in.");
        if (c.kind() == PrintConfiguration.Kind.LABEL
                && c.transport() == PrintConfiguration.Transport.LAN)
            throw bad("Máy tem cần hàng đợi Windows có driver phù hợp.");
        if (c.kind() != PrintConfiguration.Kind.LABEL && c.widthMm() != 58 && c.widthMm() != 80)
            throw bad("Chọn khổ giấy 58 hoặc 80 mm.");
        if (c.categoryId() != null
                && jdbc.sql(
                                        """
                select count(*) from category c join branch b on b.restaurant_id=c.restaurant_id
                where b.id=? and c.id=? and c.is_deleted=false
                """)
                                .params(branch, c.categoryId())
                                .query(Integer.class)
                                .single()
                        != 1) throw bad("Danh mục không thuộc nhà hàng này.");
    }

    static boolean privateIpv4(String value) {
        if (!value.matches("(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}")) return false;
        int[] parts = Arrays.stream(value.split("\\.")).mapToInt(Integer::parseInt).toArray();
        return Arrays.stream(parts).allMatch(p -> p <= 255)
                && (parts[0] == 10
                        || parts[0] == 192 && parts[1] == 168
                        || parts[0] == 172 && parts[1] >= 16 && parts[1] <= 31);
    }

    @Transactional(
            propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public String queue(
            long branch,
            String printerId,
            PrintConfiguration c,
            Ticket kind,
            String event,
            String content) {
        return queue(branch, printerId, c, kind, event, content, null);
    }

    @Transactional(
            propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public String queue(
            long branch,
            String printerId,
            PrintConfiguration c,
            Ticket kind,
            String event,
            String content,
            PrintLayout layout) {
        String id = uuid();
        jdbc.sql(
                        """
                insert into pos_print_job(id,branch_id,device_id,printer_id,printer_name,kind,transport,target,port,
                  width_mm,copies,cut_paper,content,event_key,status)
                values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,'QUEUED')
                on duplicate key update event_key=pos_print_job.event_key
                """)
                .params(
                        Arrays.asList(
                                id,
                                branch,
                                c.deviceId().toString(),
                                printerId,
                                c.name(),
                                kind.name(),
                                c.transport().name(),
                                c.target().strip(),
                                c.port(),
                                c.widthMm(),
                                c.copies(),
                                c.cutPaper(),
                                encodePrint(content, layout),
                                event))
                .update();
        return jdbc.sql("select id from pos_print_job where branch_id=? and event_key=?")
                .params(branch, event)
                .query(String.class)
                .single();
    }

    public Printer requirePrinter(long branch, String id) {
        return printers(branch).stream()
                .filter(p -> p.id().equals(id))
                .findFirst()
                .orElseThrow(
                        () ->
                                new ResponseStatusException(
                                        HttpStatus.NOT_FOUND, "Không tìm thấy máy in."));
    }

    @Transactional
    public Work claim(Agent agent) {
        int active =
                jdbc.sql(
                                "select count(*) from pos_print_device where id=? and branch_id=? and revoked=false")
                        .params(agent.id(), agent.branchId())
                        .query(Integer.class)
                        .single();
        if (active != 1) throw unauthorized();
        expire(agent.branchId());
        var work =
                jdbc.sql(
                                """
                select id,kind,transport,target,port,width_mm,copies,cut_paper,content
                from pos_print_job where device_id=? and branch_id=? and status='QUEUED'
                order by created_at,id limit 1 for update
                """)
                        .params(agent.id(), agent.branchId())
                        .query(
                                (rs, row) -> {
                                    var print = decodePrint(rs.getString("content"));
                                    return new Work(
                                            rs.getString("id"),
                                            rs.getString("kind"),
                                            rs.getString("transport"),
                                            rs.getString("target"),
                                            rs.getInt("port"),
                                            rs.getInt("width_mm"),
                                            rs.getInt("copies"),
                                            rs.getBoolean("cut_paper"),
                                            print.content(),
                                            print.layout());
                                })
                        .optional()
                        .orElse(null);
        if (work != null)
            jdbc.sql(
                            "update pos_print_job set status='CLAIMED',claimed_at=CURRENT_TIMESTAMP where id=?")
                    .param(work.id())
                    .update();
        return work;
    }

    public void finish(Agent agent, UUID id, String status, String detail) {
        if (!Set.of("SUBMITTED", "FAILED", "UNKNOWN", "SIMULATED", "REACHABLE").contains(status))
            throw bad("Trạng thái lệnh in không hợp lệ.");
        int changed =
                jdbc.sql(
                                """
                update pos_print_job set status=?,detail=?,finished_at=CURRENT_TIMESTAMP
                where device_id=? and branch_id=? and id=? and status='CLAIMED'
                """)
                        .params(
                                detail == null
                                        ? Arrays.asList(
                                                status,
                                                null,
                                                agent.id(),
                                                agent.branchId(),
                                                id.toString())
                                        : List.of(
                                                status,
                                                sanitize(detail),
                                                agent.id(),
                                                agent.branchId(),
                                                id.toString()))
                        .update();
        if (changed == 0
                && jdbc.sql(
                                        "select count(*) from pos_print_job where device_id=? and id=? and status=?")
                                .params(agent.id(), id.toString(), status)
                                .query(Integer.class)
                                .single()
                        == 0)
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Lệnh in không còn chờ phản hồi.");
    }

    public List<History> history(long branch) {
        expire(branch);
        return jdbc.sql(
                        """
                select id,printer_name,kind,status,detail,created_at,finished_at
                from pos_print_job where branch_id=? order by created_at desc,id desc limit 100
                """)
                .param(branch)
                .query(
                        (rs, n) ->
                                new History(
                                        rs.getString("id"),
                                        rs.getString("printer_name"),
                                        rs.getString("kind"),
                                        rs.getString("status"),
                                        rs.getString("detail"),
                                        rs.getTimestamp("created_at").toInstant(),
                                        rs.getTimestamp("finished_at") == null
                                                ? null
                                                : rs.getTimestamp("finished_at").toInstant()))
                .list();
    }

    public String reprint(long branch, UUID id) {
        var job =
                jdbc
                        .sql(
                                "select printer_id,kind,content from pos_print_job where id=? and branch_id=? and status in ('FAILED','UNKNOWN','SUBMITTED') and kind not in ('TEST','CHECK')")
                        .params(id.toString(), branch)
                        .query()
                        .listOfRows()
                        .stream()
                        .findFirst()
                        .orElseThrow(() -> bad("Lệnh đã xóa hoặc đang xử lý."));
        var printer = requirePrinter(branch, Objects.toString(job.get("printer_id"), ""));
        if (!printer.config().enabled()) throw bad("Máy in đang tắt.");
        var print = decodePrint(job.get("content").toString());
        return queue(
                branch,
                printer.id(),
                printer.config(),
                Ticket.valueOf(job.get("kind").toString()),
                "retry:" + uuid(),
                print.content(),
                print.layout());
    }

    private String encodePrint(String content, PrintLayout layout) {
        if (layout == null) return sanitize(content);
        try {
            return LAYOUT_PREFIX
                    + json.writeValueAsString(new StoredPrint(sanitize(content), layout));
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalStateException("Cannot encode print layout", invalid);
        }
    }

    private StoredPrint decodePrint(String value) {
        if (!value.startsWith(LAYOUT_PREFIX)) return new StoredPrint(value, null);
        try {
            return json.readValue(value.substring(LAYOUT_PREFIX.length()), StoredPrint.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalStateException("Cannot decode print layout", invalid);
        }
    }

    private void expire(long branch) {
        jdbc.sql(
                        """
                update pos_print_job set status='UNKNOWN',detail='Máy quầy chưa phản hồi sau khi nhận lệnh',
                  finished_at=CURRENT_TIMESTAMP where branch_id=? and status='CLAIMED' and claimed_at<?
                """)
                .params(branch, Timestamp.from(Instant.now().minusSeconds(120)))
                .update();
    }

    private JsonNode readInventory(String value) {
        if (value == null) return json.createObjectNode();
        try {
            return json.readTree(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            return json.createObjectNode();
        }
    }

    private static String rules(PrintConfiguration c) {
        var selected = new ArrayList<String>();
        if (c.autoBank()) selected.add("BANK");
        if (c.autoCash()) selected.add("CASH");
        if (c.autoKitchen()) selected.add("KITCHEN");
        if (c.cancelTicket()) selected.add("CANCEL");
        if (c.transferTicket()) selected.add("TRANSFER");
        return String.join(",", selected);
    }

    public static String uuid() {
        return UUID.randomUUID().toString();
    }

    private static String sanitize(String text) {
        return text.replaceAll("[\\p{Cc}&&[^\\n\\t]]", "");
    }

    private static String hash(String token) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private ResponseStatusException unauthorized() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Khóa máy quầy không hợp lệ.");
    }

    private ResponseStatusException bad(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }
}
