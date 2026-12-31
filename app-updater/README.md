# Android 应用更新和推荐

应用启动时调用 `AppUpdater.cleanupInstalled(context)` 清理已完成升级的文件。进入前台时调用 `AppUpdater.checkAndPrompt(activity, lifecycleScope, interactive = false, distribution = distribution)`，发现更高版本才提示。自动和手动检查都按当前包名请求分发服务的更新清单，并从同一来源下载 APK。

## 手动更新和应用推荐

从构建配置读取 HTTPS 分发地址和已独立核对的证书 SHA-256 集合，创建 `Distribution(origin, trustedSigners)`。正式版只接受 HTTPS 根地址。测试版允许回环地址。不要把测试地址和令牌写入正式包。

- 手动检查调用 `AppUpdater.checkAndPrompt(activity, lifecycleScope, distribution = distribution)`。服务故障时提示失败。未配置时提示“更新服务尚未配置”。两种检查都不会切换到其他下载源。
- 推荐入口调用 `AppRecommendations.show(activity, lifecycleScope, distribution)`。只显示目录中受信任的其他应用。允许暂停、继续、取消和安装。推荐下载中断后再次进入该条目，按文件和可用断点恢复。
- 自更新下载每次从头开始。安装前核验实际大小、文件 SHA-256、包名、版本和签名，由系统提示用户确认安装。升级完成后首次启动清理缓存。

## 发布

沿用正式签名，递增版本号和版本名。使用 Python 3.11 或更高版本、Java 和 Android SDK Build Tools，从最终正式 APK 生成清单。

```powershell
python app-updater/tools/create_manifest.py --repository owner/repository --tag v1.2.3 --apk path/to/app-release.apk --aapt path/to/aapt.exe --output path/to/update.json
```

默认使用 aapt 同目录下的 `lib/apksigner.jar`，可通过 `--apksigner-jar` 指定。签名和版本检查失败时停止生成。新清单保留原六个自更新字段，另含 distributionVersion、packageName、minSdk、supportedAbis、signerSha256。旧六字段清单可继续用于自动更新，参与分发时必须补齐扩展字段。

在 GitHub 网页把正式 APK 和 `update.json` 附加到同一个正式 Release，确认它是最新版本。通过 `https://github.com/owner/repository/releases/latest/download/update.json` 回读核验。只修改元数据时，若原发布允许编辑且 APK 不变，可单独替换清单。

## 应用配置

在未跟踪的 local.properties 中设置 `tvDistributionUrl` 和 `tvDistributionSigners`，也可用同名 Gradle 属性覆盖。多个证书摘要用英文逗号分隔。未配置分发地址时自动检查跳过，手动检查提示尚未配置，推荐入口隐藏。

测试正式服务时用 `-PtvBaselineTest=true` 配合更低的 `tvTestVersionCode` 和 `tvTestVersionName`。保持 tvLocalTest 关闭，仅覆盖 Debug 版本，沿用正式服务地址和签名。

仅在本地升级验收时启用 `-PtvLocalTest=true`，同时传入 `tvLocalPort`、`tvTestVersionCode`、`tvTestVersionName` 和已核对的 `tvDistributionSigners`。这组测试参数只覆盖 Debug 的服务地址和版本。确认该包与目标正式包同包名、同签名，版本号和版本名都更低。
