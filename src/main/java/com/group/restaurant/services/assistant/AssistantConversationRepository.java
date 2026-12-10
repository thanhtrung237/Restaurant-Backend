package com.group.restaurant.services.assistant;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
class AssistantConversationRepository {
    record Conversation(String id, String title, Instant lastMessageAt, int messageCount) {}

    record Message(
            String id,
            int seq,
            String role,
            String kind,
            String content,
            String meta,
            Instant createdAt) {}

    private final JdbcClient jdbc;

    List<Conversation> list(AssistantTools.Scope scope, Conversation cursor, int limit) {
        String after =
                cursor == null
                        ? ""
                        : " and (last_message_at < :time or (last_message_at = :time and id < :after))";
        var query =
                jdbc.sql(
                                """
            select id,title,last_message_at,message_count from ai_conversation
            where restaurant_id=:r and account_id=:a
            """
                                        + after
                                        + " order by last_message_at desc,id desc limit :limit")
                        .param("r", scope.restaurant())
                        .param("a", scope.account())
                        .param("limit", limit);
        if (cursor != null)
            query.param("time", Timestamp.from(cursor.lastMessageAt())).param("after", cursor.id());
        return query.query(this::conversation).list();
    }

    java.util.Optional<Conversation> find(AssistantTools.Scope scope, UUID id, boolean lock) {
        return jdbc.sql(
                        """
            select id,title,last_message_at,message_count from ai_conversation
            where id=:id and restaurant_id=:r and account_id=:a
            """
                                + (lock ? " for update" : ""))
                .param("r", scope.restaurant())
                .param("a", scope.account())
                .param("id", id.toString())
                .query(this::conversation)
                .optional();
    }

    void create(AssistantTools.Scope scope, UUID id, String title, Instant now) {
        jdbc.sql(
                        """
            insert into ai_conversation(id,restaurant_id,account_id,title,created_at,updated_at,last_message_at,message_count)
            values (:id,:r,:a,:title,:now,:now,:now,0)
            """)
                .param("id", id.toString())
                .param("r", scope.restaurant())
                .param("a", scope.account())
                .param("title", title)
                .param("now", Timestamp.from(now))
                .update();
    }

    int delete(AssistantTools.Scope scope, UUID id) {
        return jdbc.sql(
                        "delete from ai_conversation where restaurant_id=:r and account_id=:a"
                                + (id == null ? "" : " and id=:id"))
                .param("r", scope.restaurant())
                .param("a", scope.account())
                .params(id == null ? java.util.Map.of() : java.util.Map.of("id", id.toString()))
                .update();
    }

    void rename(AssistantTools.Scope scope, UUID id, String title) {
        jdbc.sql(
                        """
            update ai_conversation set title=:title,updated_at=:now
            where restaurant_id=:r and account_id=:a and id=:id
            """)
                .param("r", scope.restaurant())
                .param("a", scope.account())
                .param("id", id.toString())
                .param("title", title)
                .param("now", Timestamp.from(Instant.now()))
                .update();
    }

    List<Message> messages(UUID id, Integer before, int limit, boolean normal) {
        return jdbc.sql(
                        """
            select id,seq,role,kind,content,meta_json,created_at from ai_message
            where conversation_id=:id and seq < :before
            """
                                + (normal ? " and kind='NORMAL'" : "")
                                + " order by seq desc limit :limit")
                .param("id", id.toString())
                .param("before", before == null ? Integer.MAX_VALUE : before)
                .param("limit", limit)
                .query(this::message)
                .list();
    }

    java.util.Optional<Message> client(UUID id, UUID client) {
        return jdbc.sql(
                        """
            select id,seq,role,kind,content,meta_json,created_at from ai_message
            where conversation_id=:id and client_message_id=:client
            """)
                .param("id", id.toString())
                .param("client", client.toString())
                .query(this::message)
                .optional();
    }

    Message append(
            UUID id, int seq, String role, String kind, String content, String meta, UUID client) {
        var message =
                new Message(
                        UUID.randomUUID().toString(),
                        seq,
                        role,
                        kind,
                        content,
                        meta,
                        Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
        jdbc.sql(
                        """
            insert into ai_message(id,conversation_id,seq,role,kind,content,meta_json,client_message_id,created_at)
            values (:id,:conversation,:seq,:role,:kind,:content,:meta,:client,:created)
            """)
                .param("id", message.id())
                .param("conversation", id.toString())
                .param("seq", seq)
                .param("role", role)
                .param("kind", kind)
                .param("content", content)
                .param("meta", meta)
                .param("client", client == null ? null : client.toString())
                .param("created", Timestamp.from(message.createdAt()))
                .update();
        jdbc.sql(
                        """
            update ai_conversation set message_count=:seq,last_message_at=:now,updated_at=:now where id=:id
            """)
                .param("seq", seq)
                .param("now", Timestamp.from(message.createdAt()))
                .param("id", id.toString())
                .update();
        return message;
    }

    void expire(Instant cutoff) {
        jdbc.sql("delete from ai_conversation where last_message_at < :cutoff")
                .param("cutoff", Timestamp.from(cutoff))
                .update();
    }

    private Conversation conversation(ResultSet rs, int index) throws SQLException {
        return new Conversation(
                rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant(), rs.getInt(4));
    }

    private Message message(ResultSet rs, int index) throws SQLException {
        return new Message(
                rs.getString(1),
                rs.getInt(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getTimestamp(7).toInstant());
    }
}
