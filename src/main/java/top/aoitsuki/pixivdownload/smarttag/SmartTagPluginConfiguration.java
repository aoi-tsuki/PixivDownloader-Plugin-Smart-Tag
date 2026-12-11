package top.aoitsuki.pixivdownload.smarttag;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import top.sywyar.pixivdownload.ai.AiChatClient;
import top.sywyar.pixivdownload.core.work.query.WorkQuery;
import top.sywyar.pixivdownload.core.work.service.WorkAssetService;
import top.sywyar.pixivdownload.core.work.service.WorkMetadataRepository;
import top.sywyar.pixivdownload.core.work.service.WorkQueryService;
import top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean;
import top.sywyar.pixivdownload.plugin.api.service.PluginServices;
import top.sywyar.pixivdownload.plugin.api.storage.PluginDatabase;

/**
 * 智能标签插件在宿主 Spring 子上下文里的装配（每插件一个的配置类）。
 *
 * <p>依据 {@link top.sywyar.pixivdownload.plugin.api.plugin.PixivFeaturePlugin}
 * 的文档：业务 Bean 的配置类由装配方显式提供，不通过插件主接口返回；插件主类本身
 * 不得携带 Spring 注解。本类按约定的 {@code XxxPluginConfiguration} 命名
 * （与 {@link SmartTagPlugin} 同包同名前缀），在包描述符里用
 * {@code pixiv.configuration-classes} 声明。
 *
 * <p>注入来源（全部由宿主在子上下文里提供，本插件不自己创建）：
 * <ul>
 *   <li>{@link PluginDatabase}：本插件的私有库入口（privateSchema 的三张表），宿主必给。</li>
 *   <li>{@link PluginServices}：跨插件服务查找；多模态推理经
 *       {@link SmartTagPlugin#MULTIMODAL_KEY} 导入（契约
 *       {@code multimodal-inference-contract}，描述符里声明为必需依赖，
 *       由宿主自动安装契约包；提供者 AI 插件缺席时查找为空，降级纯文本）。</li>
 *   <li>{@link AiChatClient}：AI 插件提供的纯文本聊天客户端（降级路径）；
 *       AI 未配置 / 未安装时缺席，用 {@link ObjectProvider} 取到空，
 *       {@link SmartTagService} 退化为“只做标签管理”，不报错、不自动调用。</li>
 *   <li>{@link WorkQueryService} / {@link WorkMetadataRepository} /
 *       {@link WorkAssetService}：宿主画廊的只读查询与本地资产服务（取作品第一页
 *       缩略图作图片输入）；缺席时智能收藏夹与“按作品 id 打标签”返回 503，
 *       或退化为纯文本打标签，标签管理本身不受影响。</li>
 * </ul>
 */
@Configuration
@PluginManagedBean
public class SmartTagPluginConfiguration {

    @Bean
    public SmartTagStore smartTagStore(PluginDatabase database) {
        return new SmartTagStore(database);
    }

    /** 设置页保存的 smart-tag.* 值；缺失时用与字段默认值一致的缺省。 */
    @Bean
    public SmartTagSettings smartTagSettings(Environment environment) {
        var defaults = SmartTagSettings.defaults();
        return new SmartTagSettings(
                environment.getProperty("smart-tag.enabled", Boolean.class, defaults.enabled()),
                environment.getProperty("smart-tag.batch-size", Integer.class, defaults.batchSize()),
                environment.getProperty("smart-tag.overwrite-existing", Boolean.class,
                        defaults.overwriteExisting()),
                environment.getProperty("smart-tag.max-tags", Integer.class, defaults.maxTags()));
    }

    @Bean
    public SmartTagService smartTagService(ObjectProvider<AiChatClient> aiChatClient,
                                           ObjectProvider<PluginServices> pluginServices,
                                           SmartTagSettings settings) {
        return new SmartTagService(aiChatClient.getIfAvailable(),
                pluginServices.getIfAvailable(), settings);
    }

    @Bean
    public SmartTagCollections smartTagCollections(SmartTagStore store,
                                                  ObjectProvider<WorkQueryService> works) {
        return new SmartTagCollections(store, works.getIfAvailable());
    }

    // destroyMethod：插件卸载 / 热重载关闭子上下文时停掉批量执行器，不留旧线程。
    @Bean(destroyMethod = "shutdown")
    public SmartTagController smartTagController(SmartTagService service, SmartTagStore store,
                                                ObjectProvider<WorkMetadataRepository> metadata,
                                                ObjectProvider<WorkAssetService> assets,
                                                SmartTagSettings settings) {
        return new SmartTagController(service, store, metadata.getIfAvailable(),
                assets.getIfAvailable(), settings);
    }

    @Bean
    public SmartTagCollectionController smartTagCollectionController(SmartTagCollections collections) {
        return new SmartTagCollectionController(collections);
    }
}
