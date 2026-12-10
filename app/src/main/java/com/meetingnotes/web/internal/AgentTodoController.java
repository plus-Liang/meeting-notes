package com.meetingnotes.web.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.meetingnotes.common.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * P5-C6：B 候选行动项的**存储 + 人工确认写回**（internal 与公开端点共用同一实现）。
 *
 * <p>两层端点：浏览器拿不到 {@code X-Agent-Token}，所以公开面是
 * {@code POST /api/v1/tasks/{id}/agent-todos}（登录用户 token，校验归属）；B 走
 * {@code POST /api/v1/internal/agent/candidates}（存候选）与
 * {@code POST /api/v1/internal/agent/todos}（服务间幂等写回）。两条写回路径都调用
 * {@link #writeSelected}，幂等/不覆盖语义只有一份。
 *
 * <p>边界（写死）：候选只存契约字段，无 source 的条目丢弃并 WARN（零编造）；
 * 写回**只追加**到 {@code task_result.todos}，按 {@code agent_item_id} 幂等，
 * 绝不删除/覆盖用户原有待办；读写都先校验 task 归属 + 未软删（404 不泄露存在性）。
 */
@Component
public class AgentTodoController {

    /** 单次候选条数上限（items ≤ 50）。 */
    static final int MAX_ITEMS = 50;
    /** 单次勾选条数上限。 */
    static final int MAX_SELECTED = 50;
    static final int MAX_SESSION_CHARS = 128;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public AgentTodoController(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** 候选存储结果：{@code stored} = 该任务当前累计候选条数（重复投递不增长）。 */
    public record StoreCandidatesResult(int stored) {
    }

    /** 写回结果：{@code written} 新追加条数；{@code skipped} 已存在/无效条目数。 */
    public record WriteTodosResult(int written, int skipped) {
    }

    private record ResultRow(String agentCandidates, String todos) {
    }

    private record ParsedCandidates(long userId, long taskId, String sessionId, JsonNode items) {
    }

    record AppendResult(String json, int written, int skipped, int total) {
    }

    @Transactional
    public StoreCandidatesResult storeCandidates(long headerUserId, JsonNode body) {
        ParsedCandidates parsed = parseCandidates(headerUserId, body);
        ResultRow row = requireResultRow(parsed.taskId(), headerUserId);
        List<com.fasterxml.jackson.databind.node.ObjectNode> items =
                AgentCandidateSupport.sanitizeItems(parsed.items());
        AgentCandidateSupport.MergeResult merged = AgentCandidateSupport.mergeCandidates(
                parseOrNull(row.agentCandidates()), parsed.sessionId(), items, mapper);
        jdbc.update("UPDATE task_result SET agent_candidates = ?::jsonb WHERE task_id = ?",
                merged.json(), parsed.taskId());
        return new StoreCandidatesResult(merged.stored());
    }

    @Transactional
    public WriteTodosResult writeTodosInternal(long headerUserId, JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalid("请求体必须是 JSON 对象");
        }
        long bodyUserId = requirePositiveLong(body, "user_id");
        if (bodyUserId != headerUserId) {
            throw invalid("user_id 必须与 X-User-Id 一致");
        }
        long taskId = requirePositiveLong(body, "task_id");
        return writeSelected(taskId, headerUserId, readStringList(body.get("agent_item_ids")));
    }

    /** 人工勾选后写回：只追加、按 agent_item_id 幂等、不覆盖用户已有待办。 */
    @Transactional
    public WriteTodosResult writeSelected(long taskId, long userId, List<String> agentItemIds) {
        List<String> selected = normalizeSelection(agentItemIds);
        ResultRow row = requireResultRow(taskId, userId);
        Map<String, JsonNode> candidates =
                AgentCandidateSupport.candidatesById(parseOrNull(row.agentCandidates()));
        if (candidates.isEmpty()) {
            throw invalid("该任务没有候选行动项");
        }
        AppendResult appended = appendAgentTodos(parseOrNull(row.todos()), candidates, selected, mapper);
        jdbc.update("UPDATE task_result SET todos = ?::jsonb WHERE task_id = ?", appended.json(), taskId);
        return new WriteTodosResult(appended.written(), appended.skipped());
    }

    private ParsedCandidates parseCandidates(long headerUserId, JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalid("请求体必须是 JSON 对象");
        }
        long bodyUserId = requirePositiveLong(body, "user_id");
        if (bodyUserId != headerUserId) {
            throw invalid("user_id 必须与 X-User-Id 一致");
        }
        long taskId = requirePositiveLong(body, "task_id");
        String sessionId = requireText(body, "session_id", MAX_SESSION_CHARS);
        JsonNode items = body.get("items");
        if (items == null || !items.isArray()) {
            throw invalid("items 必须是数组");
        }
        if (items.size() > MAX_ITEMS) {
            throw invalid("单次最多 " + MAX_ITEMS + " 条候选行动项");
        }
        return new ParsedCandidates(bodyUserId, taskId, sessionId, items);
    }

    private static long requirePositiveLong(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || !node.isIntegralNumber() || node.asLong() <= 0) {
            throw invalid(field + " 必须是正整数");
        }
        return node.asLong();
    }

    private static String requireText(JsonNode body, String field, int max) {
        JsonNode node = body.get(field);
        if (node == null || !node.isTextual()) {
            throw invalid(field + " 不能为空");
        }
        String value = node.asText().trim();
        if (value.isEmpty()) {
            throw invalid(field + " 不能为空");
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static List<String> readStringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            throw invalid("agent_item_ids 必须是数组");
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isTextual()) {
                throw invalid("agent_item_ids 只能包含字符串");
            }
            out.add(item.asText());
        }
        return out;
    }

    private ResultRow requireResultRow(long taskId, long userId) {
        List<Long> owned = jdbc.queryForList(
                "SELECT id FROM task WHERE id = ? AND user_id = ? AND deleted_at IS NULL",
                Long.class, taskId, userId);
        if (owned.isEmpty()) {
            throw new ApiException(404, "TASK_NOT_FOUND", "任务 " + taskId + " 不存在");
        }
        List<ResultRow> rows = jdbc.query(
                "SELECT agent_candidates, todos FROM task_result WHERE task_id = ? FOR UPDATE",
                (rs, i) -> new ResultRow(rs.getString("agent_candidates"), rs.getString("todos")),
                taskId);
        if (rows.isEmpty()) {
            throw invalid("任务没有可写回的结果数据");
        }
        return rows.get(0);
    }

    private JsonNode parseOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return mapper.readTree(raw);
        } catch (Exception e) {
            return null; // 坏 JSON 按“没有候选/没有待办”降级，不炸接口
        }
    }

    /**
     * 只追加：已有 todos 原样保留；选中项按 agent_item_id 幂等（已存在 → skipped）；
     * 新增项写成 {action, owner, deadline, done:false, source:'agent', source_turn,
     * source_task_id, agent_item_id}。todos 非数组 → 400（不静默覆盖坏数据）。
     */
    static AppendResult appendAgentTodos(JsonNode existingTodos, Map<String, JsonNode> candidates,
                                        List<String> selected, ObjectMapper mapper) {
        ArrayNode todos;
        if (existingTodos == null || existingTodos.isNull()) {
            todos = mapper.createArrayNode();
        } else if (existingTodos.isArray()) {
            todos = (ArrayNode) existingTodos.deepCopy();
        } else {
            throw invalid("该任务的待办数据不是合法 JSON 数组");
        }
        Set<String> existingIds = new LinkedHashSet<>();
        for (JsonNode todo : todos) {
            String id = todo.path("agent_item_id").asText("");
            if (!id.isEmpty()) {
                existingIds.add(id);
            }
        }
        int written = 0;
        int skipped = 0;
        for (String id : selected) {
            if (existingIds.contains(id)) {
                skipped++;
                continue;
            }
            JsonNode candidate = candidates.get(id);
            if (candidate == null) {
                skipped++;
                continue;
            }
            ObjectNode todo = mapper.createObjectNode();
            todo.put("action", candidate.path("what").asText(""));
            putNullable(todo, "owner", textOrNull(candidate, "who"));
            putNullable(todo, "deadline", textOrNull(candidate, "when"));
            todo.put("done", false);
            todo.put("source", "agent");
            JsonNode sourceTurn = candidate.get("source_turn");
            if (sourceTurn == null || sourceTurn.isNull()) {
                todo.putNull("source_turn");
            } else {
                todo.set("source_turn", sourceTurn);
            }
            putNullable(todo, "source_task_id", textOrNull(candidate, "source_task_id"));
            todo.put("agent_item_id", id);
            todos.add(todo);
            existingIds.add(id);
            written++;
        }
        return new AppendResult(todos.toString(), written, skipped, todos.size());
    }

    /** 空选择 → 400；超过 50 条 / 空白 id → 400；重复 id 去重（保留首次出现顺序）。 */
    static List<String> normalizeSelection(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            throw invalid("agent_item_ids 不能为空");
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String item : raw) {
            String id = item == null ? null : item.trim();
            if (id == null || id.isEmpty()) {
                throw invalid("agent_item_ids 不能包含空值");
            }
            if (id.length() > AgentCandidateSupport.MAX_ID_CHARS) {
                throw invalid("agent_item_ids 单项不能超过 " + AgentCandidateSupport.MAX_ID_CHARS + " 字符");
            }
            unique.add(id);
        }
        if (unique.size() > MAX_SELECTED) {
            throw invalid("单次最多写回 " + MAX_SELECTED + " 条候选行动项");
        }
        return new ArrayList<>(unique);
    }

    private static void putNullable(ObjectNode node, String field, String value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value);
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || !value.isTextual()) {
            return null;
        }
        String text = value.asText();
        return text.isEmpty() ? null : text;
    }

    private static ApiException invalid(String message) {
        return new ApiException(400, "INVALID_PARAM", message);
    }
}