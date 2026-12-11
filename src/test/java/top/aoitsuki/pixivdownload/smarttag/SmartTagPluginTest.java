package top.aoitsuki.pixivdownload.smarttag;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 插件声明的单测：私有库表、路由、导航、i18n 与 GUI 配置段。 */
class SmartTagPluginTest {

    private final SmartTagPlugin plugin = new SmartTagPlugin();

    @Test
    void privateSchemaDeclaresThreeTables() {
        var schema = plugin.privateSchema();
        assertEquals(1, schema.size());
        var names = schema.get(0).tables().stream().map(t -> t.name()).toList();
        assertEquals(
                java.util.List.of("smart_tags", "artwork_smart_tags", "smart_tag_jobs"), names);
        var tags = schema.get(0).tables().get(0);
        assertEquals(java.util.List.of("id", "normalized_name", "display_name", "created_at"),
                tags.columns().stream().map(c -> c.name()).toList());
        assertTrue(tags.columns().get(0).autoIncrement());
        var links = schema.get(0).tables().get(1);
        assertEquals(1, links.columns().get(0).primaryKeyPosition());
        assertEquals(2, links.columns().get(1).primaryKeyPosition());
    }

    @Test
    void privateSchemaPassesHostMigrationValidation() {
        // 宿主合并私库 schema 时用 MigrationSchema 校验，中性类型只接受
        // INTEGER / REAL / TEXT / BLOB（BIGINT 会被 MIGRATION_SCHEMA_INVALID 拒绝）。
        var tables = plugin.privateSchema().get(0).tables();
        for (var table : tables) {
            for (var column : table.columns()) {
                assertTrue(java.util.Set.of("INTEGER", "REAL", "TEXT", "BLOB")
                                .contains(column.type()),
                        table.name() + "." + column.name() + " = " + column.type());
            }
        }
        var merged = new top.sywyar.pixivdownload.plugin.api.database.migration
                .MigrationSchema(1, tables, java.util.List.of(), java.util.List.of());
        assertEquals(3, merged.tables().size());
    }

    @Test
    void routesI18nAndNavigationAreDeclared() {
        var patterns = plugin.routes().stream().map(r -> r.pathPattern()).toList();
        assertEquals(java.util.List.of("/api/plugins/smart-tag/**",
                "/pixiv-smart-tag.html", "/pixiv-smart-tag/**"), patterns);
        assertTrue(plugin.routes().stream().allMatch(r ->
                r.accessPolicy() == top.sywyar.pixivdownload.plugin.api.web.AccessPolicy.ADMIN));
        assertEquals("smart-tag", plugin.i18n().get(0).namespace());
        assertEquals("i18n.smart-tag", plugin.i18n().get(0).baseName());
        var nav = plugin.navigation().get(0);
        assertEquals("smart-tag", nav.id());
        assertEquals("/pixiv-smart-tag.html", nav.href());
        assertTrue(nav.placements().contains("app.sidebar"));
        assertEquals(top.sywyar.pixivdownload.plugin.api.web.AccessPolicy.ADMIN,
                nav.visibleTo());
    }

    @Test
    void ownPageStaticResourcesAreDeclared() {
        assertTrue(plugin.pageSections().isEmpty());
        var resources = plugin.staticResources();
        assertEquals(2, resources.size());
        assertEquals("/pixiv-smart-tag.html", resources.get(0).publicPathPrefix());
        assertTrue(resources.get(0).exactFile());
        assertEquals("/pixiv-smart-tag/", resources.get(1).publicPathPrefix());
    }

    @Test
    void guiConfigDeclaresExpectedFields() {
        var contributions = plugin.guiConfigContributions();
        assertEquals(1, contributions.size());
        var keys = contributions.get(0).fields().stream().map(f -> f.key()).toList();
        assertEquals(java.util.List.of("smart-tag.enabled", "smart-tag.batch-size",
                        "smart-tag.overwrite-existing", "smart-tag.max-tags"),
                keys);
        var batchSize = contributions.get(0).fields().get(1);
        assertEquals(1, batchSize.minValue());
        assertEquals(50, batchSize.maxValue());
        assertEquals("20", batchSize.defaultValue());
        var maxTags = contributions.get(0).fields().get(3);
        assertEquals(8, maxTags.maxValue());
        assertEquals("8", maxTags.defaultValue());
    }

    @Test
    void pf4jEntryProvidesFeaturePlugin() throws Exception {
        // 描述符 plugin.class 指向的类必须能被宿主当 PF4J 入口加载：
        // 继承 org.pf4j.Plugin 并实现 PixivPluginProvider。
        var props = new java.util.Properties();
        try (var in = getClass().getResourceAsStream("/plugin.properties")) {
            props.load(in);
        }
        var entryClass = Class.forName(props.getProperty("plugin.class"));
        assertTrue(org.pf4j.Plugin.class.isAssignableFrom(entryClass));
        assertTrue(top.sywyar.pixivdownload.plugin.api.plugin.PixivPluginProvider.class
                .isAssignableFrom(entryClass));
        var provider = (top.sywyar.pixivdownload.plugin.api.plugin.PixivPluginProvider)
                entryClass.getDeclaredConstructor().newInstance();
        assertEquals("smart-tag", provider.featurePlugin().id());
    }

    @Test
    void httpParametersAreExplicitlyNamed() throws Exception {
        // Spring 7 参数绑定不能靠字节码参数名推断：每个 @PathVariable /
        // @RequestParam 都必须显式写名字。
        for (var controller : java.util.List.of(SmartTagController.class,
                SmartTagCollectionController.class)) {
            for (var method : controller.getDeclaredMethods()) {
                for (var param : method.getParameters()) {
                    var pathVar = param.getAnnotation(
                            org.springframework.web.bind.annotation.PathVariable.class);
                    if (pathVar != null) {
                        assertTrue(!pathVar.value().isBlank(),
                                controller.getSimpleName() + "." + method.getName());
                    }
                    var requestParam = param.getAnnotation(
                            org.springframework.web.bind.annotation.RequestParam.class);
                    if (requestParam != null) {
                        assertTrue(!requestParam.value().isBlank(),
                                controller.getSimpleName() + "." + method.getName());
                    }
                }
            }
        }
    }

    @Test
    void serviceImportsDeclaresMultimodalContract() {
        var imports = plugin.serviceImports();
        assertEquals(1, imports.size());
        assertEquals("multimodal-inference-contract", imports.get(0).contractId());
        assertEquals(top.sywyar.pixivdownload.multimodal.api.MultimodalInference.class,
                imports.get(0).type());
    }
}
