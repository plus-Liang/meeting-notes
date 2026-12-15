package com.meetingnotes.web;

import java.util.List;

/**
 * 汇总卡 {@code content_md} 的确定性渲染（从 {@link AgentSummaryCardStore} 拆出）。
 *
 * <p>只由白名单字段生成：标题 / 摘要 / 行动项 / 备注 / 来源；不读库、不做二次查询。
 */
final class AgentSummaryCardMarkdown {

    private AgentSummaryCardMarkdown() {
    }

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
