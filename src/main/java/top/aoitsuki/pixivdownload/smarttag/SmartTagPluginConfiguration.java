package top.aoitsuki.pixivdownload.smarttag;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import top.sywyar.pixivdownload.ai.AiChatClient;
import top.sywyar.pixivdownload.core.work.query.WorkQuery;
import top.sywyar.pixivdownload.core.work.service.WorkMetadataRepository;
import top.sywyar.pixivdownload.core.work.service.WorkQueryService;
import top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean;
import top.sywyar.pixivdownload.plugin.api.storage.PluginDatabase;

/**
 * 智能标签插件在宿主 Spring 子上下文里的装配（每插件一个的配置类）。
 *
 * <p>依据 {@link top.sywyar.pixivdownload.plugin.api.plugin.PixivFeaturePlugin}
 * 的文档：业务 Bean 的配置类由装配方显式提供，不通过插件主接口返回；插件主类本身
 * 不得携带 Spring 注解。本类按约定的 {@code XxxPluginConfiguration} 命名
 * （与 {@link SmartTagPlugin} 同包同名前缀），在包描述符里用
 * {@code pixiv.configuration-classes} 声明（键名已对照官方 Douyin 插件描述符核对）。
 *
 * <p>注入来源（全部由宿主在子上下文里提供，本插件不自己创建）：
 * <ul>
 *   <li>{@link PluginDatabase}：本插件的私有库入口（privateSchema 的三张表），宿主必给。</li>
 *   <li>{@link AiChatClient}：AI 插件提供的纯文本聊天客户端；AI 未配置 / 未安装时缺席，
 *       用 {@link ObjectProvider} 取到空，{@link SmartTagService} 退化为“只做标签管理”，
 *       不报错、不自动调用。</li>
 *   <li>{@link WorkQueryService} / {@link WorkMetadataRepository}：宿主画廊的只读查询服务；
 *       缺席时智能收藏夹与“按作品 id 打标签”返回 503，标签管理本身不受影响。</li>
 * </ul>
 *
 * <p>注意：不要在这里用 {@code PluginServices} / {@code ServiceKey} 去取服务——
 * 宿主接缝导入键的 contractId 未在 SDK jar 里给出（见 README“运行时核对”一节），
 * 编造 contractId 会导致装配被拒；先用 Spring 子上下文的标准注入，等宿主侧
 * 确认了 ai 契约包 id 后再决定是否在 {@code SmartTagPlugin.serviceImports()} 里补声明。
 */
@Configuration
@PluginManagedBean
public class SmartTagPluginConfiguration {

    @Bean
    public SmartTagStore smartTagStore(PluginDatabase database) {
        return new SmartTagStore(database);
    }

    @Bean
    public SmartTagService smartTagService(ObjectProvider<AiChatClient> aiChatClient) {
        return new SmartTagService(aiChatClient.getIfAvailable());
    }

    @Bean
    public SmartTagCollections smartTagCollections(SmartTagStore store,
                                                  ObjectProvider<WorkQueryService> works) {
        return new SmartTagCollections(store, works.getIfAvailable());
    }

    @Bean
    public SmartTagController smartTagController(SmartTagService service, SmartTagStore store,
                                                ObjectProvider<WorkMetadataRepository> metadata) {
        return new SmartTagController(service, store, metadata.getIfAvailable());
    }

    @Bean
    public SmartTagCollectionController smartTagCollectionController(SmartTagCollections collections) {
        return new SmartTagCollectionController(collections);
    }
}
