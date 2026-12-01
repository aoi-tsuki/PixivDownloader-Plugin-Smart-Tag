# 智能标签插件（smart-tag）

作者：aoi-tsuki。给已下载的 Pixiv 作品打智能标签、写一句话简介，再按标签做智能收藏夹。

许可证：MIT（见根目录 `LICENSE`，版权人 aoi-tsuki，2026 年）。

## 这个插件做什么

给已下载的 Pixiv 作品打智能标签、写一句话简介，再按标签做智能收藏夹。

关键约束（已核对过主仓库代码，不是猜的）：

- AI 插件提供的 `AiChatClient` 是**纯文本聊天**：`AiChatMessage(role, content)`，`content` 只有文本，没有图片输入；`AiChatOptions.json()` 可以要求返回 JSON 对象。
- 所以标签只能基于**标题、简介、Pixiv 原生标签、作者**这些文本来做，**不能直接看图打标签**。想看图打标签，需要等 SDK / AI 能力支持图片输入，或另外接本地视觉模型，那是第二阶段的事。
- Pixiv 原生标签已经在核心库里：`artworks` 表有 `artwork_tags`、`title`、`description`、`author_id`、`r18`、`is_ai` 等字段，画廊查询（`GalleryRepository`）就是按这些字段筛的。本插件不复制那份数据，只在自己的私有库里存“AI 补的标签”。
- 消费 AI 的正确姿势是复用翻译插件的模式：注入 `AiChatClient`，先 `isConfigured()`，持久任务用 `bind()` 固定本次执行的客户端、用 `configurationFingerprint()` 做中断恢复校验，配置变了就暂停并保留检查点，不要跨重启保存客户端。

## 范围（v1，只做这四件）

1. 单个作品 / 批量选中作品打标签：输入标题 + 简介 + Pixiv 标签，输出 3–8 个中文标签 + 一句话简介 + 置信度，JSON 输出。
2. 标签管理：标签词表去重、合并同义词（如“猫 / 貓 / cat”归一）、人工改标签、删除 AI 标签。
3. 智能收藏夹：按标签组合（与 / 或 / 非）、作者、是否 AI 生成作画来筛选已下载作品。
4. 批量任务可断点续跑：每批写检查点，AI 配置变了就停下来等确认，不静默用新配置重跑。

**不做**：看图识别、改写 Pixiv 原生标签、自动删除作品、联网搜图、把用户 API Key 发到别处。

## 技术要点

- SDK：`io.github.sywyar.pixivdownloader:pixivdownload-sdk:2.0.0`（Maven Central 已验证，latest/release 均为 2.0.0，2026-12-01 查到；`provided`，不打进 JAR），`plugin.requires=2.0`。本插件的 groupId / 包名是 `top.aoitsuki.pixivdownload` / `top.aoitsuki.pixivdownload.smarttag`。
- 语言：**Java 25**，Maven。SDK 2.0.0 的 class 文件是 Java 25（版本 69），JDK 17 编译会报 `class file has wrong version 69.0, should be 61.0`，旧文档的 JDK 17+ 已不适用；参考实现是抖音插件（`PixivDownloader-Plugin-Douyin`，插件 ID `douyin`，SDK 1.4 时代的模板）
- `AiChatClient.chat(...)` 会抛受检异常 `AiClientException`，调用方必须捕获或声明；返回 `AiChatResult`（record：`content()`、`finishReason()`、三个 token 计数）。
- 插件结构：PF4J 入口 + Spring 子上下文 + 私有库（`privateSchema()` 思路，三张表见 `SmartTagStore.java` 注释）+ 独立页面 / 画廊扩展
- 执行模式：先按 `declarative-process` 做（只做文本调用和本地库读写）；如果审核要求，再评估是否需要 `host-process-full-trust`
- 依赖：`ai@2.0`（可选依赖，AI 未配置时插件只做标签管理，不报错、不自动调用）

## 本地开发

2026-12-01 在本机已跑通构建：`mvn clean verify` **BUILD SUCCESS**，38 个测试通过，打出 `target/pixivdownload-plugin-smart-tag-0.1.0.jar`（49K，含前端模块）。构建用 Temurin JDK 25 + Maven 3.8.7（解压包在 `~/workspace/.tools/`；仓库自带 Maven Wrapper，`./mvnw` 锁定 Maven 3.8.7）。

```sh
# JDK 25 + Maven 3.8.7（或直接用仓库的 Wrapper）
./mvnw clean verify
```

注意：本机 Maven 走出口代理，`~/.m2/settings.xml` 里代理元素的顺序必须是 id、active、protocol、username、password、port、host、nonProxyHosts，顺序错了会 407；而且代理密码会变，每次跑构建前要先用当前环境的 `https_proxy` 重新生成这份 settings。Maven 读的用户 settings 在 Java 的 user.home 下（本机 root 运行时是 `/root/.m2/settings.xml`），且只用 `http` 协议的代理条目不够——Central 是 https，也要加一条 `https` 协议的代理；建议直接用 `-s` 指定 settings 并把 `<localRepository>` 指到持久目录（如 `/home/hatch/.m2/repository`），否则换机器后依赖要重下。apt 装的 JDK/Maven 在 `/usr`，虚拟机重启后可能丢失，需要时重装；2026-12-01 这次就是 apt 被系统进程占着，改用 Temurin JDK 25 + Maven 3.8.7 解压包（在 `~/workspace/.tools/`）。

## 投稿清单

- [x] 插件源码在公开 GitHub 仓库的默认分支，含开源许可证（MIT，`LICENSE` + pom `<licenses>`，SPDX：MIT）
- [x] `Plugin candidate` CI（`.github/workflows/candidate.yml`：测试 + 离线复现检查 + 候选 Draft Release），待推送后在 GitHub 上跑通验证
- [ ] 本地工作树干净，在与 CI 同一提交上跑投稿向导
- [ ] 选 Java 25 构建配置（SDK 2.0 工程）
- [ ] 生成 / 选好 Ed25519 签名密钥，私钥放仓库和临时目录之外，自行备份
- [ ] 核对版本、能力声明、SPDX 许可证、发布者身份、多语言介绍
- [ ] 提交投稿 PR，等四项准入检查 + 维护者 Approve

### 候选 CI 的模板来源与不确定点

官方 SDK 模板的 `candidate.yml` 原文未在本地拿到（模板在 SDK 发布 ZIP 里，本地未解包核对）。本仓库的 `.github/workflows/candidate.yml` 是按社区仓库验证代码的契约手写的等效实现，核对过的契约点：

- 社区 `scripts/submission-candidate.mjs` + `scripts/test/submission-candidate.test.mjs`：工作流路径 `.github/workflows/candidate.yml`、事件 `push`、head 为默认分支；构建 job 显示名 `Build candidate (<sha256(".") 前 16 位>)` = `Build candidate (cdb4ee2aea69cc6a)`；Draft Release tag `candidate-<pluginId>-<version>-<commit>`、prerelease、恰好两个附件（`pixivdownload-plugin-<id>-<version>.jar` + `source-candidate.json`）；`source-candidate.json` 的字段结构按测试夹具写（schemaVersion 1、repositoryId、repository、sourceCommit、runId、runAttempt、pluginId、version、buildProfile、artifact）。
- 构建配置 id `maven-java25-v1`：社区 `scripts/build-profiles.mjs`（SDK 2.0 / Java 25 工程）。
- 离线复现检查：同一台 CI 机器上 `clean verify` 两次（第二次 `-o` 离线），包字节必须一致；pom 已固定 `project.build.outputTimestamp` 与 MANIFEST 的 `Built-By` / `Build-Jdk`，否则同一份源码在不同机器上打出的包字节会不同，社区隔离重建核对不过。

未核对的点：官方模板的离线复现具体做法、`source-candidate.json` 里 `artifactPath` 的取值（本文件取真实产物路径 `target/pixivdownload-plugin-smart-tag-0.1.0.jar`；测试夹具里是 `target/plugin.jar`，模板工程可能把产物重命名为 `plugin.jar`）、以及投稿向导的 SDK 解析器是否还校验其他字段。推送后先在 GitHub 上看候选 CI 是否跑通；投稿向导若报候选不符，以官方模板为准改。

## 当前状态（2026-12-01）

- 构建已通过：`mvn clean verify` BUILD SUCCESS，38 个测试全过，打包
  `target/pixivdownload-plugin-smart-tag-0.1.0.jar`（49K，含前端模块）。
- 作者 aoi-tsuki；groupId `top.aoitsuki.pixivdownload`、包名
  `top.aoitsuki.pixivdownload.smarttag`；许可证 MIT（`LICENSE` + pom
  `<licenses>`，SPDX：MIT）；`plugin.properties` 已按 SDK 2.0 文档逐项核对
  （`plugin.requires=2.0`、`plugin.dependencies=ai@2.0?` 为 PF4J 可选依赖写法，
  模板原文未逐字核对）；可复现构建（`outputTimestamp` + 固定 MANIFEST 元数据）；
  候选 CI `.github/workflows/candidate.yml` + Maven Wrapper（锁定 Maven 3.8.7）已补。
- 已落地：
  - `SmartTagResult.parse()`（Jackson 3 解析 AI 返回的 JSON，标签去重归一、
    置信度校验）；`SmartTagStore` 已接 SDK 2.0 中性存储 API（`PluginDatabase`，
    三张表 `smart_tags` / `artwork_smart_tags` / `smart_tag_jobs`，见
    `SmartTagStore.schema()`），新增 `artworkIdsForTag()` 供收藏夹做集合运算。
  - `SmartTagPlugin` 已声明私有库、路由（`/api/plugins/smart-tag/**`）、侧栏导航、
    i18n（`smart-tag`）、GUI 配置段、页面区块（智能收藏夹）与静态资源
    （`static/smart-tag/smart-tag-collections.js`）。
  - 管理端控制器 `SmartTagController`：查标签 / 查词表 / 单件打标签（409 防覆盖）/
    改名 / 删标签 / 清作品标签 / 启动批量任务（202 + jobId，后台单线程跑，每件写检查点）/
    查任务检查点。批量用 `SmartTagBatchSession`：`bind()` 固定本次客户端，
    `configurationFingerprint()` 校验，配置变了就暂停（状态 `paused`），不静默重跑。
  - 宿主装配 `SmartTagPluginConfiguration`：`@Bean` 提供 Store / Service / 两个控制器 /
    收藏夹服务；`AiChatClient`、`WorkQueryService`、`WorkMetadataRepository` 用
    `ObjectProvider` 可选注入——AI 缺席时只做标签管理，画廊服务缺席时打标签与收藏夹
    返回 503，不伪造结果。
  - 智能收藏夹 `SmartTagCollections`：AI 标签与 / 或 / 非在私有库里做集合运算，
    作者 / AI 生成标记 / R18 / 分页 / 排序交给画廊的 `WorkQueryService`
    （`WorkQuery` 语义与画廊一致）；查询端点
    `GET /api/plugins/smart-tag/collections/search`。
- 还剩：投稿流程本身（仓库、CI、签名、投稿 PR），与下面“运行时核对”里的宿主侧确认。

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
   以及可选的 `AiChatClient`、`WorkQueryService`、`WorkMetadataRepository`。
   宿主实际以什么名字 / 方式注册这些 Bean（父子上下文继承还是显式注册），
   未在 SDK 里给出；缺失时 Spring 装配失败，须在宿主运行时验证。
4. **ai 契约包的 serviceImports**：本插件目前没有在 `serviceImports()` 里声明
   导入（走 Spring 注入）。`ServiceKey` 的 contractId 是“契约包 id”，SDK 文档
   说“SDK 明确提供的宿主接缝导入键遵循其自身合同”，但具体的键字符串未在 SDK jar
   里给出；如果宿主要求显式声明 ai 导入，候选值是 `new ServiceKey<>("ai",
   AiChatClient.class)`（`ai` 是 `plugin.properties` 里声明的依赖 id）——
   编造前须对照 AI 插件的契约包 id 核对。
5. **页面区块的 placement**：`pageSections()` 的 placement 暂写
   `plugins.smart-tag`（与导航 href 同名），SDK 里没有宿主页面 slot 清单；
   slot 对不上时区块不渲染（API 不受影响），须对照宿主插件页的 slot id 核对。
   静态资源前缀 `/plugins/smart-tag/static` 与模块 URL 同理。
6. **chatBound 的行为**：`SmartTagBatchSession` 用的是 `AiChatClient` 接口的
   `bind()` / `configurationFingerprint()` / `chatBound(expectedFingerprint, …)`
   （签名已用 `javap -v` 核对，`expectedFingerprint` 在前），但 AI 插件的实现
   是否支持绑定、指纹变化时是否如文档所说拒绝调用，只能在接上真实 AI 配置后验证。
7. **收藏夹页面的标题**：`WorkSummary` 只有作品类型 + id，前端模块目前只展示
   作品 id 与已有的 AI 标签；标题要按 id 再调画廊接口，画廊详情路由须在宿主
   运行时接好。
