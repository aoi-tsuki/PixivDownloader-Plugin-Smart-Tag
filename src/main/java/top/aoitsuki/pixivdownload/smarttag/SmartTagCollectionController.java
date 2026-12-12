package top.aoitsuki.pixivdownload.smarttag;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import top.sywyar.pixivdownload.core.work.model.PagedResult;
import top.sywyar.pixivdownload.core.work.model.WorkSummary;
import top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean;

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
public class SmartTagCollectionController {

    private final SmartTagCollections collections;

    public SmartTagCollectionController(SmartTagCollections collections) {
        this.collections = collections;
    }

    @GetMapping("/search")
    public PagedResult<WorkSummary> search(
            @RequestParam(value = "tags", required = false) String tags,
            @RequestParam(value = "anyTags", required = false) String anyTags,
            @RequestParam(value = "notTags", required = false) String notTags,
            @RequestParam(value = "authorIds", required = false) List<Long> authorIds,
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
                    authorIds, split(authorNames), ai, r18, page, size, sort, order));
        } catch (SQLException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "smart-tag.storage-unavailable", e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        } catch (IllegalStateException e) {
            // 画廊服务缺席等状态问题与主控制器一致映射 503，不裸奔 500。
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    e.getMessage(), e);
        }
    }

    private static List<String> split(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return List.of(value.split(",")).stream()
                .map(s -> s.strip())
                .filter(s -> !s.isEmpty())
                .toList();
    }
}
