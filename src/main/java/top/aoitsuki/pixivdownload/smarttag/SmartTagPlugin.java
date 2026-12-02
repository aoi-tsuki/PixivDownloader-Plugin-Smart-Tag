package top.aoitsuki.pixivdownload.smarttag;

import top.sywyar.pixivdownload.multimodal.api.MultimodalInference;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigEffect;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldType;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigGroupContribution;
import top.sywyar.pixivdownload.plugin.api.plugin.PixivFeaturePlugin;
import top.sywyar.pixivdownload.plugin.api.plugin.PluginKind;
import top.sywyar.pixivdownload.plugin.api.schema.SchemaContribution;
import top.sywyar.pixivdownload.plugin.api.service.ServiceKey;
import top.sywyar.pixivdownload.plugin.api.web.AccessPolicy;
import top.sywyar.pixivdownload.plugin.api.web.I18nContribution;
import top.sywyar.pixivdownload.plugin.api.web.NavigationContribution;
import top.sywyar.pixivdownload.plugin.api.web.PageSectionContribution;
import top.sywyar.pixivdownload.plugin.api.web.StaticResourceContribution;
import top.sywyar.pixivdownload.plugin.api.web.WebRouteContribution;

import java.util.List;
import java.util.Set;

/**
 * 智能标签插件入口。
 *
 * <p>给已下载的 Pixiv 作品打 AI 标签：优先结合作品第一页图片与标题、简介、
 * Pixiv 原生标签和作者判断，没有图片能力时降级为只用文本；不改原生标签。
 * 看图能力经契约 {@code multimodal-inference-contract} 的
 * {@link MultimodalInference} 调用（AI 插件 1.1.0 起提供），纯文本降级走
 * {@link top.sywyar.pixivdownload.ai.AiChatClient}；AI 未配置时只做标签管理，
 * 不报错、不自动调用。本插件不自己存模型密钥、不直接调 OpenAI。
 *
 * <p>已落地：私有库三张表（{@link SmartTagStore#schema()}）、管理端路由、导航、
 * i18n namespace、GUI 配置段（开关、批量大小、是否覆盖已有标签、每件作品最多标签数）、
 * 管理端控制器（{@link SmartTagController}）、宿主子上下文装配
 * （{@link SmartTagPluginConfiguration}）、智能收藏夹（{@link SmartTagCollections}）
 * 及页面区块与静态资源。
 * 运行时核对（见 README）：配置类的包描述符声明方式、页面区块的 placement、
 * 静态资源 URL 前缀。
 */
public class SmartTagPlugin implements PixivFeaturePlugin {

    public static final String ID = "smart-tag";

    /** i18n namespace，同时是 GUI 配置字段的默认 namespace。 */
    public static final String I18N_NAMESPACE = "smart-tag";

    /** 多模态推理契约的服务导入键（契约包 id 与类型均由契约 API 给出）。 */
    public static final ServiceKey<MultimodalInference> MULTIMODAL_KEY =
            new ServiceKey<>(MultimodalInference.CONTRACT_ID, MultimodalInference.class);

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "plugin.name";
    }

    @Override
    public String description() {
        return "plugin.summary";
    }

    @Override
    public String iconKey() {
        return "tag";
    }

    @Override
    public String colorToken() {
        return "teal";
    }

    @Override
    public PluginKind kind() {
        return PluginKind.FEATURE;
    }

    @Override
    public List<ServiceKey<?>> serviceImports() {
        return List.of(MULTIMODAL_KEY);
    }

    @Override
    public List<SchemaContribution> privateSchema() {
        return List.of(SmartTagStore.schema());
    }

    @Override
    public List<WebRouteContribution> routes() {
        // 管理端 API：/api/plugins/smart-tag/**，控制器由宿主 Spring 子上下文提供。
        return List.of(WebRouteContribution.gui("/api/plugins/smart-tag/**"));
    }

    @Override
    public List<I18nContribution> i18n() {
        return List.of(new I18nContribution(I18N_NAMESPACE, "i18n.smart-tag"));
    }

    /**
     * 智能收藏夹的页面区块：挂在插件页（{@code /plugins/smart-tag}）的 slot 上，
     * 内容由自有前端模块渲染（见 {@link #staticResources()}）。
     *
     * <p>注意：{@code placement} 取的是宿主插件页声明的 slot id，SDK jar 里没有
     * 宿主页面 slot 的清单，这里先按导航 href 的同名 slot 猜成
     * {@code plugins.smart-tag}，须在宿主运行时核对；slot 对不上时区块不渲染，
     * 但不影响管理端 API 与收藏夹查询端点。
     */
    @Override
    public List<PageSectionContribution> pageSections() {
        return List.of(new PageSectionContribution(
                "smart-tag-collections",
                "plugins.smart-tag",
                I18N_NAMESPACE, "section.collections.title",
                null,
                "/plugins/smart-tag", "tag",
                I18N_NAMESPACE, "nav.smart-tag",
                "/plugins/smart-tag/static/smart-tag-collections.js",
                AccessPolicy.GUI, 10));
    }

    /**
     * 前端模块的静态资源：jar 里的 {@code static/smart-tag/} 映射到
     * {@code /plugins/smart-tag/static}。URL 前缀的拼法须在宿主运行时核对。
     */
    @Override
    public List<StaticResourceContribution> staticResources() {
        return List.of(new StaticResourceContribution(
                "static/smart-tag/", "/plugins/smart-tag/static", false));
    }

    @Override
    public List<NavigationContribution> navigation() {
        return List.of(new NavigationContribution(ID,
                Set.of("content.sidebar"), I18N_NAMESPACE, "nav.smart-tag",
                "/plugins/smart-tag", "tag", AccessPolicy.GUI, 100));
    }

    @Override
    public List<GuiConfigContribution> guiConfigContributions() {
        var group = new GuiConfigGroupContribution(ID, "config.group.smart-tag",
                I18N_NAMESPACE, 10, true);
        var enabled = new GuiConfigFieldContribution("enabled", ID,
                "config.field.enabled", GuiConfigFieldType.BOOL, "true", 1);
        var batchSize = new GuiConfigFieldContribution("batch-size", ID,
                "config.field.batch-size", "config.field.batch-size.help", I18N_NAMESPACE,
                GuiConfigFieldType.INT, "20", 2, false, GuiConfigEffect.HOT_RELOAD,
                List.of(), List.of(), List.of(), 1, 50);
        var overwrite = new GuiConfigFieldContribution("overwrite-existing", ID,
                "config.field.overwrite-existing", GuiConfigFieldType.BOOL, "false", 3);
        var maxTags = new GuiConfigFieldContribution("max-tags", ID,
                "config.field.max-tags", "config.field.max-tags.help", I18N_NAMESPACE,
                GuiConfigFieldType.INT, "8", 4, false, GuiConfigEffect.HOT_RELOAD,
                List.of(), List.of(), List.of(), 1, 8);
        return List.of(new GuiConfigContribution(List.of(group),
                List.of(enabled, batchSize, overwrite, maxTags)));
    }
}
