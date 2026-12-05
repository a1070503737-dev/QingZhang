# 轻账 1.3.48

## 构建与安装包优化
- Release 安装包仅保留 `arm64-v8a` 架构并启用 `jniLibs.useLegacyPackaging = false` 与 16 KB 页对齐，适配 Android 15/16+ 16 KB 页面设备并大幅减小 APK 体积。
- 移除 Tesseract4Android 依赖、混淆规则及备用语言模型，图片识图记账统一为单引擎离线 ML Kit 中文 OCR；资源语言精简为中文 `localeFilters`。
- 清理仓库历史 `dist/` 目录及一次性发布 workflow，新增统一的 CI（`ci.yml`）与正式发布流水线（`release.yml`）。

## 数据安全与稳定性
- 补齐 `backup_rules.xml` 与 `data_extraction_rules.xml`，在 Android 12+ 设备传输与云端自动备份场景下显式排除私有账本与凭据数据。
- 加固 `BackupZip` 防 Zip-Bomb（条目数、单文件/总解压字节与异常压缩比限制）、`ImageStore` 防路径穿越与原子写入、`DatabaseSafety` 原子替换凭证目录与完整回滚、`BackupManager` 一致快照与数据库完整性校验。
- 将数据库恢复检查与 `ReminderWorker` 调度移出主线程，降低冷启动阻塞。
- 修复新建装修账本预算提醒漏检及无通知权限时的误标记问题；修复应用内更新检查的 Token 回退逻辑与 URL 编码路径穿越校验；修复 `Money.formatShort` 浮点精度误差与负数显示格式；修复 `ExpenseRepository` 事务删除与 `DailyRepository` 批量查重。

## 性能与体验
- `OfflineSpeechModels` 缓存模型校验戳，避免冷启动每次重新计算 237 MB SenseVoice 模型哈希。
- 语音录入串行化 JNI 生命周期，采用动态分块 PCM 缓冲降低内存占用，补充 45 秒录制上限提示并实现滑动取消即时回弹。
- 优化 `LiquidGlassDock` 绘制对象复用、`LedgerTabs`/`LedgerNavHost` 的 `derivedStateOf` 状态派生与 `ImportScreen` 列表稳定 `key`/`remember`。
- 为 `EditViewModel` 补齐 `SavedStateHandle` 草稿持久化；优化 `CameraCapture` 生命周期安全与无后摄时的前置摄像头回退；修复 `ReceiptImageDecoder` 资源与位图潜在泄漏。
