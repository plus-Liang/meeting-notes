package com.meetingnotes.web;

import com.meetingnotes.common.UserContext;
import com.meetingnotes.key.UserKeyService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * P4-C2：当前登录用户的 BYOK Key 端点（认证由 ApiTokenFilter 横切覆盖，语义一律按
 * {@link UserContext#current()} 的 user_id，不接受 query/body 传他人 id）。
 *
 * <ul>
 *   <li>{@code GET /api/v1/user/keys} → {enabled, keys:[{provider,key_mask,status,verified_at,created_at}]}；
 *       仅列出本人的 Key，**结构上不含 key_cipher**；主密钥未配置时 enabled=false + 空列表；</li>
 *   <li>{@code POST /api/v1/user/keys} body {provider, api_key} → 校验 provider ∈ {deepseek,asr}、
 *       api_key trim 后 8–200 字符，同 provider 覆盖（UPSERT），返回 mask / status=unverified；</li>
 *   <li>{@code DELETE /api/v1/user/keys/{provider}} → 幂等 {deleted:true}（不存在也 200）；</li>
 *   <li>{@code POST /api/v1/user/keys/{provider}/verify} → 只做格式/长度校验（不发起外部网络调用，
 *       真实探测留 P4-C3）：通过 → status=active + verified_at=now()；不通过 → 400 INVALID_PARAM 且
 *       状态置 invalid。</li>
 * </ul>
 *
 * <p>安全口径：任何路径都不输出 api_key / key_cipher（请求体不落日志、响应不含密文、异常 message 固定）；
 * 主密钥不可用时**所有写接口** 503 {@code BYOK_DISABLED}（读接口降级为 enabled:false，不 half-work）。
 * 响应键按 D-041 snake_case。
 */
@RestController
@RequestMapping("/api/v1/user/keys")
public class UserKeyController {

    private final UserKeyService userKeys;

    public UserKeyController(UserKeyService userKeys) {
        this.userKeys = userKeys;
    }

    /** 保存请求：字段走全局 SNAKE_CASE（{"provider":"deepseek","api_key":"..."}）。 */
    public record SaveKeyRequest(String provider, String apiKey) {
    }

    /** 列表响应：主密钥未配置时 enabled=false 且 keys 为空。行内没有 cipher 字段。 */
    public record KeysResponse(boolean enabled, List<UserKeyService.KeyRow> keys) {
    }

    @GetMapping
    @ResponseBody
    public KeysResponse list() {
        // 先判功能开关：禁用时降级为 enabled:false + 空列表，不查询、也不暴露任何 Key 行
        if (!userKeys.enabled()) {
            return new KeysResponse(false, List.of());
        }
        return new KeysResponse(true, userKeys.list(UserContext.current()));
    }

    @PostMapping
    @ResponseBody
    public UserKeyService.KeyRow save(@RequestBody(required = false) SaveKeyRequest body) {
        long userId = UserContext.current();
        return userKeys.upsert(userId, body == null ? null : body.provider(),
                body == null ? null : body.apiKey());
    }

    @DeleteMapping("/{provider}")
    @ResponseBody
    public Map<String, Object> delete(@PathVariable("provider") String provider) {
        userKeys.delete(UserContext.current(), provider);
        return Map.of("deleted", true);
    }

    @PostMapping("/{provider}/verify")
    @ResponseBody
    public UserKeyService.KeyRow verify(@PathVariable("provider") String provider) {
        return userKeys.verify(UserContext.current(), provider);
    }
}