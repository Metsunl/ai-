package com.team.briefing.web;

import com.team.briefing.domain.Todo;
import com.team.briefing.domain.TodoDeleted;
import com.team.briefing.service.TodoService;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/todos")
public class TodoController {

    private final TodoService todoService;

    public TodoController(TodoService todoService) {
        this.todoService = todoService;
    }

    @GetMapping
    public ApiEnvelope<List<Todo>> list() {
        return ApiEnvelope.ok(todoService.list());
    }

    @PostMapping
    public ResponseEntity<ApiEnvelope<Todo>> create(@RequestBody JsonNode body) {
        Todo created = todoService.create(body);
        return ResponseEntity.status(HttpStatus.CREATED)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiEnvelope.ok(created));
    }

    @PatchMapping("/{id}")
    public ApiEnvelope<Todo> patch(@PathVariable("id") String rawId, @RequestBody JsonNode body) {
        long id = Ids.parsePositiveId(rawId);
        return ApiEnvelope.ok(todoService.patch(id, body));
    }

    @DeleteMapping("/{id}")
    public ApiEnvelope<TodoDeleted> delete(@PathVariable("id") String rawId) {
        long id = Ids.parsePositiveId(rawId);
        return ApiEnvelope.ok(todoService.delete(id));
    }
}
