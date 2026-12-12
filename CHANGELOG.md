# Changelog

## [0.1.0] - 2026-12-12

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
- 加载与接口：PF4J 入口 `SmartTagPf4jPlugin` 实现 `PixivPluginProvider`
  返回功能实例，宿主可正常加载、侧栏与页面可达；HTTP 参数全部显式命名
  并保留字节码参数名，单件打标、任务进度 / 恢复、收藏夹筛选可正常绑定。
- 批量任务：恢复按 job 原子取得执行权并重读检查点，并发恢复只执行一次；
  检查点写入失败时停止推进并可查询失败原因；AI 提供者在调用期间撤回时
  任务暂停保留检查点，不卡 `running`。
- 智能收藏夹：「必须有」与「任一」独立计算再求交；标签按归一化名称精确
  取词条，词表与作品关系分页读完，不静默截断。
- 设置接线：启用开关、批量大小、默认覆盖、每件最多标签数都接入执行路径
  （`smart-tag.*`，保存后热重载）；标签归一化只做去空白与转小写，
  不合并同义词。
- 私有库与设置热更新：三张表的列类型改用中性存储契约的 `INTEGER`
  （作品 / 标签 id 与时间戳，Java 侧仍为 `long`），宿主合并 schema 不再
  拒绝；列引用按 SDK 的 `column(table, name)` 顺序构造，词表查询、作品
  标签、批量任务创建与状态查询在真实私库上可正常执行，存储操作错误按
  存储不可用报告、不误报 AI 失败；设置改由 `@ConfigurationProperties`
  可变 Bean 承载，保存后宿主重绑到同一活动实例，关掉启用开关立刻生效。
- 批量任务一致性：每件作品的结果与推进后的进度检查点同事务提交，进度
  写入失败时结果一并回滚，恢复不重复调用模型；恢复任务先把 running
  落库再入队，首件推理未完成时查询也显示正在执行，页面轮询不中断；
  插件停止时已受理但尚未开始的排队任务保存为 paused 并保留原进度，
  重载后可查到正确状态并继续。
- 输入校验与错误映射：批量创建在受理时拒绝 null / 非正作品 id（400）；
  智能收藏夹大 page 分页不再 int 溢出；画廊服务缺席时收藏夹搜索返回
  503 而不是 500。
- SDK 2.0.0（Java 25），本插件代码许可证 MIT。
