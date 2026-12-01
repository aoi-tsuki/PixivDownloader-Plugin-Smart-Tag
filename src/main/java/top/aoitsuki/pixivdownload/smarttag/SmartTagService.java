package top.aoitsuki.pixivdownload.smarttag;

import top.sywyar.pixivdownload.ai.AiChatClient;
import top.sywyar.pixivdownload.ai.AiClientException;
import top.sywyar.pixivdownload.ai.model.AiChatMessage;
import top.sywyar.pixivdownload.ai.model.AiChatOptions;
import top.sywyar.pixivdownload.ai.model.AiChatResult;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 智能标签服务（骨架，核心调用逻辑已按主仓库的 AiChatClient 接口写好）。
 *
 * <p>关键点，来自主仓库核对：
 * <ul>
 *   <li>{@code AiChatClient.chat(callType, messages, options)} 是纯文本聊天，
 *       {@code AiChatMessage} 只有 {@code role} + 文本 {@code content}，没有图片输入。</li>
 *   <li>持久批量任务要先 {@code bind()} 固定本次执行的客户端，并用
 *       {@code configurationFingerprint()} 做中断恢复校验；配置变了就暂停并保留检查点。</li>
 *   <li>{@code AiChatOptions.json()} 要求模型返回 JSON 对象，便于解析标签列表。</li>
 * </ul>
 */
public class SmartTagService {

    public static final String CALL_TYPE = "smart-tag.v1";

    private final AiChatClient ai;

    public SmartTagService(AiChatClient ai) {
        this.ai = ai;
    }

    public boolean isAvailable() {
        return ai != null && ai.isConfigured();
    }

    /**
     * 开始一次持久批量任务：固定本次执行的 AI 客户端并记下配置指纹。
     *
     * <p>按翻译插件的模式：{@code bind()} 拿到的客户端只供本次执行使用，不得持久化或跨重启保存；
     * {@code configurationFingerprint()} 是中断恢复校验用的配置身份，不含凭据。
     * 绑定不支持或能力缺席时抛 {@link IllegalStateException}，调用方应暂停任务并保留检查点。
     */
    public SmartTagBatchSession beginBatch() {
        if (!isAvailable()) {
            throw new IllegalStateException("smart-tag.ai-unavailable");
        }
        var bound = ai.bind()
                .orElseThrow(() -> new IllegalStateException("smart-tag.ai-bind-unavailable"));
        return new SmartTagBatchSession(bound, ai, ai.configurationFingerprint().orElse(null));
    }

    /** 打标签用的消息列表（系统提示词 + 作品文本），单次与批量共用。 */
    static List<AiChatMessage> messagesFor(SmartTagInput input) {
        return List.of(
                AiChatMessage.system(SmartTagPrompt.SYSTEM),
                AiChatMessage.user(SmartTagPrompt.forWork(input)));
    }

    /**
     * 给一件作品打标签。输入只用文本：标题、简介、Pixiv 原生标签、作者。
     * 不传图片、不改写 Pixiv 原生标签。
     */
    public SmartTagResult tagOne(SmartTagInput input) throws AiClientException {
        if (!isAvailable()) {
            throw new IllegalStateException("smart-tag.ai-unavailable");
        }
        // 持久任务调用方应先 beginBatch() 拿到绑定会话；这里是单次调用，沿用翻译插件的单次模式。
        var result = ai.chat(
                CALL_TYPE,
                messagesFor(input),
                AiChatOptions.json());
        return SmartTagResult.parse(result);
    }

    /** 批量任务入口：调用方按每批写检查点，配置指纹变了就停。见 README。 */
    public record SmartTagInput(
            long artworkId,
            String title,
            String description,
            List<String> pixivTags,
            String authorName) {
    }

    /** 解析 AI 返回的 JSON：{"tags": [...], "summary": "...", "confidence": 0.0-1.0}。 */
    public record SmartTagResult(List<String> tags, String summary, double confidence) {
        private static final ObjectMapper MAPPER = new ObjectMapper();

        static SmartTagResult parse(AiChatResult aiResult) {
            if (aiResult == null || aiResult.content() == null || aiResult.content().isBlank()) {
                throw new IllegalArgumentException("smart-tag.empty-ai-result");
            }
            final JsonNode root;
            try {
                root = MAPPER.readTree(aiResult.content());
            } catch (JacksonException e) {
                throw new IllegalArgumentException("smart-tag.bad-ai-json", e);
            }
            if (!root.isObject()) {
                throw new IllegalArgumentException("smart-tag.bad-ai-json");
            }
            // 标签：去空白、按小写去重（中文不受影响）、保留首次出现顺序，最多 8 个。
            var seen = new LinkedHashSet<String>();
            var tags = new ArrayList<String>();
            var tagsNode = root.get("tags");
            if (tagsNode != null && tagsNode.isArray()) {
                for (var node : tagsNode) {
                    if (!node.isTextual()) {
                        continue;
                    }
                    var tag = node.asString().strip();
                    if (tag.isEmpty() || !seen.add(tag.toLowerCase(java.util.Locale.ROOT))) {
                        continue;
                    }
                    tags.add(tag);
                    if (tags.size() >= 8) {
                        break;
                    }
                }
            }
            if (tags.isEmpty()) {
                throw new IllegalArgumentException("smart-tag.no-tags");
            }
            var summaryNode = root.get("summary");
            var summary = summaryNode != null && summaryNode.isTextual()
                    ? summaryNode.asString().strip() : "";
            var confidenceNode = root.get("confidence");
            double confidence = confidenceNode != null && confidenceNode.isNumber()
                    ? confidenceNode.asDouble() : 0.0;
            if (Double.isNaN(confidence) || confidence < 0.0 || confidence > 1.0) {
                throw new IllegalArgumentException("smart-tag.bad-confidence");
            }
            return new SmartTagResult(List.copyOf(tags), summary, confidence);
        }
    }
}
