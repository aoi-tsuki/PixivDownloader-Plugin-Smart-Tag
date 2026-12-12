package top.aoitsuki.pixivdownload.smarttag;

import org.springframework.beans.factory.DisposableBean;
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
import top.sywyar.pixivdownload.plugin.api.service.ServiceAccessException;

import java.io.IOException;
import java.nio.file.Files;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * 智能标签的管理端控制器（宿主 Spring 子上下文里的 Bean）。
 *
 * <p>路由由 {@link SmartTagPlugin#routes()} 声明为
 * {@code /api/plugins/smart-tag/**}（管理员访问策略，与智能标签页面同级）；
 * 本类只提供端点实现，不声明路由。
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
public class SmartTagController implements DisposableBean {

    /** 打标签请求：作品 id 由路径给；overwrite 缺省时取设置页的默认值。 */
    public record TagOneRequest(Boolean overwrite) {
    }

    /** 批量打标签请求：作品 id 列表 + 是否覆盖已有标签（缺省取设置默认值）。 */
    public record StartJobRequest(List<Long> artworkIds, Boolean overwrite) {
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
    private final Set<String> runningJobs = ConcurrentHashMap.newKeySet();
    /**
     * 检查点写入失败的任务及其原因：持久化失败时任务停止推进，库里还留着旧的
     * running 状态，查询时用这里的原因覆盖成 failed，避免一直显示 running。
     */
    private final Map<String, String> checkpointErrors = new ConcurrentHashMap<>();
    private final SmartTagProperties properties;
    private volatile boolean stopping;

    public SmartTagController(SmartTagService service, SmartTagStore store,
                              WorkMetadataRepository metadata, WorkAssetService assets) {
        this(service, store, metadata, assets, SmartTagSettings.defaults());
    }

    public SmartTagController(SmartTagService service, SmartTagStore store,
                              WorkMetadataRepository metadata, WorkAssetService assets,
                              SmartTagSettings settings) {
        this(service, store, metadata, assets, new SmartTagProperties(settings));
    }

    public SmartTagController(SmartTagService service, SmartTagStore store,
                              WorkMetadataRepository metadata, WorkAssetService assets,
                              SmartTagProperties properties) {
        this.service = service;
        this.store = store;
        this.metadata = metadata;
        this.assets = assets;
        this.properties = properties;
    }

    /** 当前生效的设置（页面打开时据此初始化覆盖勾选框；现读，热更新后即新值）。 */
    @GetMapping("/settings")
    public SmartTagSettings settings() {
        return properties.snapshot();
    }

    private void requireEnabled() {
        if (!properties.snapshot().enabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "smart-tag.disabled");
        }
    }

    private void requireNotStopping() {
        if (stopping) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "smart-tag.plugin-stopping");
        }
    }

    private boolean effectiveOverwrite(Boolean requested) {
        return requested != null ? requested : properties.snapshot().overwriteExisting();
    }

    /** 列出一件作品上的 AI / 人工标签。 */
    @GetMapping("/tags")
    public List<SmartTagStore.ArtworkTag> tagsForArtwork(@RequestParam("artworkId") long artworkId) {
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
    public TagOneResponse tagOne(@PathVariable("artworkId") long artworkId,
                                 @RequestBody(required = false) TagOneRequest request) {
        requireEnabled();
        boolean overwrite = effectiveOverwrite(request == null ? null : request.overwrite());
        try {
            if (!overwrite && !store.tagsForArtwork(artworkId).isEmpty()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "smart-tag.already-tagged");
            }
            var input = toInput(artworkId);
            var result = service.tagOne(input);
            if (overwrite) {
                // 同一事务里替换 AI 标签：人工标签保留，写入失败整笔回滚。
                store.replaceAiResult(artworkId, result, null);
            } else {
                store.saveResult(artworkId, result, SmartTagStore.SOURCE_AI, null);
            }
            return new TagOneResponse(artworkId, store.tagsForArtwork(artworkId),
                    result.summary(), result.confidence());
        } catch (SQLException e) {
            throw unavailable(e);
        } catch (AiClientException | IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "smart-tag.ai-failed", e);
        } catch (SmartTagAiException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.errorKey(), e);
        } catch (IllegalStateException | ServiceAccessException e) {
            // 提供者在调用期间撤回同样按服务不可用报告，不让异常裸奔成 500。
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    e instanceof IllegalStateException ? e.getMessage()
                            : "smart-tag.provider-unavailable", e);
        }
    }

    /** 改一个标签的显示名（不改归一化名称，不断开已有关系）。不存在返回 404。 */
    @PutMapping("/tags/{tagId}")
    public SmartTagStore.SmartTag renameTag(@PathVariable("tagId") long tagId,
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
    public void deleteTag(@PathVariable("tagId") long tagId) {
        try {
            store.deleteTag(tagId);
        } catch (SQLException e) {
            throw unavailable(e);
        }
    }

    /** 清掉一件作品上的全部 AI / 人工标签关系（词表保留）。 */
    @DeleteMapping("/artworks/{artworkId}/tags")
    public void deleteArtworkTags(@PathVariable("artworkId") long artworkId) {
        try {
            store.deleteArtworkTags(artworkId);
        } catch (SQLException e) {
            throw unavailable(e);
        }
    }

    /**
     * 启动批量打标签任务：先把完整任务状态（原始作品列表、覆盖选项）写入检查点，
     * 再返回 jobId，任务在后台单线程跑，每件作品后更新检查点。进程重启后凭
     * {@link #resumeJob(String)} 可恢复原任务。AI 未配置或绑定失败时任务记为
     * failed，不静默跳过。
     */
    @PostMapping("/jobs")
    public JobAccepted startJob(@RequestBody StartJobRequest request) {
        requireEnabled();
        requireNotStopping();
        if (request == null || request.artworkIds() == null || request.artworkIds().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "smart-tag.empty-job");
        }
        // 受理时校验 id：null 会让 List.copyOf 抛 NPE 裸奔 500，非正 id
        // 会被受理后跑到该件才失败、整批停在中间；都在这里 400 拒绝。
        if (request.artworkIds().stream().anyMatch(id -> id == null || id <= 0)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "smart-tag.invalid-artwork-id");
        }
        var ids = List.copyOf(new LinkedHashSet<>(request.artworkIds()));
        if (ids.size() > properties.snapshot().batchSize()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "smart-tag.batch-too-large");
        }
        String jobId = UUID.randomUUID().toString();
        var job = new SmartTagStore.SmartTagJob(jobId, 0L, null, "running", null,
                System.currentTimeMillis(), ids, effectiveOverwrite(request.overwrite()), 0);
        try {
            store.saveJobCheckpoint(job);
        } catch (SQLException e) {
            throw unavailable(e);
        }
        submit(job, null);
        return new JobAccepted(jobId, "running");
    }

    /**
     * 恢复一个未完成的批量任务（paused / failed / 重启后遗留的 running）：
     * 按检查点保存的原始列表、覆盖选项与下一件下标继续，配置指纹必须与检查点
     * 记录一致，否则暂停并保留检查点，不静默用新配置重跑。已完成的任务返回 409。
     */
    @PostMapping("/jobs/{jobId}/resume")
    public JobAccepted resumeJob(@PathVariable("jobId") String jobId) {
        requireEnabled();
        requireNotStopping();
        var existing = loadJobOr404(jobId);
        requireResumable(existing);
        // 原子取得执行权：并发恢复只有一个能入队，其余直接报 running，
        // 不会各自拿旧检查点重复执行、重复调用模型。
        if (!runningJobs.add(jobId)) {
            return new JobAccepted(jobId, "running");
        }
        try {
            // 取得执行权后重读检查点，以最新进度为准（不信任取得前的读数）。
            var job = loadJobOr404(jobId);
            requireResumable(job);
            checkpointErrors.remove(jobId);
            // 先把 running 落库再入队：恢复返回后立刻查询（哪怕首件推理
            // 还没完成）也应看到正在执行，而不是旧的 paused 让页面停轮询。
            var running = new SmartTagStore.SmartTagJob(job.jobId(), job.cursorArtworkId(),
                    job.fingerprint(), "running", null, System.currentTimeMillis(),
                    job.artworkIds(), job.overwrite(), job.nextIndex());
            try {
                store.saveJobCheckpoint(running);
            } catch (SQLException e) {
                throw unavailable(e);
            }
            enqueue(running, running.fingerprint());
        } catch (RuntimeException e) {
            runningJobs.remove(jobId);
            throw e;
        }
        return new JobAccepted(jobId, "running");
    }

    private SmartTagStore.SmartTagJob loadJobOr404(String jobId) {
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

    private static void requireResumable(SmartTagStore.SmartTagJob job) {
        if ("done".equals(job.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "smart-tag.job-done");
        }
        if (job.artworkIds().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "smart-tag.job-not-resumable");
        }
    }

    /** 查批量任务进度 / 检查点：没有该任务返回 404。 */
    @GetMapping("/jobs/{jobId}")
    public SmartTagStore.SmartTagJob jobStatus(@PathVariable("jobId") String jobId) {
        try {
            var job = store.loadJob(jobId);
            if (job == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "smart-tag.job-not-found");
            }
            String checkpointError = checkpointErrors.get(jobId);
            if (checkpointError == null && runningJobs.contains(jobId)
                    && !"done".equals(job.status()) && !"running".equals(job.status())) {
                // 本进程已受理并在执行 / 排队，但库里还留着恢复前的状态：
                // 查询应反映正在执行，页面才不会停轮询。
                return new SmartTagStore.SmartTagJob(job.jobId(), job.cursorArtworkId(),
                        job.fingerprint(), "running", null, job.updatedAt(),
                        job.artworkIds(), job.overwrite(), job.nextIndex());
            }
            if (checkpointError != null && "running".equals(job.status())) {
                // 检查点写失败后任务已停止推进，但库里仍是旧 running；
                // 查询时报告真实终态与原因，可凭 resume 从旧检查点重试。
                return new SmartTagStore.SmartTagJob(job.jobId(), job.cursorArtworkId(),
                        job.fingerprint(), "failed", checkpointError, job.updatedAt(),
                        job.artworkIds(), job.overwrite(), job.nextIndex());
            }
            return job;
        } catch (SQLException e) {
            throw unavailable(e);
        }
    }

    private void submit(SmartTagStore.SmartTagJob job, String expectedFingerprint) {
        if (runningJobs.add(job.jobId())) {
            enqueue(job, expectedFingerprint);
        }
    }

    /** 入队执行（调用方须已取得该 job 的执行权）。 */
    private void enqueue(SmartTagStore.SmartTagJob job, String expectedFingerprint) {
        try {
            jobs.execute(new JobTask(job, expectedFingerprint));
        } catch (RejectedExecutionException e) {
            runningJobs.remove(job.jobId());
            checkpoint(job, job.nextIndex(), job.fingerprint(), "paused",
                    "smart-tag.plugin-stopping", job.cursorArtworkId());
        }
    }

    /**
     * 排队中的批量任务。停止时 {@code shutdownNow()} 返回从未开始的任务，
     * 凭它把已受理未执行的任务落为可恢复状态，而不是丢弃后仍显示 running。
     */
    private final class JobTask implements Runnable {
        private final SmartTagStore.SmartTagJob job;
        private final String expectedFingerprint;

        private JobTask(SmartTagStore.SmartTagJob job, String expectedFingerprint) {
            this.job = job;
            this.expectedFingerprint = expectedFingerprint;
        }

        @Override
        public void run() {
            runJob(job, expectedFingerprint);
        }
    }

    private void runJob(SmartTagStore.SmartTagJob job, String expectedFingerprint) {
        String jobId = job.jobId();
        var artworkIds = job.artworkIds();
        boolean overwrite = job.overwrite();
        int index = Math.min(Math.max(job.nextIndex(), 0), artworkIds.size());
        long cursor = job.cursorArtworkId();
        try {
            SmartTagBatchSession session;
            try {
                session = service.beginBatch(expectedFingerprint);
            } catch (IllegalStateException | ServiceAccessException e) {
                boolean configChanged = e instanceof ServiceAccessException
                        || "smart-tag.config-changed".equals(e.getMessage());
                checkpoint(job, index, expectedFingerprint,
                        configChanged ? "paused" : "failed",
                        configChanged ? "smart-tag.config-changed" : e.getMessage(), cursor);
                return;
            }
            String fingerprint = session.fingerprint();
            for (; index < artworkIds.size(); index++) {
                long artworkId = artworkIds.get(index);
                if (stopping || Thread.currentThread().isInterrupted()) {
                    checkpoint(job, index, fingerprint, "paused",
                            "smart-tag.plugin-stopping", cursor);
                    return;
                }
                if (session.isStale()) {
                    checkpoint(job, index, fingerprint, "paused",
                            "smart-tag.config-changed", cursor);
                    return;
                }
                try {
                    if (!overwrite && !store.tagsForArtwork(artworkId).isEmpty()) {
                        cursor = artworkId;
                        if (!checkpoint(job, index + 1, fingerprint, "running", null, cursor)) {
                            return;
                        }
                        continue;
                    }
                    var input = toInput(artworkId);
                    var result = session.tagOne(input);
                    cursor = artworkId;
                    // 结果与推进后的进度同事务提交：进度写失败时结果一并
                    // 回滚，不会出现新标签已提交、检查点还停在这一件，
                    // 恢复后重复调用模型（覆盖模式下尤其如此）。
                    var progress = new SmartTagStore.SmartTagJob(jobId, cursor,
                            fingerprint, "running", null, System.currentTimeMillis(),
                            artworkIds, overwrite, index + 1);
                    try {
                        store.commitBatchResult(artworkId, result, overwrite,
                                fingerprint, progress);
                        checkpointErrors.remove(jobId);
                    } catch (SQLException e) {
                        checkpointErrors.put(jobId, "smart-tag.checkpoint-failed");
                        return;
                    }
                } catch (ResponseStatusException e) {
                    // 作品已删除 / 画廊不可用等单件失败：记录并停在当前件，
                    // 状态落 failed，不留在 running；恢复时从这件重试。
                    checkpoint(job, index, fingerprint, "failed", e.getReason(), cursor);
                    return;
                } catch (IllegalStateException | ServiceAccessException e) {
                    // AI 提供者在上传 / 推理期间撤回（ServiceAccessException）
                    // 与配置变化同等处理：暂停并保留检查点，不卡 running。
                    checkpoint(job, index, fingerprint, "paused",
                            e instanceof IllegalStateException ? e.getMessage()
                                    : "smart-tag.config-changed", cursor);
                    return;
                } catch (AiClientException e) {
                    boolean configChanged = e.getMessage() != null
                            && e.getMessage().contains("CONFIG_CHANGED");
                    checkpoint(job, index, fingerprint,
                            configChanged ? "paused" : "failed", e.getMessage(), cursor);
                    return;
                } catch (IllegalArgumentException | SmartTagAiException | SQLException e) {
                    // 模型返回无效 JSON、明确失败状态、存储失败：同样落 failed。
                    checkpoint(job, index, fingerprint, "failed", e.getMessage(), cursor);
                    return;
                }
            }
            checkpoint(job, index, fingerprint, "done", null, cursor);
        } finally {
            runningJobs.remove(jobId);
        }
    }

    /**
     * 写检查点。成功返回 true 并清掉该任务的旧写入失败记录；失败返回 false，
     * 原因记在内存里供 {@link #jobStatus(String)} 查询（库里写不进去时只能
     * 这样保留可查询的失败原因），调用方据此停止推进。
     */
    private boolean checkpoint(SmartTagStore.SmartTagJob job, int nextIndex, String fingerprint,
                               String status, String error, long cursor) {
        try {
            store.saveJobCheckpoint(new SmartTagStore.SmartTagJob(job.jobId(), cursor,
                    fingerprint, status, error, System.currentTimeMillis(),
                    job.artworkIds(), job.overwrite(), nextIndex));
            checkpointErrors.remove(job.jobId());
            return true;
        } catch (SQLException e) {
            checkpointErrors.put(job.jobId(), "smart-tag.checkpoint-failed");
            return false;
        }
    }

    /**
     * 插件卸载 / 热重载时由宿主子上下文关闭触发：停止接受新任务，中断正在跑的
     * 批量线程；任务在下一件开始前把状态落为 paused 并保留完整检查点，
     * 重载后可凭 resume 继续，不留旧线程继续存活。
     */
    @Override
    public void destroy() {
        shutdown();
    }

    public void shutdown() {
        stopping = true;
        // shutdownNow 返回已受理但从未开始的排队任务：逐个落为 paused
        // 并保留原进度，重载后可查到正确状态并凭 resume 继续；正在执行
        // 的任务在下一件开始前自行落 paused。
        for (var pending : jobs.shutdownNow()) {
            if (pending instanceof JobTask task) {
                checkpoint(task.job, task.job.nextIndex(),
                        task.expectedFingerprint != null
                                ? task.expectedFingerprint : task.job.fingerprint(),
                        "paused", "smart-tag.plugin-stopping",
                        task.job.cursorArtworkId());
                runningJobs.remove(task.job.jobId());
            }
        }
        try {
            jobs.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 执行器是否已停止（生命周期测试与诊断用）。 */
    boolean executorTerminated() {
        return jobs.isTerminated();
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
