package com.meetingnotes.config;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * P5-C1：内网 Agent 只读接口的服务间鉴权配置（{@code app.agent.internal.*}）。
 *
 * <p>三个口径（写死，验收逐条对照）：
 * <ul>
 *   <li>token 为空 → 整个 {@code /api/v1/internal/**} 面禁用（503 AGENT_INTERNAL_DISABLED），不 half-work；</li>
 *   <li>允许网段 = 逗号分隔 CIDR（裸 IP 视为 /32），按 {@code request.getRemoteAddr()} 判定，**不读**
 *       X-Forwarded-For；解析失败的项忽略并 WARN（不会回退成"全部允许"）；</li>
 *   <li>启动日志只记「已启用/已禁用 + 允许网段数量」，**永不打印 token**（token 不进日志/异常/响应）。</li>
 * </ul>
 */
@Component
@ConfigurationProperties(prefix = "app.agent.internal")
public class AgentInternalProperties {

    private static final Logger log = LoggerFactory.getLogger(AgentInternalProperties.class);

    /** 服务间令牌（{@code AGENT_INTERNAL_TOKEN}）；空 = 禁用整个 internal 面。 */
    private String token = "";

    /** 允许来源网段（{@code AGENT_ALLOWED_CIDRS}）；默认值在 application.yml，Java 侧不留硬编码网段。 */
    private List<String> allowedCidrs = new ArrayList<>();

    /** 解析后的网段缓存（配置启动期一次性绑定，运行期不变）。 */
    private volatile List<CidrRange> ranges;

    public boolean isEnabled() {
        return token != null && !token.isEmpty();
    }

    public String token() {
        return token == null ? "" : token;
    }

    /** 来源地址是否命中任一允许网段；地址无法解析/没有任何网段 → false（fail-closed）。 */
    public boolean isAllowed(String remoteAddr) {
        var address = CidrRange.parseAddress(remoteAddr);
        if (address == null) {
            return false;
        }
        for (CidrRange range : ranges()) {
            if (range.matches(address)) {
                return true;
            }
        }
        return false;
    }

    /** 解析后的允许网段（忽略空项与非法项；非法项由启动日志告警数量）。 */
    public List<CidrRange> ranges() {
        List<CidrRange> cached = ranges;
        if (cached == null) {
            synchronized (this) {
                if (ranges == null) {
                    ranges = parseRanges(allowedCidrs);
                }
                cached = ranges;
            }
        }
        return cached;
    }

    /** 配置项里非空但解析失败的条数（启动日志只报数量；网段配置本身不是密钥，但没必要逐条打印）。 */
    public int invalidRangeCount() {
        int nonBlank = 0;
        for (String raw : allowedCidrs) {
            if (raw != null && !raw.isBlank()) {
                nonBlank++;
            }
        }
        return nonBlank - ranges().size();
    }

    @PostConstruct
    void logStartupState() {
        if (!isEnabled()) {
            log.info("Agent internal 接口已禁用：AGENT_INTERNAL_TOKEN 未配置，所有 internal 请求返回 503");
            return;
        }
        List<CidrRange> parsed = ranges();
        log.info("Agent internal 接口已启用：允许网段 {} 个", parsed.size());
        if (parsed.isEmpty()) {
            log.warn("Agent internal 接口已启用但允许网段为 0：所有 internal 请求都会被拒绝（检查 AGENT_ALLOWED_CIDRS）");
        }
        int invalid = invalidRangeCount();
        if (invalid > 0) {
            log.warn("AGENT_ALLOWED_CIDRS 有 {} 项无法解析，已忽略", invalid);
        }
    }

    private static List<CidrRange> parseRanges(List<String> raw) {
        List<CidrRange> out = new ArrayList<>();
        for (String item : raw) {
            CidrRange range = CidrRange.parse(item);
            if (range != null) {
                out.add(range);
            }
        }
        return List.copyOf(out);
    }

    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token;
        this.ranges = null;
    }

    public List<String> getAllowedCidrs() {
        return allowedCidrs;
    }

    public void setAllowedCidrs(List<String> allowedCidrs) {
        this.allowedCidrs = allowedCidrs == null ? new ArrayList<>() : allowedCidrs;
        this.ranges = null;
    }
}
