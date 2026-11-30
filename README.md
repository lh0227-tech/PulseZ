# PulseZ · 偏心电波

**安卓原生 AI 角色聊天 App，支持导入部分 SillyTavern（酒馆）PNG、JSON 角色卡与世界书，也支持 TXT、Markdown 和 DOCX 长剧本。**

PulseZ · 偏心电波是一款 Android 12+ 的开源角色聊天应用。你可以在手机上导入角色卡、接回旧聊天记忆，或用长剧本和 TA 继续写故事。

PulseZ 是独立项目，**不是 SillyTavern 官方 App，也没有官方关联**。我们支持部分角色卡和世界书数据格式，并不等同于完整复刻酒馆的全部功能。

[官网下载](https://pulsez.cc/#download) · [v0.9.0 更新说明](https://blog.pulsez.cc/pulsez-0-9-0-200mb-script-and-sillytavern-card/) · [技术说明](GLOSSARY.md)

---

## 能做什么

- **在手机导入酒馆角色卡**：支持 SillyTavern V2/V3 PNG 角色卡、角色卡 JSON、开放角色包，以及包含受支持角色卡的 ZIP；卡片内嵌世界书、多开场白也可以导入。
- **使用世界书与资料库**：支持导入独立的世界书 JSON。随角色卡导入时，启用的常驻条目通常加入人设，按需条目进入 PulseZ 资料库；独立世界书导入资料库。资料库根据对话内容检索，与 SillyTavern 原有世界书触发规则并不完全相同。
- **分享角色卡**：可导出开放角色 ZIP；角色有本地封面图片时，也可导出通用酒馆 PNG 卡。角色带有世界书时，可单独导出世界书 JSON。
- **导入长剧本**：支持 TXT、Markdown 和 DOCX，单文件最高 200 MiB（应用内显示为 200 MB），可分幕、跳幕和全文查找；处理速度取决于设备与文件。
- **继续聊天与记忆**：角色首页支持图文和纯文本混排；支持单聊、群聊、图片、语音输入和系统朗读。可导入 DeepSeek 导出的 v3 聊天记录，管理、修改或删除记忆。

---

## 酒馆角色卡与世界书常见问题

### 想找酒馆手机版，能在 PulseZ 使用角色卡吗？

可以在 Android 手机上导入兼容的酒馆角色卡，不需要为 PulseZ 安装 Termux 或部署 SillyTavern。PulseZ 与酒馆是不同的应用；如需使用 SillyTavern 本身，可参考其 [Android 安装指南](https://docs.sillytavern.app/installation/android-%28termux%29/)。

### 酒馆世界书怎么导入？

角色卡内嵌的世界书会随卡导入。独立世界书 JSON 请在对应角色的聊天页打开「剧本 / 资料库」导入；导入后的条目由 PulseZ 自己的资料库处理，并非完整照搬酒馆的触发逻辑。

### PNG 角色卡为什么导入失败？

请使用包含角色数据的原始 PNG。通过聊天软件当普通图片发送或重新保存时，图片中的角色数据可能丢失；可以尝试获取原文件，或使用 ZIP 作为文件分享。导入时 PulseZ 会压缩封面并保存为 JPEG，如需保留原始画质，请留存原文件。

---

## 使用前请了解

- PulseZ 是实验性客户端，**不提供模型服务**。社区开源版无需账号，但需要自行准备 OpenAI 兼容接口和密钥；费用由你自行承担。
- 聊天记录保存在手机上。生成回复、使用「找旧事」或发送图片、文件时，相关内容会发送给你选择的服务商；语音识别使用 DeepSeek 官方接口，录音会发送给 DeepSeek。自动朗读使用手机语音引擎，文字也可能被引擎厂商收到。
- 支持导出 JSON 备份、恢复为新增副本和主动清空本地数据。软件按现状提供，不提供担保。

---

## 构建与校验

需要 **JDK 17** + **Android SDK**（`compileSdk 36` / `targetSdk 36` / `minSdk 31` / `buildToolsVersion 36.0.0`）。

当前配置使用 AGP 8.9.1 和 `compileSdk 36`。该组合已在本地通过编译和离线测试，但 [AGP 8.9 官方版本说明](https://developer.android.com/build/releases/agp-8-9-0-release-notes)列出的最高支持 API 为 35；其他构建环境的兼容性仍需验证。

本仓库未提交 Gradle Wrapper（无 `gradlew`）。请在本机安装并配置 Gradle 8.11.1，并在项目根目录的 `local.properties` 中设置 Android SDK 路径，例如：

```properties
sdk.dir=C:/path/to/android-sdk
```

```powershell
# 构建调试包
gradle --no-daemon --console=plain assembleDebug

# 构建签名发布包（需配置 keystore.properties，无配置则产出 unsigned APK）
gradle --no-daemon --console=plain assembleRelease
```

## 离线测试

全量测试默认全程离线运行（MockWebServer / Robolectric / 内存 Room），不依赖真机：

测试中使用的密钥样式字符串用于验证脱敏和请求行为；连接实际服务时请自行配置有效密钥，不要把真实密钥提交到仓库。

```powershell
gradle --no-daemon --console=plain testDebugUnitTest
```

---

## 许可

本项目以 **GNU AGPL-3.0** 开源，允许符合该许可的商业使用；如需其他授权，可向版权人申请单独的商业许可：

- 社区开源许可正文：[`LICENSE`](LICENSE)（GNU Affero General Public License v3.0）
- 单独商业授权说明：[`COMMERCIAL-LICENSE.md`](COMMERCIAL-LICENSE.md)
- 第三方开源组件与参考声明：[`NOTICE`](NOTICE)

发行 APK 时，应随发行物或随附文档提供适用的许可和第三方声明，并核对实际发行依赖的许可要求。
