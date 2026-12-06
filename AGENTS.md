# 轻账发行流程

本项目的 Android 新版本完成测试后，直接发布到本仓库的 GitHub Releases，无需逐次向项目所有者确认。发布前递增版本号和 versionCode，并更新对应的 `docs/RELEASE-<version>.md` 发行说明，使用现有正式版签名。使用 `tools/verify_apk_packaging.py`（检查单 `arm64-v8a`、无 Tesseract 残留与 16 KB 对齐）及 `tools/verify_update.py` 核对覆盖安装所需的包名、版本号和签名。

使用 `tools/create_update_manifest.py` 从签名后的 APK 生成 `update.json`。在发行草稿上传带版本号的 APK、官网直链使用的同一 APK 副本 `renovation-ledger-latest.apk`、更新清单及校验文件。核对附件齐全后设为 Latest，再验证公开的更新清单、APK 直链与增量补丁下载。

从 1.3.35 起，生成清单时用 `--base-apk` 指定上一个正式发行版的原始签名 APK。工具会在补丁小于完整包时生成 `.qzpatch`。将清单列出的补丁也纳入校验文件和发行附件，并校验补丁还原出的 APK 与新版签名包字节一致。正常发版可直接通过 `.github/workflows/release.yml` 自动化构建、16 KB 对齐、签名、校验与发布。
