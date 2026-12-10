package com.meetingnotes.web;

import com.meetingnotes.common.UserContext;
import com.meetingnotes.web.internal.AgentTodoController;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * P5-C6：公开面的「候选行动项 → 待办」写回。
 *
 * <p>为什么不在 {@code /internal/agent/todos} 上让浏览器直接调：浏览器拿不到
 * {@code X-Agent-Token}（只存在于 B 容器环境）；公开端点用登录用户 token，
 * 由 {@link ApiTokenFilter} 写入 {@link UserContext}，归属校验与 internal 端点共用
 * {@link AgentTodoController#writeSelected}（幂等/只追加语义只有一份）。
 *
 * <p>口径：
 * <ul>
 *   <li>登录用户本人；非本人/不存在/回收站 → 404 TASK_NOT_FOUND（不泄露存在性）；</li>
 *   <li>body {@code {agent_item_ids:[...]}}；空选择/无候选 → 400 INVALID_PARAM；</li>
 *   <li>幂等键 {@code agent_item_id}，重复提交不重复写；返回 {@code {written:n, skipped:n}}；</li>
 *   <li>只追加，绝不覆盖/删除用户原有 todos。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1")
public class TaskAgentTodoController {

    private final AgentTodoController agentTodoController;

    public TaskAgentTodoController(AgentTodoController agentTodoController) {
        this.agentTodoController = agentTodoController;
    }

    /** 公开写回请求体（字段 snake_case 由全局 Jackson 配置输出）。 */
    public record AgentTodoWriteRequest(List<String> agentItemIds) {
    }

    @PostMapping("/tasks/{id}/agent-todos")
    public AgentTodoController.WriteTodosResult write(
            @PathVariable("id") long id,
            @RequestBody(required = false) AgentTodoWriteRequest body) {
        return agentTodoController.writeSelected(
                id, UserContext.current(), body == null ? null : body.agentItemIds());
    }
}