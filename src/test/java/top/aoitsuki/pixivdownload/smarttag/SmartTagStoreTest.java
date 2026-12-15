package top.aoitsuki.pixivdownload.smarttag;

import org.junit.jupiter.api.Test;
import top.sywyar.pixivdownload.plugin.api.storage.PluginDatabase;
import top.sywyar.pixivdownload.plugin.api.storage.relational.DatabaseSession;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Expression;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Query;
import top.sywyar.pixivdownload.plugin.api.storage.relational.StorageFeatures;

import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 不联网的单测：用内存假会话验证 SmartTagStore 的读写流程
 *（标签去重、关系行写入、检查点先删后插），不验证宿主真实数据库的方言行为。
 */
class SmartTagStoreTest {

    /** 只实现 Store 用到的方法的假会话；query 按测试预置的队列依次返回。 */
    private static final class FakeSession implements DatabaseSession {
        final Deque<List<Map<String, Object>>> queryResults = new ArrayDeque<>();
        final List<String> inserts = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<Expression> deleteWheres = new ArrayList<>();
        final List<Map<String, Object>> insertedValues =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        String failOnInsertTable;
        long nextId = 100L;
        final Map<String, Map<String, Object>> insertedTags = new java.util.HashMap<>();

        @Override
        public List<Map<String, Object>> query(Query query) {
            // 与宿主一样校验列引用，参数写反会在这里直接失败。
            SmartTagTestFakes.FakeSession.validateQuery(query);
            String normalized =
                    SmartTagTestFakes.FakeSession.normalizedNameFilter(query);
            if (normalized != null && insertedTags.containsKey(normalized)) {
                return List.of(insertedTags.get(normalized));
            }
            return queryResults.isEmpty() ? List.of() : queryResults.removeFirst();
        }

        @Override
        public int insert(String table, Map<String, Object> values, Conflict conflict)
                throws SQLException {
            SmartTagTestFakes.FakeSession.validateKeys(table, values.keySet());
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
                var row = new java.util.HashMap<>(values);
                row.put("id", ++nextId);
                insertedTags.put(normalized, row);
            }
            return 1;
        }

        @Override
        public long insertGenerated(String table, Map<String, Object> values, String keyColumn) {
            SmartTagTestFakes.FakeSession.validateKeys(table, values.keySet());
            SmartTagTestFakes.FakeSession.validateKeys(table, List.of(keyColumn));
            inserts.add(table);
            return ++nextId;
        }

        @Override
        public int update(String table, Map<String, Expression> values, Expression where) {
            SmartTagTestFakes.FakeSession.validateKeys(table, values.keySet());
            values.values().forEach(SmartTagTestFakes.FakeSession::validateExpression);
            if (where != null) {
                SmartTagTestFakes.FakeSession.validateExpression(where);
            }
            return 1;
        }

        @Override
        public int delete(String table, Expression where) {
            SmartTagTestFakes.FakeSession.validateTable(table);
            if (where != null) {
                SmartTagTestFakes.FakeSession.validateExpression(where);
            }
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

    private static final class FakeDatabase implements PluginDatabase {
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

    @Test
    void saveResultInsertsNewTagsAndLinks() throws SQLException {
        var db = new FakeDatabase();
        var store = new SmartTagStore(db);
        // 两个标签都不在词表里：每次 ensureTag 查不到 -> insertGenerated。
        var result = new SmartTagService.SmartTagResult(
                List.of("月夜", "猫"), "月夜下的猫", 0.9);
        store.saveResult(42L, result, SmartTagStore.SOURCE_AI, "fp-1");
        assertEquals(List.of("smart_tags", "artwork_smart_tags",
                "smart_tags", "artwork_smart_tags"), db.session.inserts);
    }

    @Test
    void saveResultSkipsBlankTags() throws SQLException {
        var db = new FakeDatabase();
        var store = new SmartTagStore(db);
        var result = new SmartTagService.SmartTagResult(List.of("  ", "猫"), "", 0.5);
        store.saveResult(7L, result, SmartTagStore.SOURCE_AI, null);
        assertEquals(List.of("smart_tags", "artwork_smart_tags"), db.session.inserts);
    }

    @Test
    void listTagsMapsRows() throws SQLException {
        var db = new FakeDatabase();
        db.session.queryResults.add(List.of(
                Map.of("id", 1L, "normalized_name", "猫", "display_name", "猫",
                        "created_at", 10L)));
        var store = new SmartTagStore(db);
        var tags = store.listTags();
        assertEquals(1, tags.size());
        assertEquals("猫", tags.get(0).normalizedName());
        assertEquals(10L, tags.get(0).createdAt());
    }

    @Test
    void listTagsReadsPastFirstPage() throws SQLException {
        var db = new FakeDatabase();
        var firstPage = new java.util.ArrayList<Map<String, Object>>();
        for (long i = 1; i <= 1000; i++) {
            firstPage.add(Map.of("id", i, "normalized_name", "tag" + i,
                    "display_name", "tag" + i, "created_at", 1L));
        }
        db.session.queryResults.add(firstPage);
        db.session.queryResults.add(List.of(Map.of("id", 1001L,
                "normalized_name", "tag1001", "display_name", "tag1001", "created_at", 1L)));
        var tags = new SmartTagStore(db).listTags();
        assertEquals(1001, tags.size());
        assertEquals("tag1001", tags.get(1000).normalizedName());
    }

    @Test
    void artworkIdsForTagReadsPastFirstPage() throws SQLException {
        // 排除条件跨页：第二页的作品也必须在集合里，不能静默截断后重新出现。
        var db = new FakeDatabase();
        var firstPage = new java.util.ArrayList<Map<String, Object>>();
        for (long i = 1; i <= 1000; i++) {
            firstPage.add(Map.of("artwork_id", i));
        }
        db.session.queryResults.add(firstPage);
        db.session.queryResults.add(List.of(Map.of("artwork_id", 1001L),
                Map.of("artwork_id", 1002L)));
        var ids = new SmartTagStore(db).artworkIdsForTag(10L);
        assertEquals(1002, ids.size());
        assertTrue(ids.contains(1002L));
    }

    @Test
    void loadJobReturnsNullWhenAbsent() throws SQLException {
        var db = new FakeDatabase();
        var store = new SmartTagStore(db);
        assertNull(store.loadJob("job-1"));
    }

    @Test
    void loadJobMapsRow() throws SQLException {
        var db = new FakeDatabase();
        var row = new java.util.HashMap<String, Object>();
        row.put("job_id", "job-1");
        row.put("cursor_artwork_id", 99L);
        row.put("fingerprint", "fp-1");
        row.put("status", "paused");
        row.put("error", "smart-tag.config-changed");
        row.put("updated_at", 20L);
        row.put("artwork_ids", "11,22,33");
        row.put("overwrite_existing", 1L);
        row.put("next_index", 2L);
        db.session.queryResults.add(List.of(row));
        var store = new SmartTagStore(db);
        var job = store.loadJob("job-1");
        assertEquals(99L, job.cursorArtworkId());
        assertEquals("paused", job.status());
        assertEquals(List.of(11L, 22L, 33L), job.artworkIds());
        assertTrue(job.overwrite());
        assertEquals(2, job.nextIndex());
        assertTrue(store.listTags().isEmpty());
    }

    @Test
    void replaceAiResultDeletesOnlyAiTagsInSameTransaction() throws SQLException {
        var db = new FakeDatabase();
        var store = new SmartTagStore(db);
        var result = new SmartTagService.SmartTagResult(List.of("新标签"), "简介", 0.8);
        store.replaceAiResult(42L, result, "fp-1");
        // 删除与写入在同一笔事务里完成。
        assertEquals(1, db.transactions);
        assertEquals(1, db.session.deleteWheres.size());
        var where = (Expression.Call) db.session.deleteWheres.get(0);
        assertEquals(Expression.Operator.AND, where.operator());
        var sourceEq = (Expression.Call) where.arguments().get(1);
        var sourceColumn = (Expression.Column) sourceEq.arguments().get(0);
        assertTrue("source".equals(sourceColumn.name()) || "source".equals(sourceColumn.table()));
        assertEquals("ai", ((Expression.Value) sourceEq.arguments().get(1)).value());
        assertTrue(db.session.inserts.contains("artwork_smart_tags"));
    }

    @Test
    void replaceAiResultPropagatesWriteFailureForRollback() {
        var db = new FakeDatabase();
        db.session.failOnInsertTable = "artwork_smart_tags";
        var store = new SmartTagStore(db);
        var result = new SmartTagService.SmartTagResult(List.of("新标签"), "简介", 0.8);
        // 写入失败向上抛，宿主事务回滚后旧 AI 标签完整保留（删除不单独提交）。
        org.junit.jupiter.api.Assertions.assertThrows(SQLException.class,
                () -> store.replaceAiResult(42L, result, "fp-1"));
        assertEquals(1, db.transactions);
    }

    @Test
    void saveJobCheckpointPersistsResumableState() throws SQLException {
        var db = new FakeDatabase();
        var store = new SmartTagStore(db);
        store.saveJobCheckpoint(new SmartTagStore.SmartTagJob("job-9", 22L, "fp-1",
                "paused", "smart-tag.config-changed", 40L,
                List.of(11L, 22L, 33L), true, 2));
        var values = db.session.insertedValues.get(db.session.insertedValues.size() - 1);
        assertEquals("11,22,33", values.get("artwork_ids"));
        assertEquals(1, values.get("overwrite_existing"));
        assertEquals(2, values.get("next_index"));
    }

    @Test
    void normalizeLowercasesAndStrips() {
        assertEquals("cat", SmartTagStore.normalize("  Cat "));
        assertEquals("猫", SmartTagStore.normalize("猫"));
        assertEquals("", SmartTagStore.normalize("   "));
    }

    @Test
    void storageOperationErrorsBecomeSqlException() {
        // 宿主存储层以 IllegalArgumentException("STORAGE_...") 报告操作不合法；
        // Store 应转成 SQLException，控制器按存储不可用处理而非 AI 失败。
        var failing = new PluginDatabase() {
            @Override
            public <T> T read(DatabaseSession.Work<T> work) {
                throw new IllegalArgumentException("STORAGE_OPERATION_INVALID");
            }

            @Override
            public <T> T transaction(DatabaseSession.Work<T> work) {
                throw new IllegalArgumentException("STORAGE_OPERATION_INVALID");
            }

            @Override
            public String databaseId() {
                return "failing";
            }

            @Override
            public boolean available() {
                return true;
            }
        };
        var store = new SmartTagStore(failing);
        assertThrows(SQLException.class, store::listTags);
        assertThrows(SQLException.class, () -> store.loadJob("job-1"));
    }

    @Test
    void commitBatchResultWritesResultAndCheckpointInOneTransaction() throws Exception {
        var db = new FakeDatabase();
        var store = new SmartTagStore(db);
        var result = new SmartTagService.SmartTagResult(
                List.of("月夜", "猫"), "月夜下的猫", 0.9);
        var checkpoint = new SmartTagStore.SmartTagJob("job-1", 42L, "fp-1",
                "running", null, 100L, List.of(42L, 43L), true, 1);
        store.commitBatchResult(42L, result, true, "fp-1", checkpoint);
        // 结果关系行与进度检查点在同一个事务里提交，只开一次事务。
        assertEquals(1, db.transactions);
        assertTrue(db.session.inserts.contains("artwork_smart_tags"));
        assertTrue(db.session.inserts.contains("smart_tag_jobs"));
        var jobValues = db.session.insertedValues.stream()
                .filter(v -> v.containsKey("job_id")).findFirst().orElseThrow();
        assertEquals(1, jobValues.get("next_index"));
    }
}
