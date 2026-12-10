package com.meetingnotes.web.internal;

import com.meetingnotes.usage.TokenEstimator;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;

import java.util.ArrayList;
import java.util.List;

/**
 * P5-C2：内部 LLM 代理的**无状态转换/计量工具**（消息映射、usage 解析、内容提取、模型名归一）。
 *
 * <p>抽出来只为两件事：① {@code AgentLlmController} 保持小文件（≤300 行闸）；
 * ② 这些纯函数可以单独断言。任何方法都不碰 DB/Key/日志——尤其**不打印任何消息正文或 Key**。
 */
final class AgentChatSupport {

    private AgentChatSupport() {
    }

    /** 一次调用的计量（真实 usage 或按字符估算）。 */
    record Meter(long promptTokens, long completionTokens, boolean estimated) {
    }

    /** 校验后的消息 → Spring AI 消息（role 已在解析期白名单校验）。 */
    static List<Message> toMessages(List<AgentChatRequest.Message> messages) {
        List<Message> out = new ArrayList<>(messages.size());
        for (AgentChatRequest.Message message : messages) {
            out.add(switch (message.role()) {
                case "system" -> new SystemMessage(message.content());
                case "assistant" -> new AssistantMessage(message.content());
                default -> new UserMessage(message.content());
            });
        }
        return out;
    }

    /** 优先真实 usage（缺失/不可读/0+0 才按字符估算并标 estimated）。 */
    static Meter meterOf(List<AgentChatRequest.Message> messages, ChatResponse response) {
        Usage usage = usageOf(response);
        Integer prompt = usage == null ? null : usage.getPromptTokens();
        Integer completion = usage == null ? null : usage.getCompletionTokens();
        boolean real = prompt != null && completion != null && prompt >= 0 && completion >= 0
                && (prompt > 0 || completion > 0);
        if (real) {
            return new Meter(prompt, completion, false);
        }
        return new Meter(TokenEstimator.estimate(promptText(messages)),
                TokenEstimator.estimate(contentOf(response)), true);
    }

    private static Usage usageOf(ChatResponse response) {
        try {
            return response == null || response.getMetadata() == null ? null : response.getMetadata().getUsage();
        } catch (RuntimeException e) {
            return null; // 某些实现无 usage 会抛异常 → 按「取不到」走估算
        }
    }

    private static String promptText(List<AgentChatRequest.Message> messages) {
        StringBuilder text = new StringBuilder();
        for (AgentChatRequest.Message message : messages) {
            if (!text.isEmpty()) {
                text.append('\n');
            }
            text.append(message.role()).append(": ").append(message.content());
        }
        return text.toString();
    }

    static String contentOf(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            return "";
        }
        String text = response.getResult().getOutput().getText();
        return text == null ? "" : text;
    }

    /** 实际模型名（响应元数据优先，缺失回退请求模型）——账单按它取 catalog 快照。 */
    static String actualModel(ChatResponse response, String requested) {
        try {
            String model = response == null || response.getMetadata() == null ? null : response.getMetadata().getModel();
            return model == null || model.isBlank() ? requested : model.trim();
        } catch (RuntimeException e) {
            return requested;
        }
    }

    /** {@code provider/model} → {@code model}；裸模型名原样返回（与 QuizService 同口径）。 */
    static String bareModel(String selector) {
        if (selector == null) {
            return "";
        }
        String trimmed = selector.trim();
        int slash = trimmed.lastIndexOf('/');
        return slash >= 0 && slash < trimmed.length() - 1 ? trimmed.substring(slash + 1) : trimmed;
    }
}