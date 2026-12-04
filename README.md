# MotoNav-Standalone

基于 [baimochen/MotoNav](https://github.com/baimochen/MotoNav)（App `8.3.19` / 固件 `7.8.11`）移植的**纯 Android 单机码表版**，无需连接 ESP32 外接屏，直接在独立 Android 设备（面向 **CD12 MAX 2.38 英寸 `410×502`**，支持 64 位 `arm64-v8a`）上运行。

**本项目基于原仓库非商业使用条款修改并免费分享，仅供个人非商业学习与自用，禁止未经许可的商业使用及转售。详见 [LICENSE.md](LICENSE.md)。**

---

## 相比原版的修改内容

1. **去除 ESP32 蓝牙强依赖，改为本地直驱**
   - 新增 `LocalHudBus.kt`：直接解码并缓存 `NaviBridge` 与 `MapFeeder` 产生的导航指令、位置/航向、路线（`TYPE_ROUTE` / `TYPE_GHOST`）、矢量路网（`TYPE_CHUNK`）、栅格与 16 色卫星底图（`TYPE_RASTER`）、电子眼与红绿灯数据，同时内置离线 12 风格演示驱动。
   - 重写 `BleLink.kt`：改为本地无 BLE 桥接，保留上层调用接口不变，不再请求蓝牙扫描/连接权限。
   - 调整 `NavService.kt` 与 `AndroidManifest.xml`：前台服务仅保留 `location` 类型。

2. **Android 端单机全风格渲染引擎**
   - 新增 `StandaloneHudView.kt` 与 `StandaloneHudActivity.kt`：
     - 完整移植固件 12 套小地图风格（原版、罪恶都市、GTA5、赛博霓虹、复古纸地图、极简黑白、蓝图网格、掌机像素、雷达扫频、寻宝罗盘、卫星图、龙珠雷达四星球）及昼夜配色。
     - 支持大箭头三阶段模式、巡航模式（`CRUISE`）、弯道急缓上色、路况颜色、外圈行程环与转弯倒计时环、超速红框、到达特效。

3. **适配 CD12 MAX（`410×502`）与三栏底栏重构**
   - 新增 `WatchViewport.kt`：统一将全应用 `dp`/`sp` 归一化为 `340dp × 416dp`（`410:502` 比例）；在 `410×502` 设备上全屏铺满，在大屏手机上居中显示 `410×502` 比例视口框（右上角可一键切换全屏）。
   - 重构 `MainActivity.kt` 为三栏底栏结构（`🧭 码表` / `📍 导航` / `⚙ 设置`），并同步精简 `RoutePlanActivity.kt` 与 `NavActivity.kt` 排版。

---

## 编译与运行

- 本仓库**不包含**任何高德 / 天地图 / 和风天气凭据或个人签名文件。
- 需要 **JDK 17** 与 **Android SDK 35**（`compileSdk = 35`，`minSdk = 26`，`abiFilters = arm64-v8a`）。
- 在项目根目录创建 `local.properties`（参考 `local.properties.example`）填入本机 Android SDK 路径后执行：

```bash
./gradlew assembleDebug
```

安装后在「⚙ 设置 → 地图 Key 与天气」中填入自己申请的高德 Android 平台 Key（绑定实际安装包名和签名 SHA1）及可选的天地图 / 和风天气凭据即可使用真机导航。若仅体验界面与 12 种视觉风格，可在设置页直接点击「离线演示 12 种风格」。

---

## 依赖与许可

- 原项目自有代码及部分素材遵循 [LICENSE.md](LICENSE.md)（非商业使用条款）。
- 第三方组件（Gradle、高德 SDK 等）各自适用其原有许可与服务条款，相关声明保留在 `licenses/` 目录。
