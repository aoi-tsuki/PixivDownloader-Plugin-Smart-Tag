package top.aoitsuki.pixivdownload.smarttag;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 不联网的单测：批量会话的 bind / 指纹校验 / 配置变了就停。 */
class SmartTagBatchSessionTest {

    private static SmartTagService.SmartTagInput input() {
        return new SmartTagService.SmartTagInput(1L, "月夜", "", List.of("猫"), "画师A");
    }

    @Test
    void beginBatchBindsAndChatBoundUsesFingerprint() throws Exception {
        var ai = new SmartTagTestFakes.FakeAi();
        var service = new SmartTagService(ai);
        var session = service.beginBatch();
        assertEquals("fp-1", session.fingerprint());
        assertFalse(session.isStale());
        var result = session.tagOne(input());
        assertEquals(List.of("月夜", "猫"), result.tags());
        assertEquals("fp-1", ai.lastChatBoundFingerprint);
        assertEquals(1, ai.chatBoundCalls);
    }

    @Test
    void tagOneRefusesWhenFingerprintChanged() throws Exception {
        var ai = new SmartTagTestFakes.FakeAi();
        var service = new SmartTagService(ai);
        var session = service.beginBatch();
        ai.fingerprint = "fp-2";
        assertTrue(session.isStale());
        assertThrows(IllegalStateException.class, () -> session.tagOne(input()));
        assertEquals(0, ai.chatBoundCalls);
    }

    @Test
    void beginBatchFailsWhenAiNotConfigured() {
        var ai = new SmartTagTestFakes.FakeAi();
        ai.configured = false;
        assertThrows(IllegalStateException.class, () -> new SmartTagService(ai).beginBatch());
    }

    @Test
    void beginBatchFailsWhenBindUnsupported() {
        var ai = new SmartTagTestFakes.FakeAi();
        ai.bindSupported = false;
        assertThrows(IllegalStateException.class, () -> new SmartTagService(ai).beginBatch());
    }

    private static SmartTagService.SmartTagInput inputWithImage() {
        return new SmartTagService.SmartTagInput(1L, "月夜", "", List.of("猫"), "画师A",
                new SmartTagService.SmartTagInput.Image("image/png",
                        new byte[]{(byte) 0x89, 'P', 'N', 'G'}));
    }

    @Test
    void multimodalSessionUsesCapabilitiesFingerprint() throws Exception {
        var ai = new SmartTagTestFakes.FakeAi();
        var mm = new SmartTagTestFakes.FakeMultimodal();
        var service = new SmartTagService(ai, new SmartTagTestFakes.FakeServices(mm));
        var session = service.beginBatch();
        assertEquals("mm-fp-1", session.fingerprint());
        assertFalse(session.isStale());
        var result = session.tagOne(inputWithImage());
        assertEquals(List.of("月夜", "猫"), result.tags());
        assertEquals("mm-fp-1", mm.lastRequest.expectedFingerprint());
        assertEquals(0, ai.chatBoundCalls);
    }

    @Test
    void multimodalSessionPausesWhenFingerprintChanged() throws Exception {
        var ai = new SmartTagTestFakes.FakeAi();
        var mm = new SmartTagTestFakes.FakeMultimodal();
        var service = new SmartTagService(ai, new SmartTagTestFakes.FakeServices(mm));
        var session = service.beginBatch();
        mm.fingerprint = "mm-fp-2";
        assertTrue(session.isStale());
        assertThrows(IllegalStateException.class, () -> session.tagOne(inputWithImage()));
        assertEquals(0, mm.inferCalls);
    }

    @Test
    void multimodalSessionFallsBackToTextWithoutImage() throws Exception {
        var ai = new SmartTagTestFakes.FakeAi();
        var mm = new SmartTagTestFakes.FakeMultimodal();
        // 多模态与纯文本共用同一份 AI 配置指纹。
        ai.fingerprint = mm.fingerprint;
        var service = new SmartTagService(ai, new SmartTagTestFakes.FakeServices(mm));
        var session = service.beginBatch();
        var result = session.tagOne(input());
        assertEquals(List.of("月夜", "猫"), result.tags());
        assertEquals(0, mm.inferCalls);
        // 降级纯文本同样受会话指纹约束：走 chatBound，不走无绑定 chat。
        assertEquals(0, ai.chatCalls);
        assertEquals(1, ai.chatBoundCalls);
        assertEquals("mm-fp-1", ai.lastChatBoundFingerprint);
    }

    @Test
    void multimodalFallbackPausesWhenTextFingerprintDiffers() {
        var ai = new SmartTagTestFakes.FakeAi();
        var mm = new SmartTagTestFakes.FakeMultimodal();
        var service = new SmartTagService(ai, new SmartTagTestFakes.FakeServices(mm));
        var session = service.beginBatch();
        // 纯文本指纹（fp-1）与会话记录的多模态指纹（mm-fp-1）不一致：暂停，不调用。
        assertThrows(IllegalStateException.class, () -> session.tagOne(input()));
        assertEquals(0, ai.chatCalls);
        assertEquals(0, ai.chatBoundCalls);
    }

    @Test
    void beginBatchWithExpectedFingerprintRejectsChangedConfig() {
        var ai = new SmartTagTestFakes.FakeAi();
        var service = new SmartTagService(ai);
        assertEquals("fp-1", service.beginBatch("fp-1").fingerprint());
        var err = assertThrows(IllegalStateException.class,
                () -> service.beginBatch("fp-old"));
        assertEquals("smart-tag.config-changed", err.getMessage());
    }
}
