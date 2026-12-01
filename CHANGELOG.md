# Changelog

## [0.1.0] - 未发布

- 作者 aoi-tsuki；包名改为
  `top.aoitsuki.pixivdownload.smarttag`，Maven groupId 改为
  `top.aoitsuki.pixivdownload`（artifactId 与插件 id `smart-tag` 不变；SDK 依赖
  坐标 `io.github.sywyar.pixivdownloader:pixivdownload-sdk` 是上游发布方，不变）。
- 许可证 MIT（版权人 aoi-tsuki，2026 年）：新增根目录 `LICENSE`，pom 加
  `<licenses>`（SPDX：MIT）与 `<developers>` / `<scm>`。
- 投稿前置：补 `Plugin candidate` CI（`.github/workflows/candidate.yml`：测试 +
  离线复现检查 + 候选 Draft Release，构建配置 maven-java25-v1；模板来源与不确定
  点见 README“候选 CI 的模板来源与不确定点”）；仓库自带 Maven Wrapper
  （`mvnw` / `mvnw.cmd`，锁定 Maven 3.8.7）；`plugin.properties` 已按 SDK 2.0
  文档逐项核对（`plugin.requires=2.0`、`provider=aoi-tsuki`、`license=MIT`，
  `plugin.dependencies=ai@2.0?` 为 PF4J 可选依赖写法，模板原文未逐字核对）。
- 可复现构建：pom 固定 `project.build.outputTimestamp`，并用 maven-jar-plugin 的
  `manifestEntries` 固定 MANIFEST 的 `Built-By`（aoi-tsuki）与 `Build-Jdk`（25），
  同一份源码在不同机器上打出的包字节一致，社区隔离重建才能核对通过。
- 骨架：智能标签、标签管理、智能收藏夹、批量断点续跑的设计与源码占位。
- 构建已通过：SDK 2.0.0（Java 25），`mvn clean verify` BUILD SUCCESS。
- `SmartTagResult.parse()` 已实现（5 个解析单测）；`SmartTagStore` 已接
  `PluginDatabase`（三张私有表 + 检查点），`SmartTagPlugin` 已声明私有库、
  路由、导航、i18n 与 GUI 配置段（共 14 个测试全过）。
- 管理端控制器已实现（`SmartTagController`：查标签 / 查词表 / 单件打标签 /
  改名 / 删标签 / 清作品标签 / 批量任务 + 检查点查询），批量会话
  `SmartTagBatchSession` 按翻译插件模式用 `bind()` +
  `configurationFingerprint()` + `chatBound()`，配置变了暂停不重跑；
  `SmartTagStore` 新增 `artworkIdsForTag()`。
- 宿主装配已实现（`SmartTagPluginConfiguration`：`@Bean` 提供 Store / Service /
  两个控制器 / 收藏夹服务；`AiChatClient`、`WorkQueryService`、
  `WorkMetadataRepository` 用 `ObjectProvider` 可选注入，缺席时退化不伪造）。
- 智能收藏夹已实现（`SmartTagCollections`：AI 标签与 / 或 / 非集合运算 +
  画廊 `WorkQueryService` 筛选；`SmartTagCollectionController` 查询端点；
  `SmartTagPlugin.pageSections()` + 静态 JS 模块 `smart-tag-collections.js`）。
- 测试 38 个全过（含控制器 8 个、收藏夹 9 个、批量会话 4 个、装配 2 个）。
- 待办：把新仓库推到公开 GitHub 默认分支并等候选 CI 跑通；投稿流程本身（签名、
  投稿 PR），及 README“运行时核对”里的 7 个宿主侧确认点。
