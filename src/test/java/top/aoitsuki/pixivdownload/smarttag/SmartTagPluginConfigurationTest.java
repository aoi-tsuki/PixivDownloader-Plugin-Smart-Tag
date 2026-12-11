package top.aoitsuki.pixivdownload.smarttag;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 不联网的单测：用真实 Spring 子上下文装配配置类，验证 Bean 接线——
 * AI 在时服务可用、AI 缺席时服务退化为只做标签管理（不报错、不自动调用）。
 */
class SmartTagPluginConfigurationTest {

    private static AnnotationConfigApplicationContext context(boolean withAi) {
        return context(withAi, false);
    }

    private static AnnotationConfigApplicationContext context(boolean withAi,
                                                              boolean withMultimodal) {
        var ctx = new AnnotationConfigApplicationContext();
        ctx.getBeanFactory().registerSingleton("pluginDatabase",
                new SmartTagTestFakes.FakeDatabase());
        if (withAi) {
            ctx.getBeanFactory().registerSingleton("aiChatClient",
                    new SmartTagTestFakes.FakeAi());
        }
        if (withMultimodal) {
            ctx.getBeanFactory().registerSingleton("pluginServices",
                    new SmartTagTestFakes.FakeServices(new SmartTagTestFakes.FakeMultimodal()));
            ctx.getBeanFactory().registerSingleton("workAssetService",
                    new SmartTagTestFakes.FakeAssets());
        }
        ctx.getBeanFactory().registerSingleton("workQueryService",
                new SmartTagTestFakes.FakeWorks());
        ctx.getBeanFactory().registerSingleton("workMetadataRepository",
                new SmartTagTestFakes.FakeMetadata());
        ctx.register(SmartTagPluginConfiguration.class);
        ctx.refresh();
        return ctx;
    }

    @Test
    void wiresAllBeansWhenAiPresent() {
        try (var ctx = context(true)) {
            assertNotNull(ctx.getBean(SmartTagStore.class));
            assertTrue(ctx.getBean(SmartTagService.class).isAvailable());
            assertNotNull(ctx.getBean(SmartTagController.class));
            assertNotNull(ctx.getBean(SmartTagCollections.class));
            assertNotNull(ctx.getBean(SmartTagCollectionController.class));
        }
    }

    @Test
    void settingsComeFromSavedProperties() {
        var ctx = new AnnotationConfigApplicationContext();
        ctx.getEnvironment().getPropertySources().addFirst(
                new org.springframework.core.env.MapPropertySource("test",
                        java.util.Map.of(
                                "smart-tag.enabled", "false",
                                "smart-tag.batch-size", "5",
                                "smart-tag.overwrite-existing", "true",
                                "smart-tag.max-tags", "2")));
        ctx.getBeanFactory().registerSingleton("pluginDatabase",
                new SmartTagTestFakes.FakeDatabase());
        ctx.getBeanFactory().registerSingleton("workQueryService",
                new SmartTagTestFakes.FakeWorks());
        ctx.getBeanFactory().registerSingleton("workMetadataRepository",
                new SmartTagTestFakes.FakeMetadata());
        ctx.register(SmartTagPluginConfiguration.class);
        ctx.refresh();
        try (ctx) {
            var settings = ctx.getBean(SmartTagSettings.class);
            assertEquals(new SmartTagSettings(false, 5, true, 2), settings);
            assertEquals(settings, ctx.getBean(SmartTagController.class).settings());
        }
    }

    @Test
    void serviceDegradesWithoutAi() {
        try (var ctx = context(false)) {
            assertFalse(ctx.getBean(SmartTagService.class).isAvailable());
            assertNotNull(ctx.getBean(SmartTagController.class));
            assertNotNull(ctx.getBean(SmartTagCollections.class));
        }
    }

    @Test
    void serviceAvailableWithMultimodalOnly() {
        try (var ctx = context(false, true)) {
            assertTrue(ctx.getBean(SmartTagService.class).isAvailable());
            assertTrue(ctx.getBean(SmartTagService.class).multimodalReady());
            assertNotNull(ctx.getBean(SmartTagController.class));
        }
    }
}
