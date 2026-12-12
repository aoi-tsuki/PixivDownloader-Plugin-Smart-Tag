package top.aoitsuki.pixivdownload.smarttag;

import top.sywyar.pixivdownload.ai.AiChatClient;
import top.sywyar.pixivdownload.ai.AiClientException;

import java.util.Objects;

/**
 * 一次持久批量打标签任务的绑定会话。
 *
 * <p>由 {@link SmartTagService#beginBatch()} 创建，两种模式：
 * <ul>
 *   <li>{@link Mode#MULTIMODAL}：创建时记下多模态 {@code capabilities().fingerprint()}，
 *       每件作品以它为 {@code expectedFingerprint} 调用；地址 / 模型变了提供者返回
 *       {@code CONFIG_CHANGED}，提供者撤回同样按配置变化处理。</li>
 *   <li>{@link Mode#TEXT}：{@code bind()} 固定本次执行的纯文本客户端（提供者撤回后
 *       拒绝调用，不转接替代者），指纹来自 {@code configurationFingerprint()}。</li>
 * </ul>
 * 每次打标签前都校验指纹：配置变了就拒绝继续，调用方应暂停任务、保留检查点，
 * 等用户确认后再决定是否用新配置重跑——不要静默用新配置重跑。
 *
 * <p>会话只活在一次批量任务里，不得持久化、不得跨重启保存。
 */
public final class SmartTagBatchSession {

    enum Mode { MULTIMODAL, TEXT }

    private final SmartTagService service;
    private final Mode mode;
    private final AiChatClient boundTextClient;
    private final AiChatClient textSource;
    private final String fingerprint;

    private SmartTagBatchSession(SmartTagService service, Mode mode,
                                 AiChatClient boundTextClient, AiChatClient textSource,
                                 String fingerprint) {
        this.service = Objects.requireNonNull(service, "service");
        this.mode = Objects.requireNonNull(mode, "mode");
        this.boundTextClient = boundTextClient;
        this.textSource = textSource;
        this.fingerprint = fingerprint;
    }

    static SmartTagBatchSession multimodal(SmartTagService service, String fingerprint,
                                           AiChatClient boundTextClient,
                                           AiChatClient textSource) {
        // 降级纯文本同样用会话开始时绑定的文本客户端：指纹相同也不能
        // 证明活动能力仍属于原提供者，撤回后不得转接替代者。
        return new SmartTagBatchSession(service, Mode.MULTIMODAL,
                boundTextClient, textSource, fingerprint);
    }

    static SmartTagBatchSession text(SmartTagService service, AiChatClient bound,
                                     AiChatClient source, String fingerprint) {
        return new SmartTagBatchSession(service, Mode.TEXT,
                Objects.requireNonNull(bound, "bound"),
                Objects.requireNonNull(source, "source"), fingerprint);
    }

    Mode mode() {
        return mode;
    }

    AiChatClient boundTextClient() {
        return boundTextClient;
    }

    AiChatClient textSource() {
        return textSource;
    }

    /** 创建时记下的配置指纹；纯文本实现不支持配置绑定时为 null。 */
    public String fingerprint() {
        return fingerprint;
    }

    /** 当前配置指纹是否与创建时不同（不同 = 配置变了，本次任务应暂停）。 */
    public boolean isStale() {
        return service.isSessionStale(mode, fingerprint, textSource);
    }

    /**
     * 用本会话给一件作品打标签。指纹变了先抛
     * {@link IllegalStateException}，不发请求。
     */
    public SmartTagService.SmartTagResult tagOne(SmartTagService.SmartTagInput input)
            throws AiClientException {
        if (isStale()) {
            throw new IllegalStateException("smart-tag.config-changed");
        }
        return service.tagOneInSession(this, input);
    }
}
