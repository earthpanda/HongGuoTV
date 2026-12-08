# Android 应用更新模块

模块读取应用自己仓库的 GitHub Release，不调用 GitHub API。将模块加入工程，在应用初始化时调用 `AppUpdater.cleanupInstalled(context)`，在需要时调用 `AppUpdater.check(context, "owner/repository")` 或 `AppUpdater.checkAndPrompt(activity, lifecycleScope, "owner/repository")`。仓库地址由各应用自行配置。可传入 HTTPS 代理前缀列表，空列表表示只直连。

发布时，先使用原来的正式签名构建 APK，并递增 `versionCode`。运行下列命令从 APK 生成 `update.json`：

```powershell
python app-updater/tools/create_manifest.py --repository owner/repository --tag v1.2.3 --apk path/to/app-release.apk --aapt path/to/aapt.exe --output path/to/update.json
```

在同一个 GitHub Release 上传该 APK 和 `update.json`，并将它发布为最新正式版本。应用请求 `https://github.com/owner/repository/releases/latest/download/update.json`。文件内容包含协议版本、Android 版本号、版本名称、APK 地址、文件大小及 SHA-256。该文件不存在时视为没有新版本；网络错误可在日志中排查。

安装包从头下载，每次尝试使用新文件；下载或校验失败后删除，重试不会续传。安装前检查文件大小、SHA-256、应用包名、版本和签名，再交由 Android 系统确认。安装成功后，新版本首次启动时清理已下载的安装包。不同签名的安装包不能覆盖安装。

首次上线此机制时，需要先通过其他方式安装包含更新模块的版本。只有后续 Release 附带 `update.json`，已安装的应用才能检测到新版本。
