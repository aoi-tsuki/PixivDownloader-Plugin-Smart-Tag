package top.aoitsuki.pixivdownload.smarttag;

import org.junit.jupiter.api.Test;
import top.sywyar.pixivdownload.ai.AiChatClient;
import top.sywyar.pixivdownload.ai.AiClientException;
import top.sywyar.pixivdownload.ai.AiClientSettings;
import top.sywyar.pixivdownload.ai.model.AiChatMessage;
import top.sywyar.pixivdownload.ai.model.AiChatOptions;
import top.sywyar.pixivdownload.ai.model.AiChatResult;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 不联网的单测：用假 AiChatClient 喂 JSON，验证解析与校验。 */
class SmartTagServiceTest {

    private static AiChatClient stubClient(String jsonContent) {
        return new AiChatClient() {
            @Override
            public boolean isConfigured() {
                return true;
            }

            @Override
            public AiChatResult chat(String callType, List<AiChatMessage> messages,
                                     AiChatOptions options) throws AiClientException {
                return new AiChatResult(jsonContent, "stop", null, null, null);
            }

            @Override
            public AiChatResult chatTest(String callType, AiClientSettings settings,
                                         List<AiChatMessage> messages,
                                         AiChatOptions options) throws AiClientException {
                throw new UnsupportedOperationException("chatTest not used in this test");
            }
        };
    }

    @Test
    void tagOneParsesTagsSummaryAndConfidence() throws AiClientException {
        var service = new SmartTagService(stubClient(
                "{\"tags\": [\"月夜\", \"猫\", \"猫\", \" 治愈 \"], \"summary\": \"月夜下的猫\", \"confidence\": 0.9}"));
        var result = service.tagOne(new SmartTagService.SmartTagInput(
                1L, "月夜", "", List.of("猫"), "画师A"));
        assertEquals(List.of("月夜", "猫", "治愈"), result.tags());
        assertEquals("月夜下的猫", result.summary());
        assertEquals(0.9, result.confidence());
    }

    @Test
    void maxTagsSettingCapsParsedTags() throws AiClientException {
        var ai = stubClient("{\"tags\": [\"一\", \"二\", \"三\", \"四\"], "
                + "\"summary\": \"\", \"confidence\": 0.5}");
        var service = new SmartTagService(ai, null,
                new SmartTagSettings(true, 20, false, 2));
        var result = service.tagOne(new SmartTagService.SmartTagInput(
                1L, "月夜", "", List.of(), "画师A"));
        assertEquals(List.of("一", "二"), result.tags());
    }

    @Test
    void tagOneRejectsBadJson() {
        var service = new SmartTagService(stubClient("这不是 JSON"));
        assertThrows(IllegalArgumentException.class, () -> service.tagOne(
                new SmartTagService.SmartTagInput(1L, "月夜", "", List.of(), "画师A")));
    }

    @Test
    void tagOneRejectsOutOfRangeConfidence() {
        var service = new SmartTagService(stubClient(
                "{\"tags\": [\"月夜\"], \"summary\": \"\", \"confidence\": 1.5}"));
        assertThrows(IllegalArgumentException.class, () -> service.tagOne(
                new SmartTagService.SmartTagInput(1L, "月夜", "", List.of(), "画师A")));
    }

    @Test
    void tagOneRejectsEmptyTags() {
        var service = new SmartTagService(stubClient(
                "{\"tags\": [], \"summary\": \"\", \"confidence\": 0.5}"));
        assertThrows(IllegalArgumentException.class, () -> service.tagOne(
                new SmartTagService.SmartTagInput(1L, "月夜", "", List.of(), "画师A")));
        assertTrue(service.isAvailable());
    }

    private static SmartTagService.SmartTagInput inputWithImage() {
        return new SmartTagService.SmartTagInput(1L, "月夜", "", List.of("猫"), "画师A",
                new SmartTagService.SmartTagInput.Image("image/jpeg",
                        new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 1, 2, 3}));
    }

    @Test
    void tagOneUsesMultimodalWhenImagePresent() throws AiClientException {
        var ai = new SmartTagTestFakes.FakeAi();
        var mm = new SmartTagTestFakes.FakeMultimodal();
        var service = new SmartTagService(ai, new SmartTagTestFakes.FakeServices(mm));
        var result = service.tagOne(inputWithImage());
        assertEquals(List.of("月夜", "猫"), result.tags());
        assertEquals(1, mm.inferCalls);
        assertEquals(0, ai.chatCalls);
        assertEquals(6, mm.uploadedBytes);
        assertEquals(1, mm.closeCalls);
        var request = mm.lastRequest;
        assertEquals(SmartTagService.CALL_TYPE, request.callType());
        assertTrue(request.jsonObject());
        assertEquals("mm-fp-1", request.expectedFingerprint());
        assertEquals(2, request.messages().size());
        var userParts = request.messages().get(1).parts();
        assertEquals(2, userParts.size());
        assertTrue(userParts.get(0).text().contains("月夜"));
        assertTrue(userParts.get(1).media() != null);
    }

    @Test
    void tagOneFallsBackToTextWhenUnsupported() throws AiClientException {
        var ai = new SmartTagTestFakes.FakeAi();
        var mm = new SmartTagTestFakes.FakeMultimodal();
        mm.inferStatus = top.sywyar.pixivdownload.multimodal.api.MultimodalInference.Status.UNSUPPORTED;
        var service = new SmartTagService(ai, new SmartTagTestFakes.FakeServices(mm));
        var result = service.tagOne(inputWithImage());
        assertEquals(List.of("月夜", "猫"), result.tags());
        assertEquals(1, mm.inferCalls);
        assertEquals(1, ai.chatCalls);
    }

    @Test
    void tagOneSurfacesRejectedWithoutFallback() {
        var ai = new SmartTagTestFakes.FakeAi();
        var mm = new SmartTagTestFakes.FakeMultimodal();
        mm.inferStatus = top.sywyar.pixivdownload.multimodal.api.MultimodalInference.Status.REJECTED;
        var service = new SmartTagService(ai, new SmartTagTestFakes.FakeServices(mm));
        var err = assertThrows(SmartTagAiException.class, () -> service.tagOne(inputWithImage()));
        assertEquals("smart-tag.ai-rejected", err.errorKey());
        assertEquals(0, ai.chatCalls);
        assertEquals(1, mm.closeCalls);
    }

    @Test
    void tagOneUsesTextWhenNoImageOrProviderAbsent() throws AiClientException {
        var ai = new SmartTagTestFakes.FakeAi();
        var mm = new SmartTagTestFakes.FakeMultimodal();
        var withProvider = new SmartTagService(ai, new SmartTagTestFakes.FakeServices(mm));
        withProvider.tagOne(new SmartTagService.SmartTagInput(1L, "月夜", "", List.of(), "画师A"));
        assertEquals(0, mm.inferCalls);
        assertEquals(1, ai.chatCalls);

        var noProvider = new SmartTagService(ai, new SmartTagTestFakes.FakeServices(null));
        noProvider.tagOne(inputWithImage());
        assertEquals(2, ai.chatCalls);
    }

    @Test
    void tagOneReuploadsOnceWhenMediaUnavailable() throws AiClientException {
        var ai = new SmartTagTestFakes.FakeAi();
        var mm = new SmartTagTestFakes.FakeMultimodal();
        mm.mediaUnavailableTimes = 1;
        var service = new SmartTagService(ai, new SmartTagTestFakes.FakeServices(mm));
        var result = service.tagOne(inputWithImage());
        assertEquals(List.of("月夜", "猫"), result.tags());
        assertEquals(2, mm.openCalls);
        assertEquals(2, mm.inferCalls);
        assertEquals(2, mm.closeCalls);
    }
}
