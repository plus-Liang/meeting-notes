package com.meetingnotes.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.meetingnotes.common.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * P6-WRITEBACK：把一张汇总卡里**用户勾选**的行动项追加到目标任务的待办末尾。
 *
 * <p>这是**第三条写回路径**（P5-C6 的 {@code /tasks/{id}/agent-todos} 与
 * {@code /internal/agent/todos} 一个字不动）；幂等/不覆盖语义只在本类实现一份：
 * <ul>
 *   <li>只 append：原有 todos 原样保留（含老数据缺字段的元素），新元素追加在末尾；</li>
 *   <li>去重：同 what+who+when（归一化后）已存在 → skipped，不重复追加；</li>
 *   <li>新元素只落白名单：{@code action/owner/deadline/done/source/confirmation/
 *       source_task_id/evidence}；{@code source = "agent_card:<card_id>"}、
 *       {@code confirmation = "pending"}；</li>
 *   <li>乐观锁：{@code expected_updated_at} 与 task.updated_at 不一致 → 409，不写；</li>
 *   <li>本类不依赖 {@link AgentProxyClient}：不调 B、不耗 Agent 额度、不新建任务。</li>
 * </ul>
 *
 * <p>并发：先 {@code task ... FOR UPDATE} 再 {@code task_result ... FOR UPDATE}，
 * 两条写回路径拿同一把行锁，append 不会互相覆盖。
 */
@Component
public class AgentSummaryWritebackService {

    private static final Logger log = LoggerFactory.getLogger(AgentSummaryWritebackService.class);

    /** what+who+when 去重键的分隔符（不可见控制符，正常文本不会出现）。 */
    private static final String KEY_SEPARATOR = "\u0001";

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public AgentSummaryWritebackService(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** 解析后的写回请求（controller 已做请求体大小闸；这里只做字段校验）。 */
    record Request(long taskId, List<String> actionIds, String expectedUpdatedAt) {
    }

    /**
     * 写回结果（对外视图，Jackson 全局 snake_case）：
     * {@code card_id/task_id/added/skipped/total}。
     */
    public record Result(long cardId, long taskId, int added, int skipped, int total) {
    }

    private record Target(String status, OffsetDateTime updatedAt) {
    }

    /** 追加统计（测试直接断言；{@code json} 是要写回的完整数组文本）。 */
    record AppendResult(String json, int added, int skipped, int total) {
    }

    /**
     * 执行写回（事务内：锁任务 → DONE 校验 → 版本校验 → 锁结果行 → append → 写回）。
     *
     * @param userId 当前登录用户（只从 UserContext 取，不信任请求体）
     * @param card   已通过归属/软删校验的卡（controller 用 {@link AgentSummaryCardStore#find} 读）
     * @param body   请求体（白名单校验在这里）
     * @return added/skipped/total
     * @throws ApiException 400 参数不合法；404 任务不存在/非本人；409 非 DONE/版本冲突/结果异常
     */
    @Transactional
    public Result write(long userId, AgentSummaryCardView card, JsonNode body) {
        Request request = parseRequest(body);
        Map<String, AgentSessionView.ActionItem> itemsById = itemsById(card);
        List<AgentSessionView.ActionItem> selected = new ArrayList<>(request.actionIds().size());
        for (String id : request.actionIds()) {
            AgentSessionView.ActionItem item = itemsById.get(id);
            if (item == null) {
                throw invalid("行动项不属于这张汇总卡");
            }
            selected.add(item);
        }

        Target target = lockTarget(userId, request.taskId());
        if (!"DONE".equals(target.status())) {
            log.info("写回被拒：user={} card={} task={} 状态={}（只允许 DONE）",
                    userId, card.id(), request.taskId(), target.status());
            throw new ApiException(409, AgentSummaryWritebackContract.CODE_TASK_NOT_DONE,
                    AgentSummaryWritebackContract.MSG_TASK_NOT_DONE);
        }
        if (request.expectedUpdatedAt() != null) {
            OffsetDateTime expected = parseTimestamp(request.expectedUpdatedAt());
            if (target.updatedAt() == null || !sameInstant(expected, target.updatedAt())) {
                log.info("写回被拒：user={} card={} task={} 版本冲突（expected={} actual={}）",
                        userId, card.id(), request.taskId(), request.expectedUpdatedAt(), target.updatedAt());
                throw new ApiException(409, AgentSummaryWritebackContract.CODE_VERSION_CONFLICT,
                        AgentSummaryWritebackContract.MSG_VERSION_CONFLICT);
            }
        }

        ArrayNode todos = lockTodos(request.taskId());
        AppendResult appended = appendAgentCardTodos(todos, selected, card.id(), mapper);
        jdbc.update("UPDATE task_result SET todos = ?::jsonb WHERE task_id = ?",
                appended.json(), request.taskId());
        log.info("汇总卡写回待办：user={} card={} task={} 勾选={} 追加={} 跳过={} 合计={}",
                userId, card.id(), request.taskId(), selected.size(),
                appended.added(), appended.skipped(), appended.total());
        return new Result(card.id(), request.taskId(), appended.added(), appended.skipped(), appended.total());
    }

    /* ---------------- 请求体白名单 ---------------- */

    /**
     * 校验顺序（写死）：
     * ① 非对象 / 未知键 → 400；
     * ② task_id 必须是正整数；
     * ③ action_ids 必须是非空数组（未勾选 → 400 固定文案），元素文本/整数、去空白、去重、上限 50；
     * ④ expected_updated_at 可缺省；给了就必须是带时区的 ISO-8601（解析失败 → 400）。
     */
    Request parseRequest(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalid("请求体缺失或不是 JSON 对象");
        }
        Iterator<String> names = body.fieldNames();
        while (names.hasNext()) {
            String key = names.next();
            if (!AgentSummaryWritebackContract.INPUT_KEYS.contains(key)) {
                throw invalid("不支持的输入字段：" + abbreviate(key));
            }
        }

        JsonNode taskNode = body.get("task_id");
        if (taskNode == null || !taskNode.isIntegralNumber() || !taskNode.canConvertToLong()
                || taskNode.asLong() <= 0) {
            throw invalid("task_id 必须是正整数");
        }
        long taskId = taskNode.asLong();

        List<String> actionIds = parseActionIds(body.get("action_ids"));

        JsonNode expectedNode = body.get("expected_updated_at");
        String expected = null;
        if (expectedNode != null && !expectedNode.isNull()) {
            if (!expectedNode.isTextual() || expectedNode.asText().trim().isEmpty()) {
                throw invalid("expected_updated_at 必须是字符串");
            }
            expected = expectedNode.asText().trim();
            if (expected.length() > AgentSummaryWritebackContract.MAX_TIMESTAMP_CHARS) {
                throw invalid("expected_updated_at 过长");
            }
            parseTimestamp(expected); // 形状不对尽早 400（不把野串留到比较阶段）
        }
        return new Request(taskId, actionIds, expected);
    }

    private List<String> parseActionIds(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            throw new ApiException(400, AgentSummaryWritebackContract.CODE_NO_SELECTION,
                    AgentSummaryWritebackContract.MSG_NO_SELECTION);
        }
        if (node.size() > AgentSummaryWritebackContract.MAX_ACTION_IDS) {
            throw invalid("单次最多写回 " + AgentSummaryWritebackContract.MAX_ACTION_IDS + " 条行动项");
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (JsonNode value : node) {
            String id;
            if (value != null && value.isTextual()) {
                id = value.asText().trim();
            } else if (value != null && value.isIntegralNumber() && value.canConvertToLong()) {
                id = value.asText();
            } else {
                throw invalid("action_ids 只能包含字符串或整数 id");
            }
            if (id.isEmpty()) {
                throw invalid("action_ids 不能包含空值");
            }
            if (id.length() > AgentSummaryWritebackContract.MAX_ACTION_ID_CHARS) {
                throw invalid("action_ids 单项过长");
            }
            unique.add(id);
        }
        return List.copyOf(unique);
    }

    /* ---------------- 卡内行动项 / 目标行 ---------------- */

    /** 卡内可写回的行动项：只收有非空 id 的元素（老卡缺 id 的条目不能被选中）。 */
    static Map<String, AgentSessionView.ActionItem> itemsById(AgentSummaryCardView card) {
        Map<String, AgentSessionView.ActionItem> out = new LinkedHashMap<>();
        if (card == null || card.actionItems() == null) {
            return out;
        }
        for (AgentSessionView.ActionItem item : card.actionItems()) {
            if (item == null || item.id() == null) {
                continue;
            }
            String id = item.id().trim();
            if (!id.isEmpty()) {
                out.putIfAbsent(id, item);
            }
        }
        return out;
    }

    private Target lockTarget(long userId, long taskId) {
        List<Target> rows = jdbc.query(
                "SELECT status, updated_at FROM task "
                        + "WHERE id = ? AND user_id = ? AND deleted_at IS NULL FOR UPDATE",
                (rs, rowNum) -> new Target(rs.getString("status"),
                        rs.getObject("updated_at", OffsetDateTime.class)),
                taskId, userId);
        if (rows.isEmpty()) {
            throw new ApiException(404, AgentSummaryWritebackContract.CODE_TASK_NOT_FOUND,
                    AgentSummaryWritebackContract.MSG_TASK_NOT_FOUND);
        }
        return rows.get(0);
    }

    private ArrayNode lockTodos(long taskId) {
        List<String> rows = jdbc.query("SELECT todos FROM task_result WHERE task_id = ? FOR UPDATE",
                (rs, rowNum) -> rs.getString("todos"), taskId);
        if (rows.isEmpty()) {
            throw new ApiException(409, AgentSummaryWritebackContract.CODE_RESULT_MISSING,
                    AgentSummaryWritebackContract.MSG_RESULT_MISSING);
        }
        return parseTodos(rows.get(0));
    }

    /**
     * todos 列 → 可修改数组：null/空 = 新数组；JSON 非数组 → 409（绝不静默覆盖坏数据）。
     * H2 单测里 {@code ?::jsonb} 会落成 JSON 字符串包装，这里多解一层（生产恒为数组）。
     */
    ArrayNode parseTodos(String raw) {
        if (raw == null || raw.isBlank()) {
            return mapper.createArrayNode();
        }
        JsonNode node;
        try {
            node = mapper.readTree(raw);
        } catch (JsonProcessingException e) {
            throw new ApiException(409, AgentSummaryWritebackContract.CODE_RESULT_INVALID,
                    AgentSummaryWritebackContract.MSG_RESULT_INVALID);
        }
        if (node != null && node.isTextual()) {
            try {
                node = mapper.readTree(node.asText());
            } catch (JsonProcessingException e) {
                throw new ApiException(409, AgentSummaryWritebackContract.CODE_RESULT_INVALID,
                        AgentSummaryWritebackContract.MSG_RESULT_INVALID);
            }
        }
        if (node == null || !node.isArray()) {
            throw new ApiException(409, AgentSummaryWritebackContract.CODE_RESULT_INVALID,
                    AgentSummaryWritebackContract.MSG_RESULT_INVALID);
        }
        return (ArrayNode) node.deepCopy();
    }

    /* ---------------- 只追加 + 去重 ---------------- */

    /**
     * 只追加：已有 todos 原样保留；选中项按 what+who+when 去重（已存在 → skipped）；
     * 新项写 {@code action/owner/deadline/done/source/confirmation/source_task_id/evidence}。
     *
     * @param todos    目标任务的待办数组（会被修改）
     * @param selected 用户勾选的卡内行动项（顺序 = 请求顺序）
     * @param cardId   汇总卡 id（写入 source）
     * @param mapper   ObjectMapper（建 ObjectNode）
     */
    static AppendResult appendAgentCardTodos(ArrayNode todos, List<AgentSessionView.ActionItem> selected,
                                             long cardId, ObjectMapper mapper) {
        Set<String> existingKeys = new LinkedHashSet<>();
        for (JsonNode todo : todos) {
            if (todo != null && todo.isObject()) {
                existingKeys.add(dedupKey(
                        textOrEmpty(todo, "action"), textOrEmpty(todo, "owner"),
                        textOrEmpty(todo, "deadline")));
            }
        }
        int added = 0;
        int skipped = 0;
        for (AgentSessionView.ActionItem item : selected) {
            String what = trimToNull(item.what());
            if (what == null) {
                skipped++; // 卡内空 what（模型产物异常）不写空待办
                continue;
            }
            String who = trimToNull(item.who());
            String when = trimToNull(item.when());
            String key = dedupKey(what, who, when);
            if (!existingKeys.add(key)) {
                skipped++;
                continue;
            }
            ObjectNode todo = mapper.createObjectNode();
            todo.put("action", what);
            putNullable(todo, "owner", who);
            putNullable(todo, "deadline", when);
            todo.put("done", false);
            todo.put("source", AgentSummaryWritebackContract.SOURCE_PREFIX + cardId);
            todo.put("confirmation", AgentSummaryWritebackContract.CONFIRMATION_PENDING);
            String sourceTaskId = trimToNull(item.sourceTaskId());
            if (sourceTaskId != null) {
                todo.put("source_task_id", clip(sourceTaskId, 128));
            } else {
                todo.putNull("source_task_id");
            }
            String evidence = trimToNull(item.evidence());
            if (evidence != null) {
                todo.put("evidence", clip(evidence, 1000));
            }
            todos.add(todo);
            added++;
        }
        return new AppendResult(todos.toString(), added, skipped, todos.size());
    }

    /** 去重键：trim 后比较；null 与空串等价（老数据的 null 字段不会把重复项放进来）。 */
    static String dedupKey(String what, String who, String when) {
        return normalize(what) + KEY_SEPARATOR + normalize(who) + KEY_SEPARATOR + normalize(when);
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim();
    }

    /* ---------------- 时间 ---------------- */

    /** ISO-8601 带时区（前端直接回传列表里的 {@code updated_at}，形如 {@code ...Z}）。 */
    static OffsetDateTime parseTimestamp(String text) {
        String value = text == null ? "" : text.trim();
        try {
            return OffsetDateTime.parse(value);
        } catch (DateTimeParseException e) {
            throw invalid("expected_updated_at 不是合法时间");
        }
    }

    private static boolean sameInstant(OffsetDateTime a, OffsetDateTime b) {
        return a.toInstant().equals(b.toInstant());
    }

    /* ---------------- 工具 ---------------- */

    private static String textOrEmpty(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : "";
    }

    private static void putNullable(ObjectNode node, String field, String value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value);
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String text = value.trim();
        return text.isEmpty() ? null : text;
    }

    private static String clip(String value, int limit) {
        return value.length() <= limit ? value : value.substring(0, limit);
    }

    private static String abbreviate(String value) {
        String text = value == null ? "" : value;
        return text.length() <= 40 ? text : text.substring(0, 40);
    }

    private static ApiException invalid(String reason) {
        log.info("汇总卡写回请求不合法：{}", reason);
        return new ApiException(400, AgentSummaryCardContract.CODE_INVALID_PARAM,
                AgentSummaryCardContract.MSG_INVALID_PARAM);
    }
}