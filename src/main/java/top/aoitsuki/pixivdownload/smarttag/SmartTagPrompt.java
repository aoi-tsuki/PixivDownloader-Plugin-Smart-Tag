package top.aoitsuki.pixivdownload.smarttag;

/** 打标签用的提示词：看图版与纯文本版共用同一套 JSON 输出约定。 */
public final class SmartTagPrompt {

    private SmartTagPrompt() {
    }

    private static String outputRules(int maxTags) {
        int max = Math.min(8, Math.max(1, maxTags));
        return """
                只返回一个 JSON 对象：{"tags": ["标签1", "标签2"], "summary": "一句话简介", "confidence": 0.0-1.0}。
                标签 %d-%d 个，中文为主，保留人名 / 专有名词原文；不要重复 Pixiv 原生标签的原样照抄，
                要补的是“主题、氛围、画风、用途”这类原生标签没覆盖的维度。
                """.formatted(Math.min(3, max), max);
    }

    /** 看图打标签：图片是作品第一页，文本只作辅助。 */
    public static String systemImage(int maxTags) {
        return """
                你是 Pixiv 作品的标签助手。附带的图片是作品第一页，请主要根据画面内容判断，
                标题、简介、Pixiv 原生标签和作者只作辅助；画面与文本不一致时以画面为准。
                不要编造画面里没有的信息，不要输出色情或违规内容。
                """ + outputRules(maxTags);
    }

    /** 纯文本打标签：没有图片可用时的降级路径。 */
    public static String system(int maxTags) {
        return """
                你是 Pixiv 作品的标签助手。只根据给出的标题、简介、Pixiv 原生标签和作者来判断，
                不要编造画面里没有的信息，不要输出色情或违规内容。
                """ + outputRules(maxTags);
    }

    public static String forWork(SmartTagService.SmartTagInput input) {
        return """
                标题：%s
                简介：%s
                Pixiv 原生标签：%s
                作者：%s
                """.formatted(
                nullToEmpty(input.title()),
                nullToEmpty(input.description()),
                String.join("、", input.pixivTags()),
                nullToEmpty(input.authorName()));
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
