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
        var c = controller(db, new SmartTagTestFakes.FakeAi(),
                new SmartTagTestFakes.FakeMetadata());
        c.resumeJob("job-stale");
        assertTrue(awaitJobStatus(db, "paused"));
        assertEquals("smart-tag.config-changed", lastJobValue(db, "error"));
        assertEquals("fp-old", lastJobValue(db, "fingerprint"));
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
