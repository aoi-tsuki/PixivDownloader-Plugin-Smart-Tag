# Changelog

## [0.1.0] - 2026-12-03

- 看图打标签：经多模态推理契约 `multimodal-inference-contract`（AI 插件 1.1.0
  起提供）把作品第一页图片 + 标题 / 简介 / Pixiv 原生标签 / 作者一起发给模型；
  图片取宿主 `WorkAssetService` 的第一页缩略图（最长边 1024），多页只看第一页。
- 降级路径：提供者缺席、AI 未配置、作品没有可用图片或提供者返回
  `UNSUPPORTED` 时走纯文本 `AiChatClient`；`REJECTED` 等明确失败按状态报错、
  不自动重试；`MEDIA_UNAVAILABLE` 重新上传一次。
- Web 页面：侧栏「智能标签」进入 `/pixiv-smart-tag.html`，单件 / 批量打标签、
  批量任务进度与恢复、智能收藏夹筛选都在这一页完成并直接显示结果。
- 标签管理与智能收藏夹：AI 标签存插件私有库（`PluginDatabase` 三张表），
  支持去重归一、改名、删除；收藏夹按 AI 标签与 / 或 / 非组合加作者、
  AI 生成标记等条件筛选。覆盖打标签在同一事务里替换 AI 标签，人工标签保留，
  写入失败整笔回滚。
- 批量任务断点续跑：检查点保存原始作品列表、覆盖选项与下一件下标，重启后可
  恢复原任务；单件失败（作品已删除、模型返回无效 JSON 等）落 `failed` 不卡
  `running`。多模态用 `capabilities().fingerprint()` + `expectedFingerprint`，
  纯文本用 `bind()` + `configurationFingerprint()`，多模态批次降级纯文本同样
  受指纹约束；AI 配置变了暂停不重跑。插件卸载 / 热重载时停掉批量执行器，
  任务落 `paused` 并保留检查点。
- 依赖声明：`plugin.dependencies=multimodal-inference-contract@>=1.0,ai?@1.0`；
  风险信号 `NETWORK,FILE_READ,FILE_WRITE,HOST_DATA_ACCESS`。
- 契约 API 编译依赖：`lib/pixivdownload-multimodal-inference-api.jar` 取自官方
  契约插件包 1.0.0（来源与 SHA-256 见 pom 注释），provided 等价参与编译，
  不打进插件包；其上游许可（AGPLv3 + 链接例外）全文与精确源码链接见
  `THIRD-PARTY-NOTICES.md` 与 `licenses/`。
- SDK 2.0.0（Java 25），本插件代码许可证 MIT。
