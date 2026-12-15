package top.aoitsuki.pixivdownload.smarttag;

import top.sywyar.pixivdownload.ai.AiChatClient;
import top.sywyar.pixivdownload.ai.AiClientException;
import top.sywyar.pixivdownload.ai.AiClientSettings;
import top.sywyar.pixivdownload.ai.model.AiChatMessage;
import top.sywyar.pixivdownload.ai.model.AiChatOptions;
import top.sywyar.pixivdownload.ai.model.AiChatResult;
import top.sywyar.pixivdownload.core.work.model.WorkMetadata;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.service.WorkMetadataRepository;
import top.sywyar.pixivdownload.multimodal.api.MultimodalInference;
import top.sywyar.pixivdownload.plugin.api.service.PluginServices;
import top.sywyar.pixivdownload.plugin.api.service.ServiceBinding;
import top.sywyar.pixivdownload.plugin.api.service.ServiceBindingScope;
import top.sywyar.pixivdownload.plugin.api.service.ServiceKey;
import top.sywyar.pixivdownload.plugin.api.service.ServiceProvider;
import top.sywyar.pixivdownload.plugin.api.storage.PluginDatabase;
import top.sywyar.pixivdownload.plugin.api.storage.relational.DatabaseSession;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Expression;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Query;
import top.sywyar.pixivdownload.plugin.api.storage.relational.StorageFeatures;

import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 控制器 / 批量会话单测共用的内存假实现：不联网、不碰真实数据库。 */
final class SmartTagTestFakes {

    private SmartTagTestFakes() {
    }

    /**
     * 只实现 Store 用到的方法的假会话；query 按测试预置的队列依次返回。
     *
     * <p>与宿主存储层一样校验列引用：每个 {@link Expression.Column} 的
     * table 必须是已声明的私库表、name 必须是该表的列，insert / update 的
     * 键也必须是声明列；不合法时抛
     * {@code IllegalArgumentException("STORAGE_OPERATION_INVALID")}。
     * 这样列引用参数写反（column(name, table)）会在单测里直接失败，
     * 而不是等宿主真库才暴露。
     */
    static final class FakeSession implements DatabaseSession {
        private static final Map<String, java.util.Set<String>> DECLARED = declaredColumns();

        private static Map<String, java.util.Set<String>> declaredColumns() {
            var declared = new HashMap<String, java.util.Set<String>>();
            for (var table : SmartTagStore.schema().tables()) {
                var columns = new java.util.HashSet<String>();
                table.columns().forEach(c -> columns.add(c.name()));
                declared.put(table.name(), columns);
            }
            return declared;
        }

        static void validateTable(String table) {
            if (!DECLARED.containsKey(table)) {
                throw new IllegalArgumentException("STORAGE_OPERATION_INVALID");
            }
        }

        static void validateKeys(String table, java.util.Collection<String> keys) {
            validateTable(table);
            if (!DECLARED.get(table).containsAll(keys)) {
                throw new IllegalArgumentException("STORAGE_OPERATION_INVALID");
            }
        }

        static void validateExpression(Expression expression) {
            if (expression instanceof Expression.Column column) {
                var columns = DECLARED.get(column.table());
                if (columns == null || !columns.contains(column.name())) {
                    throw new IllegalArgumentException("STORAGE_OPERATION_INVALID");
                }
            } else if (expression instanceof Expression.Call call) {
                call.arguments().forEach(FakeSession::validateExpression);
            }
        }

        static void validateQuery(Query query) {
            query.select().values().forEach(FakeSession::validateExpression);
            if (query.where() != null) {
                validateExpression(query.where());
            }
            query.orderBy().forEach(order -> validateExpression(order.expression()));
        }
        final Deque<List<Map<String, Object>>> queryResults = new ArrayDeque<>();
        final List<Query> queries = new ArrayList<>();
        final List<String> inserts = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<Map<String, Object>> insertedValues =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<String> deletes = new ArrayList<>();
        final List<Expression> deleteWheres = new ArrayList<>();
        String failOnInsertTable;
        /** 已插入的词条（normalized_name -> 行）：模拟唯一约束与冲突忽略。 */
        final Map<String, Map<String, Object>> insertedTags = new HashMap<>();
        int updateResult = 1;
        long nextId = 100L;

        @Override
        public List<Map<String, Object>> query(Query query) {
            validateQuery(query);
            queries.add(query);
            // ensureTag 插入后回查：命中已插入词条时直接返回，不消费预置队列。
            String normalized = normalizedNameFilter(query);
            if (normalized != null && insertedTags.containsKey(normalized)) {
                return List.of(insertedTags.get(normalized));
            }
            return queryResults.isEmpty() ? List.of() : queryResults.removeFirst();
        }

        static String normalizedNameFilter(Query query) {
            if (!(query.where() instanceof Expression.Call call)
                    || call.arguments().size() != 2
                    || !(call.arguments().get(0) instanceof Expression.Column column)
                    || !"smart_tags".equals(column.table())
                    || !"normalized_name".equals(column.name())
                    || !(call.arguments().get(1) instanceof Expression.Value value)
                    || !(value.value() instanceof String text)) {
                return null;
            }
            return text;
        }

        @Override
        public int insert(String table, Map<String, Object> values, Conflict conflict)
                throws SQLException {
            validateKeys(table, values.keySet());
            if (table.equals(failOnInsertTable)) {
                throw new SQLException("injected insert failure");
            }
            inserts.add(table);
            insertedValues.add(values);
            if ("smart_tags".equals(table)) {
                String normalized = String.valueOf(values.get("normalized_name"));
                if (insertedTags.containsKey(normalized)) {
                    return 0;
                }
                var row = new HashMap<>(values);
                row.put("id", ++nextId);
                insertedTags.put(normalized, row);
            }
            return 1;
        }

        @Override
        public long insertGenerated(String table, Map<String, Object> values, String keyColumn) {
            validateKeys(table, values.keySet());
            validateKeys(table, List.of(keyColumn));
            inserts.add(table);
            return ++nextId;
        }

        @Override
        public int update(String table, Map<String, Expression> values, Expression where) {
            validateKeys(table, values.keySet());
            values.values().forEach(FakeSession::validateExpression);
            if (where != null) {
                validateExpression(where);
            }
            return updateResult;
        }

        @Override
        public int delete(String table, Expression where) {
            validateTable(table);
            if (where != null) {
                validateExpression(where);
            }
            deletes.add(table);
            deleteWheres.add(where);
            return 1;
        }

        @Override
        public void initializeCleanup(StorageFeatures.Cleanup cleanup) {
            throw new UnsupportedOperationException();
        }

        @Override
        public StorageFeatures.TextIndexMode initializeTextIndex(StorageFeatures.TextIndex index) {
            throw new UnsupportedOperationException();
        }

        @Override
        public StorageFeatures.TextIndexMode refreshTextIndex(StorageFeatures.TextIndex index,
                                                              Long version) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Long> searchText(StorageFeatures.TextIndex index, String query) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean rollbackOnly() {
            return false;
        }

        @Override
        public void close() {
        }

        @Override
        public void scan(Query query, RowVisitor visitor) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int insertFrom(String table, Query query, Conflict conflict) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Map<String, Object>> updateReturning(String table,
                                                         Map<String, Expression> values,
                                                         Expression where,
                                                         List<String> returning) {
            throw new UnsupportedOperationException();
        }
    }

    static final class FakeDatabase implements PluginDatabase {
        final FakeSession session = new FakeSession();
        int transactions;

        @Override
        public <T> T read(DatabaseSession.Work<T> work) throws SQLException {
            return work.run(session);
        }

        @Override
        public <T> T transaction(DatabaseSession.Work<T> work) throws SQLException {
            transactions++;
            return work.run(session);
        }

        @Override
        public String databaseId() {
            return "test";
        }

        @Override
        public boolean available() {
            return true;
        }
    }

    /** 固定返回一段 JSON 的假 AI 客户端；可改指纹、可关配置、可让 bind() 为空。 */
    static final class FakeAi implements AiChatClient {
        String json = "{\"tags\": [\"月夜\", \"猫\"], \"summary\": \"月夜下的猫\", \"confidence\": 0.9}";
        String fingerprint = "fp-1";
        boolean configured = true;
        boolean bindSupported = true;
        String lastChatBoundFingerprint;
        int chatBoundCalls;
        int chatCalls;
        /** 并发测试用：chatBound 进入时 countDown 并等 release 放行。 */
        java.util.concurrent.CountDownLatch entered;
        java.util.concurrent.CountDownLatch release;
        /** 非空时 chatBound 抛带此原文的 AiClientException（诊断脱敏测试）。 */
        String throwMessage;
        /** true 时普通 chat() 也走 entered/release 门控（单件占锁测试）。 */
        boolean gateChat;

        void gate() {
            if (entered != null) {
                entered.countDown();
                try {
                    release.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        @Override
        public boolean isConfigured() {
            return configured;
        }

        @Override
        public Optional<AiChatClient> bind() {
            return bindSupported ? Optional.of(new Bound()) : Optional.empty();
        }

        @Override
        public Optional<String> configurationFingerprint() {
            return fingerprint == null ? Optional.empty() : Optional.of(fingerprint);
        }

        @Override
        public AiChatResult chat(String callType, List<AiChatMessage> messages,
                                 AiChatOptions options) throws AiClientException {
            chatCalls++;
            if (gateChat) {
                gate();
            }
            return new AiChatResult(json, "stop", null, null, null);
        }

        @Override
        public AiChatResult chatBound(String expectedFingerprint, String callType,
                                      List<AiChatMessage> messages,
                                      AiChatOptions options) throws AiClientException {
            lastChatBoundFingerprint = expectedFingerprint;
            chatBoundCalls++;
            gate();
            if (throwMessage != null) {
                throw new AiClientException(throwMessage);
            }
            return new AiChatResult(json, "stop", null, null, null);
        }

        @Override
        public AiChatResult chatTest(String callType, AiClientSettings settings,
                                     List<AiChatMessage> messages,
                                     AiChatOptions options) throws AiClientException {
            throw new UnsupportedOperationException("chatTest not used in tests");
        }

        /** bind() 返回的客户端：chatBound 记下收到的指纹，chat 走同一份 JSON。 */
        final class Bound implements AiChatClient {
            @Override
            public boolean isConfigured() {
                return configured;
            }

            @Override
            public AiChatResult chatBound(String expectedFingerprint, String callType,
                                          List<AiChatMessage> messages,
                                          AiChatOptions options) throws AiClientException {
                lastChatBoundFingerprint = expectedFingerprint;
                chatBoundCalls++;
                gate();
                if (throwMessage != null) {
                    throw new AiClientException(throwMessage);
                }
                return new AiChatResult(json, "stop", null, null, null);
            }

            @Override
            public AiChatResult chat(String callType, List<AiChatMessage> messages,
                                     AiChatOptions options) throws AiClientException {
                chatCalls++;
                return new AiChatResult(json, "stop", null, null, null);
            }

            @Override
            public AiChatResult chatTest(String callType, AiClientSettings settings,
                                         List<AiChatMessage> messages,
                                         AiChatOptions options) throws AiClientException {
                throw new UnsupportedOperationException("chatTest not used in tests");
            }
        }
    }

    /** 用 id -> 元数据映射的假画廊元数据仓库。 */
    static final class FakeMetadata implements WorkMetadataRepository {
        final Map<Long, WorkMetadata> byId = new HashMap<>();

        void put(long id, String title, String author) {
            byId.put(id, new WorkMetadata(id, title, "", 0, false, 1L, author,
                    null, null, null, List.of(), 0L, 1, "", "", false, null, null,
                    null, 0L, true));
        }

        @Override
        public Optional<WorkMetadata> find(WorkType workType, long id) {
            return Optional.ofNullable(byId.get(id));
        }

        @Override
        public List<WorkMetadata> findAll(WorkType workType, List<Long> ids) {
            return ids.stream().map(byId::get).filter(m -> m != null).toList();
        }
    }

    /** 可预置作品列表与作者列表的假画廊查询服务；记录收到的 WorkQuery。 */
    static final class FakeWorks implements top.sywyar.pixivdownload.core.work.service.WorkQueryService {
        List<top.sywyar.pixivdownload.core.work.model.WorkSummary> allWorks = List.of();
        List<top.sywyar.pixivdownload.core.work.query.AuthorSummary> authors = List.of();
        final List<top.sywyar.pixivdownload.core.work.query.WorkQuery> seenQueries = new ArrayList<>();
        int searchCalls;
        int searchAllCalls;

        @Override
        public top.sywyar.pixivdownload.core.work.model.PagedResult<top.sywyar.pixivdownload.core.work.model.WorkSummary> search(
                top.sywyar.pixivdownload.core.work.query.WorkQuery query) {
            searchCalls++;
            seenQueries.add(query);
            int from = Math.min(query.page() * query.size(), allWorks.size());
            int to = Math.min(from + query.size(), allWorks.size());
            int totalPages = allWorks.isEmpty() ? 0
                    : (allWorks.size() + query.size() - 1) / query.size();
            return new top.sywyar.pixivdownload.core.work.model.PagedResult<>(
                    allWorks.subList(from, to), allWorks.size(),
                    query.page(), query.size(), totalPages);
        }

        @Override
        public List<top.sywyar.pixivdownload.core.work.model.WorkSummary> searchAll(
                top.sywyar.pixivdownload.core.work.query.WorkQuery query) {
            searchAllCalls++;
            seenQueries.add(query);
            return allWorks;
        }

        @Override
        public boolean hasWork(top.sywyar.pixivdownload.core.work.model.WorkType type, long id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean hasActiveWork(top.sywyar.pixivdownload.core.work.model.WorkType type, long id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<top.sywyar.pixivdownload.core.work.model.WorkSummary> relatedByTags(
                top.sywyar.pixivdownload.core.work.model.WorkType type, long id, int limit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<top.sywyar.pixivdownload.core.work.model.WorkSummary> byAuthor(
                top.sywyar.pixivdownload.core.work.model.WorkType type, long id, long from, int limit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<top.sywyar.pixivdownload.core.work.model.WorkSummary> bySeries(
                top.sywyar.pixivdownload.core.work.model.WorkType type, long id, long from, int limit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public java.util.Optional<top.sywyar.pixivdownload.core.work.query.SeriesNeighbors> seriesNeighbors(
                top.sywyar.pixivdownload.core.work.model.WorkType type, long id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<top.sywyar.pixivdownload.core.work.query.TagOption> tags(
                top.sywyar.pixivdownload.core.work.query.TagQuery query) {
            throw new UnsupportedOperationException();
        }

        @Override
        public java.util.Optional<top.sywyar.pixivdownload.core.work.query.TagOption> tagByName(
                top.sywyar.pixivdownload.core.work.model.WorkType type, String a, String b) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<top.sywyar.pixivdownload.core.work.query.AuthorSummary> authors(
                top.sywyar.pixivdownload.core.work.query.AuthorQuery query) {
            return authors;
        }

        @Override
        public Map<Long, String> authorNames(java.util.Collection<Long> ids) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Map<Long, Long> countBySeries(
                top.sywyar.pixivdownload.core.work.model.WorkType type,
                top.sywyar.pixivdownload.core.work.model.WorkRestriction restriction) {
            throw new UnsupportedOperationException();
        }
    }

    /** 假多模态提供者：能力 / 状态 / 回复可预置，记录上传与推理调用。 */
    static final class FakeMultimodal implements MultimodalInference {
        String json = "{\"tags\": [\"月夜\", \"猫\"], \"summary\": \"月夜下的猫\", \"confidence\": 0.9}";
        String fingerprint = "mm-fp-1";
        boolean configured = true;
        List<String> mediaTypes = List.of("image/jpeg", "image/png", "image/webp");
        Status openStatus = Status.OK;
        Status inferStatus = Status.OK;
        int mediaUnavailableTimes;
        boolean throwOnInfer;
        /** capabilities() 调用超过此次数后抛 ServiceAccessException（撤回测试）。 */
        int throwAfterCapabilities = Integer.MAX_VALUE;
        int capabilitiesCalls;
        int openCalls;
        int appendCalls;
        int inferCalls;
        int closeCalls;
        int uploadedBytes;
        Request lastRequest;

        @Override
        public Capabilities capabilities() {
            if (++capabilitiesCalls > throwAfterCapabilities) {
                throw new top.sywyar.pixivdownload.plugin.api.service.ServiceAccessException(
                        top.sywyar.pixivdownload.plugin.api.service.ServiceAccessException
                                .Reason.UNAVAILABLE);
            }
            return new Capabilities(configured, configured ? fingerprint : "",
                    mediaTypes, 20, 6 * 1024 * 1024, 12 * 1024 * 1024,
                    131072, 256, 2048, 262144);
        }

        @Override
        public Upload open(String mediaType, int length) {
            openCalls++;
            return new Upload(openStatus,
                    openStatus == Status.OK ? java.util.UUID.randomUUID() : null);
        }

        @Override
        public Status append(java.util.UUID media, int offset, byte[] bytes) {
            appendCalls++;
            uploadedBytes += bytes.length;
            return Status.OK;
        }

        @Override
        public Result infer(Request request) {
            inferCalls++;
            if (throwOnInfer) {
                throw new top.sywyar.pixivdownload.plugin.api.service.ServiceAccessException(
                        top.sywyar.pixivdownload.plugin.api.service.ServiceAccessException
                                .Reason.UNAVAILABLE);
            }
            lastRequest = request;
            if (mediaUnavailableTimes > 0) {
                mediaUnavailableTimes--;
                return new Result(Status.MEDIA_UNAVAILABLE, null, null, null, null, null);
            }
            return new Result(inferStatus,
                    inferStatus == Status.OK ? json : null, "stop", null, null, null);
        }

        boolean throwOnClose;

        @Override
        public void close(java.util.UUID media) {
            closeCalls++;
            if (throwOnClose) {
                throw new top.sywyar.pixivdownload.plugin.api.service
                        .ServiceAccessException(
                        top.sywyar.pixivdownload.plugin.api.service
                                .ServiceAccessException.Reason.INVOCATION_FAILED);
            }
        }
    }

    /** 假服务查找：只认多模态键，提供者可缺席。 */
    static final class FakeServices implements PluginServices {
        MultimodalInference multimodal;

        FakeServices(MultimodalInference multimodal) {
            this.multimodal = multimodal;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> Optional<T> find(ServiceKey<T> key) {
            if (multimodal != null && SmartTagPlugin.MULTIMODAL_KEY.equals(key)) {
                return Optional.of((T) multimodal);
            }
            return Optional.empty();
        }

        @Override
        public <T> List<ServiceProvider<T>> findAll(ServiceKey<T> key) {
            return find(key).map(s -> List.of(new ServiceProvider<>(null, s)))
                    .orElseGet(List::of);
        }

        @Override
        public ServiceBinding bind(List<ServiceKey<?>> keys,
                                   java.util.function.Consumer<ServiceBindingScope> activation) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ServiceBinding bindAll(List<ServiceKey<?>> keys,
                                      java.util.function.Consumer<ServiceBindingScope> activation) {
            throw new UnsupportedOperationException();
        }
    }

    /** 假本地资产服务：缩略图指向预置文件（或缺席），其余方法不用。 */
    static final class FakeAssets
            implements top.sywyar.pixivdownload.core.work.service.WorkAssetService {
        java.nio.file.Path thumbnailPath;
        int thumbnailCalls;

        @Override
        public Optional<top.sywyar.pixivdownload.core.work.model.LocalWorkAsset> findAsset(
                WorkType workType, long workId) {
            return Optional.empty();
        }

        @Override
        public Optional<top.sywyar.pixivdownload.core.work.model.WorkAssetFile> existingThumbnail(
                WorkType workType, long workId, int page) {
            return Optional.empty();
        }

        @Override
        public Optional<top.sywyar.pixivdownload.core.work.model.WorkAssetFile> thumbnail(
                WorkType workType, long workId, int page) {
            return thumbnail(workType, workId, page, 0);
        }

        @Override
        public Optional<top.sywyar.pixivdownload.core.work.model.WorkAssetFile> thumbnail(
                WorkType workType, long workId, int page, int maximumEdge) {
            thumbnailCalls++;
            if (thumbnailPath == null) {
                return Optional.empty();
            }
            return Optional.of(new top.sywyar.pixivdownload.core.work.model.WorkAssetFile(
                    page, thumbnailPath, "jpg"));
        }

        @Override
        public Optional<top.sywyar.pixivdownload.core.work.model.WorkAssetFile> rawFile(
                WorkType workType, long workId, int page) {
            return Optional.empty();
        }

        @Override
        public boolean deleteLocalFiles(WorkType workType, long workId) {
            throw new UnsupportedOperationException();
        }
    }
}
