# IPTV

基于 `android-slim-template` 构建的极简原生 Android 电视/手机 IPTV 直播播放器（无 `AppCompat` / `Material` 依赖，集成 Media3 + Jellyfin FFmpeg 解码器 + OkHttp + 局域网推源），支持手机触屏手势与电视遥控器操作（兼容斐讯 N1 等盒子设备）。

## GitHub Actions 打包

在 **Actions -> Build Slim APK -> Run workflow** 中可配置：

- `app_name`：应用显示名称（默认 `SlimApp`，可填 `IPTV` 等）
- `package_name`：应用安装标识 `applicationId`（默认 `com.example.slimapp`）
- `abi`：CPU 架构（`arm64-v8a` / `armeabi-v7a` / `both`，含 FFmpeg 解码库时建议按设备架构选择）
- `icon_path`：图标路径（留空默认优先选用仓库根目录 `ic_launcher.png`）

构建固定输出 `release` 压缩包，上传至 Artifact `android-apk-output`。

## 正式签名配置（可选）

未配置正式签名时自动回退 debug 签名；如需正式签名，请在仓库 **Settings -> Secrets and variables -> Actions** 添加：

- `KEYSTORE_BASE64`
- `KEYSTORE_PASSWORD`
- `KEY_ALIAS`
- `KEY_PASSWORD`
