package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Iterator;

/**
 * P3b 知识库问答的**公开代理面** {@code POST /api/v1/agent/knowledge/ask}。
 *
 * <p>浏览器只认 A：端点走既有 {@code ApiTokenFilter}（{@code /api/v1/**} 默认 Bearer，
 * 本卡**不加任何豁免**），身份只从 {@link UserContext} 取；请求体只认 {@code question}
 * （出现 {@code user_id} 等其它键 → 400），随后交给 {@link AgentProxyClient} 转发 B 的
 * {@code POST /api/v1/knowledge/ask}，响应按 {@link AgentKnowledgeView} 白名单重建。
 *
 * <p>与 Agent 会话的差异（也是不塞进 {@link AgentSessionController} 的原因）：
 * 同步一次问答、不建会话、不写回、不调 candidates/todos、不占会话并发闸；
 * 返回 {@code {answer, sources[], stats}}，固定 {@code Cache-Control: no-store}。
 */
@RestController
@RequestMapping("/api/v1/agent/knowledge")
public class AgentKnowledgeController {

    private static final Logger log = LoggerFactory.getLogger(AgentKnowledgeController.class);

    /** 请求体上限（与 Agent 页一致：POST ≤8KB）。 */
    static final long MAX_BODY_BYTES = 8192L;

    private final AgentKnowledgeProxyClient proxy;

    public AgentKnowledgeController(AgentKnowledgeProxyClient proxy) {
        this.proxy = proxy;
    }

    @PostMapping("/ask")
    public ResponseEntity<?> ask(@RequestBody(required = false) JsonNode body,
                                 HttpServletRequest request) {
        long userId = UserContext.current();
        ensureBodySize(request);
        String question = validate(body);
        AgentKnowledgeView view = proxy.askKnowledge(userId, question);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(view);
    }

    /**
     * 请求体白名单：只认 {@code question}（字符串、去空白后 1..500 字符）。
     * 出现其它键（含 {@code user_id}）→ 400；具体原因只进日志（截断，不反射全文）。
     */
    private String validate(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalid("请求体缺失或不是 JSON 对象");
        }
        Iterator<String> names = body.fieldNames();
        while (names.hasNext()) {
            String key = names.next();
            if (!AgentKnowledgeContract.INPUT_KEYS.contains(key)) {
                throw invalid("不支持的输入字段：" + abbreviate(key));
            }
        }
        JsonNode questionNode = body.get("question");
        if (questionNode == null || !questionNode.isTextual()) {
            throw invalid("question 缺失");
        }
        String question = questionNode.asText().trim();
        if (question.isEmpty()) {
            throw invalid("question 不能为空");
        }
        if (question.length() > AgentKnowledgeContract.MAX_QUESTION_CHARS) {
            throw invalid("question 超过 " + AgentKnowledgeContract.MAX_QUESTION_CHARS + " 字符");
        }
        return question;
    }

    /** 超过 8KB 直接 400（容器自身 maxPostSize 仍是更外层的兜底）。 */
    private void ensureBodySize(HttpServletRequest request) {
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            throw invalid("请求体超过 8KB 上限");
        }
    }

    private ApiException invalid(String reason) {
        log.info("agent knowledge 请求不合法：{}", reason);
        return new ApiException(400, AgentKnowledgeContract.CODE_INVALID_PARAM,
                AgentKnowledgeContract.MSG_INVALID_PARAM);
    }

    private static String abbreviate(String value) {
        String text = value == null ? "" : value;
        return text.length() <= 40 ? text : text.substring(0, 40);
    }
}