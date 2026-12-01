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
}
