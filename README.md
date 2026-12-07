# OneUI 轻盒

一台 Samsung One UI 手机上的「小工具集」：每个功能都是独立开关，开哪个才跑哪个，不开的一律不占后台。

> 设计原则
> - **不写系统分区**：只动运行期状态，兼容 KernelSU 临时 root
> - **无开关不后台**：一个开关都没开时，退出即结束进程，不留服务、不加 doze 白名单
> - **能用标准 API 就不用 root**：扬声器均衡、WiFi 探测都不需要 root
> - **不打扰**：事件一律 Toast（且只在应用前台弹），不进通知栏

## 功能

| 模块 | 说明 | 依赖 |
|---|---|---|
| WiFi 网页认证自动登录 | 探测 captive portal，自动提交账号密码；双设备被顶号时退避让位 | 可选 root / LSPosed |
| 扬声器均衡 | 10 段 EQ + 低频压缩（MBC），蓝牙连接自动还原原厂 | 无 |
| 跨设备通话路由（CMC） | 港版/国行混刷后本机 relay，让平板也能接打电话 | root |
| Hey Google 热词（国行开启） | 逐项体检 + 绑定默认助手 | root + Zygisk 模块 |

### 扬声器均衡为什么自己写

系统自带的 Equalizer 是 5 段固定频点，且和三星自己的 SoundAlive 叠在一起，调了没感觉。
这里直接用 `DynamicsProcessing` 挂在全局输出（session 0）上：

- **10 段 preEQ**：31 / 62 / 125 / 250 / 500 / 1k / 2k / 4k / 8k / 16k Hz，±12dB，自己画
- **低频推力**：不走 EQ，走 MBC 低频段压缩 + 补偿增益。手机喇叭 100Hz 以下基本没输出，
  单纯抬 62Hz 只会顶到 0dBFS 被限幅器压回去 —— 越调越闷。压缩把峰均比压平再补回来，才有"密度"
- **限幅器**：-1dB / 20:1 兜底，抬多少都不先破音
- **蓝牙一连就整体 release**：不是把增益清零，是彻底摘掉，耳机/车机走纯原厂链路

## 构建

```bash
export JAVA_HOME=/path/to/jdk-17
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

`local.properties` 里的 `sdk.dir` 需要指向本机 Android SDK。

## 发布

推一个 `v*` tag，GitHub Actions 会自动构建 APK 并挂到 Release 上：

```bash
git tag v0.4.3 && git push origin v0.4.3
```

签名证书 `keystore/debug.keystore` 随仓库一起提供，并在 `app/build.gradle.kts` 里显式指定
（不依赖 `$HOME/.android` 的默认证书）。这样本地与 CI 签出的指纹完全一致：
`0D:E7:87:…:F0:6C`，可以直接覆盖安装，不会丢已保存的 WiFi 账号。

> 这是 Android 通用调试证书（口令 `android`），仅供自用分发，不要拿去上架商店。

## 版本记录

| 版本 | 变更 |
|---|---|
| 0.5.1 | 图标改回正圆（未激活加淡描边）；顶部留白加到 84dp；卡片压矮变紧凑；功能副标题精简到一行不截断 |
| 0.5.0 | 界面重做：One UI 新版版式（纯黑底 / 居中大标题 / 30dp 胶囊卡 / squircle 图标 / 56×32 开关），设置收进一张卡；配色换成 One UI 调色板 |
| 0.4.3 | 均衡器加「通透低音」预设；18PM 曲线去闷（250Hz +8→+3、500Hz 减 1、1k~2k 不再压）；MBC 低频分频点 250→160Hz、压缩比放宽；通知改为可划掉 + 一键屏蔽入口 |
| 0.4.2 | 修复旁路对比行文字被布局挤成 0 宽；预设支持同时设推力；按机型给适配说明 |
| 0.4.1 | 低频推力随动加深压缩；状态行刷新跟上滑块 |
| 0.4.0 | 新增「扬声器均衡」，取代用 root 拉起/停掉 HXaudio 的旧方案 |
| 0.3.1 | LSPosed 模块 meta-data 与作用域修复；热词改为逐项体检 |
| 0.3.0 | 界面精简：卡片只留标题+开关+状态；事件改 Toast |
| 0.2.0 | 新增 CMC 通话路由、热词、蓝牙联动 |
| 0.1.0 | WiFi 门户静默登录（root / LSP 双路径） |

## 已知限制

- **LSPosed**：需要一次 root 生效的开机，让 Zygisk 起 `lspd`；否则管理器显示「LSPosed 未安装」
- **Hey Google**：灭屏唤醒必须 Zygisk 模块（固件指纹 / ART 哈希 / Google split 都要对），APK 侧只能做绑定
- **前台服务通知**：Android 强制要求，无法由 App 移除；关掉「后台运行」通知频道即可彻底不显示，功能不受影响
- **扬声器调音**：曲线是按 S24 Ultra 双扬特性推算的，不是实测频响；不同机器请用滑杆微调
