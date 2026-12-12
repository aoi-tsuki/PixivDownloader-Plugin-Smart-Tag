package top.aoitsuki.pixivdownload.smarttag;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 不联网的单测：直接调控制器方法（不走 Spring MVC），验证端点逻辑——
 * 查标签、单件打标签、409 冲突、改名 404、批量任务受理与检查点查询。
 */
class SmartTagControllerTest {

    private static SmartTagController controller(SmartTagTestFakes.FakeDatabase db,
                                               SmartTagTestFakes.FakeAi ai,
                                               SmartTagTestFakes.FakeMetadata meta) {
        return new SmartTagController(new SmartTagService(ai), new SmartTagStore(db), meta, null);
    }

    @Test
    void tagsForArtworkMapsRows() throws SQLException {
        var db = new SmartTagTestFakes.FakeDatabase();
        db.session.queryResults.add(List.of(Map.of(
                "tag_id", 5L, "source", "ai", "confidence", 0.9, "fingerprint", "fp-1")));
        db.session.queryResults.add(List.of(Map.of("display_name", "月夜")));
        var c = controller(db, new SmartTagTestFakes.FakeAi(),
                new SmartTagTestFakes.FakeMetadata());
        var tags = c.tagsForArtwork(42L);
        assertEquals(1, tags.size());
        assertEquals("月夜", tags.get(0).displayName());
        assertEquals("ai", tags.get(0).source());
    }

    @Test
    void tagOneSavesResultFromGalleryMetadata() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        // 1) overwrite 检查：无已有标签；2-3) 保存时两个标签都不在词表里；
        // 4-5) 保存后回查：1 行关系 + 显示名。
        db.session.queryResults.add(List.of());
        db.session.queryResults.add(List.of());
        db.session.queryResults.add(List.of());
        var relation = new java.util.HashMap<String, Object>();
        relation.put("tag_id", 101L);
        relation.put("source", "ai");
        relation.put("confidence", 0.9);
        relation.put("fingerprint", null);
        db.session.queryResults.add(List.of(relation));
        db.session.queryResults.add(List.of(Map.of("display_name", "月夜")));
        var c = controller(db, ai, meta);
        var out = c.tagOne(42L, new SmartTagController.TagOneRequest(false));
        assertEquals("月夜下的猫", out.summary());
        assertEquals(0.9, out.confidence());
        assertTrue(db.session.inserts.contains("artwork_smart_tags"));
        assertTrue(db.session.inserts.contains("smart_tags"));
    }

    @Test
    void tagOneConflictsWhenAlreadyTagged() {
        var db = new SmartTagTestFakes.FakeDatabase();
        var relation = new java.util.HashMap<String, Object>();
        relation.put("tag_id", 5L);
        relation.put("source", "ai");
        relation.put("confidence", 0.9);
        relation.put("fingerprint", null);
        db.session.queryResults.add(List.of(relation));
        db.session.queryResults.add(List.of(Map.of("display_name", "月夜")));
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        var c = controller(db, new SmartTagTestFakes.FakeAi(), meta);
        var err = assertThrows(ResponseStatusException.class,
                () -> c.tagOne(42L, new SmartTagController.TagOneRequest(false)));
        assertEquals(HttpStatus.CONFLICT, err.getStatusCode());
    }

    @Test
    void tagOneReturns404ForUnknownArtwork() {
        var db = new SmartTagTestFakes.FakeDatabase();
        var c = controller(db, new SmartTagTestFakes.FakeAi(),
                new SmartTagTestFakes.FakeMetadata());
        var err = assertThrows(ResponseStatusException.class,
                () -> c.tagOne(99L, new SmartTagController.TagOneRequest(false)));
        assertEquals(HttpStatus.NOT_FOUND, err.getStatusCode());
    }

    @Test
    void renameTagReturns404WhenNoRowUpdated() {
        var db = new SmartTagTestFakes.FakeDatabase();
        db.session.updateResult = 0;
        var c = controller(db, new SmartTagTestFakes.FakeAi(),
                new SmartTagTestFakes.FakeMetadata());
        var err = assertThrows(ResponseStatusException.class,
                () -> c.renameTag(7L, new SmartTagController.RenameTagRequest("新名")));
        assertEquals(HttpStatus.NOT_FOUND, err.getStatusCode());
    }

    @Test
    void startJobRunsInBackgroundAndCheckpointIsReadable() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        // 任务内每次 tagsForArtwork 查空（未打过标签），共 1 件作品。
        db.session.queryResults.add(List.of());
        var c = controller(db, ai, meta);
        var accepted = c.startJob(new SmartTagController.StartJobRequest(List.of(42L), false));
        assertEquals("running", accepted.status());
        assertTrue(accepted.jobId() != null && !accepted.jobId().isBlank());
        // 先等后台任务真正跑完（检查点状态落 done），最多 5 秒。
        boolean done = false;
        for (int i = 0; i < 50 && !done; i++) {
            done = "done".equals(lastJobValue(db, "status"));
            if (!done) {
                Thread.sleep(100);
            }
        }
        assertTrue(done, "background job should have finished with done checkpoint");
        assertEquals("42", lastJobValue(db, "artwork_ids"));
        assertEquals(1, lastJobValue(db, "next_index"));
        assertTrue(db.session.inserts.contains("artwork_smart_tags"));
        db.session.queryResults.add(List.of(Map.of(
                "job_id", accepted.jobId(), "cursor_artwork_id", 42L, "fingerprint", "fp-1",
                "status", "done", "error", "", "updated_at", 30L)));
        var job = c.jobStatus(accepted.jobId());
        assertEquals("done", job.status());
        assertEquals(42L, job.cursorArtworkId());
    }

    @Test
    void jobStatusReturns404WhenAbsent() {
        var db = new SmartTagTestFakes.FakeDatabase();
        var c = controller(db, new SmartTagTestFakes.FakeAi(),
                new SmartTagTestFakes.FakeMetadata());
        var err = assertThrows(ResponseStatusException.class, () -> c.jobStatus("no-such-job"));
        assertEquals(HttpStatus.NOT_FOUND, err.getStatusCode());
    }

    @Test
    void startJobRejectsEmptyRequest() {
        var db = new SmartTagTestFakes.FakeDatabase();
        var c = controller(db, new SmartTagTestFakes.FakeAi(),
                new SmartTagTestFakes.FakeMetadata());
        var err = assertThrows(ResponseStatusException.class,
                () -> c.startJob(new SmartTagController.StartJobRequest(List.of(), false)));
        assertEquals(HttpStatus.BAD_REQUEST, err.getStatusCode());
    }

    @Test
    void tagOneSendsThumbnailImageToMultimodal() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        var mm = new SmartTagTestFakes.FakeMultimodal();
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        var thumb = java.nio.file.Files.createTempFile("smart-tag-thumb", ".jpg");
        java.nio.file.Files.write(thumb,
                new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 1, 2, 3, 4});
        var assets = new SmartTagTestFakes.FakeAssets();
        assets.thumbnailPath = thumb;
        db.session.queryResults.add(List.of());
        db.session.queryResults.add(List.of());
        db.session.queryResults.add(List.of());
        var relation = new java.util.HashMap<String, Object>();
        relation.put("tag_id", 101L);
        relation.put("source", "ai");
        relation.put("confidence", 0.9);
        relation.put("fingerprint", null);
        db.session.queryResults.add(List.of(relation));
        db.session.queryResults.add(List.of(Map.of("display_name", "月夜")));
        var service = new SmartTagService(ai, new SmartTagTestFakes.FakeServices(mm));
        var c = new SmartTagController(service, new SmartTagStore(db), meta, assets);
        try {
            var out = c.tagOne(42L, new SmartTagController.TagOneRequest(false));
            assertEquals("月夜下的猫", out.summary());
            assertEquals(1, assets.thumbnailCalls);
            assertEquals(1, mm.inferCalls);
            assertEquals(7, mm.uploadedBytes);
            assertEquals(0, ai.chatCalls);
        } finally {
            java.nio.file.Files.deleteIfExists(thumb);
        }
    }

    private static Object lastJobValue(SmartTagTestFakes.FakeDatabase db, String key) {
        Object value = null;
        for (var values : db.session.insertedValues) {
            if (values.containsKey("job_id")) {
                value = values.get(key);
            }
        }
        return value;
    }

    private static boolean awaitJobStatus(SmartTagTestFakes.FakeDatabase db, String status)
            throws Exception {
        for (int i = 0; i < 50; i++) {
            if (status.equals(lastJobValue(db, "status"))) {
                return true;
            }
            Thread.sleep(100);
        }
        return status.equals(lastJobValue(db, "status"));
    }

    @Test
    void batchFailureLandsFailedNotRunning() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var c = controller(db, new SmartTagTestFakes.FakeAi(),
                new SmartTagTestFakes.FakeMetadata());
        // 作品 99 不存在：单件失败应把任务落 failed 并停在当前件，不卡 running。
        c.startJob(new SmartTagController.StartJobRequest(List.of(99L), false));
        assertTrue(awaitJobStatus(db, "failed"));
        assertEquals(0, lastJobValue(db, "next_index"));
        assertEquals("99", lastJobValue(db, "artwork_ids"));
    }

    @Test
    void resumeJobContinuesFromCheckpoint() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        var row = new java.util.HashMap<String, Object>();
        row.put("job_id", "job-resume");
        row.put("cursor_artwork_id", 11L);
        row.put("fingerprint", "fp-1");
        row.put("status", "paused");
        row.put("error", "smart-tag.plugin-stopping");
        row.put("updated_at", 20L);
        row.put("artwork_ids", "11,42");
        row.put("overwrite_existing", 0L);
        row.put("next_index", 1L);
        db.session.queryResults.add(List.of(row));
        db.session.queryResults.add(List.of(row));
        var c = controller(db, new SmartTagTestFakes.FakeAi(), meta);
        var accepted = c.resumeJob("job-resume");
        assertEquals("running", accepted.status());
        assertTrue(awaitJobStatus(db, "done"));
        assertEquals(2, lastJobValue(db, "next_index"));
        assertEquals("11,42", lastJobValue(db, "artwork_ids"));
    }

    @Test
    void resumeJobPausesWhenConfigChanged() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var row = new java.util.HashMap<String, Object>();
        row.put("job_id", "job-stale");
        row.put("cursor_artwork_id", 0L);
        row.put("fingerprint", "fp-old");
        row.put("status", "paused");
        row.put("error", "");
        row.put("updated_at", 20L);
        row.put("artwork_ids", "42");
        row.put("overwrite_existing", 0L);
        row.put("next_index", 0L);
        db.session.queryResults.add(List.of(row));
        db.session.queryResults.add(List.of(row));
        var c = controller(db, new SmartTagTestFakes.FakeAi(),
                new SmartTagTestFakes.FakeMetadata());
        c.resumeJob("job-stale");
        assertTrue(awaitJobStatus(db, "paused"));
        assertEquals("smart-tag.config-changed", lastJobValue(db, "error"));
        assertEquals("fp-old", lastJobValue(db, "fingerprint"));
    }

    private static java.util.HashMap<String, Object> jobRow(String jobId, String ids,
                                                            long nextIndex) {
        var row = new java.util.HashMap<String, Object>();
        row.put("job_id", jobId);
        row.put("cursor_artwork_id", 0L);
        row.put("fingerprint", "fp-1");
        row.put("status", "paused");
        row.put("error", "");
        row.put("updated_at", 20L);
        row.put("artwork_ids", ids);
        row.put("overwrite_existing", 0L);
        row.put("next_index", nextIndex);
        return row;
    }

    @Test
    void concurrentResumeExecutesOnlyOnce() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        ai.entered = new java.util.concurrent.CountDownLatch(1);
        ai.release = new java.util.concurrent.CountDownLatch(1);
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        var row = jobRow("job-race", "42", 0L);
        db.session.queryResults.add(List.of(row));
        db.session.queryResults.add(List.of(row));
        var c = controller(db, ai, meta);
        var first = new Thread(() -> c.resumeJob("job-race"));
        first.start();
        assertTrue(ai.entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
        // 第二个恢复请求在任务运行中到达：只报 running，不再入队执行。
        db.session.queryResults.add(List.of(row));
        var second = c.resumeJob("job-race");
        assertEquals("running", second.status());
        ai.release.countDown();
        first.join(5000);
        assertTrue(awaitJobStatus(db, "done"));
        assertEquals(1, ai.chatBoundCalls);
    }

    @Test
    void checkpointWriteFailureStopsJobAndIsQueryable() throws Exception {
        // 覆盖模式：结果与进度同事务提交。进度写入失败时整笔回滚，
        // 不会出现新标签已提交、nextIndex 还停在这一件导致恢复重复调模型。
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        ai.entered = new java.util.concurrent.CountDownLatch(1);
        ai.release = new java.util.concurrent.CountDownLatch(1);
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        meta.put(43L, "海", "画师A");
        var row = jobRow("job-ckpt", "42,43", 0L);
        row.put("overwrite_existing", 1L);
        db.session.queryResults.add(List.of(row));
        db.session.queryResults.add(List.of(row));
        var c = controller(db, ai, meta);
        c.resumeJob("job-ckpt");
        assertTrue(ai.entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
        int transactionsBeforeCommit = db.transactions;
        db.session.failOnInsertTable = "smart_tag_jobs";
        ai.release.countDown();
        // 第一件提交失败后停止推进，第二件不再调用模型。
        Thread.sleep(2000);
        assertEquals(1, ai.chatBoundCalls);
        // 结果与进度同事务提交（失败回滚），随后独立再试一次持久化
        // result-uncertain 状态；两次都写不进去时内存记录兜底查询。
        assertEquals(transactionsBeforeCommit + 2, db.transactions);
        var runningRow = jobRow("job-ckpt", "42,43", 0L);
        runningRow.put("status", "running");
        runningRow.put("overwrite_existing", 1L);
        db.session.queryResults.add(List.of(runningRow));
        var status = c.jobStatus("job-ckpt");
        assertEquals("failed", status.status());
        assertEquals("smart-tag.result-uncertain", status.error());
    }

    @Test
    void resumeStatusIsRunningWhileFirstItemInFlight() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        ai.entered = new java.util.concurrent.CountDownLatch(1);
        ai.release = new java.util.concurrent.CountDownLatch(1);
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        var row = jobRow("job-live", "42", 0L);
        db.session.queryResults.add(List.of(row));
        db.session.queryResults.add(List.of(row));
        var c = controller(db, ai, meta);
        var accepted = c.resumeJob("job-live");
        assertEquals("running", accepted.status());
        // 首件推理尚未完成时查询：库里若还是旧 paused，页面会停轮询。
        assertTrue(ai.entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
        db.session.queryResults.add(List.of(row));
        assertEquals("running", c.jobStatus("job-live").status());
        ai.release.countDown();
        assertTrue(awaitJobStatus(db, "done"));
    }

    @Test
    void shutdownSavesQueuedJobAsPaused() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        ai.entered = new java.util.concurrent.CountDownLatch(1);
        ai.release = new java.util.concurrent.CountDownLatch(1);
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        meta.put(43L, "海", "画师A");
        var c = controller(db, ai, meta);
        c.startJob(new SmartTagController.StartJobRequest(List.of(42L), false));
        assertTrue(ai.entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
        // 第一项占用线程，第二项已受理排队、从未开始。
        var queued = c.startJob(new SmartTagController.StartJobRequest(List.of(43L), false));
        c.shutdown();
        assertTrue(c.executorTerminated());
        // 排队任务被保存为可恢复状态：paused + 原进度，而不是仍显示 running。
        Map<String, Object> queuedCheckpoint = null;
        for (var values : db.session.insertedValues) {
            if (queued.jobId().equals(values.get("job_id"))) {
                queuedCheckpoint = values;
            }
        }
        assertTrue(queuedCheckpoint != null);
        assertEquals("paused", queuedCheckpoint.get("status"));
        assertEquals("smart-tag.plugin-stopping", queuedCheckpoint.get("error"));
        assertEquals(0, queuedCheckpoint.get("next_index"));
        assertEquals("43", queuedCheckpoint.get("artwork_ids"));
    }

    @Test
    void providerWithdrawalPausesBatchJob() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var ai = new SmartTagTestFakes.FakeAi();
        var mm = new SmartTagTestFakes.FakeMultimodal();
        mm.throwOnInfer = true;
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        var thumb = java.nio.file.Files.createTempFile("smart-tag-thumb", ".jpg");
        java.nio.file.Files.write(thumb,
                new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 1, 2, 3, 4});
        var assets = new SmartTagTestFakes.FakeAssets();
        assets.thumbnailPath = thumb;
        var service = new SmartTagService(ai, new SmartTagTestFakes.FakeServices(mm));
        var c = new SmartTagController(service, new SmartTagStore(db), meta, assets);
        try {
            c.startJob(new SmartTagController.StartJobRequest(List.of(42L), false));
            assertTrue(awaitJobStatus(db, "paused"));
            assertEquals("smart-tag.config-changed", lastJobValue(db, "error"));
        } finally {
            java.nio.file.Files.deleteIfExists(thumb);
        }
    }

    @Test
    void startJobRejectsNullAndNonPositiveIds() {
        var db = new SmartTagTestFakes.FakeDatabase();
        var c = controller(db, new SmartTagTestFakes.FakeAi(),
                new SmartTagTestFakes.FakeMetadata());
        var withNull = assertThrows(ResponseStatusException.class,
                () -> c.startJob(new SmartTagController.StartJobRequest(
                        java.util.Arrays.asList(42L, null), false)));
        assertEquals(HttpStatus.BAD_REQUEST, withNull.getStatusCode());
        assertEquals("smart-tag.invalid-artwork-id", withNull.getReason());
        var withNegative = assertThrows(ResponseStatusException.class,
                () -> c.startJob(new SmartTagController.StartJobRequest(
                        List.of(42L, -1L), false)));
        assertEquals(HttpStatus.BAD_REQUEST, withNegative.getStatusCode());
        var withZero = assertThrows(ResponseStatusException.class,
                () -> c.startJob(new SmartTagController.StartJobRequest(
                        List.of(0L), false)));
        assertEquals(HttpStatus.BAD_REQUEST, withZero.getStatusCode());
    }

    @Test
    void settingsGateTaggingAndBatchSize() {
        var db = new SmartTagTestFakes.FakeDatabase();
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        var disabled = new SmartTagController(
                new SmartTagService(new SmartTagTestFakes.FakeAi()),
                new SmartTagStore(db), meta, null,
                new SmartTagSettings(false, 20, false, 8));
        var err = assertThrows(ResponseStatusException.class,
                () -> disabled.tagOne(42L, new SmartTagController.TagOneRequest(null)));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, err.getStatusCode());
        var smallBatch = new SmartTagController(
                new SmartTagService(new SmartTagTestFakes.FakeAi()),
                new SmartTagStore(db), meta, null,
                new SmartTagSettings(true, 1, false, 8));
        var tooLarge = assertThrows(ResponseStatusException.class,
                () -> smallBatch.startJob(
                        new SmartTagController.StartJobRequest(List.of(42L, 43L), null)));
        assertEquals(HttpStatus.BAD_REQUEST, tooLarge.getStatusCode());
    }

    @Test
    void overwriteDefaultComesFromSettings() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        // 已有标签 + 请求未传 overwrite + 设置默认覆盖：不应 409，应走覆盖保存。
        db.session.queryResults.add(List.of());
        db.session.queryResults.add(List.of());
        var relation = new java.util.HashMap<String, Object>();
        relation.put("tag_id", 101L);
        relation.put("source", "ai");
        relation.put("confidence", 0.9);
        relation.put("fingerprint", null);
        db.session.queryResults.add(List.of(relation));
        db.session.queryResults.add(List.of(Map.of("display_name", "月夜")));
        var c = new SmartTagController(
                new SmartTagService(new SmartTagTestFakes.FakeAi()),
                new SmartTagStore(db), meta, null,
                new SmartTagSettings(true, 20, true, 8));
        var out = c.tagOne(42L, new SmartTagController.TagOneRequest(null));
        assertEquals("月夜下的猫", out.summary());
        assertTrue(db.session.deletes.contains("artwork_smart_tags"));
    }

    @Test
    void shutdownStopsExecutor() throws Exception {
        var db = new SmartTagTestFakes.FakeDatabase();
        var meta = new SmartTagTestFakes.FakeMetadata();
        meta.put(42L, "月夜", "画师A");
        var c = controller(db, new SmartTagTestFakes.FakeAi(), meta);
        c.startJob(new SmartTagController.StartJobRequest(List.of(42L), false));
        assertTrue(awaitJobStatus(db, "done"));
        c.destroy();
        assertTrue(c.executorTerminated());
    }

    @Test
    void mediaTypeDetectionByMagicBytes() {
        assertEquals("image/jpeg", SmartTagController.mediaTypeOf(
                new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF}));
        assertEquals("image/png", SmartTagController.mediaTypeOf(
                new byte[]{(byte) 0x89, 'P', 'N', 'G', 0, 0, 0, 0}));
        assertEquals("image/webp", SmartTagController.mediaTypeOf(
                new byte[]{'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P'}));
        assertEquals(null, SmartTagController.mediaTypeOf(new byte[]{'G', 'I', 'F'}));
    }
}
