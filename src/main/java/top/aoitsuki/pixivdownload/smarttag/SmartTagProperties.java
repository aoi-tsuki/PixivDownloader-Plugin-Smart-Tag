package top.aoitsuki.pixivdownload.smarttag;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 智能标签的运行设置（设置页字段 {@code smart-tag.*} 的保存值）。
 *
 * <p>四个字段都声明 {@code HOT_RELOAD}：宿主保存设置后，会把新值重新绑定到
 * 插件子上下文里带 {@link ConfigurationProperties} 的 Bean 上（同一活动实例，
 * 不重建上下文）。因此本类必须是可变的 JavaBean，控制器与服务每次操作时
 * 调用 {@link #snapshot()} 读当前值，而不是在装配时把设置抄成不可变副本——
 * 抄副本的话管理员关掉打标签开关后，活动实例仍按旧值接受请求。
 *
 * <ul>
 *   <li>{@code enabled}：关闭时单件 / 批量打标签与任务恢复返回 503，
 *       标签查询、改名、删除与智能收藏夹不受影响。</li>
 *   <li>{@code batchSize}：单个批量任务最多包含的作品数，超出拒绝创建。</li>
 *   <li>{@code overwriteExisting}：请求未显式传 {@code overwrite} 时的默认值；
 *       页面打开时按它初始化覆盖勾选框。</li>
 *   <li>{@code maxTags}：每件作品最多保留的标签数，提示词与结果解析都按它截断。</li>
 * </ul>
 *
 * <p>字段用 {@code volatile}，重绑线程写入后请求线程立即可见；数值字段在
 * setter 里钳制到设置页声明的范围。
 */
@ConfigurationProperties(prefix = "smart-tag")
public class SmartTagProperties {

    private volatile boolean enabled = true;
    private volatile int batchSize = 20;
    private volatile boolean overwriteExisting = false;
    private volatile int maxTags = 8;

    public SmartTagProperties() {
    }

    /** 由一份设置快照构造（测试与旧构造路径用）。 */
    public SmartTagProperties(SmartTagSettings settings) {
        this.enabled = settings.enabled();
        this.batchSize = settings.batchSize();
        this.overwriteExisting = settings.overwriteExisting();
        this.maxTags = settings.maxTags();
    }

    /** 当前生效设置的不可变快照，每次操作现读。 */
    public SmartTagSettings snapshot() {
        return new SmartTagSettings(enabled, batchSize, overwriteExisting, maxTags);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getBatchSize() {
        return batchSize;
    }

    public void setBatchSize(int batchSize) {
        this.batchSize = Math.min(50, Math.max(1, batchSize));
    }

    public boolean isOverwriteExisting() {
        return overwriteExisting;
    }

    public void setOverwriteExisting(boolean overwriteExisting) {
        this.overwriteExisting = overwriteExisting;
    }

    public int getMaxTags() {
        return maxTags;
    }

    public void setMaxTags(int maxTags) {
        this.maxTags = Math.min(8, Math.max(1, maxTags));
    }
}
