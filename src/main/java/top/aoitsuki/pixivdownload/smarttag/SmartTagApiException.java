package top.aoitsuki.pixivdownload.smarttag;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import top.sywyar.pixivdownload.plugin.api.web.ApiErrorResponse;

import java.util.Map;

/**
 * 本插件的业务错误：稳定原因键（smart-tag.*）+ HTTP 状态。
 *
 * <p>宿主全局异常处理只按状态码映射 {@link ResponseStatusException}，
 * reason 会丢失（409 只剩“发生未处理异常”）；控制器用
 * {@code @ExceptionHandler} 把本异常转成 {@link ApiErrorResponse}，
 * code 保留原因键、error 给可读说明，调用方能区分业务原因。
 */
public final class SmartTagApiException extends ResponseStatusException {

    private static final Map<String, String> MESSAGES = Map.ofEntries(
            Map.entry("smart-tag.already-tagged", "Artwork already has smart tags"),
            Map.entry("smart-tag.artwork-not-found", "Artwork not found"),
            Map.entry("smart-tag.tag-not-found", "Tag not found"),
            Map.entry("smart-tag.job-not-found", "Job not found"),
            Map.entry("smart-tag.job-done", "Job already completed"),
            Map.entry("smart-tag.job-not-resumable", "Job cannot be resumed"),
            Map.entry("smart-tag.disabled", "Smart tagging is disabled"),
            Map.entry("smart-tag.plugin-stopping", "Plugin is stopping"),
            Map.entry("smart-tag.empty-job", "No artwork ids given"),
            Map.entry("smart-tag.invalid-artwork-id", "Invalid artwork id"),
            Map.entry("smart-tag.batch-too-large", "Batch exceeds the configured size"),
            Map.entry("smart-tag.bad-display-name", "Display name is empty"),
            Map.entry("smart-tag.bad-author-id", "Invalid author id"),
            Map.entry("smart-tag.bad-ai-filter", "Invalid ai filter"),
            Map.entry("smart-tag.bad-r18-filter", "Invalid r18 filter"),
            Map.entry("smart-tag.ai-failed", "AI request failed"),
            Map.entry("smart-tag.ai-unavailable", "AI is not available"),
            Map.entry("smart-tag.config-unverifiable",
                    "AI configuration cannot be verified"),
            Map.entry("smart-tag.provider-unavailable", "AI provider unavailable"),
            Map.entry("smart-tag.gallery-unavailable", "Gallery service unavailable"),
            Map.entry("smart-tag.storage-unavailable", "Plugin storage unavailable"));

    public SmartTagApiException(HttpStatus status, String code) {
        super(status, code);
    }

    public SmartTagApiException(HttpStatus status, String code, Throwable cause) {
        super(status, code, cause);
    }

    /** 原因键（smart-tag.*）。 */
    public String code() {
        return getReason();
    }

    /** 转成宿主统一错误结构：code 保留业务原因，不带外部异常原文。 */
    public ResponseEntity<ApiErrorResponse> toResponse() {
        String code = code() == null ? "smart-tag.internal-error" : code();
        return ResponseEntity.status(getStatusCode())
                .body(ApiErrorResponse.of(code,
                        MESSAGES.getOrDefault(code, code)));
    }
}
