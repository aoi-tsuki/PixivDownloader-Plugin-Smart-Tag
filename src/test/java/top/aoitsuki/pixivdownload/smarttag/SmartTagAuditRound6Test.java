package top.aoitsuki.pixivdownload.smarttag;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import top.sywyar.pixivdownload.core.work.model.WorkSummary;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.query.AuthorSummary;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Expression;
import top.sywyar.pixivdownload.plugin.api.task.PluginRuntimeTask;
import top.sywyar.pixivdownload.plugin.api.task.PluginRuntimeTaskRegistrar;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 审计轮次回归：小数 id、受理固定指纹、任务登记、异常边界、收藏夹与分页排序。 */
class SmartTagAuditRound6Test {

    // —— P1-1 反序列化边界 ——

    @Test
    void decimalArtworkIdRejectedAtDeserialization() {
        var mapper = new ObjectMapper();
        assertThrows(Exception.class, () -> mapper.readValue(
                "{\"artworkIds\":[42.5],\"overwrite\":true}",
                SmartTagController.StartJobRequest.class));
        assertThrows(Exception.class, () -> mapper.readValue(
                "{\"artworkIds\":[42.0]}", SmartTagController.StartJobRequest.class));
        assertThrows(Exception.class, () -> mapper.readValue(
                "{\"artworkIds\":[\"42\"]}", SmartTagController.StartJobRequest.class));
        assertThrows(Exception.class, () -> mapper.readValue(
                "{\"artworkIds\":[42],\"overwrite\":1}",
                SmartTagController.StartJobRequest.class));
        var ok = mapper.readValue("{\"artworkIds\":[42,43],\"overwrite\":true}",
                SmartTagController.StartJobRequest.class);
        assertEquals(List.of(42L, 43L), ok.artworkIds());
        assertEquals(Boolean.TRUE, ok.overwrite());
    }

    // —— P1-2 受理固定指纹 ——

    private static SmartTagController controller(SmartTagTestFakes.FakeDatabase db,
                                                 SmartTagTestFakes.FakeAi ai,
                                                 SmartTagTestFakes.FakeMetadata meta) {
        return new SmartTagController(new SmartTagService(ai), new SmartTagStore(db), meta, null);
    }

    private static Object jobValue(SmartTagTestFakes.FakeDatabase db, String jobId, String key) {
        Object value = null;
        for (var values : db.session.insertedValues) {
            if (jobId.equals(values.get("job_id"))) {
                value = values.get(key);
            }
        }
        return value;
    }

    private static boolean awaitJob(SmartTagTestFakes.FakeDatabase db, String jobId,
                                    String status) throws Exception {
        for (int i = 0; i < 50; i++) {
            if (status.equals(jobValue(db, jobId, "status"))) {
                return true;
            }
            Thread.sleep(100);
        }
        return status.equals(jobValue(db, jobId, "status"));
    }

    @Test
    void startJobPinsFingerprintAtAcceptance() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        var c = controller(db, ai, meta);
        var accepted = c.startJob(new SmartTagController.StartJobRequest(List.of(42L), false));
        // 受理检查点里就带指纹，不是执行时才决定。
        assertEquals("fp-1", jobValue(db, accepted.jobId(), "fingerprint"));
        assertTrue(awaitJob(db, accepted.jobId(), "done"));
    }

    @Test
    void queuedJobPausesWhenConfigChangesBeforeStart() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        ai.entered = new CountDownLatch(1);
        ai.release = new CountDownLatch(1);
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        meta.put(43L, "海", "画师A");
        var c = controller(db, ai, meta);
        var a = c.startJob(new SmartTagController.StartJobRequest(List.of(42L), false));
        assertTrue(ai.entered.await(5, TimeUnit.SECONDS));
        var b = c.startJob(new SmartTagController.StartJobRequest(List.of(43L), false));
        // B 排队期间切换 AI 配置：B 受理时已固定 fp-1，开始时应暂停，
        // 不向新配置发送作品。
        ai.fingerprint = "fp-2";
        ai.release.countDown();
        assertTrue(awaitJob(db, a.jobId(), "done"));
        assertTrue(awaitJob(db, b.jobId(), "paused"));
        assertEquals("smart-tag.config-changed", jobValue(db, b.jobId(), "error"));
        assertEquals(1, ai.chatBoundCalls);
    }

    @Test
    void startJobPausesWhenFingerprintUnverifiable() {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        ai.fingerprint = null;
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        var c = controller(db, ai, meta);
        var accepted = c.startJob(new SmartTagController.StartJobRequest(List.of(42L), false));
        assertEquals("paused", accepted.status());
        assertEquals("smart-tag.config-unverifiable",
                jobValue(db, accepted.jobId(), "error"));
        assertEquals(0, ai.chatCalls);
        assertEquals(0, ai.chatBoundCalls);
    }

    @Test
    void queuedJobPausesWhenDisabledBeforeStart() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        ai.entered = new CountDownLatch(1);
        ai.release = new CountDownLatch(1);
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        meta.put(43L, "海", "画师A");
        var properties = new SmartTagProperties();
        var c = new SmartTagController(new SmartTagService(ai, null, properties),
                new SmartTagStore(db), meta, null, properties);
        var a = c.startJob(new SmartTagController.StartJobRequest(List.of(42L), false));
        assertTrue(ai.entered.await(5, TimeUnit.SECONDS));
        var b = c.startJob(new SmartTagController.StartJobRequest(List.of(43L), false));
        properties.setEnabled(false);
        ai.release.countDown();
        // 推理期间关开关：提交前复查，A 的结果不提交、落 paused；
        // 排队的 B 不再调用模型。
        assertTrue(awaitJob(db, a.jobId(), "paused"));
        assertTrue(awaitJob(db, b.jobId(), "paused"));
        assertEquals("smart-tag.disabled", jobValue(db, b.jobId(), "error"));
        assertEquals(1, ai.chatBoundCalls);
    }

    // —— P1-3 宿主任务登记 ——

    static final class FakeRegistrar implements PluginRuntimeTaskRegistrar {
        final List<FakeTask> registered = new java.util.ArrayList<>();
        boolean reject;

        static final class FakeTask implements PluginRuntimeTask {
            private final Runnable delegate;
            Future<?> bound;
            boolean cancelled;
            boolean discarded;

            FakeTask(Runnable delegate) {
                this.delegate = delegate;
            }

            @Override
            public void run() {
                delegate.run();
            }

            @Override
            public void bindCancellation(Future<?> future) {
                bound = future;
            }

            @Override
            public void cancel() {
                cancelled = true;
                if (bound != null) {
                    bound.cancel(false);
                }
            }

            @Override
            public void discardUnsubmitted() {
                discarded = true;
            }
        }

        @Override
        public PluginRuntimeTask registerOneShot(Runnable delegate) {
            if (reject) {
                throw new top.sywyar.pixivdownload.plugin.api.task
                        .PluginRuntimeTaskRejectedException();
            }
            var task = new FakeTask(delegate);
            registered.add(task);
            return task;
        }

        @Override
        public PluginRuntimeTask registerPeriodic(Runnable delegate) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean acceptsNewTasks() {
            return !reject;
        }
    }

    @Test
    void batchJobRegisteredWithHostAndBoundToFuture() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        var registrar = new FakeRegistrar();
        var c = new SmartTagController(new SmartTagService(ai), new SmartTagStore(db),
                meta, null, new SmartTagProperties(), registrar);
        var accepted = c.startJob(new SmartTagController.StartJobRequest(List.of(42L), false));
        assertEquals(1, registrar.registered.size());
        assertTrue(registrar.registered.get(0).bound != null);
        assertTrue(awaitJob(db, accepted.jobId(), "done"));
    }

    @Test
    void cancelQueuedJobPausesWithCancelledReason() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        ai.entered = new CountDownLatch(1);
        ai.release = new CountDownLatch(1);
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        meta.put(43L, "海", "画师A");
        var c = controller(db, ai, meta);
        var a = c.startJob(new SmartTagController.StartJobRequest(List.of(42L), false));
        assertTrue(ai.entered.await(5, TimeUnit.SECONDS));
        var b = c.startJob(new SmartTagController.StartJobRequest(List.of(43L), false));
        db.session.queryResults.add(List.of(jobRow(b.jobId(), "43")));
        var cancelled = c.cancelJob(b.jobId());
        assertEquals("paused", cancelled.status());
        assertEquals("smart-tag.cancelled", jobValue(db, b.jobId(), "error"));
        ai.release.countDown();
        assertTrue(awaitJob(db, a.jobId(), "done"));
        assertEquals(1, ai.chatBoundCalls);
    }

    private static Map<String, Object> jobRow(String jobId, String ids) {
        var row = new java.util.HashMap<String, Object>();
        row.put("job_id", jobId);
        row.put("cursor_artwork_id", 0L);
        row.put("fingerprint", "fp-1");
        row.put("status", "running");
        row.put("error", null);
        row.put("updated_at", 1L);
        row.put("artwork_ids", ids);
        row.put("overwrite_existing", 0L);
        row.put("next_index", 0L);
        return row;
    }

    // —— P1-4 异常边界与诊断脱敏 ——

    @Test
    void providerWithdrawalDuringStaleCheckPausesNotRunning() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        var multimodal = new SmartTagTestFakes.FakeMultimodal();
        // 受理固定指纹 + beginBatch 各查一次能力，isStale 时提供者撤回。
        multimodal.throwAfterCapabilities = 2;
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        var service = new SmartTagService(ai,
                new SmartTagTestFakes.FakeServices(multimodal));
        var c = new SmartTagController(service, new SmartTagStore(db), meta, null);
        var accepted = c.startJob(new SmartTagController.StartJobRequest(List.of(42L), false));
        assertTrue(awaitJob(db, accepted.jobId(), "paused"));
        assertEquals("smart-tag.config-changed",
                jobValue(db, accepted.jobId(), "error"));
        assertEquals(0, multimodal.inferCalls);
    }

    @Test
    void providerErrorTextNotPersisted() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        ai.throwMessage = "provider secret detail https://example.invalid/key=abc";
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        var c = controller(db, ai, meta);
        var accepted = c.startJob(new SmartTagController.StartJobRequest(List.of(42L), false));
        assertTrue(awaitJob(db, accepted.jobId(), "failed"));
        assertEquals("smart-tag.ai-failed", jobValue(db, accepted.jobId(), "error"));
    }

    // —— P2-1 稳定分页排序 ——

    @Test
    void relationPagingHasUniqueSecondSortKey() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var store = new SmartTagStore(db);
        store.artworkIdsForTag(10L);
        store.tagsForArtwork(42L);
        store.listTags();
        var orders = db.session.queries.stream()
                .map(q -> q.orderBy().stream()
                        .map(o -> ((Expression.Column) o.expression()).name())
                        .toList())
                .toList();
        assertEquals(List.of("created_at", "artwork_id"), orders.get(0));
        assertEquals(List.of("created_at", "tag_id"), orders.get(1));
        assertEquals(List.of("normalized_name", "id"), orders.get(2));
    }

    // —— P2-2 提交时防覆盖复查 ——

    @Test
    void commitBatchResultRechecksExistingTags() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var store = new SmartTagStore(db);
        // 推理期间作品已被打上标签：提交时复查命中，只推进检查点。
        db.session.queryResults.add(List.of(Map.of("tag_id", 5L)));
        var result = new SmartTagService.SmartTagResult(List.of("猫"), "s", 0.9);
        var checkpoint = new SmartTagStore.SmartTagJob("job-1", 42L, "fp-1",
                "running", null, 1L, List.of(42L), false, 1);
        boolean written = store.commitBatchResult(42L, result, false, "fp-1", checkpoint);
        assertFalse(written);
        assertFalse(db.session.inserts.contains("artwork_smart_tags"));
        assertTrue(db.session.inserts.contains("smart_tag_jobs"));
    }

    // —— P2-3 收藏夹作者与显示名 ——

    @Test
    void authorIdsParsingIgnoresEmptySegments() {
        assertEquals(List.of(1L, 2L),
                SmartTagCollectionController.parseAuthorIds("1,,2,"));
        assertEquals(List.of(), SmartTagCollectionController.parseAuthorIds(""));
        assertThrows(ResponseStatusException.class,
                () -> SmartTagCollectionController.parseAuthorIds("1,x"));
    }

    private static SmartTagCollections.SmartCollectionFilter authorFilter(
            List<String> names) {
        return new SmartTagCollections.SmartCollectionFilter(
                List.of(), List.of(), List.of(), List.of(), names,
                "any", "any", 0, 20, "date", "desc");
    }

    @Test
    void sameNameAuthorsAllMatchAndUnknownNameIgnored() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var works = new SmartTagTestFakes.FakeWorks();
        works.allWorks = List.of(new WorkSummary(WorkType.ARTWORK, 1L),
                new WorkSummary(WorkType.ARTWORK, 2L));
        works.authors = List.of(new AuthorSummary(7L, "同名", 1),
                new AuthorSummary(8L, "同名", 1));
        var collections = new SmartTagCollections(new SmartTagStore(db), works);
        collections.search(authorFilter(List.of("同名", "不存在的作者")));
        var query = works.seenQueries.get(works.seenQueries.size() - 1);
        assertEquals(List.of(7L, 8L), query.authorIds());
    }

    @Test
    void renamedTagFoundByDisplayName() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var works = new SmartTagTestFakes.FakeWorks();
        works.allWorks = List.of(new WorkSummary(WorkType.ARTWORK, 1L),
                new WorkSummary(WorkType.ARTWORK, 2L));
        // 原始名称「猫」改显示名为「小猫」：词表扫描按显示名归一化匹配。
        db.session.queryResults.add(List.of(Map.of(
                "id", 10L, "normalized_name", "猫", "display_name", "小猫",
                "created_at", 1L)));
        db.session.queryResults.add(List.of(Map.of("artwork_id", 2L)));
        var collections = new SmartTagCollections(new SmartTagStore(db), works);
        var page = collections.search(new SmartTagCollections.SmartCollectionFilter(
                List.of("小猫"), List.of(), List.of(), List.of(), List.of(),
                "any", "any", 0, 20, "date", "desc"));
        assertEquals(List.of(2L),
                page.content().stream().map(WorkSummary::workId).toList());
    }
}
