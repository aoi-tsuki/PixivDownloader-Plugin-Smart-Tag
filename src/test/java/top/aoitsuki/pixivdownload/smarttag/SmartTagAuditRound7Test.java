package top.aoitsuki.pixivdownload.smarttag;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import top.sywyar.pixivdownload.core.work.model.WorkSummary;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.plugin.api.task.PluginRuntimeTask;
import top.sywyar.pixivdownload.plugin.api.task.PluginRuntimeTaskRegistrar;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 2026-12-13 审计回归：取消竞态、登记残留、降级绑定、孤儿 running、显示名筛选。 */
class SmartTagAuditRound7Test {

    private static Object jobValue(SmartTagTestFakes.FakeDatabase db, String jobId,
                                   String key) {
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

    private static HashMap<String, Object> jobRow(String jobId, String status,
                                                  String error, long nextIndex) {
        var row = new HashMap<String, Object>();
        row.put("job_id", jobId);
        row.put("cursor_artwork_id", 0L);
        row.put("fingerprint", "fp-1");
        row.put("status", status);
        row.put("error", error);
        row.put("updated_at", 20L);
        row.put("artwork_ids", "42");
        row.put("overwrite_existing", 0L);
        row.put("next_index", nextIndex);
        return row;
    }

    private static SmartTagController controller(SmartTagTestFakes.FakeDatabase db,
                                                 SmartTagTestFakes.FakeAi ai,
                                                 SmartTagTestFakes.FakeMetadata meta) {
        return new SmartTagController(new SmartTagService(ai, null),
                new SmartTagStore(db), meta, null, new SmartTagProperties());
    }

    // —— P1-1 等待作品锁期间取消：不再向模型发送 ——

    @Test
    void cancelWhileWaitingArtworkLockDoesNotCallModel() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        ai.gateChat = true;
        ai.entered = new CountDownLatch(1);
        ai.release = new CountDownLatch(1);
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        var c = controller(db, ai, meta);
        // 单件打标占用作品 42 的锁（推理被门控）。
        var single = new Thread(() -> c.tagOne(42L,
                new SmartTagController.TagOneRequest(false)));
        single.start();
        assertTrue(ai.entered.await(5, TimeUnit.SECONDS));
        // 批量任务等待同一作品锁期间被取消。
        var job = c.startJob(new SmartTagController.StartJobRequest(List.of(42L), true));
        Thread.sleep(300);
        db.session.queryResults.add(List.of(jobRow(job.jobId(), "running", "", 0)));
        assertEquals("paused", c.cancelJob(job.jobId()).status());
        ai.release.countDown();
        single.join(5000);
        assertTrue(awaitJob(db, job.jobId(), "paused"));
        assertEquals("smart-tag.cancelled", jobValue(db, job.jobId(), "error"));
        assertEquals(1, ai.chatCalls, "只有单件调用了模型");
        assertEquals(0, ai.chatBoundCalls, "批量没有再向模型发送作品");
    }

    // —— P1-2 迟到取消不回退终态、不覆盖失败诊断 ——

    @Test
    void cancelDoneJobConflictsAndFailedKeepsDiagnosis() {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        var meta = new SmartTagTestFakes.FakeMetadata();
        var c = controller(db, ai, meta);
        db.session.queryResults.add(List.of(jobRow("job-done", "done", "", 1)));
        var err = assertThrows(SmartTagApiException.class, () -> c.cancelJob("job-done"));
        assertEquals(HttpStatus.CONFLICT, err.getStatusCode());
        assertEquals("smart-tag.job-done", err.code());

        db.session.queryResults.add(List.of(
                jobRow("job-uncertain", "failed", "smart-tag.result-uncertain", 0)));
        int insertsBefore = db.session.insertedValues.size();
        assertEquals("failed", c.cancelJob("job-uncertain").status());
        assertEquals(insertsBefore, db.session.insertedValues.size(),
                "取消不覆盖 result-uncertain 诊断");
    }

    // —— P1-3 取消排队任务释放队列槽位与宿主登记 ——

    static final class FakeRegistrar implements PluginRuntimeTaskRegistrar {
        final List<FakeTask> registered = new ArrayList<>();

        static final class FakeTask implements PluginRuntimeTask {
            private final Runnable delegate;
            Future<?> bound;
            boolean cancelled;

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
            }
        }

        @Override
        public PluginRuntimeTask registerOneShot(Runnable task) {
            var fake = new FakeTask(task);
            registered.add(fake);
            return fake;
        }

        @Override
        public PluginRuntimeTask registerPeriodic(Runnable task) {
            return registerOneShot(task);
        }

        @Override
        public boolean acceptsNewTasks() {
            return true;
        }
    }

    @Test
    void cancellingQueuedJobsFreesQueueAndRegistrar() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        ai.entered = new CountDownLatch(1);
        ai.release = new CountDownLatch(1);
        var meta = new SmartTagTestFakes.FakeMetadata();
        for (long id = 100; id < 130; id++) {
            meta.put(id, "作品" + id, "画师A");
        }
        var registrar = new FakeRegistrar();
        var properties = new SmartTagProperties();
        var c = new SmartTagController(new SmartTagService(ai, null, properties),
                new SmartTagStore(db), meta, null, properties, registrar);
        var first = c.startJob(new SmartTagController.StartJobRequest(List.of(100L), false));
        assertTrue(ai.entered.await(5, TimeUnit.SECONDS));
        // 连续创建并取消 16 个排队任务（队列上限），再创建不应 queue-full。
        for (long id = 101; id <= 116; id++) {
            var queued = c.startJob(new SmartTagController.StartJobRequest(List.of(id), false));
            assertEquals("running", queued.status());
            db.session.queryResults.add(List.of(jobRow(queued.jobId(), "running", "", 0)));
            assertEquals("paused", c.cancelJob(queued.jobId()).status());
        }
        var next = c.startJob(new SmartTagController.StartJobRequest(List.of(117L), false));
        assertEquals("running", next.status(), "已取消任务不占队列槽位");
        long cancelledRegistrations = registrar.registered.stream()
                .filter(t -> t.cancelled).count();
        assertEquals(16, cancelledRegistrations, "宿主登记都收到取消");
        ai.release.countDown();
        assertTrue(awaitJob(db, first.jobId(), "done"));
        assertTrue(awaitJob(db, next.jobId(), "done"));
    }

    // —— P1-4 多模态降级用会话绑定的文本客户端 ——

    @Test
    void multimodalFallbackUsesBoundTextClient() throws Exception {
        var ai = new SmartTagTestFakes.FakeAi();
        ai.fingerprint = "mm-fp-1";
        var multimodal = new SmartTagTestFakes.FakeMultimodal();
        var service = new SmartTagService(ai, new SmartTagTestFakes.FakeServices(multimodal));
        var session = service.beginBatch("mm-fp-1");
        // 无图作品降级纯文本：走绑定客户端 chatBound，不走普通 chat。
        var result = session.tagOne(new SmartTagService.SmartTagInput(
                42L, "月夜", "", List.of(), "画师A"));
        assertEquals(1, ai.chatBoundCalls);
        assertEquals(0, ai.chatCalls);
        assertEquals("mm-fp-1", ai.lastChatBoundFingerprint);
        assertTrue(result.tags().contains("月夜"));
    }

    // —— P2-6 孤儿 running 标为中断 ——

    @Test
    void orphanedRunningJobIsMarkedInterrupted() {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        var meta = new SmartTagTestFakes.FakeMetadata();
        var c = controller(db, ai, meta);
        db.session.queryResults.add(List.of(jobRow("job-orphan", "running", "", 0)));
        db.session.queryResults.add(List.of(jobRow("job-orphan", "running", "", 0)));
        var job = c.jobStatus("job-orphan");
        assertEquals("paused", job.status());
        assertEquals("smart-tag.interrupted", job.error());
        assertEquals("paused", jobValue(db, "job-orphan", "status"));
        assertEquals("smart-tag.interrupted", jobValue(db, "job-orphan", "error"));
    }

    // —— P2-7 显示名 Unicode 归一化与重名并集 ——

    private static Map<String, Object> tagRow(long id, String normalized, String display) {
        return Map.of("id", id, "normalized_name", normalized,
                "display_name", display, "created_at", 1L);
    }

    private static SmartTagCollections.SmartCollectionFilter filter(
            List<String> all, List<String> not) {
        return new SmartTagCollections.SmartCollectionFilter(all, List.of(), not,
                List.of(), List.of(), "any", "any", 0, 20, "date", "desc");
    }

    @Test
    void displayNameUnicodeAndDuplicateUnion() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var works = new SmartTagTestFakes.FakeWorks();
        works.allWorks = List.of(new WorkSummary(WorkType.ARTWORK, 1L),
                new WorkSummary(WorkType.ARTWORK, 2L),
                new WorkSummary(WorkType.ARTWORK, 3L));
        var collections = new SmartTagCollections(new SmartTagStore(db), works);
        var vocab = List.of(tagRow(10, "summer", "Été"),
                tagRow(11, "cat", "dog"), tagRow(12, "dog", "dog"));
        // 搜 Été（Unicode 小写归一化）命中 summer 的作品 1。
        db.session.queryResults.add(vocab);
        db.session.queryResults.add(List.of(Map.of("artwork_id", 1L)));
        var page = collections.search(filter(List.of("Été"), List.of()));
        assertEquals(List.of(1L),
                page.content().stream().map(WorkSummary::workId).toList());
        // 搜 dog：改名后的 cat 与原 dog 并集，作品 2、3 都命中。
        db.session.queryResults.add(vocab);
        db.session.queryResults.add(List.of(Map.of("artwork_id", 2L)));
        db.session.queryResults.add(List.of(Map.of("artwork_id", 3L)));
        page = collections.search(filter(List.of("dog"), List.of()));
        assertEquals(List.of(2L, 3L),
                page.content().stream().map(WorkSummary::workId).toList());
        // 排除 dog：两件都不出现。
        db.session.queryResults.add(vocab);
        db.session.queryResults.add(List.of(Map.of("artwork_id", 2L)));
        db.session.queryResults.add(List.of(Map.of("artwork_id", 3L)));
        page = collections.search(filter(List.of(), List.of("dog")));
        assertEquals(List.of(1L),
                page.content().stream().map(WorkSummary::workId).toList());
    }

    // —— P2-9 无实际约束直接画廊分页 ——

    @Test
    void excludingUnknownTagUsesGalleryPaging() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var works = new SmartTagTestFakes.FakeWorks();
        works.allWorks = List.of(new WorkSummary(WorkType.ARTWORK, 1L),
                new WorkSummary(WorkType.ARTWORK, 2L),
                new WorkSummary(WorkType.ARTWORK, 3L));
        db.session.queryResults.add(List.of()); // 词表无此标签
        var collections = new SmartTagCollections(new SmartTagStore(db), works);
        var page = collections.search(filter(List.of(), List.of("不存在的标签")));
        assertEquals(3, page.totalElements());
        assertEquals(1, works.searchCalls);
        assertEquals(20, works.seenQueries.get(0).size(), "直接按请求页大小查画廊");
    }

    // —— ensureTag 并发冲突：冲突忽略插入后回查先到者 id ——

    @Test
    void ensureTagConflictReusesWinnerId() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        // 先到者已插入「月夜」词条 id=555；后到者首次查询时还看不到
        // （预置空结果），插入冲突被忽略，回查命中先到者 id，不抛异常、
        // 不中止事务，已推理结果照常保存。
        db.session.insertedTags.put("月夜", Map.of(
                "id", 555L, "normalized_name", "月夜",
                "display_name", "月夜", "created_at", 1L));
        db.session.queryResults.add(List.of());
        var store = new SmartTagStore(db);
        store.saveResult(42L, new SmartTagService.SmartTagResult(
                List.of("月夜"), "月夜下的猫", 0.9), SmartTagStore.SOURCE_AI, null);
        assertEquals(1, db.session.insertedTags.size(), "不产生重复词条");
        boolean linkedToWinner = db.session.insertedValues.stream()
                .anyMatch(v -> Long.valueOf(555L).equals(v.get("tag_id")));
        assertTrue(linkedToWinner, "关系行指向先到者词条");
    }

    // —— 自查批：围栏 JSON / NFKC / close 失败 / 孤儿与恢复竞态 ——

    @Test
    void fencedAndPrefixedJsonParses() {
        var fenced = SmartTagService.SmartTagResult.parse(
                "```json\n{\"tags\": [\"月夜\"], \"summary\": \"s\","
                        + " \"confidence\": 0.5}\n```", 8);
        assertEquals(List.of("月夜"), fenced.tags());
        var prefixed = SmartTagService.SmartTagResult.parse(
                "好的，结果如下：{\"tags\": [\"猫\"], \"summary\": \"s\","
                        + " \"confidence\": 0.5} 以上。", 8);
        assertEquals(List.of("猫"), prefixed.tags());
    }

    @Test
    void normalizeUnifiesUnicodeForms() {
        assertEquals(SmartTagStore.normalize("Été"),
                SmartTagStore.normalize("E\u0301te\u0301"));
        assertEquals("cat", SmartTagStore.normalize("Ｃａｔ"));
    }

    @Test
    void mediaCloseFailureDoesNotMaskResult() throws Exception {
        var ai = new SmartTagTestFakes.FakeAi();
        ai.fingerprint = "mm-fp-1";
        var multimodal = new SmartTagTestFakes.FakeMultimodal();
        multimodal.throwOnClose = true;
        var service = new SmartTagService(ai,
                new SmartTagTestFakes.FakeServices(multimodal));
        var session = service.beginBatch("mm-fp-1");
        var result = session.tagOne(new SmartTagService.SmartTagInput(
                42L, "月夜", "", List.of(), "画师A",
                new SmartTagService.SmartTagInput.Image("image/jpeg",
                        new byte[] {1, 2, 3})));
        assertTrue(result.tags().contains("月夜"));
        assertEquals(1, multimodal.closeCalls);
    }

    @Test
    void jobStatusAfterResumeClaimStaysRunning() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        ai.entered = new CountDownLatch(1);
        ai.release = new CountDownLatch(1);
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        var c = controller(db, ai, meta);
        var job = c.startJob(new SmartTagController.StartJobRequest(List.of(42L), false));
        assertTrue(ai.entered.await(5, TimeUnit.SECONDS));
        // 执行中查询：孤儿判定不触发，状态保持 running 不被标 interrupted。
        db.session.queryResults.add(List.of(jobRow(job.jobId(), "running", "", 0)));
        assertEquals("running", c.jobStatus(job.jobId()).status());
        ai.release.countDown();
        assertTrue(awaitJob(db, job.jobId(), "done"));
    }

    @Test
    void collectionSplitDoesNotDoubleDecode() {
        assertEquals(List.of("C++"), SmartTagCollectionController.split("C++"));
        assertEquals(List.of("100%"), SmartTagCollectionController.split("100%"));
        assertEquals(List.of("a,b", "猫"),
                SmartTagCollectionController.split("a%2Cb,猫"));
    }

    @Test
    void jsonPrefixBracesDoNotBlockRealObject() {
        var result = SmartTagService.SmartTagResult.parse(
                "格式示例 {示例}，结果：{\"tags\": [\"月夜\"],"
                        + " \"summary\": \"s\", \"confidence\": 0.5} 完}",
                8);
        assertEquals(List.of("月夜"), result.tags());
    }

    @Test
    void aiTagsDedupeByNormalizedName() {
        var result = SmartTagService.SmartTagResult.parse(
                "{\"tags\": [\"Ｃａｔ\", \"cat\", \"猫\"],"
                        + " \"summary\": \"s\", \"confidence\": 0.5}", 8);
        assertEquals(List.of("Ｃａｔ", "猫"), result.tags());
    }

    @Test
    void exampleObjectWithEmptyTagsDoesNotBlockRealObject() {
        var result = SmartTagService.SmartTagResult.parse(
                "示例 {\"tags\": []}，结果：{\"tags\": [\"月夜\"],"
                        + " \"summary\": \"s\", \"confidence\": 0.5}", 8);
        assertEquals(List.of("月夜"), result.tags());
    }

    @Test
    void blankNormalizedTagSkipped() {
        var result = SmartTagService.SmartTagResult.parse(
                "{\"tags\": [\"\\u00a0\", \"猫\"],"
                        + " \"summary\": \"s\", \"confidence\": 0.5}", 8);
        assertEquals(List.of("猫"), result.tags());
    }

    @Test
    void nestedExampleObjectDoesNotReplaceRealResult() {
        var result = SmartTagService.SmartTagResult.parse(
                "示例 {\"example\":{\"tags\":[\"x\"]}}"
                        + " 结果 {\"tags\":[\"real\"],\"confidence\":0.9}", 8);
        assertEquals(List.of("real"), result.tags());
    }

    @Test
    void invalidConfidenceExampleDoesNotBlockRealResult() {
        var result = SmartTagService.SmartTagResult.parse(
                "{\"tags\":[\"x\"],\"confidence\":2}"
                        + " {\"tags\":[\"real\"],\"confidence\":0.9}", 8);
        assertEquals(List.of("real"), result.tags());
    }

    @Test
    void nbspWrappedTagDisplayNameTrimmed() {
        var result = SmartTagService.SmartTagResult.parse(
                "{\"tags\":[\"\\u00a0cat\\u00a0\"],\"confidence\":0.5}", 8);
        assertEquals(List.of("cat"), result.tags());
    }

    @Test
    void wrappedResultObjectUsedAsFallback() {
        var result = SmartTagService.SmartTagResult.parse(
                "{\"result\":{\"tags\":[\"real\"],\"confidence\":0.9}}", 8);
        assertEquals(List.of("real"), result.tags());
        // 示例在前、顶层真结果在后时仍用顶层的，不用兜底。
        var exampleFirst = SmartTagService.SmartTagResult.parse(
                "{\"example\":{\"tags\":[\"x\"]}}"
                        + " {\"tags\":[\"real\"],\"confidence\":0.9}", 8);
        assertEquals(List.of("real"), exampleFirst.tags());
    }

    @Test
    void zeroWidthWrappedTagUnifiesAndSummaryTrimmed() {
        var result = SmartTagService.SmartTagResult.parse(
                "{\"tags\":[\"\\u200bcat\\u200b\",\"cat\"],"
                        + "\"summary\":\"\\u00a0简介\\u00a0\","
                        + "\"confidence\":0.5}", 8);
        assertEquals(List.of("cat"), result.tags());
        assertEquals("简介", result.summary());
    }

    @Test
    void renameRejectsNbspOnlyDisplayName() {
        var db = new SmartTagTestFakes.FakeDatabase();
        var c = controller(db, new SmartTagTestFakes.FakeAi(),
                new SmartTagTestFakes.FakeMetadata());
        var e = assertThrows(SmartTagApiException.class, () -> c.renameTag(10L,
                new SmartTagController.RenameTagRequest("\u00a0")));
        assertEquals("smart-tag.bad-display-name", e.code());
    }

    @Test
    void lastNestedFallbackWins() {
        var result = SmartTagService.SmartTagResult.parse(
                "{\"example\":{\"tags\":[\"x\"]}}"
                        + " {\"result\":{\"tags\":[\"real\"],"
                        + "\"confidence\":0.9}}", 8);
        assertEquals(List.of("real"), result.tags());
    }

    @Test
    void invisibleCategoryCharsTrimmed() {
        assertEquals("cat", SmartTagStore.trimDisplayName("\u200ecat\u2066"));
        assertEquals("cat", SmartTagStore.normalize("\u00adcat\u034f"));
        assertEquals("", SmartTagStore.trimDisplayName("\u0001\u200e"));
    }

    @Test
    void stringConfidenceParsed() {
        var result = SmartTagService.SmartTagResult.parse(
                "{\"tags\":[\"cat\"],\"confidence\":\"0.9\"}", 8);
        assertEquals(0.9, result.confidence());
    }

    @Test
    void lastNestedFallbackWinsWithinOneWrapper() {
        var result = SmartTagService.SmartTagResult.parse(
                "{\"example\":{\"tags\":[\"x\"]},"
                        + "\"result\":{\"tags\":[\"real\"],"
                        + "\"confidence\":0.9}}", 8);
        assertEquals(List.of("real"), result.tags());
        assertEquals(0.9, result.confidence());
    }

    @Test
    void supplementaryInvisibleAndVariationSelectorsTrimmed() {
        // U+E0001 / U+E0061 是补充平面 FORMAT，U+FE0F / U+E0100
        // 是变体选择符，都不该让同名标签分裂或纯不可见名落库。
        assertEquals("cat", SmartTagStore.trimDisplayName(
                "\uDB40\uDC01cat\uDB40\uDC61"));
        assertEquals("cat", SmartTagStore.normalize(
                "\uFE0Fcat\uDB40\uDD00"));
        assertEquals("", SmartTagStore.trimDisplayName(
                "\uFE0F\uDB40\uDD00"));
        var result = SmartTagService.SmartTagResult.parse(
                "{\"tags\":[\"\\uDB40\\uDC01cat\",\"cat\"],"
                        + "\"confidence\":0.5}", 8);
        assertEquals(List.of("cat"), result.tags());
    }

    @Test
    void nullAndWrappedStringConfidenceAccepted() {
        var nullConfidence = SmartTagService.SmartTagResult.parse(
                "{\"tags\":[\"cat\"],\"confidence\":null}", 8);
        assertEquals(List.of("cat"), nullConfidence.tags());
        assertEquals(0.0, nullConfidence.confidence());
        var wrapped = SmartTagService.SmartTagResult.parse(
                "{\"tags\":[\"cat\"],"
                        + "\"confidence\":\"\\u00a00.9\\u00a0\"}", 8);
        assertEquals(0.9, wrapped.confidence());
        var fullWidth = SmartTagService.SmartTagResult.parse(
                "{\"tags\":[\"cat\"],\"confidence\":\"０．９\"}", 8);
        assertEquals(0.9, fullWidth.confidence());
    }

    @Test
    void fillerCharsDoNotFormTags() {
        // Hangul filler 等 default-ignorable 字符纯由它们组成的
        // 标签/显示名应视为空。
        assertEquals("", SmartTagStore.trimDisplayName("\u3164\u115f\u1160"));
        assertEquals("", SmartTagStore.normalize("\u17b4\uffa0"));
        assertEquals("cat", SmartTagStore.normalize("\u3164cat\u3164"));
        var e = assertThrows(IllegalArgumentException.class, () ->
                SmartTagService.SmartTagResult.parse(
                        "{\"tags\":[\"\\u3164\"],\"confidence\":0.5}", 8));
        assertEquals("smart-tag.bad-ai-json", e.getMessage());
    }

    @Test
    void internalZeroWidthUnifiesTags() {
        assertEquals("cat", SmartTagStore.normalize("ca\u200bt"));
        var result = SmartTagService.SmartTagResult.parse(
                "{\"tags\":[\"ca\\u200bt\",\"cat\"],"
                        + "\"confidence\":0.5}", 8);
        assertEquals(1, result.tags().size());
    }

    @Test
    void stringConfidenceDecimalOnly() {
        var internal = SmartTagService.SmartTagResult.parse(
                "{\"tags\":[\"cat\"],\"confidence\":\"0.\\u200b9\"}", 8);
        assertEquals(0.9, internal.confidence());
        var scientific = SmartTagService.SmartTagResult.parse(
                "{\"tags\":[\"cat\"],\"confidence\":\"9e-1\"}", 8);
        assertEquals(0.9, scientific.confidence());
        for (String bad : new String[] {"0.9d", "0x1.8p-1", "NaN", "90%"}) {
            var e = assertThrows(IllegalArgumentException.class, () ->
                    SmartTagService.SmartTagResult.parse(
                            "{\"tags\":[\"cat\"],\"confidence\":\""
                                    + bad + "\"}", 8));
            assertEquals("smart-tag.bad-ai-json", e.getMessage(), bad);
        }
    }

    // —— 边缘：业务错误保留原因键 ——

    @Test
    void apiErrorResponseKeepsBusinessCode() {
        var db = new SmartTagTestFakes.FakeDatabase();
        var c = controller(db, new SmartTagTestFakes.FakeAi(),
                new SmartTagTestFakes.FakeMetadata());
        var response = c.handleApiError(new SmartTagApiException(
                HttpStatus.CONFLICT, "smart-tag.already-tagged"));
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals("smart-tag.already-tagged", response.getBody().code());
    }
}
