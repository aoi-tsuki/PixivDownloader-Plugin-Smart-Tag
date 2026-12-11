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
            var properties = ctx.getBean(SmartTagProperties.class);
            assertEquals(new SmartTagSettings(false, 5, true, 2), properties.snapshot());
            assertEquals(properties.snapshot(),
                    ctx.getBean(SmartTagController.class).settings());
        }
    }

    @Test
    void settingsRebindUpdatesLiveInstance() {
        // 模拟宿主保存设置后的重绑：更新属性源，再把新值绑到子上下文里
        // 带 @ConfigurationProperties 的 Bean（同一活动实例）。控制器与
        // /settings 必须立刻看到新值，关掉开关后打标请求返回禁用状态。
        var saved = new java.util.HashMap<String, Object>(java.util.Map.of(
                "smart-tag.enabled", "true",
                "smart-tag.max-tags", "8"));
        var ctx = new AnnotationConfigApplicationContext();
        ctx.getEnvironment().getPropertySources().addFirst(
                new org.springframework.core.env.MapPropertySource("test", saved));
        ctx.getBeanFactory().registerSingleton("pluginDatabase",
                new SmartTagTestFakes.FakeDatabase());
        ctx.getBeanFactory().registerSingleton("workQueryService",
                new SmartTagTestFakes.FakeWorks());
        ctx.getBeanFactory().registerSingleton("workMetadataRepository",
                new SmartTagTestFakes.FakeMetadata());
        ctx.register(SmartTagPluginConfiguration.class);
        ctx.refresh();
        try (ctx) {
            var controller = ctx.getBean(SmartTagController.class);
            assertTrue(controller.settings().enabled());
            assertEquals(8, controller.settings().maxTags());

            saved.put("smart-tag.enabled", "false");
            saved.put("smart-tag.max-tags", "2");
            var binder = new org.springframework.boot.context.properties.bind.Binder(
                    org.springframework.boot.context.properties.source
                            .ConfigurationPropertySources
                            .from(ctx.getEnvironment().getPropertySources()));
            var rebound = new java.util.HashSet<String>();
            for (var bean : ctx.getBeansWithAnnotation(
                    org.springframework.boot.context.properties
                            .ConfigurationProperties.class).values()) {
                binder.bind("smart-tag",
                        org.springframework.boot.context.properties.bind.Bindable
                                .ofInstance(bean));
                rebound.add("smart-tag.enabled");
                rebound.add("smart-tag.max-tags");
            }
            assertEquals(java.util.Set.of("smart-tag.enabled", "smart-tag.max-tags"),
                    rebound);
            assertFalse(controller.settings().enabled());
            assertEquals(2, controller.settings().maxTags());
            var err = org.junit.jupiter.api.Assertions.assertThrows(
                    org.springframework.web.server.ResponseStatusException.class,
                    () -> controller.tagOne(42L,
                            new SmartTagController.TagOneRequest(null)));
            assertEquals(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    err.getStatusCode());
            assertEquals("smart-tag.disabled", err.getReason());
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
