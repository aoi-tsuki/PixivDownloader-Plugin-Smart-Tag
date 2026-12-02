package top.aoitsuki.pixivdownload.smarttag;

import top.sywyar.pixivdownload.multimodal.api.MultimodalInference;

/**
 * 多模态推理返回了非 OK 状态（且不属于可降级到纯文本的情况）。
 *
 * <p>{@link #errorKey()} 是给管理端展示的稳定错误键，按契约状态区分处理方式：
 * REJECTED 不要自动重试（检查密钥 / 模型是否支持图片 / 内容限制），
 * BUSY / RATE_LIMITED 可稍后重试，其余按失败处理。detail 是提供者的即时摘要，
 * 不持久化、不据此判断原因，所以这里不带它。
 */
public final class SmartTagAiException extends RuntimeException {

    private final MultimodalInference.Status status;

    public SmartTagAiException(MultimodalInference.Status status) {
        super("smart-tag.ai-" + status.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-'));
        this.status = status;
    }

    public MultimodalInference.Status status() {
        return status;
    }

    public String errorKey() {
        return getMessage();
    }
}
