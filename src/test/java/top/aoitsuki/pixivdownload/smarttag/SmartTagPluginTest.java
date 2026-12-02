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
    void routesI18nAndNavigationAreDeclared() {
        assertEquals("/api/plugins/smart-tag/**", plugin.routes().get(0).pathPattern());
        assertEquals("smart-tag", plugin.i18n().get(0).namespace());
        assertEquals("i18n.smart-tag", plugin.i18n().get(0).baseName());
        var nav = plugin.navigation().get(0);
        assertEquals("smart-tag", nav.id());
        assertEquals("/plugins/smart-tag", nav.href());
        assertTrue(nav.placements().contains("content.sidebar"));
    }

    @Test
    void pageSectionAndStaticResourcesAreDeclared() {
        var sections = plugin.pageSections();
        assertEquals(1, sections.size());
        assertEquals("smart-tag-collections", sections.get(0).id());
        assertEquals("/plugins/smart-tag/static/smart-tag-collections.js",
                sections.get(0).moduleUrl());
        var resources = plugin.staticResources();
        assertEquals(1, resources.size());
        assertEquals("/plugins/smart-tag/static", resources.get(0).publicPathPrefix());
    }

    @Test
    void guiConfigDeclaresExpectedFields() {
        var contributions = plugin.guiConfigContributions();
        assertEquals(1, contributions.size());
        var keys = contributions.get(0).fields().stream().map(f -> f.key()).toList();
        assertEquals(java.util.List.of("enabled", "batch-size", "overwrite-existing", "max-tags"),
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
    void serviceImportsDeclaresMultimodalContract() {
        var imports = plugin.serviceImports();
        assertEquals(1, imports.size());
        assertEquals("multimodal-inference-contract", imports.get(0).contractId());
        assertEquals(top.sywyar.pixivdownload.multimodal.api.MultimodalInference.class,
                imports.get(0).type());
    }
}
