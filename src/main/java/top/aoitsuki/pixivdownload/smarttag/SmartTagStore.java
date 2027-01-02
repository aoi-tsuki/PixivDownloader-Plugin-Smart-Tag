package top.aoitsuki.pixivdownload.smarttag;

import top.sywyar.pixivdownload.plugin.api.schema.ColumnSpec;
import top.sywyar.pixivdownload.plugin.api.schema.IndexOrigin;
import top.sywyar.pixivdownload.plugin.api.schema.IndexSpec;
import top.sywyar.pixivdownload.plugin.api.schema.SchemaContribution;
import top.sywyar.pixivdownload.plugin.api.schema.TableSpec;
import top.sywyar.pixivdownload.plugin.api.storage.PluginDatabase;
import top.sywyar.pixivdownload.plugin.api.storage.relational.DatabaseSession;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Expression;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Query;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 智能标签的私有库读写。
 *
 * <p>只用 SDK 2.0 的中性存储 API（{@link PluginDatabase} /
 * {@link DatabaseSession} / {@link Expression} / {@link Query}），不写 SQL
 * 方言、不碰核心的 {@code artworks} 表、不改写 Pixiv 原生标签。
 * 三张表的声明见 {@link #schema()}，由宿主 schema registry 建表 / 校验。
 *
 * <ul>
 *   <li>{@code smart_tags}：标签词表（id、归一化名称、显示名、创建时间）。</li>
 *   <li>{@code artwork_smart_tags}：作品与标签关系（artwork_id、tag_id、来源 ai/manual、
 *       置信度、模型配置指纹、一句话简介、创建时间）。配置指纹变了，旧标签标为“待复核”，不静默覆盖。</li>
 *   <li>{@code smart_tag_jobs}：批量任务检查点（job_id、原始作品列表、覆盖选项、
 *       下一件下标、已处理游标、配置指纹、状态、失败原因），重启后可凭检查点恢复原任务。</li>
 * </ul>
 *
 * <p>注意：本类只负责“存 / 取标签与检查点”。AI 调用在 {@link SmartTagService}，
 * 路由 / 页面控制器由宿主 Spring 子上下文装配（见 README 未完成事项）。
 */
public final class SmartTagStore {

    /** 标签词表。 */
    public static final String TAGS_TABLE = "smart_tags";
    /** 作品—标签关系表。 */
    public static final String ARTWORK_TAGS_TABLE = "artwork_smart_tags";
    /** 批量任务检查点表。 */
    public static final String JOBS_TABLE = "smart_tag_jobs";

    /** AI 打的标签来源。 */
    public static final String SOURCE_AI = "ai";
    /** 人工改 / 人工打的标签来源。 */
    public static final String SOURCE_MANUAL = "manual";

    /** 分页读取的单页大小；所有列表查询都读到不足一页为止。 */
    private static final int PAGE_SIZE = 1000;

    private final PluginDatabase db;

    public SmartTagStore(PluginDatabase db) {
        this.db = Objects.requireNonNull(db, "db");
    }

    /** 三张私有表的纯数据声明，宿主负责建表与冲突检查。 */
    public static SchemaContribution schema() {
        var tags = new TableSpec(TAGS_TABLE, List.of(
                new ColumnSpec("id", "INTEGER", true, null, 1, true),
                new ColumnSpec("normalized_name", "TEXT", true, null, 0),
                new ColumnSpec("display_name", "TEXT", true, null, 0),
                new ColumnSpec("created_at", "INTEGER", true, null, 0)),
                List.of(new IndexSpec(null, IndexOrigin.UNIQUE_CONSTRAINT, true,
                        List.of("normalized_name"))));
        var artworkTags = new TableSpec(ARTWORK_TAGS_TABLE, List.of(
                new ColumnSpec("artwork_id", "INTEGER", true, null, 1),
                new ColumnSpec("tag_id", "INTEGER", true, null, 2),
                new ColumnSpec("source", "TEXT", true, null, 0),
                new ColumnSpec("confidence", "REAL", true, null, 0),
                new ColumnSpec("fingerprint", "TEXT", false, null, 0),
                new ColumnSpec("summary", "TEXT", false, null, 0),
                new ColumnSpec("created_at", "INTEGER", true, null, 0)),
                List.of(new IndexSpec("idx_artwork_smart_tags_tag", IndexOrigin.CREATE_INDEX,
                        false, List.of("tag_id"))));
        var jobs = new TableSpec(JOBS_TABLE, List.of(
                new ColumnSpec("job_id", "TEXT", true, null, 1),
                new ColumnSpec("cursor_artwork_id", "INTEGER", true, null, 0),
                new ColumnSpec("fingerprint", "TEXT", false, null, 0),
                new ColumnSpec("status", "TEXT", true, null, 0),
                new ColumnSpec("error", "TEXT", false, null, 0),
                new ColumnSpec("updated_at", "INTEGER", true, null, 0),
                // 恢复原任务所需的完整状态：原始作品列表（逗号分隔）、覆盖选项、下一件下标。
                new ColumnSpec("artwork_ids", "TEXT", false, null, 0),
                new ColumnSpec("overwrite_existing", "INTEGER", false, null, 0),
                new ColumnSpec("next_index", "INTEGER", false, null, 0)),
                List.of());
        return new SchemaContribution(List.of(tags, artworkTags, jobs), List.of(), List.of());
    }

    /** 标签词表的一行。 */
    public record SmartTag(long id, String normalizedName, String displayName, long createdAt) {
    }

    /** 一件作品上的一个 AI / 人工标签。 */
    public record ArtworkTag(long tagId, String displayName, String source,
                             double confidence, String fingerprint) {
    }

    /**
     * 批量任务检查点：除进度外还保存原始作品列表与覆盖选项，
     * 进程重启后可凭 {@code nextIndex} 从未处理的那件继续恢复原任务。
     */
    public record SmartTagJob(String jobId, long cursorArtworkId, String fingerprint,
                              String status, String error, long updatedAt,
                              List<Long> artworkIds, boolean overwrite, int nextIndex) {
        public SmartTagJob {
            artworkIds = artworkIds == null ? List.of() : List.copyOf(artworkIds);
        }
    }

    /**
     * 标签归一化：NFKC 统一组合/分解式与全角半角（Été 两种形态、
     * 全角 Ｃａｔ 与 cat 归同一词条），再去空白转小写。
     */
    public static String normalize(String tag) {
        if (tag == null) {
            return "";
        }
        // 内部的格式/控制/filler 字符也去掉（ca\u200bt 与 cat
        // 归同一词条），显示名本身不改。
        String nfkc = java.text.Normalizer.normalize(trimDisplayName(tag),
                java.text.Normalizer.Form.NFKC);
        var out = new StringBuilder(nfkc.length());
        nfkc.codePoints().forEach(cp -> {
            if (!isInvisibleInner(cp)) {
                out.appendCodePoint(cp);
            }
        });
        return out.toString().strip().toLowerCase(java.util.Locale.ROOT);
    }

    /** 去掉字符串中全部不可见字符（两端与内部），供数值解析等用。 */
    public static String removeInvisibleChars(String text) {
        if (text == null) {
            return "";
        }
        var out = new StringBuilder(text.length());
        text.codePoints().forEach(cp -> {
            if (!isInvisibleEdge(cp)) {
                out.appendCodePoint(cp);
            }
        });
        return out.toString();
    }

    /**
     * 显示名去两端不可见字符：普通空白、NFKC 后才变空白的字符
     * （如不换行空格）与零宽/格式字符，不让它们随显示名落库、
     * 也不让零宽包裹的同名标签分裂成两个词条。
     */
    public static String trimDisplayName(String tag) {
        if (tag == null) {
            return "";
        }
        int start = 0;
        int end = tag.length();
        // 按 code point 走：补充平面字符是代理对，按 char 判类别
        // 只会得到 SURROGATE，trim 不掉。
        while (start < end) {
            int cp = tag.codePointAt(start);
            if (!isInvisibleEdge(cp)) {
                break;
            }
            start += Character.charCount(cp);
        }
        while (end > start) {
            int cp = tag.codePointBefore(end);
            if (!isInvisibleEdge(cp)) {
                break;
            }
            end -= Character.charCount(cp);
        }
        return tag.substring(start, end);
    }

    private static boolean isInvisibleEdge(int cp) {
        // 按 Unicode 类别判，不逐个枚举：FORMAT 含零宽与方向控制
        // （含补充平面的标签字符），CONTROL 含控制字符；U+034F
        // 是组合标记、变体选择符是组合标记（Mn），单列范围；
        // Hangul filler 等 default-ignorable 码点类别是 Lo/Mn，
        // 单列；NFKC 后变空白的（如不换行空格）也算。
        return isInvisibleInner(cp)
                || java.text.Normalizer.normalize(Character.toString(cp),
                        java.text.Normalizer.Form.NFKC).isBlank();
    }

    /** 内部也应去掉的不可见字符（不含普通空白类）。 */
    private static boolean isInvisibleInner(int cp) {
        int type = Character.getType(cp);
        return type == Character.FORMAT || type == Character.CONTROL
                || cp == 0x034f
                || cp == 0x115f || cp == 0x1160
                || cp == 0x17b4 || cp == 0x17b5
                || cp == 0x2800
                || cp == 0x3164
                || cp == 0xffa0
                || (cp >= 0xfe00 && cp <= 0xfe0f)
                || (cp >= 0xe0100 && cp <= 0xe01ef);
    }

    /** 列出全部标签词，按归一化名称排序（分页读完，不静默截断）。 */
    public List<SmartTag> listTags() throws SQLException {
        var out = new ArrayList<SmartTag>();
        for (int offset = 0; ; offset += PAGE_SIZE) {
            int pageOffset = offset;
            var rows = read(session -> session.query(new Query(TAGS_TABLE,
                    Map.of("id", col("id", TAGS_TABLE),
                            "normalized_name", col("normalized_name", TAGS_TABLE),
                            "display_name", col("display_name", TAGS_TABLE),
                            "created_at", col("created_at", TAGS_TABLE)),
                    null, List.of(), List.of(orderBy("normalized_name", TAGS_TABLE), orderBy("id", TAGS_TABLE)),
                    PAGE_SIZE, pageOffset)));
            for (var row : rows) {
                out.add(new SmartTag(longValue(row, "id"), stringValue(row, "normalized_name"),
                        stringValue(row, "display_name"), longValue(row, "created_at")));
            }
            if (rows.size() < PAGE_SIZE) {
                return List.copyOf(out);
            }
        }
    }

    /** 按归一化名称精确取一个词条；没有返回 null。 */
    public SmartTag findTagByNormalizedName(String normalizedName) throws SQLException {
        var rows = read(session -> session.query(new Query(TAGS_TABLE,
                Map.of("id", col("id", TAGS_TABLE),
                        "normalized_name", col("normalized_name", TAGS_TABLE),
                        "display_name", col("display_name", TAGS_TABLE),
                        "created_at", col("created_at", TAGS_TABLE)),
                eq("normalized_name", TAGS_TABLE, normalizedName),
                List.of(), List.of(), 1, 0)));
        if (rows.isEmpty()) {
            return null;
        }
        var row = rows.get(0);
        return new SmartTag(longValue(row, "id"), stringValue(row, "normalized_name"),
                stringValue(row, "display_name"), longValue(row, "created_at"));
    }

    /**
     * 按名称取全部匹配词条：归一化名称相同，或当前显示名归一化后相同。
     * 归一化统一在 Java 侧做（Unicode 小写），不依赖数据库 LOWER_ASCII，
     * Été 这类显示名也能查到；多个词条同显示名时全部返回，调用方取并集，
     * 内部关联仍用稳定标签 id。
     */
    public List<SmartTag> findTagsByName(String name) throws SQLException {
        String wanted = normalize(name);
        if (wanted.isEmpty()) {
            return List.of();
        }
        var out = new ArrayList<SmartTag>();
        for (var tag : listTags()) {
            if (tag.normalizedName().equals(wanted)
                    || normalize(tag.displayName()).equals(wanted)) {
                out.add(tag);
            }
        }
        return List.copyOf(out);
    }

    /** 一件作品上的全部标签（先查关系行，再逐个取显示名；v1 接受 N+1，量小）。 */
    public List<ArtworkTag> tagsForArtwork(long artworkId) throws SQLException {
        var out = new ArrayList<ArtworkTag>();
        for (int offset = 0; ; offset += PAGE_SIZE) {
            int pageOffset = offset;
            var rows = read(session -> session.query(new Query(ARTWORK_TAGS_TABLE,
                    Map.of("tag_id", col("tag_id", ARTWORK_TAGS_TABLE),
                            "source", col("source", ARTWORK_TAGS_TABLE),
                            "confidence", col("confidence", ARTWORK_TAGS_TABLE),
                            "fingerprint", col("fingerprint", ARTWORK_TAGS_TABLE)),
                    eq("artwork_id", ARTWORK_TAGS_TABLE, artworkId),
                    List.of(), List.of(orderBy("created_at", ARTWORK_TAGS_TABLE),
                            orderBy("tag_id", ARTWORK_TAGS_TABLE)),
                    PAGE_SIZE, pageOffset)));
            for (var row : rows) {
                long tagId = longValue(row, "tag_id");
                out.add(new ArtworkTag(tagId, displayNameOf(tagId),
                        stringValue(row, "source"), doubleValue(row, "confidence"),
                        stringValue(row, "fingerprint")));
            }
            if (rows.size() < PAGE_SIZE) {
                return List.copyOf(out);
            }
        }
    }

    /**
     * 打上某一个标签的全部作品 id（按关系行创建时间顺序，去重）。
     * 智能收藏夹用它做标签组合的集合运算，不读核心库。
     */
    public List<Long> artworkIdsForTag(long tagId) throws SQLException {
        // 分页读完整个关系集：排除条件用到它时，超出单页上限的作品
        // 不能因为没读到就重新出现在结果里。
        var seen = new java.util.LinkedHashSet<Long>();
        for (int offset = 0; ; offset += PAGE_SIZE) {
            int pageOffset = offset;
            var rows = read(session -> session.query(new Query(ARTWORK_TAGS_TABLE,
                    Map.of("artwork_id", col("artwork_id", ARTWORK_TAGS_TABLE)),
                    eq("tag_id", ARTWORK_TAGS_TABLE, tagId),
                    List.of(), List.of(orderBy("created_at", ARTWORK_TAGS_TABLE),
                            orderBy("artwork_id", ARTWORK_TAGS_TABLE)),
                    PAGE_SIZE, pageOffset)));
            for (var row : rows) {
                seen.add(longValue(row, "artwork_id"));
            }
            if (rows.size() < PAGE_SIZE) {
                return List.copyOf(seen);
            }
        }
    }

    /**
     * 保存一次 AI 打标签的结果：标签不存在就进词表，关系行按 (artwork_id, tag_id)
     * 去重写入。{@code source} 一般取 {@link #SOURCE_AI}。
     */
    public void saveResult(long artworkId, SmartTagService.SmartTagResult result,
                           String source, String fingerprint) throws SQLException {
        Objects.requireNonNull(result, "result");
        transaction(session -> {
            insertResult(session, artworkId, result, source, fingerprint);
            return null;
        });
    }

    /**
     * 覆盖打标签：在同一事务里先删旧的 AI 标签关系、再写入新结果。
     * 人工标签（{@link #SOURCE_MANUAL}）不在覆盖范围内，完整保留；
     * 写入中途失败时整笔事务回滚，旧 AI 标签也不会丢。
     */
    /**
     * 不覆盖保存：同一事务里先确认作品上还没有任何标签关系，有则不写入
     * 并返回 false。单件与批量并发时，推理前的检查都可能通过，最终以
     * 提交时的复查为准，避免 overwrite=false 仍写出两份标签。
     */
    public boolean saveResultIfAbsent(long artworkId, SmartTagService.SmartTagResult result,
                                      String source, String fingerprint) throws SQLException {
        Objects.requireNonNull(result, "result");
        return transaction(session -> {
            if (hasRelations(session, artworkId)) {
                return false;
            }
            insertResult(session, artworkId, result, source, fingerprint);
            return true;
        });
    }

    private boolean hasRelations(DatabaseSession session, long artworkId)
            throws SQLException {
        var rows = session.query(new Query(ARTWORK_TAGS_TABLE,
                Map.of("tag_id", col("tag_id", ARTWORK_TAGS_TABLE)),
                eq("artwork_id", ARTWORK_TAGS_TABLE, artworkId),
                List.of(), List.of(), 1, 0));
        return !rows.isEmpty();
    }

    public void replaceAiResult(long artworkId, SmartTagService.SmartTagResult result,
                                String fingerprint) throws SQLException {
        Objects.requireNonNull(result, "result");
        transaction(session -> {
            deleteAiRelations(session, artworkId);
            insertResult(session, artworkId, result, SOURCE_AI, fingerprint);
            return null;
        });
    }

    private void deleteAiRelations(DatabaseSession session, long artworkId)
            throws SQLException {
        session.delete(ARTWORK_TAGS_TABLE, Expression.call(Expression.Operator.AND,
                eq("artwork_id", ARTWORK_TAGS_TABLE, artworkId),
                eq("source", ARTWORK_TAGS_TABLE, SOURCE_AI)));
    }

    /**
     * 批量任务一件作品的结果与对应进度检查点在同一事务里提交：要么新标签
     * 与推进后的 nextIndex 一起落库，要么一起回滚。分开写时若进度写入失败，
     * 新标签已提交而检查点还停在这一件，恢复后会重复调用模型（计费模型
     * 可能重复收费）；同事务则不存在这种不一致状态。
     */
    /**
     * 返回是否写入了结果。不覆盖模式下提交时复查：作品在推理期间已被
     * 其它路径打上标签时，只推进检查点、不再写入第二份结果。
     */
    public boolean commitBatchResult(long artworkId, SmartTagService.SmartTagResult result,
                                     boolean overwrite, String fingerprint,
                                     SmartTagJob checkpoint) throws SQLException {
        Objects.requireNonNull(result, "result");
        Objects.requireNonNull(checkpoint, "checkpoint");
        return transaction(session -> {
            if (!overwrite && hasRelations(session, artworkId)) {
                insertCheckpoint(session, checkpoint);
                return false;
            }
            if (overwrite) {
                deleteAiRelations(session, artworkId);
            }
            insertResult(session, artworkId, result, SOURCE_AI, fingerprint);
            insertCheckpoint(session, checkpoint);
            return true;
        });
    }

    private void insertResult(DatabaseSession session, long artworkId,
                              SmartTagService.SmartTagResult result,
                              String source, String fingerprint) throws SQLException {
        long now = System.currentTimeMillis();
        for (var tag : result.tags()) {
            var normalized = normalize(tag);
            if (normalized.isEmpty()) {
                continue;
            }
            long tagId = ensureTag(session, normalized, tag.strip());
            var values = new LinkedHashMap<String, Object>();
            values.put("artwork_id", artworkId);
            values.put("tag_id", tagId);
            values.put("source", source);
            values.put("confidence", result.confidence());
            values.put("fingerprint", fingerprint);
            values.put("summary", result.summary());
            values.put("created_at", now);
            session.insert(ARTWORK_TAGS_TABLE, values,
                    DatabaseSession.Conflict.ignore("artwork_id", "tag_id"));
        }
    }

    /** 改一个标签的显示名（不改归一化名称，不断开已有关系）。 */
    public int renameTag(long tagId, String displayName) throws SQLException {
        Objects.requireNonNull(displayName, "displayName");
        return transaction(session -> session.update(TAGS_TABLE,
                Map.of("display_name", Expression.value(displayName)),
                eq("id", TAGS_TABLE, tagId)));
    }

    /** 删一个标签：先删全部关系行，再删词表行。 */
    public void deleteTag(long tagId) throws SQLException {
        transaction(session -> {
            session.delete(ARTWORK_TAGS_TABLE, eq("tag_id", ARTWORK_TAGS_TABLE, tagId));
            session.delete(TAGS_TABLE, eq("id", TAGS_TABLE, tagId));
            return null;
        });
    }

    /** 清掉一件作品上的全部 AI / 人工标签关系（词表保留）。 */
    public int deleteArtworkTags(long artworkId) throws SQLException {
        return transaction(session -> session.delete(ARTWORK_TAGS_TABLE,
                eq("artwork_id", ARTWORK_TAGS_TABLE, artworkId)));
    }

    /** 写批量任务检查点：同一 job_id 先删后插，保证断点续跑只认最后一次。 */
    public void saveJobCheckpoint(SmartTagJob job) throws SQLException {
        Objects.requireNonNull(job, "job");
        transaction(session -> {
            insertCheckpoint(session, job);
            return null;
        });
    }

    private void insertCheckpoint(DatabaseSession session, SmartTagJob job)
            throws SQLException {
        session.delete(JOBS_TABLE, eq("job_id", JOBS_TABLE, job.jobId()));
        var values = new LinkedHashMap<String, Object>();
        values.put("job_id", job.jobId());
        values.put("cursor_artwork_id", job.cursorArtworkId());
        values.put("fingerprint", job.fingerprint());
        values.put("status", job.status());
        values.put("error", job.error());
        values.put("updated_at", job.updatedAt());
        values.put("artwork_ids", joinIds(job.artworkIds()));
        values.put("overwrite_existing", job.overwrite() ? 1 : 0);
        values.put("next_index", job.nextIndex());
        session.insert(JOBS_TABLE, values, DatabaseSession.Conflict.error());
    }

    /** 读批量任务检查点，没有返回 null（调用方当作新任务）。 */
    public SmartTagJob loadJob(String jobId) throws SQLException {
        var rows = read(session -> session.query(new Query(JOBS_TABLE,
                Map.of("job_id", col("job_id", JOBS_TABLE),
                        "cursor_artwork_id", col("cursor_artwork_id", JOBS_TABLE),
                        "fingerprint", col("fingerprint", JOBS_TABLE),
                        "status", col("status", JOBS_TABLE),
                        "error", col("error", JOBS_TABLE),
                        "updated_at", col("updated_at", JOBS_TABLE),
                        "artwork_ids", col("artwork_ids", JOBS_TABLE),
                        "overwrite_existing", col("overwrite_existing", JOBS_TABLE),
                        "next_index", col("next_index", JOBS_TABLE)),
                eq("job_id", JOBS_TABLE, jobId),
                List.of(), List.of(), 1, 0)));
        if (rows.isEmpty()) {
            return null;
        }
        var row = rows.get(0);
        return new SmartTagJob(stringValue(row, "job_id"), longValue(row, "cursor_artwork_id"),
                stringValue(row, "fingerprint"), stringValue(row, "status"),
                stringValue(row, "error"), longValue(row, "updated_at"),
                parseIds(stringValue(row, "artwork_ids")),
                longValue(row, "overwrite_existing") != 0,
                (int) longValue(row, "next_index"));
    }

    private static String joinIds(List<Long> ids) {
        var sb = new StringBuilder();
        for (long id : ids) {
            if (!sb.isEmpty()) {
                sb.append(',');
            }
            sb.append(id);
        }
        return sb.toString();
    }

    private static List<Long> parseIds(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        var out = new ArrayList<Long>();
        for (var part : text.split(",")) {
            var trimmed = part.strip();
            if (!trimmed.isEmpty()) {
                out.add(Long.parseLong(trimmed));
            }
        }
        return List.copyOf(out);
    }

    private long ensureTag(DatabaseSession session, String normalized, String display)
            throws SQLException {
        var rows = session.query(new Query(TAGS_TABLE,
                Map.of("id", col("id", TAGS_TABLE)),
                eq("normalized_name", TAGS_TABLE, normalized),
                List.of(), List.of(), 1, 0));
        if (!rows.isEmpty()) {
            return longValue(rows.get(0), "id");
        }
        // 并发写入同一新标签：用冲突忽略插入而不是先查后插撞唯一约束。
        // PostgreSQL 下唯一约束冲突会中止整个事务，已推理结果与检查点
        // 一并回滚、恢复可能重复计费；ON CONFLICT DO NOTHING 不中止
        // 事务，插入后回查取先到者（或自己）的 id 继续。
        session.insert(TAGS_TABLE,
                Map.of("normalized_name", normalized, "display_name", display,
                        "created_at", System.currentTimeMillis()),
                DatabaseSession.Conflict.ignore("normalized_name"));
        var inserted = session.query(new Query(TAGS_TABLE,
                Map.of("id", col("id", TAGS_TABLE)),
                eq("normalized_name", TAGS_TABLE, normalized),
                List.of(), List.of(), 1, 0));
        if (inserted.isEmpty()) {
            throw new SQLException("smart-tag tag insert did not take effect");
        }
        return longValue(inserted.get(0), "id");
    }

    private String displayNameOf(long tagId) throws SQLException {
        var rows = read(session -> session.query(new Query(TAGS_TABLE,
                Map.of("display_name", col("display_name", TAGS_TABLE)),
                eq("id", TAGS_TABLE, tagId), List.of(), List.of(), 1, 0)));
        return rows.isEmpty() ? "" : stringValue(rows.get(0), "display_name");
    }

    private static Expression col(String name, String table) {
        // SDK 签名是 column(table, name)，与本 helper 的 (name, table) 相反。
        return Expression.column(table, name);
    }

    /**
     * 宿主存储层以 {@code IllegalArgumentException("STORAGE_...")} 报告操作
     * 不合法（列引用写错、类型不符等）；统一转成 {@link SQLException}，
     * 调用方按存储不可用处理，不误报成 AI 调用失败。
     */
    private <T> T read(DatabaseSession.Work<T> work) throws SQLException {
        try {
            return db.read(work);
        } catch (IllegalArgumentException e) {
            throw translateStorageError(e);
        }
    }

    private <T> T transaction(DatabaseSession.Work<T> work) throws SQLException {
        try {
            return db.transaction(work);
        } catch (IllegalArgumentException e) {
            throw translateStorageError(e);
        }
    }

    private static SQLException translateStorageError(IllegalArgumentException e) {
        if (e.getMessage() != null && e.getMessage().startsWith("STORAGE_")) {
            return new SQLException(e.getMessage(), e);
        }
        throw e;
    }

    private static Expression eq(String name, String table, Object value) {
        return Expression.call(Expression.Operator.EQUAL, col(name, table), Expression.value(value));
    }

    private static Query.Order orderBy(String name, String table) {
        return new Query.Order(col(name, table), false, false);
    }

    private static long longValue(Map<String, Object> row, String key) {
        var value = row.get(key);
        return value instanceof Number number ? number.longValue() : 0L;
    }

    private static double doubleValue(Map<String, Object> row, String key) {
        var value = row.get(key);
        return value instanceof Number number ? number.doubleValue() : 0.0;
    }

    private static String stringValue(Map<String, Object> row, String key) {
        var value = row.get(key);
        return value == null ? null : String.valueOf(value);
    }
}
