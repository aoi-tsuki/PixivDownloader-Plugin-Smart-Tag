package top.aoitsuki.pixivdownload.smarttag;

import top.sywyar.pixivdownload.core.work.model.PagedResult;
import top.sywyar.pixivdownload.core.work.model.WorkSummary;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.query.AuthorQuery;
import top.sywyar.pixivdownload.core.work.query.WorkQuery;
import top.sywyar.pixivdownload.core.work.service.WorkQueryService;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 智能收藏夹：按 AI 标签组合（与 / 或 / 非）、作者、是否 AI 生成作画筛选已下载作品。
 *
 * <p>查询分两层，都是只读、不复制核心库数据：
 * <ol>
 *   <li>AI 标签层——在本插件私有库里做集合运算：{@code all} 取交集（与）、
 *       {@code any} 取并集（或）、{@code not} 取排除集（非）。标签名按
 *       {@link SmartTagStore#normalize(String)} 归一后在词表里解析。</li>
 *   <li>画廊层——把作者、AI 生成标记、R18、分页、排序交给宿主的
 *       {@link WorkQueryService}（{@link WorkQuery} 的语义与画廊查询一致：
 *       {@code tagIds} 必须匹配、{@code excludedTagIds} 必须排除、
 *       {@code optionalTagIds} 可选匹配；{@code ai} 取 {@code any / yes / no}；
 *       {@code r18} 取 {@code any / yes / no / r18 / r18g / r18plus}）。</li>
 * </ol>
 * 有 AI 标签条件时先拿画廊的全部匹配再与 AI 标签的作品 id 集求交 / 排除、内存分页；
 * 没有 AI 标签条件时直接用画廊的分页查询。{@link WorkSummary} 只有作品类型 + id，
 * 标题等详情由调用方按 id 再取（画廊已有接口），本类不复制元数据。
 */
public final class SmartTagCollections {

    /** 智能收藏夹的筛选条件（调用方传什么就按什么筛，不过滤掉空值之外的任何东西）。 */
    public record SmartCollectionFilter(
            List<String> allTags,
            List<String> anyTags,
            List<String> notTags,
            List<Long> authorIds,
            List<String> authorNames,
            String ai,
            String r18,
            int page,
            int size,
            String sort,
            String order) {

        public SmartCollectionFilter {
            allTags = orEmpty(allTags);
            anyTags = orEmpty(anyTags);
            notTags = orEmpty(notTags);
            authorIds = orEmpty(authorIds);
            authorNames = orEmpty(authorNames);
            ai = ai == null || ai.isBlank() ? "any" : ai.strip();
            r18 = r18 == null || r18.isBlank() ? "any" : r18.strip();
            page = Math.max(0, page);
            size = size < 1 ? 20 : Math.min(100, size);
            sort = sort == null || sort.isBlank() ? "date" : sort.strip();
            order = order == null || order.isBlank() ? "desc" : order.strip();
        }

        private static <T> List<T> orEmpty(List<T> list) {
            // 含 null 元素的列表（如 authorIds=1,,2 的解析残留）不让
            // List.copyOf 抛 NPE 裸奔 500，空位直接忽略。
            return list == null ? List.of()
                    : list.stream().filter(java.util.Objects::nonNull).toList();
        }

        /** 是否带了 AI 标签条件（任一标签列表非空）。 */
        public boolean hasSmartTagFilter() {
            return !allTags.isEmpty() || !anyTags.isEmpty() || !notTags.isEmpty();
        }
    }

    /**
     * AI 标签层的解析结果：{@code include} 为 null 表示没有“必须命中”的约束
     * （只有 not 条件或无 AI 标签条件）；{@code exclude} 是 not 标签的作品 id 集。
     */
    private record SmartTagMatch(Set<Long> include, Set<Long> exclude) {
    }

    private static final Set<String> AI_VALUES = Set.of("any", "yes", "no");
    private static final Set<String> R18_VALUES =
            Set.of("any", "yes", "no", "r18", "r18g", "r18plus");

    private final SmartTagStore store;
    private final WorkQueryService works;

    public SmartTagCollections(SmartTagStore store, WorkQueryService works) {
        this.store = store;
        this.works = works;
    }

    /** 按筛选条件查作品（分页）。画廊服务缺席时抛 IllegalStateException，不伪造空结果。 */
    public PagedResult<WorkSummary> search(SmartCollectionFilter filter) throws SQLException {
        if (works == null) {
            throw new IllegalStateException("smart-tag.gallery-unavailable");
        }
        if (!AI_VALUES.contains(filter.ai())) {
            throw new IllegalArgumentException("smart-tag.bad-ai-filter");
        }
        if (!R18_VALUES.contains(filter.r18())) {
            throw new IllegalArgumentException("smart-tag.bad-r18-filter");
        }
        SmartTagMatch match = resolveSmartTagMatch(filter);
        if (match.include() != null && match.include().isEmpty()) {
            return new PagedResult<>(List.of(), 0, filter.page(), filter.size(), 0);
        }
        List<Long> authorIds = resolveAuthors(filter);
        if (authorIds != null && authorIds.isEmpty()) {
            return new PagedResult<>(List.of(), 0, filter.page(), filter.size(), 0);
        }
        var query = new WorkQuery(WorkType.ARTWORK, filter.page(), filter.size(),
                filter.sort(), filter.order(), null, null, filter.r18(), filter.ai(),
                null, null, null, null, null,
                authorIds, null, null, null, null, null);
        if (!filter.hasSmartTagFilter()
                || (match.include() == null && match.exclude().isEmpty())) {
            // 没有实际约束（如只排除不存在的标签）：直接用画廊分页，
            // 不扫描整座画廊。
            return works.search(query);
        }
        // 有实际 AI 标签约束：分页扫描画廊（每页 100 件），累计命中
        // 总数、只收集当前页内容，不保留全部命中对象。
        long from = (long) filter.page() * filter.size();
        long to = from + filter.size();
        var pageContent = new ArrayList<WorkSummary>();
        long total = 0;
        for (int scanPage = 0; ; scanPage++) {
            var scanQuery = new WorkQuery(WorkType.ARTWORK, scanPage, 100,
                    filter.sort(), filter.order(), null, null, filter.r18(), filter.ai(),
                    null, null, null, null, null,
                    authorIds, null, null, null, null, null);
            var chunk = works.search(scanQuery);
            for (var work : chunk.content()) {
                if ((match.include() == null || match.include().contains(work.workId()))
                        && !match.exclude().contains(work.workId())) {
                    if (total >= from && total < to) {
                        pageContent.add(work);
                    }
                    total++;
                }
            }
            if (chunk.content().size() < 100
                    || (long) (scanPage + 1) * 100 >= chunk.totalElements()) {
                break;
            }
        }
        int totalPages = total == 0 ? 0
                : (int) ((total + filter.size() - 1) / filter.size());
        return new PagedResult<>(pageContent, total,
                filter.page(), filter.size(), totalPages);
    }

    /**
     * 把 AI 标签名解析成 include / exclude 两个作品 id 集。
     * {@code all}（必须有）逐个求交；{@code any}（任一）先独立求并，
     * 再与必须组求交——只有任一组标签、没有必须组标签的作品不算命中。
     * 标签按归一化名称精确查词条，不扫词表前若干条。
     */
    private SmartTagMatch resolveSmartTagMatch(SmartCollectionFilter filter) throws SQLException {
        if (!filter.hasSmartTagFilter()) {
            return new SmartTagMatch(null, Set.of());
        }
        // 词表只扫一次，全部名称在内存里匹配，不逐标签全量扫。
        var vocabulary = store.listTags();
        Set<Long> include = null;
        for (String name : filter.allTags()) {
            var tagIds = tagIdsOf(name, vocabulary);
            if (tagIds.isEmpty()) {
                return new SmartTagMatch(Set.of(), Set.of());
            }
            // 同名（含改名后同显示名）多个词条取并集：命中任一即算有此标签。
            var ids = new HashSet<Long>();
            for (long tagId : tagIds) {
                ids.addAll(store.artworkIdsForTag(tagId));
            }
            include = include == null ? ids : intersect(include, ids);
            if (include.isEmpty()) {
                return new SmartTagMatch(Set.of(), Set.of());
            }
        }
        if (!filter.anyTags().isEmpty()) {
            Set<Long> any = new HashSet<>();
            for (String name : filter.anyTags()) {
                for (long tagId : tagIdsOf(name, vocabulary)) {
                    any.addAll(store.artworkIdsForTag(tagId));
                }
            }
            include = include == null ? any : intersect(include, any);
            if (include.isEmpty()) {
                return new SmartTagMatch(Set.of(), Set.of());
            }
        }
        Set<Long> exclude = new HashSet<>();
        for (String name : filter.notTags()) {
            for (long tagId : tagIdsOf(name, vocabulary)) {
                exclude.addAll(store.artworkIdsForTag(tagId));
            }
        }
        return new SmartTagMatch(include, exclude);
    }

    /**
     * 按名称取全部匹配词条 id（归一化名称或当前显示名，Unicode 归一化）：
     * 标签改名后按新显示名也能筛到；重名时全部返回、取并集。
     */
    private static List<Long> tagIdsOf(String name,
                                       List<SmartTagStore.SmartTag> vocabulary) {
        String wanted = SmartTagStore.normalize(name);
        if (wanted.isEmpty()) {
            return List.of();
        }
        return vocabulary.stream()
                .filter(tag -> tag.normalizedName().equals(wanted)
                        || SmartTagStore.normalize(tag.displayName()).equals(wanted))
                .map(SmartTagStore.SmartTag::id).toList();
    }

    /** 作者名解析成 id（画廊 authors() 按名精确匹配，忽略大小写）；无作者条件返回 null。 */
    private List<Long> resolveAuthors(SmartCollectionFilter filter) {
        var names = filter.authorNames().stream()
                .map(n -> n == null ? "" : n.strip())
                .filter(n -> !n.isEmpty())
                .toList();
        var ids = new ArrayList<>(filter.authorIds());
        if (names.isEmpty()) {
            return ids.isEmpty() ? null : List.copyOf(new LinkedHashSet<>(ids));
        }
        // 同名作者可能有多位：按名字应返回全部同名作者的作品，不只第一位。
        var byName = works.authors(new AuthorQuery(WorkType.ARTWORK, null)).stream()
                .collect(Collectors.groupingBy(
                        a -> a.name().toLowerCase(Locale.ROOT),
                        Collectors.mapping(a -> a.authorId(), Collectors.toList())));
        for (String name : names) {
            // 不存在的作者名只是不贡献结果，不清空其它有效作者的命中；
            // 全部名字都不存在且没有 authorIds 时 ids 为空，调用方返回空集。
            ids.addAll(byName.getOrDefault(name.toLowerCase(Locale.ROOT), List.of()));
        }
        return List.copyOf(new LinkedHashSet<>(ids));
    }

    private static Set<Long> intersect(Set<Long> a, Set<Long> b) {
        var out = new HashSet<>(a);
        out.retainAll(b);
        return out;
    }

    private static Set<Long> union(Set<Long> a, Set<Long> b) {
        var out = new HashSet<>(a);
        out.addAll(b);
        return out;
    }
}
