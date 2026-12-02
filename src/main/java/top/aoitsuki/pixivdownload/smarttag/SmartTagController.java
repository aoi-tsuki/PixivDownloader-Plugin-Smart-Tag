package top.aoitsuki.pixivdownload.smarttag;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import top.sywyar.pixivdownload.ai.AiClientException;
import top.sywyar.pixivdownload.core.work.model.WorkMetadata;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.service.WorkAssetService;
import top.sywyar.pixivdownload.core.work.service.WorkMetadataRepository;
import top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean;

import java.io.IOException;
import java.nio.file.Files;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 智能标签的管理端控制器（宿主 Spring 子上下文里的 Bean）。
 *
 * <p>路由由 {@link SmartTagPlugin#routes()} 声明为
 * {@code /api/plugins/smart-tag/**}（GUI 访问策略）；本类只提供端点实现，不声明路由。
 * 所有写操作只动本插件的私有库（{@link SmartTagStore}），不改写 Pixiv 原生标签、
 * 不删除作品。打标签的输入来自画廊元数据（{@link WorkMetadataRepository} 的
 * 标题、简介、Pixiv 原生标签和作者）与本地资产（{@link WorkAssetService} 的
 * 第一页缩略图）；多模态不可用时只用文本。
 *
 * <p>发现方式（需宿主运行时验证）：本类带 {@link PluginManagedBean} 标记，由
 * {@link SmartTagPluginConfiguration} 以 {@code @Bean} 形式提供给宿主子上下文；
 * 宿主把子上下文里的 {@code @RestController} 接到自己的 dispatcher 上。
 */
@RestController
@PluginManagedBean
@RequestMapping("/api/plugins/smart-tag")
public class SmartTagController {

    /** 打标签请求：作品 id 由路径给，只传是否覆盖已有标签。 */
    public record TagOneRequest(boolean overwrite) {
    }

    /** 批量打标签请求：作品 id 列表 + 是否覆盖已有标签。 */
    public record StartJobRequest(List<Long> artworkIds, boolean overwrite) {
    }

    /** 改标签显示名请求。 */
    public record RenameTagRequest(String displayName) {
    }

    /** 批量任务受理回执。 */
    public record JobAccepted(String jobId, String status) {
    }

    /** 一件作品的打标签结果。 */
    public record TagOneResponse(long artworkId, List<SmartTagStore.ArtworkTag> tags,
                                 String summary, double confidence) {
    }

    private final SmartTagService service;
    private final SmartTagStore store;
    private final WorkMetadataRepository metadata;
    private final WorkAssetService assets;
    private final ExecutorService jobs = Executors.newSingleThreadExecutor(r -> {
        var t = new Thread(r, "smart-tag-batch");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, String> runningJobs = new ConcurrentHashMap<>();

    public SmartTagController(SmartTagService service, SmartTagStore store,
                              WorkMetadataRepository metadata, WorkAssetService assets) {
        this.service = service;
        this.store = store;
        this.metadata = metadata;
        this.assets = assets;
    }

    /** 列出一件作品上的 AI / 人工标签。 */
    @GetMapping("/tags")
    public List<SmartTagStore.ArtworkTag> tagsForArtwork(@RequestParam long artworkId) {
        try {
            return store.tagsForArtwork(artworkId);
        } catch (SQLException e) {
            throw unavailable(e);
        }
    }

    /** 列出标签词表（供管理页与智能收藏夹的筛选器用）。 */
    @GetMapping("/tags/vocabulary")
    public List<SmartTagStore.SmartTag> vocabulary() {
        try {
            return store.listTags();
        } catch (SQLException e) {
            throw unavailable(e);
        }
    }

    /**
     * 给一件作品打标签：从画廊元数据取标题 / 简介 / Pixiv 原生标签 / 作者，
     * 多模态可用时再带上第一页图片，调 AI 后把结果存进私有库。已有标签且
     * {@code overwrite=false} 时返回 409，不静默覆盖。
     */
    @PostMapping("/artworks/{artworkId}/tag")
    public TagOneResponse tagOne(@PathVariable long artworkId,
                                 @RequestBody(required = false) TagOneRequest request) {
        boolean overwrite = request != null && request.overwrite();
        try {
            if (!overwrite && !store.tagsForArtwork(artworkId).isEmpty()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "smart-tag.already-tagged");
            }
            var input = toInput(artworkId);
            var result = service.tagOne(input);
            if (overwrite) {
                store.deleteArtworkTags(artworkId);
            }
            store.saveResult(artworkId, result, SmartTagStore.SOURCE_AI, null);
            return new TagOneResponse(artworkId, store.tagsForArtwork(artworkId),
                    result.summary(), result.confidence());
        } catch (SQLException e) {
            throw unavailable(e);
        } catch (AiClientException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "smart-tag.ai-failed", e);
        } catch (SmartTagAiException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.errorKey(), e);
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage(), e);
        }
    }

    /** 改一个标签的显示名（不改归一化名称，不断开已有关系）。不存在返回 404。 */
    @PutMapping("/tags/{tagId}")
    public SmartTagStore.SmartTag renameTag(@PathVariable long tagId,
                                           @RequestBody RenameTagRequest request) {
        if (request == null || request.displayName() == null
                || request.displayName().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "smart-tag.bad-display-name");
        }
        try {
            if (store.renameTag(tagId, request.displayName().strip()) == 0) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "smart-tag.tag-not-found");
            }
            return store.listTags().stream()
                    .filter(t -> t.id() == tagId)
                    .findFirst()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                            "smart-tag.tag-not-found"));
        } catch (SQLException e) {
            throw unavailable(e);
        }
    }

    /** 删一个标签：先删全部关系行，再删词表行。 */
    @DeleteMapping("/tags/{tagId}")
    public void deleteTag(@PathVariable long tagId) {
        try {
            store.deleteTag(tagId);
        } catch (SQLException e) {
            throw unavailable(e);
        }
    }

    /** 清掉一件作品上的全部 AI / 人工标签关系（词表保留）。 */
    @DeleteMapping("/artworks/{artworkId}/tags")
    public void deleteArtworkTags(@PathVariable long artworkId) {
        try {
            store.deleteArtworkTags(artworkId);
        } catch (SQLException e) {
            throw unavailable(e);
        }
    }

    /**
     * 启动批量打标签任务：立即返回 202 + jobId，任务在后台单线程跑，
     * 每件作品写一次检查点（见 {@link #jobStatus(String)}）。AI 未配置或
     * 绑定失败时任务直接记为 failed，不静默跳过。
     */
    @PostMapping("/jobs")
    public JobAccepted startJob(@RequestBody StartJobRequest request) {
        if (request == null || request.artworkIds() == null || request.artworkIds().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "smart-tag.empty-job");
        }
        var ids = List.copyOf(new LinkedHashSet<>(request.artworkIds()));
        String jobId = UUID.randomUUID().toString();
        runningJobs.put(jobId, "running");
        jobs.execute(() -> runJob(jobId, ids, request.overwrite()));
        return new JobAccepted(jobId, "running");
    }

    /** 查批量任务进度 / 检查点：没有该任务返回 404。 */
    @GetMapping("/jobs/{jobId}")
    public SmartTagStore.SmartTagJob jobStatus(@PathVariable String jobId) {
        try {
            var job = store.loadJob(jobId);
            if (job == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "smart-tag.job-not-found");
            }
            return job;
        } catch (SQLException e) {
            throw unavailable(e);
        }
    }

    private void runJob(String jobId, List<Long> artworkIds, boolean overwrite) {
        SmartTagBatchSession session;
        try {
            session = service.beginBatch();
        } catch (IllegalStateException e) {
            checkpoint(jobId, 0L, null, "failed", e.getMessage());
            runningJobs.remove(jobId);
            return;
        }
        long cursor = 0L;
        for (long artworkId : artworkIds) {
            if (session.isStale()) {
                checkpoint(jobId, cursor, session.fingerprint(), "paused", "smart-tag.config-changed");
                runningJobs.remove(jobId);
                return;
            }
            try {
                if (!overwrite && !store.tagsForArtwork(artworkId).isEmpty()) {
                    cursor = artworkId;
                    checkpoint(jobId, cursor, session.fingerprint(), "running", null);
                    continue;
                }
                var input = toInput(artworkId);
                var result = session.tagOne(input);
                if (overwrite) {
                    store.deleteArtworkTags(artworkId);
                }
                store.saveResult(artworkId, result, SmartTagStore.SOURCE_AI, session.fingerprint());
                cursor = artworkId;
                checkpoint(jobId, cursor, session.fingerprint(), "running", null);
            } catch (AiClientException | SQLException | IllegalStateException
                     | SmartTagAiException e) {
                checkpoint(jobId, cursor, session.fingerprint(), "failed", e.getMessage());
                runningJobs.remove(jobId);
                return;
            }
        }
        checkpoint(jobId, cursor, session.fingerprint(), "done", null);
        runningJobs.remove(jobId);
    }

    private void checkpoint(String jobId, long cursor, String fingerprint, String status,
                            String error) {
        try {
            store.saveJobCheckpoint(new SmartTagStore.SmartTagJob(jobId, cursor, fingerprint,
                    status, error, System.currentTimeMillis()));
        } catch (SQLException ignored) {
            // 检查点写失败不改变任务本身的终态；下次查询不到进度时由调用方按 jobId 重试查询。
        }
    }

    /** 缩略图最长边（像素）：够模型看清画面，又不把原图整张发出去。 */
    private static final int IMAGE_MAX_EDGE = 1024;

    /** 图片字节硬上限：与 AI 插件公布的单图上限（6 MiB）一致，超了就不带图。 */
    private static final int IMAGE_MAX_BYTES = 6 * 1024 * 1024;

    /** 从画廊元数据拼打标签输入；作品不存在时 404。多模态可用时带上第一页图片。 */
    private SmartTagService.SmartTagInput toInput(long artworkId) {
        if (metadata == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "smart-tag.gallery-unavailable");
        }
        WorkMetadata meta = metadata.find(WorkType.ARTWORK, artworkId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "smart-tag.artwork-not-found"));
        return new SmartTagService.SmartTagInput(
                artworkId,
                meta.title(),
                meta.description(),
                meta.tags().stream().map(t -> t.name()).toList(),
                meta.authorName(),
                service.multimodalReady() ? loadImage(artworkId) : null);
    }

    /**
     * 取作品第一页缩略图作图片输入。资产服务缺席、缩略图不可得、类型不支持
     * （动图等）或超上限时返回 null，服务层自动降级纯文本，不报错。
     */
    private SmartTagService.SmartTagInput.Image loadImage(long artworkId) {
        if (assets == null) {
            return null;
        }
        try {
            var thumb = assets.thumbnail(WorkType.ARTWORK, artworkId, 0, IMAGE_MAX_EDGE);
            if (thumb.isEmpty()) {
                return null;
            }
            var path = thumb.get().path();
            if (Files.size(path) > IMAGE_MAX_BYTES) {
                return null;
            }
            byte[] bytes = Files.readAllBytes(path);
            String mediaType = mediaTypeOf(bytes);
            return mediaType == null ? null
                    : new SmartTagService.SmartTagInput.Image(mediaType, bytes);
        } catch (IOException e) {
            return null;
        }
    }

    /** 按魔数判图片类型（声明类型须与内容一致，契约会核对）；不支持返回 null。 */
    static String mediaTypeOf(byte[] bytes) {
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8
                && (bytes[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if (bytes.length >= 8
                && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N'
                && bytes[3] == 'G') {
            return "image/png";
        }
        if (bytes.length >= 12
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    private static ResponseStatusException unavailable(SQLException e) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "smart-tag.storage-unavailable", e);
    }
}
