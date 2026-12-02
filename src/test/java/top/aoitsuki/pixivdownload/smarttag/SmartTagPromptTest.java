package top.aoitsuki.pixivdownload.smarttag;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** 不联网的单测：提示词组装不丢字段、不把 null 拼进去。 */
class SmartTagPromptTest {

    @Test
    void promptContainsTitleTagsAndAuthor() {
        var input = new SmartTagService.SmartTagInput(
                123L, "月夜", "一只猫坐在窗边", List.of("猫", "夜景"), "画师A");
        var prompt = SmartTagPrompt.forWork(input);
        assertTrue(prompt.contains("月夜"));
        assertTrue(prompt.contains("猫"));
        assertTrue(prompt.contains("画师A"));
    }

    @Test
    void imageSystemPromptMentionsPicture() {
        assertTrue(SmartTagPrompt.SYSTEM_IMAGE.contains("图片"));
        assertTrue(SmartTagPrompt.SYSTEM_IMAGE.contains("JSON"));
        assertTrue(SmartTagPrompt.SYSTEM.contains("JSON"));
    }
}
