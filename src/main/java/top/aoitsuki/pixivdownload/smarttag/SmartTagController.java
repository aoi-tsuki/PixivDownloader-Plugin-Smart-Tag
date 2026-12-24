package top.aoitsuki.pixivdownload.smarttag;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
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
import top.sywyar.pixivdownload.core.web.KnownErrorCodes;
import top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean;
import top.sywyar.pixivdownload.plugin.api.web.ApiErrorResponse;
import top.sywyar.pixivdownload.plugin.api.service.ServiceAccessException;
import top.sywyar.pixivdownload.plugin.api.task.PluginRuntimeTask;
import top.sywyar.pixivdownload.plugin.api.task.PluginRuntimeTaskRegistrar;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.io.IOException;
import java.nio.file.Files;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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
@KnownErrorCodes(status = "400", value = {"smart-tag.empty-job",
        "smart-tag.invalid-artwork-id", "smart-tag.batch-too-large",
        "smart-tag.bad-display-name"})
@KnownErrorCodes(status = "404", value = {"smart-tag.artwork-not-found",
        "smart-tag.tag-not-found", "smart-tag.job-not-found"})
@KnownErrorCodes(status = "409", value = {"smart-tag.already-tagged",
        "smart-tag.job-done", "smart-tag.job-not-resumable"})
@KnownErrorCodes(status = "502", value = {"smart-tag.ai-failed"})
@KnownErrorCodes(status = "503", value = {"smart-tag.disabled",
        "smart-tag.plugin-stopping", "smart-tag.ai-unavailable",
        "smart-tag.config-unverifiable", "smart-tag.provider-unavailable",
        "smart-tag.gallery-unavailable", "smart-tag.storage-unavailable"})
public class SmartTagController implements DisposableBean {

    /**
     * 作品 id 只接受 JSON 整数：默认绑定会把 {@code 42.5} 截断成 42，
     * 结果给另一件作品发图片、覆盖它的标签。非整数在反序列化边界整批
     * 拒绝，不创建任务、不调用模型、不修改旧标签。
     */
    public static final class ExactInteger extends ValueDeserializer<Long> {
        @Override
        public Long deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
                return context.reportInputMismatch(Long.class,
                        "artwork id must be a JSON integer");
            }
            return parser.getLongValue();
        }
    }

    /** overwrite 只接受 JSON 布尔值：数字 / 字符串不强制转换成 true。 */
    public static final class ExactBoolean extends ValueDeserializer<Boolean> {
        @Override
        public Boolean deserialize(JsonParser parser, DeserializationContext context) {
            if (parser.hasToken(JsonToken.VALUE_TRUE)) {
                return Boolean.TRUE;
            }
            if (parser.hasToken(JsonToken.VALUE_FALSE)) {
                return Boolean.FALSE;
            }
            if (parser.hasToken(JsonToken.VALUE_NULL)) {
                return null;
            }
            return context.reportInputMismatch(Boolean.class,
                    "overwrite must be a JSON boolean");
        }
    }

    /** 打标签请求：作品 id 由路径给；overwrite 缺省时取设置页的默认值。 */
    public record TagOneRequest(
            @JsonDeserialize(using = ExactBoolean.class)
            @Schema(description = "Overwrite existing AI tags; defaults to the settings value")
            Boolean overwrite) {
    }

    /** 批量打标签请求：作品 id 列表 + 是否覆盖已有标签（缺省取设置默认值）。 */
    public record StartJobRequest(
            @JsonDeserialize(contentUsing = ExactInteger.class)
            @Schema(description = "Error response")
            List<@NotNull @Positive Long> artworkIds,
            @JsonDeserialize(using = ExactBoolean.class)
            @Schema(description = "Overwrite existing AI tags; defaults to the settings value")
            Boolean overwrite) {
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

    private static final Logger log = LoggerFactory.getLogger(SmartTagController.class);

    /** 批量队列上限：无界队列会让阻塞的推理后面积压任意多已受理任务。 */
    static final int MAX_QUEUED_JOBS = 16;

    private final SmartTagService service;
    private final SmartTagStore store;
    private final WorkMetadataRepository metadata;
    private final WorkAssetService assets;
    private final ThreadPoolExecutor jobs = new ThreadPoolExecutor(1, 1,
            0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(MAX_QUEUED_JOBS), r -> {
        var t = new Thread(r, "smart-tag-batch");
        t.setDaemon(true);
        return t;
    }, new ThreadPoolExecutor.AbortPolicy());
    /** 宿主任务登记入口（子上下文提供）；缺席时退回本插件执行器直接运行。 */
    private final PluginRuntimeTaskRegistrar tasks;
    private final Set<String> runningJobs = ConcurrentHashMap.newKeySet();
    /** 已受理任务的宿主包装器与取消句柄，按 jobId 供取消入口与停机使用。 */
    private final Map<String, PluginRuntimeTask> registeredTasks = new ConcurrentHashMap<>();
    private final Map<String, FutureTask<?>> jobFutures = new ConcurrentHashMap<>();
    /** 用户已请求取消的任务：执行线程在下一件 / 提交前据此停下。 */
    private final Set<String> cancelledJobs = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean shutdownOnce = new AtomicBoolean();
    /**
     * 按作品协调执行权的条纹锁：同一作品的单件与批量打标串行执行，
     * overwrite=false 的防覆盖检查与写入不被并发穿插。
     */
    private final Object[] artworkStripes = new Object[64];

    {
        for (int i = 0; i < artworkStripes.length; i++) {
            artworkStripes[i] = new Object();
        }
    }

    /**
     * 按任务协调状态更新的条纹锁：取消、恢复、完成共享同一把锁，
     * 迟到的取消不会把已完成任务的检查点回退。
     */
    private final Object[] jobStripes = new Object[64];

    {
        for (int i = 0; i < jobStripes.length; i++) {
            jobStripes[i] = new Object();
        }
    }

    private Object jobStateLock(String jobId) {
        return jobStripes[(jobId.hashCode() & 0x7fffffff) % jobStripes.length];
    }

    /** 本进程已确认完成的任务：终态检查点不被迟到写入回退。 */
    // 插入顺序集合：超限时淘汰的确实是最旧的终态守卫；访问持集合锁。
    private final Set<String> completedJobs =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    private Object artworkLock(long artworkId) {
        return artworkStripes[(int) ((artworkId ^ (artworkId >>> 16)) & 63)];
    }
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
        this(service, store, metadata, assets, properties, null);
    }

    public SmartTagController(SmartTagService service, SmartTagStore store,
                              WorkMetadataRepository metadata, WorkAssetService assets,
                              SmartTagProperties properties,
                              PluginRuntimeTaskRegistrar tasks) {
        this.service = service;
        this.store = store;
        this.metadata = metadata;
        this.assets = assets;
        this.properties = properties;
        this.tasks = tasks;
    }

    /** 业务错误转统一错误结构，保留 smart-tag.* 原因键。 */
    @ExceptionHandler(SmartTagApiException.class)
    public ResponseEntity<ApiErrorResponse> handleApiError(SmartTagApiException e) {
        return e.toResponse();
    }

    /** 当前生效的设置（页面打开时据此初始化覆盖勾选框；现读，热更新后即新值）。 */
    @GetMapping("/settings")
    @Operation(summary = "Current smart-tag settings")
    public SmartTagSettings settings() {
        return properties.snapshot();
    }

    private void requireEnabled() {
        if (!properties.snapshot().enabled()) {
            throw new SmartTagApiException(HttpStatus.SERVICE_UNAVAILABLE,
                    "smart-tag.disabled");
        }
    }

    private void requireNotStopping() {
        if (stopping) {
            throw new SmartTagApiException(HttpStatus.SERVICE_UNAVAILABLE,
                    "smart-tag.plugin-stopping");
        }
    }

    private boolean effectiveOverwrite(Boolean requested) {
        return requested != null ? requested : properties.snapshot().overwriteExisting();
    }

    /** 列出一件作品上的 AI / 人工标签。 */
    @GetMapping("/tags")
    @Operation(summary = "List smart tags on an artwork")
    @ApiResponses({
            @ApiResponse(responseCode = "200", useReturnTypeSchema = true, description = "Tag list"),
            @ApiResponse(responseCode = "503", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)), description = "Plugin storage unavailable")})
    public List<SmartTagStore.ArtworkTag> tagsForArtwork(@RequestParam("artworkId") long artworkId) {
        try {
            return store.tagsForArtwork(artworkId);
        } catch (SQLException e) {
            throw unavailable(e);
        }
    }

    /** 列出标签词表（供管理页与智能收藏夹的筛选器用）。 */
    @GetMapping("/tags/vocabulary")
    @Operation(summary = "List tag vocabulary")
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
    @Operation(summary = "Tag one artwork with AI")
    @ApiResponses({
            @ApiResponse(responseCode = "200", useReturnTypeSchema = true, description = "Tagging completed"),
            @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)), description = "Invalid request"),
            @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)),
                    description = "Error response"),
            @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)),
                    description = "Error response"),
            @ApiResponse(responseCode = "502", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)),
                    description = "Error response"),
            @ApiResponse(responseCode = "503", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)),
                    description = "Error response")})
    public TagOneResponse tagOne(@PathVariable("artworkId") long artworkId,
                                 @RequestBody(required = false) TagOneRequest request) {
        requireEnabled();
        boolean overwrite = effectiveOverwrite(request == null ? null : request.overwrite());
        // 同一作品的单件与批量打标串行：防覆盖检查、推理、写入不被穿插，
        // 两边 overwrite=false 时不会各写一份、调用两次模型。
        synchronized (artworkLock(artworkId)) {
            try {
                // 等待作品锁期间可能关掉开关 / 插件开始停止：模型调用前复查。
                requireEnabled();
                requireNotStopping();
                if (!overwrite && !store.tagsForArtwork(artworkId).isEmpty()) {
                    throw new SmartTagApiException(HttpStatus.CONFLICT,
                            "smart-tag.already-tagged");
                }
                var input = toInput(artworkId);
                requireEnabled();
                requireNotStopping();
                var result = service.tagOne(input);
                requireEnabled();
                requireNotStopping();
                if (overwrite) {
                    // 同一事务里替换 AI 标签：人工标签保留，写入失败整笔回滚。
                    store.replaceAiResult(artworkId, result, null);
                } else if (!store.saveResultIfAbsent(artworkId, result,
                        SmartTagStore.SOURCE_AI, null)) {
                    // 提交时复查发现已被其它路径打上标签：按防覆盖语义报 409，
                    // 不写第二份。业务原因保留在 reason 里，不被通用异常文案吞掉。
                    throw new SmartTagApiException(HttpStatus.CONFLICT,
                            "smart-tag.already-tagged");
                }
                log.info("smart-tag single artwork={} overwrite={} tags={}",
                        artworkId, overwrite, result.tags().size());
                return new TagOneResponse(artworkId, store.tagsForArtwork(artworkId),
                        result.summary(), result.confidence());
            } catch (SQLException e) {
                throw unavailable(e);
            } catch (AiClientException | IllegalArgumentException e) {
                // 提供者异常原文只进日志，不经响应返回。
                log.warn("smart-tag single artwork={} ai failed type={}", artworkId, e.getClass().getSimpleName());
                throw new SmartTagApiException(HttpStatus.BAD_GATEWAY,
                        "smart-tag.ai-failed", e);
            } catch (SmartTagAiException e) {
                throw new SmartTagApiException(HttpStatus.BAD_GATEWAY, e.errorKey(), e);
            } catch (IllegalStateException | ServiceAccessException e) {
                // 提供者在调用期间撤回同样按服务不可用报告，不让异常裸奔成 500。
                throw new SmartTagApiException(HttpStatus.SERVICE_UNAVAILABLE,
                        e instanceof IllegalStateException
                                ? errorKeyOf(e, "smart-tag.ai-unavailable")
                                : "smart-tag.provider-unavailable", e);
            }
        }
    }

    /** 改一个标签的显示名（不改归一化名称，不断开已有关系）。不存在返回 404。 */
    @PutMapping("/tags/{tagId}")
    @Operation(summary = "Rename a tag")
    @ApiResponses({
            @ApiResponse(responseCode = "200", useReturnTypeSchema = true, description = "Renamed tag"),
            @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)), description = "Display name is empty"),
            @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)), description = "Tag not found")})
    public SmartTagStore.SmartTag renameTag(@PathVariable("tagId") long tagId,
                                           @RequestBody RenameTagRequest request) {
        String displayName = request == null ? ""
                : SmartTagStore.trimDisplayName(request.displayName());
        if (displayName.isEmpty()) {
            throw new SmartTagApiException(HttpStatus.BAD_REQUEST, "smart-tag.bad-display-name");
        }
        try {
            if (store.renameTag(tagId, displayName) == 0) {
                throw new SmartTagApiException(HttpStatus.NOT_FOUND, "smart-tag.tag-not-found");
            }
            return store.listTags().stream()
                    .filter(t -> t.id() == tagId)
                    .findFirst()
                    .orElseThrow(() -> new SmartTagApiException(HttpStatus.NOT_FOUND,
                            "smart-tag.tag-not-found"));
        } catch (SQLException e) {
            throw unavailable(e);
        }
    }

    /** 删一个标签：先删全部关系行，再删词表行。 */
    @DeleteMapping("/tags/{tagId}")
    @Operation(summary = "Delete a tag and its relations")
    public void deleteTag(@PathVariable("tagId") long tagId) {
        try {
            store.deleteTag(tagId);
        } catch (SQLException e) {
            throw unavailable(e);
        }
    }

    /** 清掉一件作品上的全部 AI / 人工标签关系（词表保留）。 */
    @DeleteMapping("/artworks/{artworkId}/tags")
    @Operation(summary = "Clear all smart tags on an artwork")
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
    @Operation(summary = "Start a batch tagging job")
    @ApiResponses({
            @ApiResponse(responseCode = "200", useReturnTypeSchema = true,
                    description = "Error response"),
            @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)),
                    description = "Error response"),
            @ApiResponse(responseCode = "503", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)),
                    description = "Error response")})
    public JobAccepted startJob(@RequestBody StartJobRequest request) {
        requireEnabled();
        requireNotStopping();
        if (request == null || request.artworkIds() == null || request.artworkIds().isEmpty()) {
            throw new SmartTagApiException(HttpStatus.BAD_REQUEST, "smart-tag.empty-job");
        }
        // 受理时校验 id：null 会让 List.copyOf 抛 NPE 裸奔 500，非正 id
        // 会被受理后跑到该件才失败、整批停在中间；都在这里 400 拒绝。
        // 小数 id 已在反序列化边界被 ExactInteger 整批拒绝。
        if (request.artworkIds().stream().anyMatch(id -> id == null || id <= 0)) {
            throw new SmartTagApiException(HttpStatus.BAD_REQUEST,
                    "smart-tag.invalid-artwork-id");
        }
        var ids = List.copyOf(new LinkedHashSet<>(request.artworkIds()));
        if (ids.size() > properties.snapshot().batchSize()) {
            throw new SmartTagApiException(HttpStatus.BAD_REQUEST,
                    "smart-tag.batch-too-large");
        }
        // 受理阶段就固定配置身份并持久化：排队期间改了 AI 接口 / 模型，
        // 任务开始时按指纹不一致暂停，不静默向新配置发送作品图片。
        String fingerprint;
        try {
            fingerprint = service.currentFingerprint();
        } catch (ServiceAccessException e) {
            throw new SmartTagApiException(HttpStatus.SERVICE_UNAVAILABLE,
                    "smart-tag.provider-unavailable", e);
        }
        String jobId = UUID.randomUUID().toString();
        boolean overwrite = effectiveOverwrite(request.overwrite());
        if (fingerprint == null) {
            // 没有可验证指纹（AI 未配置 / 提供者不给指纹）：先落 paused
            // 等明确处理，不受理成 running 后在后台自行决定用哪套配置。
            var paused = new SmartTagStore.SmartTagJob(jobId, 0L, null, "paused",
                    "smart-tag.config-unverifiable", System.currentTimeMillis(),
                    ids, overwrite, 0);
            try {
                store.saveJobCheckpoint(paused);
            } catch (SQLException e) {
                throw unavailable(e);
            }
            log.info("smart-tag job {} accepted paused config-unverifiable artworks={}",
                    jobId, ids.size());
            return new JobAccepted(jobId, "paused");
        }
        var job = new SmartTagStore.SmartTagJob(jobId, 0L, fingerprint, "running", null,
                System.currentTimeMillis(), ids, overwrite, 0);
        runningJobs.add(jobId);
        try {
            store.saveJobCheckpoint(job);
        } catch (SQLException e) {
            runningJobs.remove(jobId);
            throw unavailable(e);
        }
        String status = enqueue(job, fingerprint);
        log.info("smart-tag job {} accepted status={} artworks={} overwrite={}",
                jobId, status, ids.size(), overwrite);
        return new JobAccepted(jobId, status);
    }

    /**
     * 恢复一个未完成的批量任务（paused / failed / 重启后遗留的 running）：
     * 按检查点保存的原始列表、覆盖选项与下一件下标继续，配置指纹必须与检查点
     * 记录一致，否则暂停并保留检查点，不静默用新配置重跑。已完成的任务返回 409。
     * 检查点没有指纹（受理时配置不可验证）时，恢复是用户的明确确认：
     * 在恢复受理时固定当前配置指纹并持久化，之后仍按该指纹校验。
     */
    @PostMapping("/jobs/{jobId}/resume")
    @Operation(summary = "Resume an unfinished batch job")
    @ApiResponses({
            @ApiResponse(responseCode = "200", useReturnTypeSchema = true, description = "Resumed (or already running)"),
            @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)), description = "Job not found"),
            @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)), description = "Job completed or not resumable"),
            @ApiResponse(responseCode = "503", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)),
                    description = "Error response")})
    public JobAccepted resumeJob(@PathVariable("jobId") String jobId) {
        // 与取消 / 孤儿判定共享任务状态锁：取得执行权、落库 running、
        // 入队都在锁内，查询的孤儿标记不会覆盖刚受理的恢复。
        synchronized (jobStateLock(jobId)) {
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
                cancelledJobs.remove(jobId);
                String fingerprint = job.fingerprint();
                if (fingerprint == null || fingerprint.isBlank()) {
                    try {
                        fingerprint = service.currentFingerprint();
                    } catch (ServiceAccessException e) {
                        throw new SmartTagApiException(HttpStatus.SERVICE_UNAVAILABLE,
                                "smart-tag.provider-unavailable", e);
                    }
                    if (fingerprint == null) {
                        throw new SmartTagApiException(HttpStatus.SERVICE_UNAVAILABLE,
                                "smart-tag.config-unverifiable");
                    }
                }
                // 先把 running 与固定指纹落库再入队：恢复返回后立刻查询
                // （哪怕首件推理还没完成）也应看到正在执行，而不是旧的
                // paused 让页面停轮询；重启后指纹也不会丢。
                var running = new SmartTagStore.SmartTagJob(job.jobId(), job.cursorArtworkId(),
                        fingerprint, "running", null, System.currentTimeMillis(),
                        job.artworkIds(), job.overwrite(), job.nextIndex());
                try {
                    store.saveJobCheckpoint(running);
                } catch (SQLException e) {
                    throw unavailable(e);
                }
                String status = enqueue(running, fingerprint);
                log.info("smart-tag job {} resume status={} nextIndex={}",
                        jobId, status, running.nextIndex());
                return new JobAccepted(jobId, status);
            } catch (RuntimeException e) {
                runningJobs.remove(jobId);
                throw e;
            }
        }
    }

    /**
     * 取消一个批量任务：排队中的直接落 paused（smart-tag.cancelled），
     * 执行中的在当前件提交前 / 下一件开始前停下并保留检查点，可再恢复。
     * 不在本进程执行（已终态或重启遗留）的任务直接落 paused。
     */
    @PostMapping("/jobs/{jobId}/cancel")
    @Operation(summary = "Cancel a batch job (checkpoint kept)")
    @ApiResponses({
            @ApiResponse(responseCode = "200", useReturnTypeSchema = true, description = "Cancellation accepted"),
            @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)), description = "Job not found"),
            @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)), description = "Job already completed")})
    public JobAccepted cancelJob(@PathVariable("jobId") String jobId) {
        // 与恢复 / 完成共享任务状态锁并在锁内重读检查点：等待期间任务
        // 已完成时返回 409，不把旧进度写回；已 failed / paused 的任务
        // 保留原有诊断，不被取消覆盖。
        synchronized (jobStateLock(jobId)) {
            var job = loadJobOr404(jobId);
            if ("done".equals(job.status()) || completedJobs.contains(jobId)) {
                throw new SmartTagApiException(HttpStatus.CONFLICT,
                        "smart-tag.job-done");
            }
            if ("failed".equals(job.status()) || "paused".equals(job.status())) {
                return new JobAccepted(jobId, job.status());
            }
            cancelledJobs.add(jobId);
            // 先取齐宿主登记与 Future 再取消：先取消宿主登记句柄，
            // 再取消 Future 并从执行器队列移除，避免登记残留与
            // 已取消任务继续占队列槽位造成虚假 queue-full。
            var registered = registeredTasks.get(jobId);
            var future = jobFutures.get(jobId);
            if (registered != null) {
                registered.cancel();
            }
            if (future != null) {
                future.cancel(false);
                jobs.remove(future);
            }
            if (!runningJobs.contains(jobId)) {
                checkpoint(job, job.nextIndex(), job.fingerprint(), "paused",
                        "smart-tag.cancelled", job.cursorArtworkId());
                cancelledJobs.remove(jobId);
            }
            log.info("smart-tag job {} cancel requested", jobId);
            return new JobAccepted(jobId, "paused");
        }
    }

    private SmartTagStore.SmartTagJob loadJobOr404(String jobId) {
        try {
            var job = store.loadJob(jobId);
            if (job == null) {
                throw new SmartTagApiException(HttpStatus.NOT_FOUND, "smart-tag.job-not-found");
            }
            return job;
        } catch (SQLException e) {
            throw unavailable(e);
        }
    }

    private static void requireResumable(SmartTagStore.SmartTagJob job) {
        if ("done".equals(job.status())) {
            throw new SmartTagApiException(HttpStatus.CONFLICT, "smart-tag.job-done");
        }
        if (job.artworkIds().isEmpty()) {
            throw new SmartTagApiException(HttpStatus.CONFLICT, "smart-tag.job-not-resumable");
        }
    }

    /** 查批量任务进度 / 检查点：没有该任务返回 404。 */
    @GetMapping("/jobs/{jobId}")
    @Operation(summary = "Get batch job progress / checkpoint")
    @ApiResponses({
            @ApiResponse(responseCode = "200", useReturnTypeSchema = true, description = "Job status and checkpoint"),
            @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)), description = "Job not found")})
    public SmartTagStore.SmartTagJob jobStatus(@PathVariable("jobId") String jobId) {
        try {
            var job = store.loadJob(jobId);
            if (job == null) {
                throw new SmartTagApiException(HttpStatus.NOT_FOUND, "smart-tag.job-not-found");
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
            if (checkpointError == null && "running".equals(job.status())
                    && !runningJobs.contains(jobId)) {
                // 持久 running 但本进程没有执行者：检查点写入失败后
                // 重启、或旧实例遗留。明确标为中断并尽量落盘，
                // 不再假装正在运行；恢复可能重复调用模型，页面会提示。
                // 与恢复共享任务状态锁并在锁内重读：等待期间任务已被
                // 恢复受理时不拿旧快照覆盖正在执行的任务。
                synchronized (jobStateLock(jobId)) {
                    var fresh = store.loadJob(jobId);
                    if (fresh != null && "running".equals(fresh.status())
                            && !runningJobs.contains(jobId)) {
                        var interrupted = new SmartTagStore.SmartTagJob(
                                fresh.jobId(), fresh.cursorArtworkId(),
                                fresh.fingerprint(), "paused",
                                "smart-tag.interrupted",
                                System.currentTimeMillis(), fresh.artworkIds(),
                                fresh.overwrite(), fresh.nextIndex());
                        checkpoint(fresh, fresh.nextIndex(), fresh.fingerprint(),
                                "paused", "smart-tag.interrupted",
                                fresh.cursorArtworkId());
                        return interrupted;
                    }
                    return fresh == null ? job : fresh;
                }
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

    private String submit(SmartTagStore.SmartTagJob job, String expectedFingerprint) {
        if (runningJobs.add(job.jobId())) {
            return enqueue(job, expectedFingerprint);
        }
        return "running";
    }

    /**
     * 入队执行（调用方须已取得该 job 的执行权）。任务先登记到宿主
     * {@link PluginRuntimeTaskRegistrar}，包装器提交给本插件有界执行器，
     * 执行器返回的 Future 立即 bindCancellation——宿主热重载 quiesce
     * 时能看到真实活动任务、取消排队任务并等待执行中的任务排空，
     * 不会误判已排空后让新实例重复恢复同一任务。登记被拒（owner 已
     * 停止接收）或队列已满时任务落 paused，可恢复，不假装 running。
     */
    private String enqueue(SmartTagStore.SmartTagJob job, String expectedFingerprint) {
        var jobTask = new JobTask(job, expectedFingerprint);
        PluginRuntimeTask registered = null;
        if (tasks != null) {
            try {
                registered = tasks.registerOneShot(jobTask);
            } catch (RejectedExecutionException e) {
                runningJobs.remove(job.jobId());
                checkpoint(job, job.nextIndex(), expectedFingerprint, "paused",
                        "smart-tag.plugin-stopping", job.cursorArtworkId());
                log.info("smart-tag job {} paused plugin-stopping at enqueue", job.jobId());
                return "paused";
            }
            registeredTasks.put(job.jobId(), registered);
            jobTask.registered = registered;
        }
        Runnable delegate = registered != null ? registered : jobTask;
        var future = new FutureTask<Void>(delegate, null) {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                // 排队中被取消：业务任务不会再运行，在这里把检查点落为
                // 可恢复状态；执行中则只置中断，任务自行在提交前停下。
                if (jobTask.claimed.compareAndSet(false, true)) {
                    jobTask.onCancelledBeforeStart();
                }
                return super.cancel(mayInterruptIfRunning);
            }
        };
        jobFutures.put(job.jobId(), future);
        jobTask.future = future;
        try {
            jobs.execute(future);
        } catch (RejectedExecutionException e) {
            jobFutures.remove(job.jobId(), future);
            if (registered != null) {
                registeredTasks.remove(job.jobId(), registered);
                registered.discardUnsubmitted();
            }
            runningJobs.remove(job.jobId());
            String reason = stopping ? "smart-tag.plugin-stopping" : "smart-tag.queue-full";
            checkpoint(job, job.nextIndex(), expectedFingerprint, "paused",
                    reason, job.cursorArtworkId());
            log.info("smart-tag job {} paused {} at enqueue", job.jobId(), reason);
            return "paused";
        }
        if (registered != null) {
            registered.bindCancellation(future);
        }
        return "running";
    }

    /**
     * 排队中的批量任务。停止时 {@code shutdownNow()} 返回从未开始的任务，
     * 凭它把已受理未执行的任务落为可恢复状态，而不是丢弃后仍显示 running。
     * {@code claimed} 保证业务任务与取消落盘只发生一次。
     */
    private final class JobTask implements Runnable {
        private final SmartTagStore.SmartTagJob job;
        private final String expectedFingerprint;
        private final AtomicBoolean claimed = new AtomicBoolean();
        /** 本次执行的句柄：清理时条件移除，不误删新一次执行的句柄。 */
        volatile FutureTask<?> future;
        volatile PluginRuntimeTask registered;

        private JobTask(SmartTagStore.SmartTagJob job, String expectedFingerprint) {
            this.job = job;
            this.expectedFingerprint = expectedFingerprint;
        }

        @Override
        public void run() {
            if (claimed.compareAndSet(false, true)) {
                runJob(job, expectedFingerprint, this);
            }
        }

        /** 排队阶段被取消（用户取消或宿主 quiesce）：落可恢复状态。 */
        void onCancelledBeforeStart() {
            String reason = cancelledJobs.remove(job.jobId())
                    ? "smart-tag.cancelled" : "smart-tag.plugin-stopping";
            checkpoint(job, job.nextIndex(),
                    expectedFingerprint != null ? expectedFingerprint : job.fingerprint(),
                    "paused", reason, job.cursorArtworkId());
            runningJobs.remove(job.jobId());
            if (future != null) {
                jobFutures.remove(job.jobId(), future);
            }
            if (registered != null) {
                registeredTasks.remove(job.jobId(), registered);
            }
            log.info("smart-tag job {} paused {} before start", job.jobId(), reason);
        }
    }

    /**
     * 执行一个批量任务。整个执行都在异常边界内：配置检查、推理、提交
     * 任一步抛错都落成可查询的 paused / failed，不留永久 running。
     * 外部推理已完成但本地提交失败时标 {@code smart-tag.result-uncertain}：
     * 结果未落库，恢复重试可能再次调用模型并产生费用，明确告知用户，
     * 不承诺不重复计费。
     */
    private void runJob(SmartTagStore.SmartTagJob job, String expectedFingerprint,
                        JobTask task) {
        String jobId = job.jobId();
        var artworkIds = job.artworkIds();
        boolean overwrite = job.overwrite();
        int index = Math.min(Math.max(job.nextIndex(), 0), artworkIds.size());
        long cursor = job.cursorArtworkId();
        String fingerprint = expectedFingerprint;
        boolean inferenceDoneUncommitted = false;
        log.info("smart-tag job {} started nextIndex={} total={}",
                jobId, index, artworkIds.size());
        try {
            SmartTagBatchSession session;
            try {
                session = service.beginBatch(expectedFingerprint);
            } catch (IllegalStateException | ServiceAccessException e) {
                boolean configIssue = e instanceof ServiceAccessException
                        || isConfigKey(e.getMessage());
                String reason = e instanceof ServiceAccessException
                        ? "smart-tag.config-changed"
                        : errorKeyOf(e, "smart-tag.ai-unavailable");
                checkpoint(job, index, expectedFingerprint,
                        configIssue ? "paused" : "failed", reason, cursor);
                log.info("smart-tag job {} {} {}", jobId,
                        configIssue ? "paused" : "failed", reason);
                return;
            }
            fingerprint = session.fingerprint();
            for (; index < artworkIds.size(); index++) {
                long artworkId = artworkIds.get(index);
                String stopReason = stopReason(jobId);
                if (stopReason != null) {
                    checkpoint(job, index, fingerprint, "paused", stopReason, cursor);
                    log.info("smart-tag job {} paused {} nextIndex={}",
                            jobId, stopReason, index);
                    return;
                }
                if (!properties.snapshot().enabled()) {
                    // 排队期间关掉智能标签开关：已受理任务也不再推理。
                    checkpoint(job, index, fingerprint, "paused",
                            "smart-tag.disabled", cursor);
                    log.info("smart-tag job {} paused smart-tag.disabled", jobId);
                    return;
                }
                try {
                    // 配置检查也在单件异常边界内：提供者在检查期间撤回
                    // 同样落 paused，不让线程退出后仍显示 running。
                    if (session.isStale()) {
                        checkpoint(job, index, fingerprint, "paused",
                                "smart-tag.config-changed", cursor);
                        log.info("smart-tag job {} paused smart-tag.config-changed",
                                jobId);
                        return;
                    }
                    synchronized (artworkLock(artworkId)) {
                        // 等待作品锁期间可能已被取消 / 关闭开关：取得锁后、
                        // 准备媒体前先复查，不再向模型发送这件作品。
                        String lockStop = pauseReason(jobId);
                        if (lockStop != null) {
                            checkpoint(job, index, fingerprint, "paused",
                                    lockStop, cursor);
                            log.info("smart-tag job {} paused {} after artwork lock",
                                    jobId, lockStop);
                            return;
                        }
                        if (!overwrite && !store.tagsForArtwork(artworkId).isEmpty()) {
                            cursor = artworkId;
                            if (!checkpoint(job, index + 1, fingerprint, "running",
                                    null, cursor)) {
                                return;
                            }
                            continue;
                        }
                        var input = toInput(artworkId);
                        // 媒体准备完成后、实际模型调用前再复查一次。
                        String preCallStop = pauseReason(jobId);
                        if (preCallStop != null) {
                            checkpoint(job, index, fingerprint, "paused",
                                    preCallStop, cursor);
                            log.info("smart-tag job {} paused {} before model call",
                                    jobId, preCallStop);
                            return;
                        }
                        var result = session.tagOne(input);
                        inferenceDoneUncommitted = true;
                        // 推理期间被取消 / 关闭开关 / 插件停止：不提交结果。
                        String lateStop = pauseReason(jobId);
                        if (lateStop != null) {
                            checkpoint(job, index, fingerprint, "paused",
                                    lateStop, cursor);
                            log.info("smart-tag job {} paused {} after inference",
                                    jobId, lateStop);
                            return;
                        }
                        cursor = artworkId;
                        // 结果与推进后的进度同事务提交：进度写失败时结果一并
                        // 回滚，不会出现新标签已提交、检查点还停在这一件。
                        var progress = new SmartTagStore.SmartTagJob(jobId, cursor,
                                fingerprint, "running", null,
                                System.currentTimeMillis(), artworkIds, overwrite,
                                index + 1);
                        try {
                            synchronized (jobStateLock(jobId)) {
                                String commitStop = pauseReason(jobId);
                                if (commitStop != null) {
                                    checkpoint(job, index, fingerprint, "paused",
                                            commitStop, cursor);
                                    log.info("smart-tag job {} paused {} before commit",
                                            jobId, commitStop);
                                    return;
                                }
                                store.commitBatchResult(artworkId, result, overwrite,
                                        fingerprint, progress);
                            }
                            checkpointErrors.remove(jobId);
                            inferenceDoneUncommitted = false;
                        } catch (SQLException e) {
                            // 推理已执行、本地未提交：独立再试一次把不确定
                            // 状态持久化（指纹已在受理时落库，重启后仍可查）；
                            // 写不进去时内存记录兜底供本进程查询。
                            log.warn("smart-tag job {} result commit failed artwork={} type={}",
                                    jobId, artworkId, e.getClass().getSimpleName());
                            if (!checkpoint(job, index, fingerprint, "failed",
                                    "smart-tag.result-uncertain", cursor)) {
                                checkpointErrors.put(jobId,
                                        "smart-tag.result-uncertain");
                            }
                            return;
                        }
                    }
                } catch (ResponseStatusException e) {
                    checkpoint(job, index, fingerprint, "failed",
                            errorKeyOf(e.getReason(), "smart-tag.artwork-unavailable"),
                            cursor);
                    log.info("smart-tag job {} failed {} artwork={}",
                            jobId, e.getReason(), artworkId);
                    return;
                } catch (IllegalStateException | ServiceAccessException e) {
                    String reason = e instanceof IllegalStateException
                            ? errorKeyOf(e, "smart-tag.config-changed")
                            : "smart-tag.config-changed";
                    checkpoint(job, index, fingerprint, "paused", reason, cursor);
                    log.info("smart-tag job {} paused {}", jobId, reason);
                    return;
                } catch (AiClientException e) {
                    String stop = stopReason(jobId);
                    if (stop != null) {
                        // 取消 / 停机中断了推理：按暂停落盘，不报 AI 失败。
                        checkpoint(job, index, fingerprint, "paused", stop, cursor);
                        log.info("smart-tag job {} paused {} during inference",
                                jobId, stop);
                        return;
                    }
                    boolean configChanged = e.getMessage() != null
                            && e.getMessage().contains("CONFIG_CHANGED");
                    String reason = configChanged
                            ? "smart-tag.config-changed" : "smart-tag.ai-failed";
                    // 提供者异常原文只进日志，持久化与查询只给固定原因键。
                    log.warn("smart-tag job {} ai failed artwork={} type={}",
                            jobId, artworkId, e.getClass().getSimpleName());
                    checkpoint(job, index, fingerprint,
                            configChanged ? "paused" : "failed", reason, cursor);
                    return;
                } catch (SmartTagAiException e) {
                    checkpoint(job, index, fingerprint, "failed", e.errorKey(), cursor);
                    return;
                } catch (IllegalArgumentException e) {
                    log.warn("smart-tag job {} bad ai result artwork={} type={}",
                            jobId, artworkId, e.getClass().getSimpleName());
                    checkpoint(job, index, fingerprint, "failed",
                            "smart-tag.bad-ai-result", cursor);
                    return;
                } catch (SQLException e) {
                    log.warn("smart-tag job {} storage failed artwork={} type={}",
                            jobId, artworkId, e.getClass().getSimpleName());
                    String reason = inferenceDoneUncommitted
                            ? "smart-tag.result-uncertain"
                            : "smart-tag.storage-unavailable";
                    if (!checkpoint(job, index, fingerprint, "failed", reason, cursor)) {
                        checkpointErrors.put(jobId, reason);
                    }
                    return;
                }
            }
            if (checkpoint(job, index, fingerprint, "done", null, cursor)
                    && completedJobs.contains(jobId)) {
                log.info("smart-tag job {} done total={}", jobId, artworkIds.size());
            } else {
                log.info("smart-tag job {} final checkpoint not done total={}",
                        jobId, artworkIds.size());
            }
        } catch (Throwable unexpected) {
            if (unexpected instanceof VirtualMachineError
                    || unexpected instanceof ThreadDeath) {
                throw (Error) unexpected;
            }
            // 兜底异常边界：任何未预期错误都落终态，不留永久 running。
            log.error("smart-tag job {} unexpected failure type={}",
                    jobId, unexpected.getClass().getSimpleName());
            String reason = inferenceDoneUncommitted
                    ? "smart-tag.result-uncertain" : "smart-tag.internal-error";
            if (!checkpoint(job, index, fingerprint, "failed", reason, cursor)) {
                checkpointErrors.put(jobId, reason);
            }
        } finally {
            runningJobs.remove(jobId);
            if (task.future != null) {
                jobFutures.remove(jobId, task.future);
            }
            if (task.registered != null) {
                registeredTasks.remove(jobId, task.registered);
            }
            cancelledJobs.remove(jobId);
        }
    }

    /** 任务应停下的原因（用户取消 / 插件停止 / 线程中断），不停返回 null。 */
    private String stopReason(String jobId) {
        if (cancelledJobs.contains(jobId)) {
            return "smart-tag.cancelled";
        }
        if (stopping || Thread.currentThread().isInterrupted()) {
            return "smart-tag.plugin-stopping";
        }
        return null;
    }

    /** 暂停原因：取消 / 停机优先，其次启用开关关闭。 */
    private String pauseReason(String jobId) {
        String stop = stopReason(jobId);
        if (stop != null) {
            return stop;
        }
        return properties.snapshot().enabled() ? null : "smart-tag.disabled";
    }

    private static boolean isConfigKey(String message) {
        return "smart-tag.config-changed".equals(message)
                || "smart-tag.config-unverifiable".equals(message);
    }

    /**
     * 诊断信息脱敏：只放行本插件的固定原因键（smart-tag.*），提供者 /
     * 存储等外部异常原文不持久化、不经查询接口返回，只进服务端日志。
     */
    static String errorKeyOf(Throwable e, String fallback) {
        return errorKeyOf(e == null ? null : e.getMessage(), fallback);
    }

    static String errorKeyOf(String message, String fallback) {
        return message != null && message.startsWith("smart-tag.")
                && message.matches("[a-z0-9.\\-]+") ? message : fallback;
    }

    /**
     * 写检查点。成功返回 true 并清掉该任务的旧写入失败记录；失败返回 false，
     * 原因记在内存里供 {@link #jobStatus(String)} 查询（库里写不进去时只能
     * 这样保留可查询的失败原因），调用方据此停止推进。
     */
    private boolean checkpoint(SmartTagStore.SmartTagJob job, int nextIndex, String fingerprint,
                               String status, String error, long cursor) {
        synchronized (jobStateLock(job.jobId())) {
            if (completedJobs.contains(job.jobId()) && !"done".equals(status)) {
                // 终态不回退：迟到的取消 / 暂停写入不能覆盖已完成检查点。
                return false;
            }
            if ("smart-tag.interrupted".equals(error)
                    && runningJobs.contains(job.jobId())) {
                // 孤儿判定基于旧快照时不覆盖已被恢复受理的执行中任务。
                return false;
            }
            if ("done".equals(status) && cancelledJobs.contains(job.jobId())) {
                status = "paused";
                error = "smart-tag.cancelled";
            }
            try {
                store.saveJobCheckpoint(new SmartTagStore.SmartTagJob(job.jobId(), cursor,
                        fingerprint, status, error, System.currentTimeMillis(),
                        job.artworkIds(), job.overwrite(), nextIndex));
                if ("done".equals(status)) {
                    synchronized (completedJobs) {
                        if (completedJobs.size() > 4096) {
                            // 只淘汰最旧四分之一，不整表清掉终态守卫。
                            var it = completedJobs.iterator();
                            for (int i = 0; i < 1024 && it.hasNext(); i++) {
                                it.next();
                                it.remove();
                            }
                        }
                        completedJobs.add(job.jobId());
                    }
                    checkpointErrors.remove(job.jobId());
                } else if ("failed".equals(status) || "paused".equals(status)) {
                    // 终态 / 暂停原因已持久化，内存诊断记录及时回收。
                    checkpointErrors.remove(job.jobId());
                }
                return true;
            } catch (SQLException e) {
                checkpointErrors.put(job.jobId(),
                        error != null && error.startsWith("smart-tag.")
                                ? error : "smart-tag.checkpoint-failed");
                return false;
            }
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
        // DisposableBean.destroy 与 @Bean(destroyMethod) 可能各调一次：
        // 只执行一次，避免重复等待把关闭拖成两倍时长。
        if (!shutdownOnce.compareAndSet(false, true)) {
            return;
        }
        stopping = true;
        // 先撤销宿主登记的任务：排队中的包装器被宿主清除 delegate，
        // Future 取消走 onCancelledBeforeStart 落 paused；执行中的
        // 任务在提交前 / 下一件开始前检查 stopping 自行落 paused，
        // 不把结果提交到已关闭的私库、也不与新实例重复推理。
        var registeredSnapshot = new ArrayList<>(registeredTasks.values());
        var futureSnapshot = new ArrayList<>(jobFutures.values());
        for (var registered : registeredSnapshot) {
            registered.cancel();
        }
        for (var future : futureSnapshot) {
            future.cancel(false);
            jobs.remove(future);
        }
        // shutdownNow 返回已受理但从未开始的排队 Future：逐个取消，
        // 落盘逻辑与上面同一条路径（claimed 保证只落一次）。
        for (var pending : jobs.shutdownNow()) {
            if (pending instanceof FutureTask<?> future) {
                future.cancel(false);
            }
        }
        try {
            if (!jobs.awaitTermination(5, TimeUnit.SECONDS)) {
                // 提供者忽略中断时旧线程可能仍存活：明确记录，任务检查点
                // 保持可恢复状态；宿主侧以登记任务的 drain 为准。
                log.warn("smart-tag batch executor did not terminate within 5s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        log.info("smart-tag controller shutdown complete");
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
            throw new SmartTagApiException(HttpStatus.SERVICE_UNAVAILABLE,
                    "smart-tag.gallery-unavailable");
        }
        WorkMetadata meta = metadata.find(WorkType.ARTWORK, artworkId)
                .orElseThrow(() -> new SmartTagApiException(HttpStatus.NOT_FOUND,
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
        return new SmartTagApiException(HttpStatus.SERVICE_UNAVAILABLE,
                "smart-tag.storage-unavailable", e);
    }
}
