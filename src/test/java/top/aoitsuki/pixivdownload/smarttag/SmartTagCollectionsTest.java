package top.aoitsuki.pixivdownload.smarttag;

import org.junit.jupiter.api.Test;
import top.sywyar.pixivdownload.core.work.model.PagedResult;
import top.sywyar.pixivdownload.core.work.model.WorkSummary;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.query.AuthorSummary;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 不联网的单测：用假画廊查询服务 + 假私有库，验证智能收藏夹的
 * 标签与 / 或 / 非组合、作者解析、AI 标记透传与分页。
 */
class SmartTagCollectionsTest {

    private static SmartTagCollections collections(SmartTagTestFakes.FakeDatabase db,
                                                 SmartTagTestFakes.FakeWorks works) {
        return new SmartTagCollections(new SmartTagStore(db), works);
    }

    /** 词表查询的行：id、归一化名、显示名、创建时间。 */
    private static List<Map<String, Object>> vocab(Object... rows) {
        return List.of(rows).stream()
                .map(r -> (Map<String, Object>) r)
                .toList();
    }

    private static Map<String, Object> tagRow(long id, String name) {
        return Map.of("id", id, "normalized_name", name, "display_name", name,
                "created_at", 1L);
    }

    private static List<Map<String, Object>> artworkRows(long... ids) {
        var out = new java.util.ArrayList<Map<String, Object>>();
        for (long id : ids) {
            out.add(Map.of("artwork_id", id));
        }
        return out;
    }

    private static List<WorkSummary> works(long... ids) {
        var out = new java.util.ArrayList<WorkSummary>();
        for (long id : ids) {
            out.add(new WorkSummary(WorkType.ARTWORK, id));
        }
        return out;
    }

    private static List<Long> workIds(PagedResult<WorkSummary> page) {
        return page.content().stream().map(WorkSummary::workId).toList();
    }

    private static SmartTagCollections.SmartCollectionFilter filter(
            List<String> all, List<String> any, List<String> not) {
        return new SmartTagCollections.SmartCollectionFilter(
                all, any, not, List.of(), List.of(), "any", "any", 0, 20, "date", "desc");
    }

    @Test
    void allTagsIntersect() throws SQLException {
        var db = new SmartTagTestFakes.FakeDatabase();
        var works = new SmartTagTestFakes.FakeWorks();
        works.allWorks = works(1, 2, 3, 4);
        db.session.queryResults.add(vocab(tagRow(10, "月夜")));
        db.session.queryResults.add(artworkRows(1, 2, 3));
        db.session.queryResults.add(vocab(tagRow(11, "猫")));
        db.session.queryResults.add(artworkRows(2, 3, 4));
        var page = collections(db, works).search(filter(List.of("月夜", "猫"), List.of(), List.of()));
        assertEquals(List.of(2L, 3L), workIds(page));
        assertEquals(2, page.totalElements());
        assertEquals(0, works.searchAllCalls);
        assertEquals(1, works.searchCalls);
    }

    @Test
    void anyTagsUnionMinusNotTags() throws SQLException {
        var db = new SmartTagTestFakes.FakeDatabase();
        var works = new SmartTagTestFakes.FakeWorks();
        works.allWorks = works(1, 2, 3, 4, 5);
        db.session.queryResults.add(vocab(tagRow(11, "猫")));
        db.session.queryResults.add(artworkRows(2, 3, 4));
        db.session.queryResults.add(vocab(tagRow(10, "月夜")));
        db.session.queryResults.add(artworkRows(1, 2));
        var page = collections(db, works).search(filter(List.of(), List.of("猫"), List.of("月夜")));
        assertEquals(List.of(3L, 4L), workIds(page));
    }

    @Test
    void notOnlyExcludesFromGalleryResults() throws SQLException {
        var db = new SmartTagTestFakes.FakeDatabase();
        var works = new SmartTagTestFakes.FakeWorks();
        works.allWorks = works(1, 2, 3);
        db.session.queryResults.add(vocab(tagRow(10, "月夜")));
        db.session.queryResults.add(artworkRows(2));
        var page = collections(db, works).search(filter(List.of(), List.of(), List.of("月夜")));
        assertEquals(List.of(1L, 3L), workIds(page));
    }

    @Test
    void unknownAllTagReturnsEmptyWithoutQueryingGallery() throws SQLException {
        var db = new SmartTagTestFakes.FakeDatabase();
        var works = new SmartTagTestFakes.FakeWorks();
        works.allWorks = works(1, 2);
        db.session.queryResults.add(List.of());
        var page = collections(db, works).search(filter(List.of("不存在"), List.of(), List.of()));
        assertTrue(page.content().isEmpty());
        assertEquals(0, page.totalElements());
        assertEquals(0, works.searchAllCalls);
        assertEquals(0, works.searchCalls);
    }

    @Test
    void allAndAnyIntersectAfterUnion() throws SQLException {
        // 必须有 A 且任一 B/C：只有 B 或 C、没有 A 的作品不能出现。
        var db = new SmartTagTestFakes.FakeDatabase();
        var works = new SmartTagTestFakes.FakeWorks();
        works.allWorks = works(1, 2, 3, 4);
        db.session.queryResults.add(vocab(tagRow(10, "A")));
        db.session.queryResults.add(artworkRows(1, 2));
        db.session.queryResults.add(vocab(tagRow(11, "B")));
        db.session.queryResults.add(artworkRows(2, 3));
        db.session.queryResults.add(vocab(tagRow(12, "C")));
        db.session.queryResults.add(artworkRows(4));
        var page = collections(db, works).search(
                filter(List.of("A"), List.of("B", "C"), List.of()));
        assertEquals(List.of(2L), workIds(page));
    }

    @Test
    void unknownAnyTagContributesNothing() throws SQLException {
        var db = new SmartTagTestFakes.FakeDatabase();
        var works = new SmartTagTestFakes.FakeWorks();
        works.allWorks = works(1, 2, 3);
        db.session.queryResults.add(vocab(tagRow(10, "A")));
        db.session.queryResults.add(artworkRows(1, 2));
        db.session.queryResults.add(List.of());
        db.session.queryResults.add(List.of());
        db.session.queryResults.add(vocab(tagRow(11, "B")));
        db.session.queryResults.add(artworkRows(2, 3));
        var page = collections(db, works).search(
                filter(List.of("A"), List.of("不存在", "B"), List.of()));
        assertEquals(List.of(2L), workIds(page));
    }

    @Test
    void noSmartTagFilterUsesPagedGallerySearch() throws SQLException {
        var db = new SmartTagTestFakes.FakeDatabase();
        var works = new SmartTagTestFakes.FakeWorks();
        works.allWorks = works(1, 2, 3);
        var page = collections(db, works).search(
                new SmartTagCollections.SmartCollectionFilter(
                        List.of(), List.of(), List.of(), List.of(), List.of(),
                        "yes", "any", 0, 2, "date", "desc"));
        assertEquals(List.of(1L, 2L), workIds(page));
        assertEquals(3, page.totalElements());
        assertEquals(1, works.searchCalls);
        assertEquals(0, works.searchAllCalls);
        assertEquals("yes", works.seenQueries.get(0).ai());
    }

    @Test
    void authorNameResolvesToId() throws SQLException {
        var db = new SmartTagTestFakes.FakeDatabase();
        var works = new SmartTagTestFakes.FakeWorks();
        works.allWorks = works(1, 2);
        works.authors = List.of(new AuthorSummary(7L, "画师A", 2));
        var page = collections(db, works).search(
                new SmartTagCollections.SmartCollectionFilter(
                        List.of(), List.of(), List.of(), List.of(), List.of("画师A"),
                        "any", "any", 0, 20, "date", "desc"));
        assertEquals(List.of(1L, 2L), workIds(page));
        assertEquals(List.of(7L), works.seenQueries.get(0).authorIds());
    }

    @Test
    void unknownAuthorNameReturnsEmpty() throws SQLException {
        var db = new SmartTagTestFakes.FakeDatabase();
        var works = new SmartTagTestFakes.FakeWorks();
        works.authors = List.of(new AuthorSummary(7L, "画师A", 2));
        var page = collections(db, works).search(
                new SmartTagCollections.SmartCollectionFilter(
                        List.of(), List.of(), List.of(), List.of(), List.of("不存在"),
                        "any", "any", 0, 20, "date", "desc"));
        assertTrue(page.content().isEmpty());
        assertEquals(0, works.searchCalls);
    }

    @Test
    void badAiFilterIsRejected() {
        var db = new SmartTagTestFakes.FakeDatabase();
        var works = new SmartTagTestFakes.FakeWorks();
        assertThrows(IllegalArgumentException.class, () -> collections(db, works).search(
                new SmartTagCollections.SmartCollectionFilter(
                        List.of(), List.of(), List.of(), List.of(), List.of(),
                        "maybe", "any", 0, 20, "date", "desc")));
    }

    @Test
    void missingGalleryServiceFailsInsteadOfFakingEmpty() {
        var db = new SmartTagTestFakes.FakeDatabase();
        var c = new SmartTagCollections(new SmartTagStore(db), null);
        assertThrows(IllegalStateException.class,
                () -> c.search(filter(List.of(), List.of(), List.of())));
    }

    @Test
    void hugePageDoesNotOverflow() throws SQLException {
        var db = new SmartTagTestFakes.FakeDatabase();
        var works = new SmartTagTestFakes.FakeWorks();
        works.allWorks = works(1, 2, 3);
        db.session.queryResults.add(vocab(tagRow(10, "月夜")));
        db.session.queryResults.add(artworkRows(1, 2, 3));
        var page = collections(db, works).search(
                new SmartTagCollections.SmartCollectionFilter(
                        List.of("月夜"), List.of(), List.of(), List.of(), List.of(),
                        "any", "any", 30_000_000, 100, "date", "desc"));
        assertTrue(page.content().isEmpty());
        assertEquals(3, page.totalElements());
    }

    @Test
    void galleryUnavailableMapsTo503() {
        var db = new SmartTagTestFakes.FakeDatabase();
        var controller = new SmartTagCollectionController(
                new SmartTagCollections(new SmartTagStore(db), null));
        var err = assertThrows(
                org.springframework.web.server.ResponseStatusException.class,
                () -> controller.search(null, null, null, null, null,
                        "any", "any", 0, 20, "date", "desc"));
        assertEquals(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                err.getStatusCode());
        assertEquals("smart-tag.gallery-unavailable", err.getReason());
    }
}
