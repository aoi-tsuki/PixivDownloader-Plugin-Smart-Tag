package top.aoitsuki.pixivdownload.smarttag;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import top.sywyar.pixivdownload.core.work.model.PagedResult;
import top.sywyar.pixivdownload.core.work.model.WorkSummary;
import top.sywyar.pixivdownload.core.web.KnownErrorCodes;
import top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean;
import top.sywyar.pixivdownload.plugin.api.web.ApiErrorResponse;

import java.sql.SQLException;
import java.util.List;

/**
 * 智能收藏夹的查询端点（宿主 Spring 子上下文里的 Bean，与管理端控制器并列）。
 *
 * <p>只读：按 AI 标签组合（与 / 或 / 非）、作者、是否 AI 生成作画筛已下载作品。
 * 参数用逗号分隔的标签名；{@code ai} 取 {@code any / yes / no}，
 * {@code r18} 取 {@code any / yes / no / r18 / r18g / r18plus}。
 * 结果是 {@link WorkSummary}（作品类型 + id）分页，标题等详情由调用方按 id 再取，
 * 本端点不复制画廊元数据。
 */
@RestController
@PluginManagedBean
@RequestMapping("/api/plugins/smart-tag/collections")
@KnownErrorCodes(status = "400", value = {"smart-tag.bad-ai-filter",
        "smart-tag.bad-r18-filter", "smart-tag.bad-author-id"})
@KnownErrorCodes(status = "503", value = {"smart-tag.gallery-unavailable",
        "smart-tag.storage-unavailable"})
public class SmartTagCollectionController {

    private final SmartTagCollections collections;

    public SmartTagCollectionController(SmartTagCollections collections) {
        this.collections = collections;
    }

    /** 业务错误转统一错误结构，保留 smart-tag.* 原因键。 */
    @ExceptionHandler(SmartTagApiException.class)
    public ResponseEntity<ApiErrorResponse> handleApiError(SmartTagApiException e) {
        return e.toResponse();
    }

    @GetMapping("/search")
    @Operation(summary = "Search artworks by smart-tag combination")
    @ApiResponses({
            @ApiResponse(responseCode = "200", useReturnTypeSchema = true, description = "Result page"),
            @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)),
                    description = "Error"),
            @ApiResponse(responseCode = "503", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)),
                    description = "Error")})
    public PagedResult<WorkSummary> search(
            @Parameter(description = "Tags that must all match, comma-separated; URL-encode commas inside a tag name")
            @RequestParam(value = "tags", required = false) String tags,
            @Parameter(description = "Any of these tags, comma-separated")
            @RequestParam(value = "anyTags", required = false) String anyTags,
            @Parameter(description = "Exclude these tags, comma-separated")
            @RequestParam(value = "notTags", required = false) String notTags,
            @Parameter(description = "Author ids, comma-separated; empty segments ignored")
            @RequestParam(value = "authorIds", required = false) String authorIds,
            @RequestParam(value = "authorNames", required = false) String authorNames,
            @RequestParam(value = "ai", required = false, defaultValue = "any") String ai,
            @RequestParam(value = "r18", required = false, defaultValue = "any") String r18,
            @RequestParam(value = "page", required = false, defaultValue = "0") int page,
            @RequestParam(value = "size", required = false, defaultValue = "20") int size,
            @RequestParam(value = "sort", required = false, defaultValue = "date") String sort,
            @RequestParam(value = "order", required = false, defaultValue = "desc") String order) {
        try {
            return collections.search(new SmartTagCollections.SmartCollectionFilter(
                    split(tags), split(anyTags), split(notTags),
                    parseAuthorIds(authorIds), split(authorNames),
                    ai, r18, page, size, sort, order));
        } catch (SQLException e) {
            throw new SmartTagApiException(HttpStatus.SERVICE_UNAVAILABLE,
                    "smart-tag.storage-unavailable", e);
        } catch (IllegalArgumentException e) {
            throw new SmartTagApiException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        } catch (IllegalStateException e) {
            // 画廊服务缺席等状态问题与主控制器一致映射 503，不裸奔 500。
            throw new SmartTagApiException(HttpStatus.SERVICE_UNAVAILABLE,
                    e.getMessage(), e);
        }
    }

    /**
     * 解析逗号分隔的作者 id：空段（{@code 1,,2}、尾随逗号）忽略，不让
     * 框架把空段绑成 null 后在过滤器构造里抛 NPE；非数字段整批 400。
     */
    static List<Long> parseAuthorIds(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        var out = new java.util.ArrayList<Long>();
        for (var part : value.split(",")) {
            var trimmed = part.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            try {
                out.add(Long.parseLong(trimmed));
            } catch (NumberFormatException e) {
                throw new SmartTagApiException(HttpStatus.BAD_REQUEST,
                        "smart-tag.bad-author-id", e);
            }
        }
        return List.copyOf(out);
    }

    /**
     * 逗号分隔拆分；每段做 URL 解码，标签名本身含逗号时调用方把逗号
     * 编码为 %2C 即可达（页面对已知词表名整体编码）。
     */
    private static List<String> split(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return List.of(value.split(",")).stream()
                .map(s -> java.net.URLDecoder.decode(s.strip(),
                        java.nio.charset.StandardCharsets.UTF_8))
                .filter(s -> !s.isEmpty())
                .toList();
    }
}
