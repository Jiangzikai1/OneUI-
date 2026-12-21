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
| WiFi 网页认证自动登录 | 探测 captive portal，自动提交账号密码；无人值守强制开 WiFi、自动连已保存网络（含仅 WiFi 密码的家庭网）；双设备被顶号时退避让位 | 可选 root / LSPosed |
| 扬声器均衡 | 10 段 EQ + 低频压缩（MBC），蓝牙连接自动还原原厂 | 无 |
| 全局旁路充电 | 电量阈值自动切换：高于上限进入旁路/兼容直供（充电器供系统、电池不过流），低于下限恢复充电；二级页可调上下限；硬件 pass_through 机型接非 PD/PPS 充电器自动回退兼容直供，S21 等无节点机型用 batt_full_capacity 保持，普通/低压充电器同样有效 | root |
| 跨设备通话路由（CMC） | 港版/国行混刷后本机 relay，让平板也能接打电话 | root |
| Hey Google 热词（国行开启） | 逐项体检 + 绑定默认助手 | root + Zygisk 模块 |


## 无人值守守卫（默认常驻，不可关闭）

- 开机自启、进程/服务被杀拉起全部已开启功能；主界面不再提供开关（已从功能卡片移除）
- 多层兜底：`BOOT_COMPLETED`/更新/解锁广播 + 前台 `START_STICKY` 守护 + 每分钟 Alarm 自检 + 15 分钟 JobScheduler + root 下 KernelSU `service.d` 看门狗脚本与 doze/standby/appops/精确闹钟放行
- **值守状态只在「设置」里查看**：主页点设置卡片，第一行即「值守状态：值守中 · 60 秒自检（· root看门狗在线）」，只读不可关
- 实现细节：`features/keepalive/KeepAlive.kt` 全量常驻逻辑；`KeepAliveService`/`KeepAliveReceiver`/`KeepAliveJobService`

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

> **每次发版必须 commit + tag 一起推**：改完 `app/build.gradle.kts` 的 `versionName`/`versionCode` 并更新本文件版本记录后，
> 必须同步打对应的 `vX.Y.Z` tag 并 `git push origin main --tags`。只推 commit 不会触发工作流，Release 里就没有新的 APK。

签名证书 `keystore/debug.keystore` 随仓库一起提供，并在 `app/build.gradle.kts` 里显式指定
（不依赖 `$HOME/.android` 的默认证书）。这样本地与 CI 签出的指纹完全一致：
`0D:E7:87:…:F0:6C`，可以直接覆盖安装，不会丢已保存的 WiFi 账号。

> 这是 Android 通用调试证书（口令 `android`），仅供自用分发，不要拿去上架商店。

## 版本记录

| 版本 | 变更 |
|---|---|
| 0.8.8 | 全新浅色 One UI 风格应用图标：浅蓝白渐变底 + 白色圆角「轻盒」卡片 + 三组 One UI 蓝滑杆（综合小工具集主题，不再只偏充电），同步更新单色主题图标层 |
| 0.8.7 | 设置里的 GitHub 入口改为固定跳转项目主页 `https://github.com/Jiangzikai1/OneUI-`，不再写死版本 APK 链接，后续迭代始终可用 |
| 0.8.6 | 设置弹窗新增「GitHub 下载地址」（github.com/Jiangzikai1/OneUI-），点击直接用浏览器下载当前版本 APK，失败回退到 Releases 最新页面 |
| 0.8.5 | 全局旁路充电新增二级设置页：可调「低电量下限（恢复充电）/ 高电量上限（进入旁路）」并带迟滞状态机，拔电后重新判断；硬件机型在非 PD/PPS 充电器下自动回退兼容直供保持，S21 等机型用 batt_full_capacity 跟随电量压住截止上限，普通/低压充电器也能实现长期插电电池不过流 |
| 0.8.4 | 修复重启后 root 已授权但显示未激活（RootShell 失败缓存仅 2 秒自动重探、固定使用探测到的 su 路径、探测先 waitFor 不再卡死）；旁路充电按实时电池电流判断是否真在旁路，未接 PD/PPS 快充时卡片如实显示「已开启 · 需PD/PPS快充」 |
| 0.8.3 | 无人值守保活改为默认常驻、无法关闭，主界面移除开关，值守状态收进「设置」只读展示；门户登录支持华为/华三 HTTPS 自签交换机门户（/simple/view/login.html、POST /login.cgi 的 UserName/Password/Edition=0），并记录响应 ErrorMsg/body 方便排查「没找到登录表」 |
| 0.8.2 | 新增「无人值守保活」：开机/更新/解锁自启全部功能，进程或服务被杀自动补拉；WiFi 自动连接修复：系统保存但被禁用的开放热点（如 APEX_BUILDING_B）自动用 connect-network 拉起、通配门户账号记住上次门户 SSID，WiFi 被关 3 秒内强制打开并立即尝试连接 |
| 0.8.1 | WiFi 自动登录改为无人值守：总开关打开即强制开启 WiFi（被手动关闭 3 秒内自动重开）、自动连接所有已保存的 WiFi（含只需 WiFi 密码的家庭网络，用系统 WifiNetworkSuggestion + root 自动批准）；门户登录后若系统仍卡在「登录到 WLAN 网络」/感叹号，自动重建一次 WiFi 让系统重新验证并清掉通知 |
| 0.8.0 | 新增「全局旁路充电」：全局保持三星旁路充电状态（硬件 `pass_through` 优先；S21 等无节点机型回退到 `batt_full_capacity` 截止直供），随插拔/重启自动维护，关闭即恢复；内置 20% 安全回充 |
| 0.7.6 | 开关一律可点（不再 isEnabled=false，此前 Hey Google 因此“点了没反应”）；外部输出判定改为零权限的设备类型表，覆盖音频分享/BLE 广播 |
| 0.7.5 | 修复蓝牙连接后均衡器仍挂载（改用 AudioManager 路由判断，不再依赖 BLUETOOTH_CONNECT 权限）；功能开关不再因环境缺失而回弹 |
| 0.7.4 | 外观改三态（始终深色/始终浅色/跟随系统）；修复 attachBaseContext 取 applicationContext 导致的启动 NPE；LSP 不再门控功能开关 |
| 0.7.3 | 适配平板/宽屏：screenWidthDp≥600 时内容收成 620dp 居中列，顶部留白按比例减半 |
| 0.7.2 | 全新纯净图标：白底 + 单色蓝「盒中滑杆」，含 Android 13 单色主题图标层 |
| 0.7.1 | 二级页标题改为左上角 20sp（腾出内容空间）；控件内边距统一为左右 20dp/上下 15dp；EQ 滑杆两侧留白 |
| 0.7.0 | 各详情页改为 One UI 设置页版式（居中大标题+返回+分组卡片）；主页去掉副标题；扬声器均衡更名 OneUI 均衡器；还原改为「还原当前预设的默认值」 |
| 0.6.0 | WiFi 改为多套账号（按 SSID 匹配，公司/宿舍自动切换）；支持「自动连接」用 root 主动连网；账号管理页重做为列表+编辑 |
| 0.5.4 | 标题上方留白减半（208→104dp），标题到卡片保持 104dp |
| 0.5.3 | 留白翻倍（顶部 104→208dp，标题到卡片 52→104dp）；开关、卡片、预设、滑杆加触感反馈 |
| 0.5.2 | 激活状态从右上角移到标题下方的「● 已激活」小字；顶部留白 84→104dp，标题到卡片间距 40→52dp |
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
