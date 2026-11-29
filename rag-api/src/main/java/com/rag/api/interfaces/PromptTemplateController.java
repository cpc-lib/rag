package com.rag.api.interfaces;

import com.rag.api.application.PromptTemplateService;
import com.rag.api.application.UserManageService;
import com.rag.api.common.ApiResult;
import com.rag.api.common.BizException;
import com.rag.api.common.TenantContext;
import com.rag.api.infrastructure.persistence.entity.PromptTemplateEntity;
import com.rag.api.interfaces.dto.Dtos;
import com.rag.api.interfaces.security.AuthGuard;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/prompts")
@RequiredArgsConstructor
public class PromptTemplateController {

    private final PromptTemplateService promptTemplateService;
    private final UserManageService userManageService;

    @GetMapping
    public ApiResult<List<PromptTemplateEntity>> list(@RequestParam(required = false) Long kbId) {
        // kbId 非空（问答页）：按知识库 + 用户授权过滤；否则为管理页/授权弹窗返回租户全部（仅管理员）
        if (kbId == null) {
            AuthGuard.requireTenantAdmin();
            return ApiResult.ok(promptTemplateService.list(TenantContext.require().tenantId()));
        }
        return ApiResult.ok(userManageService.visiblePrompts(kbId));
    }

    @PostMapping
    public ApiResult<PromptTemplateEntity> create(@RequestBody @Valid Dtos.PromptReq req) {
        AuthGuard.requireTenantAdmin();
        return ApiResult.ok(promptTemplateService.create(TenantContext.require().tenantId(), req));
    }

    @PutMapping("/{id}")
    public ApiResult<PromptTemplateEntity> update(@PathVariable long id,
                                                  @RequestBody @Valid Dtos.PromptReq req) {
        AuthGuard.requireTenantAdmin();
        return ApiResult.ok(promptTemplateService.update(TenantContext.require().tenantId(), id, req));
    }

    @DeleteMapping("/{id}")
    public ApiResult<Void> delete(@PathVariable long id) {
        AuthGuard.requireTenantAdmin();
        promptTemplateService.delete(TenantContext.require().tenantId(), id);
        return ApiResult.ok(null);
    }

    // ---- 字幕翻译提示词（租户级，不属于知识库） ----

    @GetMapping("/subtitle")
    public ApiResult<PromptTemplateEntity> getSubtitle() {
        return ApiResult.ok(promptTemplateService.getSubtitleTemplate(TenantContext.require().tenantId()));
    }

    @PutMapping("/subtitle")
    public ApiResult<PromptTemplateEntity> updateSubtitle(@RequestBody @Valid Dtos.SubtitlePromptReq req) {
        // 平台管理员与租户管理员均可编辑本租户的字幕翻译提示词
        TenantContext.Session s = TenantContext.require();
        if (s.userType() != 0 && s.userType() != 1) {
            throw new BizException(com.rag.api.common.ErrorCode.FORBIDDEN, "仅管理员可操作");
        }
        return ApiResult.ok(promptTemplateService.updateSubtitleTemplate(s.tenantId(), req.content()));
    }
}
