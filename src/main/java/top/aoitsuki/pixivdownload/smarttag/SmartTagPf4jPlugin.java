package top.aoitsuki.pixivdownload.smarttag;

import org.pf4j.Plugin;
import top.sywyar.pixivdownload.plugin.api.plugin.PixivFeaturePlugin;
import top.sywyar.pixivdownload.plugin.api.plugin.PixivPluginProvider;

/**
 * PF4J 入口（描述符 {@code plugin.class} 指向本类）：宿主实例化本类后经
 * {@link PixivPluginProvider#featurePlugin()} 取得功能实例。框架代码只停留在
 * 入口层，功能声明都在 {@link SmartTagPlugin}。
 */
public final class SmartTagPf4jPlugin extends Plugin implements PixivPluginProvider {

    @Override
    public PixivFeaturePlugin featurePlugin() {
        return new SmartTagPlugin();
    }
}
