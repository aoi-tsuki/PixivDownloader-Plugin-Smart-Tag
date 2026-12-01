package top.aoitsuki.pixivdownload.smarttag;

import top.sywyar.pixivdownload.ai.AiChatClient;
import top.sywyar.pixivdownload.ai.AiClientException;
import top.sywyar.pixivdownload.ai.model.AiChatOptions;

import java.util.Objects;
import java.util.Optional;

/**
 * 一次持久批量打标签任务的绑定会话。
 *
 * <p>由 {@link SmartTagService#beginBatch()} 创建：{@code bound} 是
 * {@link AiChatClient#bind()} 固定给本次执行的客户端（提供者撤回后拒绝调用，不转接替代者），
 * {@code fingerprint} 是创建时 {@link AiChatClient#configurationFingerprint()} 记下的
 * 配置身份（不含凭据）。每次打标签前都校验指纹：配置变了就拒绝继续，调用方应暂停任务、
 * 保留检查点，等用户确认后再决定是否用新配置重跑——不要静默用新配置重跑。
 *
 * <p>会话只活在一次批量任务里，不得持久化、不得跨重启保存（见
 * {@link AiChatClient#bind()} 的文档）。
 */
public final class SmartTagBatchSession {

    private final AiChatClient bound;
    private final AiChatClient source;
    private final String fingerprint;

    SmartTagBatchSession(AiChatClient bound, AiChatClient source, String fingerprint) {
        this.bound = Objects.requireNonNull(bound, "bound");
        this.source = Objects.requireNonNull(source, "source");
        this.fingerprint = fingerprint;
    }

    /** 创建时记下的配置指纹；实现不支持配置绑定时为 null。 */
    public String fingerprint() {
        return fingerprint;
    }

    /** 当前配置指纹是否与创建时不同（不同 = 配置变了，本次任务应暂停）。 */
    public boolean isStale() {
        Optional<String> current = source.configurationFingerprint();
        return !Objects.equals(current.orElse(null), fingerprint);
    }

    /**
     * 用绑定客户端给一件作品打标签。指纹变了先抛
     * {@link IllegalStateException}，不发请求。
     */
    public SmartTagService.SmartTagResult tagOne(SmartTagService.SmartTagInput input)
            throws AiClientException {
        if (isStale()) {
            throw new IllegalStateException("smart-tag.config-changed");
        }
        var messages = SmartTagService.messagesFor(input);
        if (fingerprint != null) {
            return SmartTagService.SmartTagResult.parse(bound.chatBound(
                    fingerprint, SmartTagService.CALL_TYPE, messages, AiChatOptions.json()));
        }
        return SmartTagService.SmartTagResult.parse(bound.chat(
                SmartTagService.CALL_TYPE, messages, AiChatOptions.json()));
    }
}
