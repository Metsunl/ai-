package com.team.briefing.service;

import com.team.briefing.domain.Todo;
import com.team.briefing.domain.TodoDeleted;
import com.team.briefing.store.TodoRepository;
import com.team.briefing.web.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * Todo CRUD with strict request validation matching the contract request schemas:
 * unknown fields rejected, text trimmed and non-blank, due dates as valid YYYY-MM-DD,
 * and PATCH updating only the fields that are present.
 */
@Service
public class TodoService {

    private static final Set<String> CREATE_FIELDS = Set.of("text", "due_date");
    private static final Set<String> PATCH_FIELDS = Set.of("text", "done", "due_date");
    private static final Pattern DATE_PATTERN = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");

    private final TodoRepository repository;
    private final TimeService time;

    public TodoService(TodoRepository repository, TimeService time) {
        this.repository = repository;
        this.time = time;
    }

    public List<Todo> list() {
        return repository.findAll();
    }

    public Todo create(JsonNode body) {
        ObjectNode object = requireObject(body);
        rejectUnknownFields(object, CREATE_FIELDS);

        if (!object.has("text")) {
            throw ApiException.invalid("text 不能为空");
        }
        String text = requireNonBlankText(object.get("text"), "text");
        String dueDate = null;
        if (object.has("due_date")) {
            dueDate = parseNullableDate(object.get("due_date"), "due_date");
        }

        String now = time.format(time.now());
        long id = repository.insert(text, dueDate, now);
        return repository.findById(id)
                .orElseThrow(() -> new IllegalStateException("Created todo not found"));
    }

    public Todo patch(long id, JsonNode body) {
        ObjectNode object = requireObject(body);
        rejectUnknownFields(object, PATCH_FIELDS);
        if (object.size() == 0) {
            throw ApiException.invalid("至少需要提供一个待更新字段");
        }

        boolean hasText = object.has("text");
        boolean hasDone = object.has("done");
        boolean hasDueDate = object.has("due_date");

        String newText = null;
        Boolean newDone = null;
        String newDueDate = null;
        if (hasText) {
            newText = requireNonBlankText(object.get("text"), "text");
        }
        if (hasDone) {
            JsonNode doneNode = object.get("done");
            if (doneNode == null || !doneNode.isBoolean()) {
                throw ApiException.invalid("done 必须为布尔值");
            }
            newDone = doneNode.booleanValue();
        }
        if (hasDueDate) {
            newDueDate = parseNullableDate(object.get("due_date"), "due_date");
        }

        Todo existing = repository.findById(id).orElseThrow(ApiException::notFound);
        String text = hasText ? newText : existing.text();
        boolean done = hasDone ? newDone : existing.done();
        String dueDate = hasDueDate ? newDueDate : existing.dueDate();
        String updatedAt = time.format(time.now());
        repository.update(id, text, done, dueDate, updatedAt);
        return repository.findById(id)
                .orElseThrow(() -> new IllegalStateException("Updated todo not found"));
    }

    public TodoDeleted delete(long id) {
        if (repository.deleteById(id) == 0) {
            throw ApiException.notFound();
        }
        return new TodoDeleted(id, true);
    }

    private static ObjectNode requireObject(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw ApiException.invalid("请求体必须为 JSON 对象");
        }
        return (ObjectNode) body;
    }

    private static void rejectUnknownFields(ObjectNode object, Set<String> allowed) {
        Iterator<String> fieldNames = object.fieldNames();
        while (fieldNames.hasNext()) {
            String name = fieldNames.next();
            if (!allowed.contains(name)) {
                throw ApiException.invalid("请求包含未知字段：" + name);
            }
        }
    }

    private static String requireNonBlankText(JsonNode node, String field) {
        if (node == null || !node.isTextual()) {
            throw ApiException.invalid(field + " 必须为非空字符串");
        }
        String value = node.textValue().strip();
        if (value.isEmpty()) {
            throw ApiException.invalid(field + " 不能为空");
        }
        return value;
    }

    private static String parseNullableDate(JsonNode node, String field) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw ApiException.invalid(field + " 必须为 YYYY-MM-DD 日期或 null");
        }
        String value = node.textValue();
        if (!DATE_PATTERN.matcher(value).matches()) {
            throw ApiException.invalid(field + " 必须为 YYYY-MM-DD 日期");
        }
        try {
            LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw ApiException.invalid(field + " 不是有效日期");
        }
        return value;
    }
}
