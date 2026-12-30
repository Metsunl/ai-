package com.team.briefing.store;

import com.team.briefing.domain.Todo;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class TodoRepository {

    private static final String COLUMNS = "id, text, done, due_date, created_at, updated_at";

    private final JdbcTemplate jdbc;

    private final RowMapper<Todo> rowMapper = (rs, rowNum) -> new Todo(
            rs.getLong("id"),
            rs.getString("text"),
            rs.getInt("done") != 0,
            rs.getString("due_date"),
            rs.getString("created_at"),
            rs.getString("updated_at"));

    public TodoRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Todo> findAll() {
        return jdbc.query("SELECT " + COLUMNS + " FROM todos ORDER BY id ASC", rowMapper);
    }

    public Optional<Todo> findById(long id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM todos WHERE id = ?", rowMapper, id)
                .stream().findFirst();
    }

    public long insert(String text, String dueDate, String now) {
        return JdbcSupport.insertAndReturnId(jdbc,
                "INSERT INTO todos (text, done, due_date, created_at, updated_at) VALUES (?, 0, ?, ?, ?)",
                text, dueDate, now, now);
    }

    public int update(long id, String text, boolean done, String dueDate, String updatedAt) {
        return jdbc.update(
                "UPDATE todos SET text = ?, done = ?, due_date = ?, updated_at = ? WHERE id = ?",
                text, done ? 1 : 0, dueDate, updatedAt, id);
    }

    public int deleteById(long id) {
        return jdbc.update("DELETE FROM todos WHERE id = ?", id);
    }

    public long count() {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM todos", Long.class);
        return count == null ? 0L : count;
    }
}
