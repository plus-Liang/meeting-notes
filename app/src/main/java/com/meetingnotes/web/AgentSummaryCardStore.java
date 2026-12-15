package com.meetingnotes.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;

import java.sql.PreparedStatement;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;

/**
 * P2b：汇总卡的**唯一读写入口**（表 {@code agent_summary_card}，V30）。
 *
 * <p>隔离与软删写死在每条 SQL 里：读/删都带 {@code user_id}、带 {@code deleted_at IS NULL}；
 * 删只写 {@code deleted_at}，不物理删。jsonb 参数走 {@code ?::jsonb}（PostgreSQL 在服务端解析，
 * 与仓内既有纪律一致）；H2 单测用 {@code CREATE DOMAIN jsonb AS JSON} 执行同一段 SQL。
 *
 * <p>存进去的只有白名单（{@code summary/action_items/sources/notes}），元素结构复用
 * {@link AgentSessionView.ActionItem} / {@link AgentSessionView.Source}；写入前再把
 * {@code confirmation} 强制成 {@code pending}（即使调用方传了别的值，库里也不会出现 confirmed）。
 */
@Component
public class AgentSummaryCardStore {

    private static final Logger log = LoggerFactory.getLogger(AgentSummaryCardStore.class);

    static final String INSERT = "INSERT INTO agent_summary_card "
            + "(user_id, title, summary, action_items, sources, notes, content_md) "
            + "VALUES (?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?)";

    static final String SELECT_ONE = "SELECT id, title, summary, action_items, sources, notes, "
            + "created_at, updated_at FROM agent_summary_card "
            + "WHERE id = ? AND user_id = ? AND deleted_at IS NULL";

    /* 列表也读 action_items：单材料产物没有 sources 时，来源材料 id 要从行动项的
     * source_task_id 兜底，保证列表与详情的 source_task_ids 同口径（只多一列，不算大）。 */
    static final String SELECT_LIST = "SELECT id, title, summary, sources, action_items, created_at "
            + "FROM agent_summary_card WHERE user_id = ? AND deleted_at IS NULL "
            + "ORDER BY created_at DESC, id DESC LIMIT ?";

    static final String SOFT_DELETE = "UPDATE agent_summary_card SET deleted_at = now(), updated_at = now() "
            + "WHERE id = ? AND user_id = ? AND deleted_at IS NULL";

    /** 待落库的快照（controller 已校验/归一化；store 不再信任外部输入）。 */
    public record Draft(long userId, String title, String summary,
                        List<AgentSessionView.ActionItem> actionItems,
                        List<AgentSessionView.Source> sources,
                        List<String> notes) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public AgentSummaryCardStore(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /**
     * 新建一张卡并返回详情视图（含 id/created_at/updated_at）。
     *
     * @throws IllegalStateException INSERT 未返回主键（数据库异常，不是业务拒绝）
     */
    public AgentSummaryCardView create(Draft draft) {
        List<AgentSessionView.ActionItem> items = pendingOnly(draft.actionItems());
        List<AgentSessionView.Source> sources = draft.sources() == null ? List.of() : draft.sources();
        List<String> notes = draft.notes() == null ? List.of() : draft.notes();
        String title = draft.title();
        String summary = draft.summary() == null ? "" : draft.summary();
        String contentMd = markdown(title, summary, items, sources, notes);

        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            /* 显式只取 id：H2/PgJDBC 的 RETURN_GENERATED_KEYS 都可能把带默认值的列全回传，
             * GeneratedKeyHolder.getKey() 在多列时直接抛异常（H2 实测回传 ID/CREATED_AT/UPDATED_AT）。 */
            PreparedStatement statement = connection.prepareStatement(INSERT, new String[]{"id"});
            statement.setLong(1, draft.userId());
            statement.setString(2, title);
            statement.setString(3, summary);
            statement.setString(4, json(items));
            statement.setString(5, json(sources));
            statement.setString(6, json(notes));
            statement.setString(7, contentMd);
            return statement;
        }, keys);
        Number key = keys.getKey();
        if (key == null) {
            throw new IllegalStateException("agent_summary_card INSERT 未返回主键");
        }
        return find(draft.userId(), key.longValue()).orElseThrow(
                () -> new IllegalStateException("agent_summary_card 刚写入却读不到 id=" + key));
    }

    /** 列表：本人、未软删、创建时间倒序；summary 截断到一两行（详情给全文）。 */
    public AgentSummaryCardView.Page list(long userId, int limit) {
        List<AgentSummaryCardView.Item> items = jdbc.query(SELECT_LIST, (rs, rowNum) -> {
            List<AgentSessionView.Source> sources = parseList(rs.getString("sources"),
                    AgentSessionView.Source.class);
            List<AgentSessionView.ActionItem> actionItems = parseList(rs.getString("action_items"),
                    AgentSessionView.ActionItem.class);
            return new AgentSummaryCardView.Item(
                    rs.getLong("id"),
                    rs.getString("title"),
                    listSummary(rs.getString("summary")),
                    sourceTaskIds(sources, actionItems),
                    rs.getObject("created_at", OffsetDateTime.class));
        }, userId, limit);
        return new AgentSummaryCardView.Page(List.copyOf(items));
    }

    /** 详情：不存在 / 非本人 / 已软删 → 空（controller 统一转 404，不泄露存在性）。 */
    public Optional<AgentSummaryCardView> find(long userId, long id) {
        List<AgentSummaryCardView> rows = jdbc.query(SELECT_ONE, (rs, rowNum) -> {
            List<AgentSessionView.ActionItem> items = parseList(rs.getString("action_items"),
                    AgentSessionView.ActionItem.class);
            List<AgentSessionView.Source> sources = parseList(rs.getString("sources"),
                    AgentSessionView.Source.class);
            List<String> notes = parseNotes(rs.getString("notes"));
            return new AgentSummaryCardView(
                    rs.getLong("id"),
                    rs.getString("title"),
                    rs.getString("summary"),
                    items,
                    sources,
                    notes,
                    sourceTaskIds(sources, items),
                    rs.getObject("created_at", OffsetDateTime.class),
                    rs.getObject("updated_at", OffsetDateTime.class));
        }, id, userId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** 软删：true = 本次真的删了；false = 不存在 / 非本人 / 已删。 */
    public boolean softDelete(long userId, long id) {
        return jdbc.update(SOFT_DELETE, id, userId) > 0;
    }

    /* ---------------- 序列化 / 反序列化（白名单结构） ---------------- */

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            log.warn("汇总卡 JSON 序列化失败（{}），按空数组落库", e.getClass().getSimpleName());
            return "[]";
        }
    }

    private <T> List<T> parseList(String raw, Class<T> type) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = unwrapStringNode(mapper.readTree(raw));
            if (node == null || !node.isArray()) {
                return List.of();
            }
            List<T> out = new ArrayList<>(node.size());
            for (JsonNode item : node) {
                if (item != null && item.isObject()) {
                    try {
                        out.add(mapper.treeToValue(item, type));
                    } catch (JsonProcessingException e) {
                        log.warn("汇总卡元素解析失败（{}），跳过该条", e.getClass().getSimpleName());
                    }
                }
            }
            return List.copyOf(out);
        } catch (JsonProcessingException e) {
            log.warn("汇总卡 JSON 解析失败（{}），按空数组处理", e.getClass().getSimpleName());
            return List.of();
        }
    }

    /**
     * H2 单测里 {@code ?::jsonb} 参数会落成 JSON **字符串**（真 PostgreSQL 落成数组本身），
     * 读回是带引号的 JSON 文本；这里多解一层字符串包装，让同一段读 SQL 在两种库上语义一致。
     * 生产数据恒为数组（写入方只有本类），解一层后不是数组就按空处理。
     */
    private JsonNode unwrapStringNode(JsonNode node) {
        if (node == null || !node.isTextual()) {
            return node;
        }
        try {
            return mapper.readTree(node.asText());
        } catch (JsonProcessingException e) {
            return node;
        }
    }

    private List<String> parseNotes(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = unwrapStringNode(mapper.readTree(raw));
            if (node == null || !node.isArray()) {
                return List.of();
            }
            List<String> notes = new ArrayList<>();
            for (JsonNode item : node) {
                if (item != null && item.isTextual() && !item.asText().isBlank()) {
                    notes.add(AgentSummaryCardContract.clip(item.asText(),
                            AgentSummaryCardContract.MAX_NOTE_CHARS));
                }
            }
            return List.copyOf(notes);
        } catch (JsonProcessingException e) {
            log.warn("汇总卡 notes 解析失败（{}），按空数组处理", e.getClass().getSimpleName());
            return List.of();
        }
    }

    /** 白名单结构里唯一允许「改」的字段：confirmation 恒为 pending（不自动确认）。 */
    static List<AgentSessionView.ActionItem> pendingOnly(List<AgentSessionView.ActionItem> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        List<AgentSessionView.ActionItem> out = new ArrayList<>(items.size());
        for (AgentSessionView.ActionItem item : items) {
            if (item == null) {
                continue;
            }
            out.add(new AgentSessionView.ActionItem(
                    item.id(), item.who(), item.what(), item.when(),
                    item.sourceTurn(), item.sourceTaskId(), item.confidence(),
                    item.evidence(), item.timePosition(), item.ownerStatus(),
                    item.priority(), item.dependency(), item.risk(),
                    AgentSessionContract.ACTION_CONFIRMATION_PENDING));
        }
        return List.copyOf(out);
    }

    /**
     * 来源材料 id（列表/详情都要）：先取 sources[].task_id，再用 action_items[].source_task_id 兜底
     * （单材料产物可能没有 sources），去重保序、只收正整数。
     */
    static List<Long> sourceTaskIds(List<AgentSessionView.Source> sources,
                                    List<AgentSessionView.ActionItem> items) {
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        if (sources != null) {
            for (AgentSessionView.Source source : sources) {
                if (source != null && source.taskId() != null && source.taskId() > 0) {
                    ids.add(source.taskId());
                }
            }
        }
        if (items != null) {
            for (AgentSessionView.ActionItem item : items) {
                if (item == null || item.sourceTaskId() == null) {
                    continue;
                }
                String text = item.sourceTaskId().trim();
                if (text.matches("\\d{1,18}")) {
                    long value = Long.parseLong(text);
                    if (value > 0) {
                        ids.add(value);
                    }
                }
            }
        }
        return List.copyOf(ids);
    }

    /** 列表摘要截断（口径同回答历史：上限 120，截断时末位是 …）。 */
    static String listSummary(String summary) {
        if (summary == null) {
            return "";
        }
        int limit = AgentSummaryCardContract.LIST_SUMMARY_CHARS;
        return summary.length() <= limit ? summary : summary.substring(0, limit - 1) + "…";
    }

    /* ---------------- content_md：只由白名单字段确定性生成 ---------------- */

    static String markdown(String title, String summary,
                           List<AgentSessionView.ActionItem> items,
                           List<AgentSessionView.Source> sources,
                           List<String> notes) {
        StringBuilder out = new StringBuilder();
        out.append("# ").append(title).append("\n\n");
        if (summary != null && !summary.isBlank()) {
            out.append("## 摘要\n\n").append(summary.trim()).append("\n\n");
        }
        int written = 0;
        if (items != null && !items.isEmpty()) {
            StringBuilder body = new StringBuilder();
            for (AgentSessionView.ActionItem item : items) {
                if (item == null || text(item.what()).isEmpty()) {
                    continue;
                }
                written++;
                body.append(written).append(". ").append(text(item.what())).append('\n');
                body.append("   - 负责人：").append(owner(item)).append('\n');
                String when = text(item.when());
                if (!when.isEmpty()) {
                    body.append("   - 截止：").append(when).append('\n');
                }
                String evidence = text(item.evidence());
                if (!evidence.isEmpty()) {
                    body.append("   - 证据：").append(evidence).append('\n');
                }
                body.append("   - 来源：").append(itemSource(item)).append('\n');
            }
            if (written > 0) {
                out.append("## 行动项\n\n").append(body).append('\n');
            }
        }
        if (notes != null && !notes.isEmpty()) {
            out.append("## 备注\n\n");
            for (String note : notes) {
                if (note != null && !note.isBlank()) {
                    out.append("- ").append(note.trim()).append('\n');
                }
            }
            out.append('\n');
        }
        if (sources != null && !sources.isEmpty()) {
            out.append("## 来源\n\n");
            for (AgentSessionView.Source source : sources) {
                if (source == null || source.taskId() == null || source.taskId() <= 0) {
                    continue;
                }
                out.append("- 材料 #").append(source.taskId());
                if (source.turn() != null && source.turn() > 0) {
                    out.append(" · 第 ").append(source.turn()).append(" 段");
                }
                if (source.quote() != null && !source.quote().isBlank()) {
                    out.append(" — “").append(source.quote().trim()).append("”");
                }
                out.append('\n');
            }
            out.append('\n');
        }
        return out.toString().trim() + "\n";
    }

    private static String owner(AgentSessionView.ActionItem item) {
        String who = text(item.who());
        if (who.isEmpty() || "unconfirmed".equals(item.ownerStatus())) {
            return "待确认";
        }
        return "ai_suggested".equals(item.ownerStatus()) ? who + "（AI 建议）" : who;
    }

    private static String itemSource(AgentSessionView.ActionItem item) {
        String text = text(item.sourceTaskId());
        String line;
        if (text.matches("\\d{1,18}")) {
            line = "材料 #" + text;
        } else if (!text.isEmpty()) {
            line = "材料 " + text;
        } else {
            return "—";
        }
        if (item.sourceTurn() != null && item.sourceTurn() > 0) {
            line += " · 第 " + item.sourceTurn() + " 段";
        }
        return line;
    }

    private static String text(String value) {
        return value == null ? "" : value.trim();
    }
}