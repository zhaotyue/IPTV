# IPTV 开发与打包规范

本项目基于 `android-slim-template` 精简模板规范构建，保留极简原生 `Activity` 架构并集成音视频解码依赖。

## 架构与修改约束

1. **零多余 UI 框架**：继续使用原生 `android.app.Activity` 与原生控件构建界面，不引入 `AppCompat` / `Material` / `ConstraintLayout`。
2. **包名与 `namespace` 解耦**：
   - 源码与 `R` 类固定在 `namespace = "com.example.slimapp"`（`app/src/main/java/com/example/slimapp/`）。
   - CI 打包时仅通过 `package_name`（`-PAPP_ID`）覆盖 `defaultConfig.applicationId`，不要在 CI 中重写 `.kt` 源码包名或移动文件。
3. **显示名称与图标**：
   - `app_name` 由 `app/build.gradle.kts` 的 `resValue` 注入，不在 `strings.xml` 中硬编码 `app_name`。
   - 启动图标统一放在仓库根目录（替换 `ic_launcher.png` 即可），构建时单份写入 `mipmap-xxxhdpi/ic_app_icon.*`。
4. **全屏沉浸与盒子兼容**：
   - `MainActivity.kt` 采用全屏沉浸式播放（`enterImmersiveFullscreen()`）与 `Theme.DeviceDefault.NoActionBar.Fullscreen`，不要像普通页面模板那样给根节点整体加 `WindowInsets` padding。
   - 保留 `minSdk = 21` 与 `AndroidManifest.xml` 中的 `touchscreen required=false`、`leanback` 和 `tv_banner` 配置，兼顾老设备与电视桌面。
5. **ProGuard 与 R8**：
   - 保留 `app/proguard-rules.pro` 中对 `androidx.media3.**`、`org.jellyfin.media3.**`、`okhttp3.**` 的 `-keep` 规则，且不要把 `kotlin/**` 或 `**.kotlin_builtins` 加入 `excludes`。
