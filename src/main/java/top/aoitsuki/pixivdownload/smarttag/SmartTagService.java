package top.aoitsuki.pixivdownload.smarttag;

import top.sywyar.pixivdownload.ai.AiChatClient;
import top.sywyar.pixivdownload.ai.AiClientException;
import top.sywyar.pixivdownload.ai.model.AiChatMessage;
import top.sywyar.pixivdownload.ai.model.AiChatOptions;
import top.sywyar.pixivdownload.ai.model.AiChatResult;
import top.sywyar.pixivdownload.multimodal.api.MultimodalInference;
import top.sywyar.pixivdownload.plugin.api.service.PluginServices;
import top.sywyar.pixivdownload.plugin.api.service.ServiceAccessException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * 智能标签服务：优先看图打标签，没有图片能力时降级为纯文本。
 *
 * <p>两条路径，共用同一份用户 AI 配置（AI 插件的服务商 / 模型 / 凭据，本插件不接触密钥）：
 * <ul>
 *   <li><b>多模态（主路径）</b>：经契约 {@code multimodal-inference-contract} 的
 *       {@link MultimodalInference} 把作品第一页图片 + 标题 / 简介 / 原生标签 / 作者
 *       一起发给模型。每次操作前用 {@code PluginServices.find} 检查提供者，
 *       按 {@code capabilities()} 的上限校验图片与文本，上传句柄在 finally 里关闭。</li>
 *   <li><b>纯文本（降级）</b>：提供者缺席、AI 未配置、作品没有可用图片，或提供者返回
 *       {@code UNSUPPORTED} 时，走 {@link AiChatClient} 只用文本打标签（0.1.0 的行为）。
 *       {@code REJECTED} 等明确失败不降级、不自动重试，按状态抛
 *       {@link SmartTagAiException}。</li>
 * </ul>
 *
 * <p>持久批量任务在 {@link #beginBatch()} 时记下配置指纹（多模态用
 * {@code capabilities().fingerprint()}，纯文本用 {@code configurationFingerprint()}），
 * 恢复 / 继续时以 {@code expectedFingerprint} 校验；配置变了就暂停并保留检查点，
 * 不静默用新配置重跑。
 */
public class SmartTagService {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(SmartTagService.class);

    public static final String CALL_TYPE = "smart-tag.v1";

    private final AiChatClient ai;
    private final PluginServices services;
    private final SmartTagProperties properties;

    public SmartTagService(AiChatClient ai, PluginServices services) {
        this(ai, services, SmartTagSettings.defaults());
    }

    public SmartTagService(AiChatClient ai, PluginServices services,
                           SmartTagSettings settings) {
        this(ai, services, new SmartTagProperties(settings));
    }

    public SmartTagService(AiChatClient ai, PluginServices services,
                           SmartTagProperties properties) {
        this.ai = ai;
        this.services = services;
        this.properties = properties;
    }

    /** 只有纯文本客户端的构造（多模态提供者缺席时的等价形态）。 */
    public SmartTagService(AiChatClient ai) {
        this(ai, null);
    }

    /** 多模态或纯文本任一路径可用即可打标签。 */
    public boolean isAvailable() {
        return multimodal() != null || textAvailable();
    }

    /** 多模态提供者在场且已配置（调用方据此决定要不要准备图片）。 */
    public boolean multimodalReady() {
        return multimodal() != null;
    }

    private boolean textAvailable() {
        return ai != null && ai.isConfigured();
    }

    /**
     * 当前可用的多模态提供者：缺席、未配置或代理已失效时返回 null。
     * 多个提供者（AMBIGUOUS）不猜，同样按不可用处理并降级纯文本。
     */
    private MultimodalInference multimodal() {
        if (services == null) {
            return null;
        }
        try {
            var inference = services.find(SmartTagPlugin.MULTIMODAL_KEY).orElse(null);
            if (inference == null || !inference.capabilities().configured()) {
                return null;
            }
            return inference;
        } catch (ServiceAccessException e) {
            return null;
        }
    }

    /**
     * 开始一次持久批量任务并记下配置指纹。
     *
     * <p>多模态可用时走多模态会话；否则退到纯文本会话（{@code bind()} 固定本次执行
     * 的客户端）。两条路径都不可用、或纯文本绑定不支持时抛
     * {@link IllegalStateException}，调用方应暂停任务并保留检查点。
     */
    public SmartTagBatchSession beginBatch() {
        return beginBatch(null);
    }

    /**
     * 恢复持久批量任务时开始会话：{@code expectedFingerprint} 是检查点里记录的
     * 配置指纹。当前配置与它不一致（或记录了指纹但当前无可用路径）时抛
     * {@link IllegalStateException}（{@code smart-tag.config-changed}），
     * 调用方应暂停任务并保留检查点，等用户确认后再决定是否用新配置重跑，
     * 不得静默用新配置继续、把结果记在旧指纹名下。
     */
    /**
     * 当前配置身份（多模态优先，与 {@link #beginBatch(String)} 选路一致）：
     * 批量任务受理时用它固定并持久化指纹，排队期间配置变了也不会被静默
     * 换用。没有可用路径或提供者不给可验证指纹时返回 null，调用方应把
     * 任务置为暂停等待明确处理，而不是先受理、执行时再决定用哪套配置。
     */
    public String currentFingerprint() {
        var inference = multimodal();
        if (inference != null) {
            String fingerprint = inference.capabilities().fingerprint();
            return fingerprint == null || fingerprint.isBlank() ? null : fingerprint;
        }
        if (!textAvailable()) {
            return null;
        }
        return ai.configurationFingerprint()
                .filter(f -> !f.isBlank()).orElse(null);
    }

    public SmartTagBatchSession beginBatch(String expectedFingerprint) {
        var inference = multimodal();
        if (inference != null) {
            String fingerprint = inference.capabilities().fingerprint();
            if (fingerprint == null || fingerprint.isBlank()) {
                // 持久任务没有可验证的配置身份就不能发请求：暂停等明确处理，
                // 不退回无绑定调用。
                throw new IllegalStateException("smart-tag.config-unverifiable");
            }
            if (expectedFingerprint != null && !expectedFingerprint.equals(fingerprint)) {
                throw new IllegalStateException("smart-tag.config-changed");
            }
            // 会话开始时就绑定降级用的文本客户端（无图作品时用）：
            // 绑定不支持 / 未配置时 bound 为 null，降级时暂停，
            // 不在执行中途重新取得当前活动客户端。
            AiChatClient bound = null;
            if (textAvailable()) {
                bound = ai.bind().orElse(null);
            }
            return SmartTagBatchSession.multimodal(this, fingerprint, bound, ai);
        }
        if (!textAvailable()) {
            throw new IllegalStateException(expectedFingerprint != null
                    ? "smart-tag.config-changed" : "smart-tag.ai-unavailable");
        }
        String fingerprint = ai.configurationFingerprint().orElse(null);
        if (fingerprint == null || fingerprint.isBlank()) {
            throw new IllegalStateException("smart-tag.config-unverifiable");
        }
        if (expectedFingerprint != null && !expectedFingerprint.equals(fingerprint)) {
            throw new IllegalStateException("smart-tag.config-changed");
        }
        var bound = ai.bind()
                .orElseThrow(() -> new IllegalStateException("smart-tag.ai-bind-unavailable"));
        return SmartTagBatchSession.text(this, bound, ai, fingerprint);
    }

    /** 批量会话的指纹是否已失效（配置变了或提供者撤回 = 本次任务应暂停）。 */
    boolean isSessionStale(SmartTagBatchSession.Mode mode, String fingerprint,
                           AiChatClient textSource) {
        if (fingerprint == null || fingerprint.isBlank()) {
            return true;
        }
        return switch (mode) {
            case MULTIMODAL -> {
                var inference = multimodal();
                yield inference == null
                        || !Objects.equals(inference.capabilities().fingerprint(), fingerprint);
            }
            case TEXT -> !Objects.equals(
                    textSource.configurationFingerprint().orElse(null), fingerprint);
        };
    }

    /**
     * 给一件作品打标签：有图片且多模态可用时看图，否则纯文本。
     * 不改写 Pixiv 原生标签。
     */
    public SmartTagResult tagOne(SmartTagInput input) throws AiClientException {
        var inference = multimodal();
        if (inference != null && input.image() != null) {
            var result = tagWithImage(inference, input, inference.capabilities().fingerprint());
            if (result != null) {
                return result;
            }
            // UNSUPPORTED / 能力上限不允许这张图：降级纯文本（契约建议换用其它输入）。
        }
        return tagWithText(input, null, null);
    }

    /** 批量会话内打标签：指纹校验由会话先行，这里按会话模式执行。 */
    SmartTagResult tagOneInSession(SmartTagBatchSession session, SmartTagInput input)
            throws AiClientException {
        return switch (session.mode()) {
            case MULTIMODAL -> {
                var inference = multimodal();
                if (inference == null) {
                    throw new IllegalStateException("smart-tag.config-changed");
                }
                if (input.image() != null) {
                    var result = tagWithImage(inference, input, session.fingerprint());
                    if (result != null) {
                        yield result;
                    }
                }
                // 本件没有可用图片或提供者不支持：降级纯文本，但仍受会话指纹约束——
                // 先确认纯文本路径的配置指纹与会话记录一致，再以 chatBound 绑定调用，
                // 避免用已变更的配置生成结果、却记在旧指纹名下。
                yield tagWithTextInMultimodalSession(session, input);
            }
            case TEXT -> tagWithText(input, session.boundTextClient(), session.fingerprint());
        };
    }

    /**
     * 多模态会话内降级纯文本：纯文本客户端的配置指纹必须与会话记录的指纹一致，
     * 且以 {@code chatBound} 做配置身份校验；指纹不一致或纯文本不可用时按配置变化
     * 暂停（{@code smart-tag.config-changed}），不绕过检查点约束。
     */
    private SmartTagResult tagWithTextInMultimodalSession(SmartTagBatchSession session,
                                                          SmartTagInput input)
            throws AiClientException {
        String fingerprint = session.fingerprint();
        var bound = session.boundTextClient();
        var source = session.textSource();
        if (fingerprint == null || bound == null || source == null
                || !fingerprint.equals(source.configurationFingerprint().orElse(null))) {
            throw new IllegalStateException("smart-tag.config-changed");
        }
        return tagWithText(input, bound, fingerprint);
    }

    /**
     * 看图打标签。返回 null 表示应降级纯文本（UNSUPPORTED 或能力上限不允许）；
     * 配置变化抛 {@link IllegalStateException}（暂停信号），其余失败状态抛
     * {@link SmartTagAiException}。
     */
    private SmartTagResult tagWithImage(MultimodalInference inference, SmartTagInput input,
                                        String expectedFingerprint) {
        var caps = inference.capabilities();
        var image = input.image();
        String system = SmartTagPrompt.systemImage(properties.snapshot().maxTags());
        String user = SmartTagPrompt.forWork(input);
        if (!caps.mediaTypes().contains(image.mediaType())
                || caps.maxMediaPerRequest() < 1
                || image.bytes().length == 0
                || image.bytes().length > caps.maxMediaBytes()
                || image.bytes().length > caps.maxRequestMediaBytes()
                || caps.maxMessages() < 2
                || caps.maxParts() < 3
                || system.length() + user.length() > caps.maxTextChars()) {
            return null;
        }
        // MEDIA_UNAVAILABLE（句柄失效）按契约重新上传一次；其余状态不重试。
        for (int attempt = 0; attempt < 2; attempt++) {
            var upload = inference.open(image.mediaType(), image.bytes().length);
            if (upload.status() != MultimodalInference.Status.OK) {
                return onStatus(upload.status());
            }
            try {
                byte[] bytes = image.bytes();
                for (int offset = 0; offset < bytes.length; offset += MultimodalInference.CHUNK_BYTES) {
                    var appended = inference.append(upload.media(), offset, Arrays.copyOfRange(
                            bytes, offset, Math.min(bytes.length, offset + MultimodalInference.CHUNK_BYTES)));
                    if (appended != MultimodalInference.Status.OK) {
                        return onStatus(appended);
                    }
                }
                var messages = List.of(
                        new MultimodalInference.Message(MultimodalInference.Role.SYSTEM,
                                List.of(new MultimodalInference.Part(system, null))),
                        new MultimodalInference.Message(MultimodalInference.Role.USER, List.of(
                                new MultimodalInference.Part(user, null),
                                new MultimodalInference.Part(null, upload.media()))));
                var result = inference.infer(new MultimodalInference.Request(
                        CALL_TYPE, messages, null, true, expectedFingerprint));
                if (result.status() == MultimodalInference.Status.MEDIA_UNAVAILABLE && attempt == 0) {
                    continue;
                }
                if (result.status() != MultimodalInference.Status.OK) {
                    return onStatus(result.status());
                }
                return SmartTagResult.parse(result.text(), properties.snapshot().maxTags());
            } finally {
                try {
                    inference.close(upload.media());
                } catch (ServiceAccessException failure) {
                    // 关闭句柄失败不掩盖推理结果：结果已拿到（或降级信号
                    // 已决定），抛错会丢已付费结果、恢复重复计费。
                    log.warn("smart-tag media close failed reason={}",
                            failure.reason());
                }
            }
        }
        throw new SmartTagAiException(MultimodalInference.Status.MEDIA_UNAVAILABLE);
    }

    /** 状态分流：可降级的返回 null，配置变化转暂停信号，其余抛带状态的异常。 */
    private SmartTagResult onStatus(MultimodalInference.Status status) {
        return switch (status) {
            case UNSUPPORTED, NOT_CONFIGURED -> null;
            case CONFIG_CHANGED -> throw new IllegalStateException("smart-tag.config-changed");
            default -> throw new SmartTagAiException(status);
        };
    }

    /**
     * 纯文本打标签。{@code bound} 非空时是批量会话的绑定客户端，
     * 指纹非空时走 {@code chatBound} 做配置身份校验。
     */
    private SmartTagResult tagWithText(SmartTagInput input, AiChatClient bound, String fingerprint)
            throws AiClientException {
        var client = bound != null ? bound : ai;
        if (client == null || !client.isConfigured()) {
            throw new IllegalStateException("smart-tag.ai-unavailable");
        }
        var messages = messagesFor(input);
        if (bound != null && (fingerprint == null || fingerprint.isBlank())) {
            // 批量会话的绑定客户端没有可验证指纹时不退回普通 chat()：
            // 那会绕过配置身份校验、把结果记在未知配置名下。
            throw new IllegalStateException("smart-tag.config-unverifiable");
        }
        var result = fingerprint != null
                ? client.chatBound(fingerprint, CALL_TYPE, messages, AiChatOptions.json())
                : client.chat(CALL_TYPE, messages, AiChatOptions.json());
        return SmartTagResult.parse(result, properties.snapshot().maxTags());
    }

    /** 纯文本消息列表（系统提示词 + 作品文本）。 */
    List<AiChatMessage> messagesFor(SmartTagInput input) {
        return List.of(
                AiChatMessage.system(SmartTagPrompt.system(properties.snapshot().maxTags())),
                AiChatMessage.user(SmartTagPrompt.forWork(input)));
    }

    /** 打标签输入：作品文本 + 可选的第一页图片（没有可用图片时为 null）。 */
    public record SmartTagInput(
            long artworkId,
            String title,
            String description,
            List<String> pixivTags,
            String authorName,
            Image image) {

        public SmartTagInput(long artworkId, String title, String description,
                             List<String> pixivTags, String authorName) {
            this(artworkId, title, description, pixivTags, authorName, null);
        }

        /** 一张待上传的图片：媒体类型（image/jpeg 等）+ 原始字节。 */
        public record Image(String mediaType, byte[] bytes) {
        }
    }

    /** 解析 AI 返回的 JSON：{"tags": [...], "summary": "...", "confidence": 0.0-1.0}。 */
    public record SmartTagResult(List<String> tags, String summary, double confidence) {
        private static final ObjectMapper MAPPER = new ObjectMapper();

        /**
         * 解析 JSON 对象：容忍 ```json 围栏与前后缀说明文字（不遵守
         * JSON 模式的服务商常这样输出）。逐个 { 作为候选起点尝试，
         * 前缀里的 {示例} 不会挡住真正的对象；取第一个能解析成
         * 含 tags 的对象。
         */
        private static JsonNode readJsonObject(String content) {
            JsonNode nestedFallback = null;
            for (int start = content.indexOf('{'); start >= 0; ) {
                int next = content.indexOf('{', start + 1);
                try (var parser = MAPPER.createParser(content.substring(start))) {
                    // 只读第一个完整对象，后缀文字不影响解析。
                    var node = MAPPER.reader()
                            .without(tools.jackson.databind.DeserializationFeature
                                    .FAIL_ON_TRAILING_TOKENS)
                            .readTree(parser);
                    if (node != null && node.isObject()
                            && hasUsableTags(node) && hasValidConfidence(node)) {
                        return node;
                    }
                    long end = parser.currentLocation().getCharOffset();
                    if (end > 0) {
                        // 候选被拒后跳过其内部的 {：嵌套示例对象
                        // {"example":{"tags":[...]}} 不顶替后面的真正
                        // 结果；但记下可用嵌套候选作兜底，后面没有
                        // 顶层真结果时包装对象 {"result":{...}} 也能用。
                        // 兜底记最后一个可用嵌套候选：示例在前、真
                        // 结果在后时用真结果的，同一包装内也一样。
                        var nested = lastUsableNested(
                                content, start + 1, start + (int) end);
                        if (nested != null) {
                            nestedFallback = nested;
                        }
                        next = content.indexOf('{', start + (int) end);
                    }
                } catch (JacksonException ignored) {
                    // 不是这个起点，试下一个 {
                }
                start = next;
            }
            if (nestedFallback != null) {
                return nestedFallback;
            }
            throw new IllegalArgumentException("smart-tag.bad-ai-json");
        }

        /**
         * 在 [from, to) 内找最后一个可用的嵌套对象候选。
         * 同一包装内示例在前、真结果在后
         * （{"example":{...},"result":{...}}）时用真结果的；
         * 命中可用候选后跳过其内部，候选里再嵌的对象不顶替它。
         */
        private static JsonNode lastUsableNested(String content, int from, int to) {
            JsonNode fallback = null;
            for (int start = content.indexOf('{', from);
                    start >= 0 && start < to; ) {
                int next = content.indexOf('{', start + 1);
                try (var parser = MAPPER.createParser(content.substring(start))) {
                    var node = MAPPER.reader()
                            .without(tools.jackson.databind.DeserializationFeature
                                    .FAIL_ON_TRAILING_TOKENS)
                            .readTree(parser);
                    if (node != null && node.isObject()
                            && hasUsableTags(node) && hasValidConfidence(node)) {
                        fallback = node;
                        long end = parser.currentLocation().getCharOffset();
                        if (end > 0) {
                            next = content.indexOf('{', start + (int) end);
                        }
                    }
                } catch (JacksonException ignored) {
                    // 继续找
                }
                start = next;
            }
            return fallback;
        }

        /** 候选 confidence 须合法或缺省，非法示例不挡真正结果。 */
        private static boolean hasValidConfidence(JsonNode node) {
            Double value = confidenceValue(node);
            return value == null
                    || (!Double.isNaN(value) && value >= 0.0 && value <= 1.0);
        }

        /**
         * confidence 取值：数字直接取，字符串数字解析（不静默变 0，
         * 先去全部不可见字符并 NFKC，全角数字、内部零宽都能解析，
         * 再按十进制格式校验，0.9d / 十六进制浮点不算），缺省或
         * null 返回 null，非数字字符串返回 NaN 视为非法。
         */
        private static Double confidenceValue(JsonNode node) {
            var confidence = node.get("confidence");
            if (confidence == null || confidence.isNull()) {
                return null;
            }
            if (confidence.isNumber()) {
                return confidence.asDouble();
            }
            if (confidence.isTextual()) {
                String cleaned = java.text.Normalizer.normalize(
                        SmartTagStore.removeInvisibleChars(confidence.asString()),
                        java.text.Normalizer.Form.NFKC);
                if (!cleaned.matches(
                        "[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?")) {
                    return Double.NaN;
                }
                return Double.parseDouble(cleaned);
            }
            return Double.NaN;
        }


        /** 候选对象须含可用标签数组，示例对象 {"tags": []} 不算。 */
        private static boolean hasUsableTags(JsonNode node) {
            var tags = node.get("tags");
            if (tags == null || !tags.isArray()) {
                return false;
            }
            for (var tag : tags) {
                if (tag.isTextual()
                        && !SmartTagStore.normalize(tag.asString()).isEmpty()) {
                    return true;
                }
            }
            return false;
        }

        static SmartTagResult parse(AiChatResult aiResult, int maxTags) {
            return parse(aiResult == null ? null : aiResult.content(), maxTags);
        }

        static SmartTagResult parse(String content, int maxTags) {
            if (content == null || content.isBlank()) {
                throw new IllegalArgumentException("smart-tag.empty-ai-result");
            }
            final JsonNode root = readJsonObject(content);
            // 标签：去空白、按归一化名去重（NFKC + 小写，与落库一致，
            // Ｃａｔ 与 cat 不重复占名额）、保留首次出现顺序，
            // 最多保留设置里的 maxTags 个。
            var seen = new LinkedHashSet<String>();
            var tags = new ArrayList<String>();
            var tagsNode = root.get("tags");
            if (tagsNode != null && tagsNode.isArray()) {
                for (var node : tagsNode) {
                    if (!node.isTextual()) {
                        continue;
                    }
                    var tag = SmartTagStore.trimDisplayName(node.asString());
                    String normalized = SmartTagStore.normalize(tag);
                    // 归一化后为空（如不换行空格）跳过，不占名额、
                    // 不让付费结果落库时整件被静默丢弃。
                    if (normalized.isEmpty() || !seen.add(normalized)) {
                        continue;
                    }
                    tags.add(tag);
                    if (tags.size() >= Math.max(1, maxTags)) {
                        break;
                    }
                }
            }
            if (tags.isEmpty()) {
                throw new IllegalArgumentException("smart-tag.no-tags");
            }
            var summaryNode = root.get("summary");
            var summary = summaryNode != null && summaryNode.isTextual()
                    ? SmartTagStore.trimDisplayName(summaryNode.asString()) : "";
            Double parsedConfidence = confidenceValue(root);
            double confidence = parsedConfidence == null ? 0.0 : parsedConfidence;
            if (Double.isNaN(confidence) || confidence < 0.0 || confidence > 1.0) {
                throw new IllegalArgumentException("smart-tag.bad-confidence");
            }
            return new SmartTagResult(List.copyOf(tags), summary, confidence);
        }
    }
}
