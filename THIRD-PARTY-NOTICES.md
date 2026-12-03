# 第三方代码与许可说明

本插件自身代码以 MIT 许可证发布（见根目录 `LICENSE`，版权人 aoi-tsuki）。
仓库中另有一份上游官方代码，仅作编译期依赖，不打进本插件的安装 JAR：

## lib/pixivdownload-multimodal-inference-api.jar

- 内容：多模态推理契约 API（`top.sywyar.pixivdownload.multimodal.api.MultimodalInference`
  及其嵌套类型），按插件开发文档从官方契约插件包中取出、原样存放于 `lib/`，
  作为 provided 等价依赖参与编译；运行时由契约包 `multimodal-inference-contract`
  承载，本插件包内不包含这份 JAR。
- 来源包：PixivDownloader-plugins 发布 `multimodal-inference-contract-v1.0.0`
  （https://github.com/Sywyar/PixivDownloader-plugins/releases/tag/multimodal-inference-contract-v1.0.0 ），
  包 SHA-256 `fcbda425d19fe8224ffb10fe6667d26c5675df8aa4717222eb19b6181e151911`；
  本 JAR 的 SHA-256 为
  `1323d2cbfbf29f12ca5c543d98cfbdbc363de1854562d850dc7433370961b5ce`，
  与契约包内 `plugin.properties` 的 `pixiv.contract-sha256` 一致。
- 精确源码：https://github.com/Sywyar/PixivDownloader/blob/0c379f141ac35763a867c3ca7e4d2fad0263ad6d/pixivdownload-multimodal-inference-api/src/main/java/top/sywyar/pixivdownload/multimodal/api/MultimodalInference.java
  （上游仓库 Sywyar/PixivDownloader，提交 `0c379f141ac35763a867c3ca7e4d2fad0263ad6d`）。
- 许可：这份 API JAR 是上游 PixivDownloader 的代码，适用 GNU Affero General
  Public License v3（全文见 `licenses/AGPL-3.0.txt`）与 PixivDownloader Plugin
  Linking Exception 1.0（全文见 `licenses/PLUGIN-LINKING-EXCEPTION.txt`）。
  链接例外允许独立插件采用 MIT 等自选许可证，同时保留对所分发官方代码的
  AGPLv3 义务；本插件的 MIT 许可证不限制接收者对这份官方代码的 AGPLv3 权利。
