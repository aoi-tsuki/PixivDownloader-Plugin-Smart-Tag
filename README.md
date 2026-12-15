# 智能标签插件（smart-tag）

作者：aoi-tsuki。给已下载的 Pixiv 作品打智能标签、写一句话简介，再按标签做智能收藏夹。

许可证：本插件自身代码为 MIT（见根目录 `LICENSE`，版权人 aoi-tsuki，2026 年）。
`lib/` 下的官方多模态契约 API JAR 是上游代码，适用 AGPLv3 + PixivDownloader
Plugin Linking Exception，许可全文与精确源码链接见 `THIRD-PARTY-NOTICES.md`
与 `licenses/`。

## 这个插件做什么

给已下载的 Pixiv 作品打智能标签、写一句话简介，再按标签做智能收藏夹。

关键约束（已核对过主仓库代码与插件开发文档，不是猜的）：

- 看图打标签走多模态推理契约 `multimodal-inference-contract`（AI 插件 1.1.0 起提供）：`MultimodalInference` 输入文本 + 图片、返回文本，推理用用户在「AI 模型」页保存的服务商 / 模型 / 凭据，本插件不接触密钥。能否识别图片取决于所选模型。
- 契约 API 的编译方式按官方文档：从契约插件包取出 `lib/pixivdownload-multimodal-inference-api.jar`（本仓库 `lib/` 下即该文件，来源与 SHA-256 见 pom 注释），作为 provided 等价依赖参与编译，不打进本插件包；描述符声明必需依赖 `multimodal-inference-contract@>=1.0`，契约包由宿主自动安装。AI 插件缺席时本插件仍启动。
- 没有图片能力时降级纯文本：提供者缺席、AI 未配置、作品没有可用图片（动图、文件缺失等）或提供者返回 `UNSUPPORTED` 时，走 `AiChatClient` 只用标题、简介、Pixiv 原生标签、作者打标签。`REJECTED` 等明确失败不降级、不自动重试。
- 图片取作品第一页缩略图（宿主 `WorkAssetService.thumbnail`，最长边 1024），不猜文件名、不读原图；多页作品只看第一页。
- Pixiv 原生标签已经在核心库里：`artworks` 表有 `artwork_tags`、`title`、`description`、`author_id`、`r18`、`is_ai` 等字段，画廊查询（`GalleryRepository`）就是按这些字段筛的。本插件不复制那份数据，只在自己的私有库里存“AI 补的标签”。
- 持久批量任务记下配置指纹（多模态用 `capabilities().fingerprint()`，纯文本用 `bind()` + `configurationFingerprint()`），配置变了就暂停并保留检查点，不要跨重启保存客户端 / 句柄。

## 范围（只做这四件）

1. 单个作品 / 批量选中作品打标签：输入第一页图片 + 标题 + 简介 + Pixiv 标签（无图片能力时只用文本），输出中文标签（个数按设置「每件作品最多标签数」，默认最多 8 个） + 一句话简介 + 置信度，JSON 输出。
2. 标签管理：标签词表按归一化名称去重（去首尾空白、转小写；不做同义词合并，
   “猫 / 貓 / cat”是三个不同词条）、人工改标签显示名、删除标签。
3. 智能收藏夹：按标签组合（与 / 或 / 非）、作者、是否 AI 生成作画来筛选已下载作品。
4. 批量任务可断点续跑：每批写检查点，AI 配置变了就停下来等确认，不静默用新配置重跑。

**不做**：改写 Pixiv 原生标签、自动删除作品、联网搜图、把用户 API Key 发到别处、多页作品逐页看图。

## 技术要点

- SDK：`io.github.sywyar.pixivdownloader:pixivdownload-sdk:2.0.0`（Maven Central 已验证，latest/release 均为 2.0.0，2026-12-01 查到；`provided`，不打进 JAR），`plugin.requires=2.0`。本插件的 groupId / 包名是 `top.aoitsuki.pixivdownload` / `top.aoitsuki.pixivdownload.smarttag`。
- 语言：**Java 25**，Maven。SDK 2.0.0 的 class 文件是 Java 25（版本 69），JDK 17 编译会报 `class file has wrong version 69.0, should be 61.0`，旧文档的 JDK 17+ 已不适用；参考实现是抖音插件（`PixivDownloader-Plugin-Douyin`，插件 ID `douyin`，SDK 1.4 时代的模板）
- `AiChatClient.chat(...)` 会抛受检异常 `AiClientException`，调用方必须捕获或声明；返回 `AiChatResult`（record：`content()`、`finishReason()`、三个 token 计数）。多模态 `MultimodalInference.infer(...)` 不抛业务异常，按 `Status` 返回结果码；宿主代理的准入 / 复制 / 生命周期错误以 `ServiceAccessException` 报告。
- 插件结构：PF4J 入口（`SmartTagPf4jPlugin`，实现 `PixivPluginProvider` 返回
  `SmartTagPlugin`）+ Spring 子上下文 + 私有库（三张表见 `SmartTagStore.java`
  注释）+ 独立页面 / 侧栏导航
- 执行模式：`host-process-full-trust`（描述符 `pixiv.execution-mode` 声明）：
  控制器、Spring 子上下文、私有库与 AI 调用都在宿主进程内运行，安装时按
  完全信任处理；风险信号 `NETWORK,FILE_READ,FILE_WRITE,HOST_DATA_ACCESS`。
- 依赖：`multimodal-inference-contract@>=1.0`（必需，契约包自动安装）+ `ai?@1.0`（可选，纯文本降级；AI 未配置时插件只做标签管理，不报错、不自动调用）

## 本地开发

2026-12-12 本机编译 + 单测已跑通（109 个测试全过）；完整 `mvn clean verify` 以候选 CI 为准。构建用 Temurin JDK 25 + Maven 3.8.7（解压包在 `~/workspace/.tools/`；仓库自带 Maven Wrapper，`./mvnw` 锁定 Maven 3.8.7）。

```sh
# JDK 25 + Maven 3.8.7（或直接用仓库的 Wrapper）
./mvnw clean verify
```

注意：本机 Maven 走出口代理，`~/.m2/settings.xml` 里代理元素的顺序必须是 id、active、protocol、username、password、port、host、nonProxyHosts，顺序错了会 407；而且代理密码会变，每次跑构建前要先用当前环境的 `https_proxy` 重新生成这份 settings。Maven 读的用户 settings 在 Java 的 user.home 下（本机 root 运行时是 `/root/.m2/settings.xml`），且只用 `http` 协议的代理条目不够——Central 是 https，也要加一条 `https` 协议的代理；建议直接用 `-s` 指定 settings 并把 `<localRepository>` 指到持久目录（如 `/home/hatch/.m2/repository`），否则换机器后依赖要重下。apt 装的 JDK/Maven 在 `/usr`，虚拟机重启后可能丢失，需要时重装；2026-12-01 这次就是 apt 被系统进程占着，改用 Temurin JDK 25 + Maven 3.8.7 解压包（在 `~/workspace/.tools/`）。

## 投稿清单

- [x] 插件源码在公开 GitHub 仓库的默认分支，含开源许可证（MIT，`LICENSE` + pom `<licenses>`，SPDX：MIT）
- [x] `Plugin candidate` CI（`.github/workflows/candidate.yml`：测试 + 离线复现检查 + 候选 Draft Release）
- [x] 本地工作树干净，在与 CI 同一提交上跑投稿向导
- [x] 选 Java 25 构建配置（SDK 2.0 工程）
- [x] 生成 / 选好 Ed25519 签名密钥，私钥放仓库和临时目录之外，自行备份
- [x] 核对版本、能力声明、SPDX 许可证、发布者身份、多语言介绍
- [ ] 提交投稿 PR，等四项准入检查 + 维护者 Approve

### 候选 CI 的模板来源与不确定点

官方 SDK 模板的 `candidate.yml` 原文未在本地拿到（模板在 SDK 发布 ZIP 里，本地未解包核对）。本仓库的 `.github/workflows/candidate.yml` 是按社区仓库验证代码的契约手写的等效实现，核对过的契约点：

- 社区 `scripts/submission-candidate.mjs` + `scripts/test/submission-candidate.test.mjs`：工作流路径 `.github/workflows/candidate.yml`、事件 `push`、head 为默认分支；构建 job 显示名 `Build candidate (<sha256(".") 前 16 位>)` = `Build candidate (cdb4ee2aea69cc6a)`；Draft Release tag `candidate-<pluginId>-<version>-<commit>`、prerelease、恰好两个附件（`pixivdownload-plugin-<id>-<version>.jar` + `source-candidate.json`）；`source-candidate.json` 的字段结构按测试夹具写（schemaVersion 1、repositoryId、repository、sourceCommit、runId、runAttempt、pluginId、version、buildProfile、artifact）。
- 构建配置 id `maven-java25-v1`：社区 `scripts/build-profiles.mjs`（SDK 2.0 / Java 25 工程）。
- 离线复现检查：同一台 CI 机器上 `clean verify` 两次（第二次 `-o` 离线），包字节必须一致；pom 已固定 `project.build.outputTimestamp` 与 MANIFEST 的 `Built-By` / `Build-Jdk`，否则同一份源码在不同机器上打出的包字节会不同，社区隔离重建核对不过。

未核对的点：官方模板的离线复现具体做法、`source-candidate.json` 里 `artifactPath` 的取值（本文件取真实产物路径 `target/pixivdownload-plugin-smart-tag-0.1.0.jar`；测试夹具里是 `target/plugin.jar`，模板工程可能把产物重命名为 `plugin.jar`）、以及投稿向导的 SDK 解析器是否还校验其他字段。推送后先在 GitHub 上看候选 CI 是否跑通；投稿向导若报候选不符，以官方模板为准改。

## 当前状态（2026-12-12，0.1.0）

- 看图打标签：经多模态推理契约把第一页图片 + 文本发给模型，
  无图片能力时降级纯文本；109 个测试全过（本机编译 + 单测），完整构建以候选 CI 为准。
- 作者 aoi-tsuki；groupId `top.aoitsuki.pixivdownload`、包名
  `top.aoitsuki.pixivdownload.smarttag`；许可证 MIT（`LICENSE` + pom
  `<licenses>`，SPDX：MIT）；`plugin.properties` 已按 SDK 2.0 文档逐项核对
  （`plugin.requires=2.0`、依赖 `multimodal-inference-contract@>=1.0,ai?@1.0`）；
  可复现构建（`outputTimestamp` + 固定 MANIFEST 元数据）；
  候选 CI `.github/workflows/candidate.yml` + Maven Wrapper（锁定 Maven 3.8.7）。
- 已落地：
  - `SmartTagResult.parse()`（Jackson 3 解析 AI 返回的 JSON，标签去重归一、
    置信度校验）；`SmartTagStore` 已接 SDK 2.0 中性存储 API（`PluginDatabase`，
    三张表 `smart_tags` / `artwork_smart_tags` / `smart_tag_jobs`，见
    `SmartTagStore.schema()`），新增 `artworkIdsForTag()` 供收藏夹做集合运算。
  - `SmartTagPlugin` 已声明私有库、路由（`/api/plugins/smart-tag/**`，管理员策略）、
    侧栏导航（`app.sidebar` + 画廊工具栏）、i18n（`smart-tag`）、GUI 配置段与
    自有页面（`/pixiv-smart-tag.html` + `static/pixiv-smart-tag/smart-tag.js`，
    单件 / 批量打标签、任务恢复、智能收藏夹筛选都在这一页）。
  - 管理端控制器 `SmartTagController`：查标签 / 查词表 / 单件打标签（409 防覆盖）/
    改名 / 删标签 / 清作品标签 / 启动批量任务（200 + jobId，后台单线程跑，每件写检查点；受理时固定 AI 配置指纹，排队期间配置变化 / 关开关则暂停）/
    查任务检查点。批量用 `SmartTagBatchSession`：多模态记 `capabilities()` 指纹、
    纯文本用 `bind()` + `configurationFingerprint()`，配置变了就暂停（状态 `paused`），
    不静默重跑。
  - 宿主装配 `SmartTagPluginConfiguration`：`@Bean` 提供 Store / Service / 两个控制器 /
    收藏夹服务；`PluginServices`、`AiChatClient`、`WorkQueryService`、
    `WorkMetadataRepository`、`WorkAssetService` 用 `ObjectProvider` 可选注入——
    AI 缺席时只做标签管理，画廊服务缺席时打标签与收藏夹返回 503，不伪造结果。
  - 智能收藏夹 `SmartTagCollections`：AI 标签与 / 或 / 非在私有库里做集合运算，
    作者 / AI 生成标记 / R18 / 分页 / 排序交给画廊的 `WorkQueryService`
    （`WorkQuery` 语义与画廊一致）；查询端点
    `GET /api/plugins/smart-tag/collections/search`。
- 还剩：下面“运行时核对”里的宿主侧确认。

## 运行时核对（本地编译通过、宿主运行时才能验证的点）

本地没有 AI 插件 / 抖音插件源码，也没有宿主主仓库；以下各点都是按 SDK 2.0.0 jar
（`javap` + 内嵌 Javadoc JSON）核对过的 API 写的，但宿主侧的接线方式只能在
宿主里跑起来验证：

1. **配置类的声明**：`SmartTagPluginConfiguration` 按 `PixivFeaturePlugin`
   文档里“每插件一个的 `XxxPluginConfiguration` 以 `@Bean` 形式提供”的约定写，
   与 `SmartTagPlugin` 同包同名前缀。包描述符里用 `pixiv.configuration-classes`
   声明本类——键名已对照官方 Douyin 插件的描述符与宿主包校验源码
   （`PluginPackageReader`）核对，投稿向导的包检查（`inspect`）已通过。
2. **控制器的发现**：两个控制器带 `@PluginManagedBean`（`@Target(TYPE)`、
   `@Retention(RUNTIME)`，已核对）+ Spring MVC 注解，由配置类以 `@Bean` 提供。
   宿主是否把子上下文里的 `@RestController` 接到自己的 dispatcher 上、以及
   `routes()` 声明的 `/api/plugins/smart-tag/**` 如何映射到这些 Bean，未在 SDK
   里给出，须在宿主运行时验证。
3. **子上下文的 Bean 供给**：配置类要求宿主在子上下文里提供 `PluginDatabase`、
   以及可选的 `PluginServices`、`AiChatClient`、`WorkQueryService`、
   `WorkMetadataRepository`、`WorkAssetService`。宿主实际以什么名字 / 方式注册
   这些 Bean（父子上下文继承还是显式注册），未在 SDK 里给出；缺失时 Spring
   装配失败，须在宿主运行时验证。
4. **多模态契约的 serviceImports**：已按插件开发文档声明
   `new ServiceKey<>(MultimodalInference.CONTRACT_ID, MultimodalInference.class)`
   并注入 `PluginServices` 查找；契约包自动安装、提供者绑定与代理复制的实际
   行为须在宿主运行时验证（本地只用假提供者测了调用顺序与状态分流）。
5. **自有页面**：页面与脚本按官方插件的静态资源方式声明
   （`classpath:/static/` → `/pixiv-smart-tag.html` 精确文件、
   `classpath:/static/pixiv-smart-tag/` → `/pixiv-smart-tag/`），导航进
   `app.sidebar` 与画廊工具栏，页面与 API 同为管理员策略；侧栏进入后
   实际完成一次打标签的效果须在宿主运行时验证。
6. **chatBound 与多模态指纹的行为**：纯文本批量用 `AiChatClient` 接口的
   `bind()` / `configurationFingerprint()` / `chatBound(expectedFingerprint, …)`，
   多模态批量用 `capabilities().fingerprint()` + `expectedFingerprint`；AI 插件的
   实现是否如文档所说在指纹变化时拒绝 / 返回 `CONFIG_CHANGED`，只能在接上真实
   AI 配置后验证。
7. **收藏夹页面的标题**：`WorkSummary` 只有作品类型 + id，页面目前只展示
   作品 id 与已有的 AI 标签；标题要按 id 再调画廊接口，画廊详情路由须在宿主
   运行时接好。
