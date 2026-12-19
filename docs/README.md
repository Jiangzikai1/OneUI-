# 轻盒（QingHe）· Android 小工具箱 + LSP 模块宿主

一个**纯 APK、零系统分区改动**的安卓工具容器：每个能力是一个可插拔「功能」，WiFi 网页认证自动登录是第一个。
同一份 APK 既是普通应用（root 引擎），也是 LSPosed / Vector 的 Xposed 模块（`assets/xposed_init`）。

```
qinghe/
├─ app/                     主应用
│  ├─ src/main/assets/xposed_init        LSP 入口声明
│  ├─ src/main/java/com/zikai/qinghe/
│  │  ├─ App.kt                          Application，注册功能
│  │  ├─ core/                           Feature 框架、RootShell、日志、加密存储、LSP 状态
│  │  ├─ features/wifi/                 功能 1：网页认证自动登录（已验证）
│  │  ├─ features/cmc/                  功能 3：跨设备通话路由（root）
│  │  ├─ features/hotword/              功能 4：Hey Google 热词（部分可做）
│  │  ├─ features/ksu/                  KernelSU 模块管家（root）
│  │  ├─ xposed/                        ModuleEntry + HookFeature 注册表
│  │  └─ ui/                            手写 UI（无 appcompat/material 依赖）
└─ xposed-stub/             编译期 Xposed API 桩（compileOnly，不打包）
```

## 构建

```bash
# 本机环境：JDK 17 + Gradle 8.13 + SDK Platform 35
export JAVA_HOME=/c/Users/M00056619/tools/jdk-17.0.21.1+2
./gradle-8.13/bin/gradle assembleDebug --offline
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

- `compileSdk 35` / `targetSdk 35` / `minSdk 29`
- 依赖只有 `androidx.core-ktx` + `kotlinx-coroutines-android`，APK ≈ 5.3 MB

## 功能清单与状态

| id | 名称 | 依赖 | 状态 |
|---|---|---|---|
| `wifi_autologin` | WiFi 网页认证自动登录 | 无（root 可选增强） | **已在 SM-X810 / Android 17 实测通过** |
| `ksu_module` | KernelSU 模块管家 | root | 已实现，本机 root 未启用未验证 |
| `bypass_charge` | 全局旁路充电 | root | **已在 SM-G9980 / One UI 6.1 实测**（EMULATED 路径；HARDWARE 路径待 S22+ 机型验证） |
| `auto_keepalive` | 无人值守保活（开机自启/被杀拉起/关 WiFi 重连） | root 增强（无 root 也可用） | **已在 SM-S9280 / One UI 8.5 实测**：强停 12s 恢复、kill 2-3s 恢复、关 WiFi 24s 连回、重启自动恢复 |
| `cmc_route` | 跨设备通话路由（CMC） | root + iptables | 已实现，本机 root 未启用未验证 |
| `hotword` | Hey Google 热词（国行） | root（仅部分能力） | 只做能做的部分，见拆解文档 |

## WiFi 自动登录：关键实现点

1. **门户地址自动获取**（用户只需输一次账号密码）
   - 先读默认路由网关（`LinkProperties`），`GET http://<网关>/`，看 302 `Location`；
   - 再看 `NET_CAPABILITY_CAPTIVE_PORTAL`；
   - 再用 `generate_204` 探测（gstatic / miui / vivo / baidu 四个候选）识别 302 或门户页。
   - **不要只信 `NET_CAPABILITY_VALIDATED`**：门户会话过期后系统会继续标记已联网，必须主动探测（本项目的真实踩坑点）。
2. **表单解析**：正则抓 `<form>` / `<input>`，字段名启发式匹配（`txtLogin`/`txtPasswd`、`username`/`password` 等），
   自动带隐藏字段（`reqUrl`、`reqCheck`、`chkRemember`），并对未渲染的 `%变量` 做兜底。
3. **成功判定**：响应头 `X-Auth-State: true`（IBSG 门户）→ 页面 "currently online" → 二次 204 探测，三重判定。
4. **网络绑定**：整个登录过程 `bindProcessToNetwork(wifi)`，避免请求走流量卡导致打不开门户。
5. **触发时机**：`NetworkCallback`（连上/验证状态变化）+ 30s 心跳主动探测 + LSP Hook 广播（系统门户页出现）。
6. **重试策略**：失败退避，8 次后进入 5 分钟冷却；root 可用时第 3 次失败触发 `cmd wifi reconnect`。
7. **明文 HTTP**：`network_security_config` 放开 cleartext（门户都是 http 且网关 IP 不固定），仅在认证请求上使用。

实测记录（APEX_BUILDING_B / IBSG 门户）：门户登出后 **1.2 秒内**自动完成 POST 并恢复联网，`X-Auth-State=true`。

## LSP 接入（Vector / LSPosed）

- 入口：`assets/xposed_init` → `com.zikai.qinghe.xposed.ModuleEntry`
- Hook 注册表：实现 `HookFeature` 并加入 `ModuleEntry.features`，与 root 侧 `Feature` 完全解耦
- 现有两个 Hook：
  - `SelfAliveHook`：hook 本应用 `Application.onCreate`，写时间戳到 SharedPreferences → 主界面可显示「LSP 已注入」而不是靠猜
  - `CaptivePortalHook`：hook `com.android.captiveportallogin.CaptivePortalLoginActivity#onCreate/onResume`，
    向本应用广播「门户页已出现」，把登录触发提前（不读写凭证，不做 UI 篡改）
- **Hook 运行在目标进程**，uid 不是本应用，读不到本应用私有数据；需要回传信息一律走广播（`LspBridge`）

在 Vector 里的作用域建议：`com.zikai.qinghe`（必须）+ `com.android.captiveportallogin`（可选，用于提前触发）+ `系统框架`（可选，仅打日志）。

## KernelSU 模块管家

调用 `ksud module install <zip>`（PATH / `/data/adb/ksu/bin` / `/data/adb` 三处兜底）安装模块到 `/data/adb/modules`。
**不 mount / 不 remount / 不写 /system 与 /product**，因此可与临时 root 共存，也不破坏系统分区。装完需重启。

## 已知限制

- **root 不是必需**：WiFi 功能纯 HTTP 实现；本机当前 `su` 不可用（`init.svc.minsos-ksunext=stopped`），
  因此 root 类开关显示「需要 root」，`Root` 角标为灰色。
- **SSID 读取**：Android 13+ 即使给了 `ACCESS_FINE_LOCATION` 也可能被打码；已加 `WifiManager` 与 root 双兜底，
  读不到时不影响「匹配任意门户」模式。
- **门户兼容性**：非表单式/带 JS 加密（深澜 srun 之类）的门户需要单独写适配器，当前只做通用表单。
- **热词与灭屏唤醒**：必须 Zygisk 原生 + `/product` 权限 overlay，APK 无法提供（见拆解文档）。

## 验收清单（换机/换门户时照着跑）

1. 连上需要认证的 WiFi → 确认出现门户页
2. 打开「WiFi 网页认证自动登录」开关 → 填账号密码 → 保存
3. 点「立即测试登录」→ 结果区应出现 `✅ 成功`，过程里能看到 `X-Auth-State`
4. 在门户页点 Logout → 30 秒内应自动登回，日志出现「检测到认证门户 → 登录成功」
5. 重启手机 → 后台服务应自动恢复（`BootReceiver` + `specialUse` 前台服务）
