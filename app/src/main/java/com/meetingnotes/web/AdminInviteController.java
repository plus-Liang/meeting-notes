package com.meetingnotes.web;

import com.meetingnotes.common.UserContext;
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
 * P4-C1：管理员邀请码端点（requireAdmin——非 ADMIN 403 FORBIDDEN；认证由 ApiTokenFilter 横切覆盖）。
 * <ul>
 *   <li>{@code POST /api/v1/admin/invites} body {max_uses?, expires_in_days?} →
 *       {id, code, max_uses, expires_at}；max_uses 缺省 1，expires_in_days 缺省=永不过期；</li>
 *   <li>{@code GET /api/v1/admin/invites} → 列表（含 used_count / status：active/exhausted/expired/revoked）；</li>
 *   <li>{@code DELETE /api/v1/admin/invites/{id}} → 撤销（幂等：重复撤销仍 200，保留首次撤销时间；
 *       不存在 → 404 NOT_FOUND）。</li>
 * </ul>
 * 口径：码只在 ADMIN 端点出现、可反复查看以便复制分发；**任何路径都不把码写进日志或异常文案**
 * （InviteCodeService 只记录模式/数量，不记录码本体）。响应键按 D-041 snake_case。
 */
@RestController
@RequestMapping("/api/v1/admin/invites")
public class AdminInviteController {

    private final AuthService authService;
    private final InviteCodeService inviteCodes;

    public AdminInviteController(AuthService authService, InviteCodeService inviteCodes) {
        this.authService = authService;
        this.inviteCodes = inviteCodes;
    }

    /** 生成请求：字段由全局 SNAKE_CASE 映射（max_uses / expires_in_days）。 */
    public record CreateInviteRequest(Integer maxUses, Integer expiresInDays) {
    }

    /** 生成响应（卡面形状：id / code / max_uses / expires_at；expires_at 为 ISO-8601 或 null）。 */
    public record CreatedInviteResponse(long id, String code, int maxUses, String expiresAt) {
    }

    /** 列表行：id/code/max_uses/used_count/status/expires_at/revoked_at/created_at。 */
    public record InviteRowResponse(long id, String code, int maxUses, int usedCount, String status,
                                    String expiresAt, String revokedAt, String createdAt) {
    }

    @PostMapping
    @ResponseBody
    public CreatedInviteResponse create(@RequestBody(required = false) CreateInviteRequest body) {
        long adminId = UserContext.current();
        authService.requireAdmin(adminId);
        InviteCodeService.CreatedInvite created = inviteCodes.create(adminId,
                body == null ? null : body.maxUses(),
                body == null ? null : body.expiresInDays());
        return new CreatedInviteResponse(created.id(), created.code(), created.maxUses(), created.expiresAt());
    }

    @GetMapping
    @ResponseBody
    public List<InviteRowResponse> list() {
        authService.requireAdmin(UserContext.current());
        return inviteCodes.list().stream()
                .map(row -> new InviteRowResponse(row.id(), row.code(), row.maxUses(), row.usedCount(),
                        row.status(), row.expiresAt(), row.revokedAt(), row.createdAt()))
                .toList();
    }

    @DeleteMapping("/{id}")
    @ResponseBody
    public Map<String, Object> revoke(@PathVariable("id") long id) {
        authService.requireAdmin(UserContext.current());
        inviteCodes.revoke(id);
        return Map.of("id", id, "revoked", true);
    }
}
