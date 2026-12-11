package top.aoitsuki.pixivdownload.smarttag;

/**
 * 智能标签运行设置的一份不可变快照，由 {@link SmartTagProperties#snapshot()}
 * 在每次操作时现读生成（设置页保存后宿主把新值重绑到那个可变 Bean 上，
 * 快照随之更新）。四个字段都接在执行路径上：
 * <ul>
 *   <li>{@code enabled}：关闭时单件 / 批量打标签与任务恢复返回 503，
 *       标签查询、改名、删除与智能收藏夹不受影响。</li>
 *   <li>{@code batchSize}：单个批量任务最多包含的作品数，超出拒绝创建。</li>
 *   <li>{@code overwriteExisting}：请求未显式传 {@code overwrite} 时的默认值；
 *       页面打开时按它初始化覆盖勾选框。</li>
 *   <li>{@code maxTags}：每件作品最多保留的标签数，提示词与结果解析都按它截断。</li>
 * </ul>
 */
public record SmartTagSettings(boolean enabled, int batchSize,
                               boolean overwriteExisting, int maxTags) {

    public SmartTagSettings {
        batchSize = Math.min(50, Math.max(1, batchSize));
        maxTags = Math.min(8, Math.max(1, maxTags));
    }

    /** 与设置页字段默认值一致。 */
    public static SmartTagSettings defaults() {
        return new SmartTagSettings(true, 20, false, 8);
    }
}
