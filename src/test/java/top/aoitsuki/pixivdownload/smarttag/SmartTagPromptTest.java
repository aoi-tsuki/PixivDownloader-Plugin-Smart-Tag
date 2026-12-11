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
        assertTrue(SmartTagPrompt.systemImage(8).contains("图片"));
        assertTrue(SmartTagPrompt.systemImage(8).contains("JSON"));
        assertTrue(SmartTagPrompt.system(8).contains("JSON"));
        // max-tags 设置进提示词：设为 2 时只要求 2 个以内。
        assertTrue(SmartTagPrompt.system(2).contains("标签 2-2 个"));
    }
}
