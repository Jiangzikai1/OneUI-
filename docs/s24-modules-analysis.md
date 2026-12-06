# 两个 S24 模块拆解与「做成开关」的可行性

对象（Quick Share 收到的 zip）：

| zip | module id | 作用 |
|---|---|---|
| `S24-Ultra-Hey-Google-KernelSU-v2.0.0.zip` | `s24_google_hotword` | 国行系统开启 "Hey Google" 热词 + 灭屏唤醒 |
| `S24-CMC-Push-Route-v1.1.zip` | `s24_cmc_push_route` | 港版刷国行后恢复「跨设备接打电话」（CMC） |

> 两个 zip 都带 `module.prop` / `customize.sh` / `service.sh`，是 **KernelSU 模块**，不是 LSP 模块。
> （另外 `Vector_(LSP)_v2.2.zip` 与 `Vector_(LSP)_v2.2-1.zip` md5 完全相同，是同一份 LSP 框架，需刷入才能 Hook。）

---

## 一、s24_google_hotword

### 它做了什么（三步）

1. **权限 overlay**：`mount.sh` 用 overlayfs 把 `privapp-permissions-s24-google-hotword-local.xml`
   挂到 `/product/etc/permissions`（只读层），内容只有一条：

   ```xml
   <privapp-permissions package="com.google.android.googlequicksearchbox">
     <deny-permission name="android.permission.OBSERVE_ROLE_HOLDERS"/>
   </privapp-permissions>
   ```

   即：**撤销** Google 应用的 `OBSERVE_ROLE_HOLDERS`（国行上该权限会让语音助手角色判定异常）。
2. **助手绑定**：`boot-completed.sh` 在开机后校验
   - `cmd role get-role-holders android.app.role.ASSISTANT` = Google
   - `settings get secure assistant` = `com.google.android.voiceinteraction.GsaVoiceInteractionService`
   - `CAPTURE_AUDIO_HOTWORD: granted=true`
   然后写 `settings put secure voice_interaction_service <组件>`（首次备份原值到 `original-binding`）。
3. **灭屏唤醒**：`zygisk/arm64-v8a.so`（Dobby + LSPlant + DuckMock）做 ART hook，
   启动时把 **ART 库 sha256** 与配置里的 `ART_HASH` 对比，通过才写 `/dev/.s24-google-hotword-native.active`，
   并在 `boot-completed.sh` 里据此设置 `settings put secure s24_google_hotword_native 1`。

### 哪些能搬进 APK

| 步骤 | APK 能否做 | 原因 |
|---|---|---|
| 撤销 OBSERVE_ROLE_HOLDERS | ❌ | privapp 权限只能由开机扫描的 `*/etc/permissions` XML 决定；`pm revoke` 对 signature/privileged 权限无效 |
| 改 `voice_interaction_service` | ✅ | `settings put secure` + root 即可（已实现） |
| 灭屏唤醒（热词常驻） | ❌ | 需要 Zygisk 注入 Zygote + 原生 ART hook，必须开机阶段加载 `.so` |

**结论**：这一栏开关只能做到「绑定助手」，没有权限 overlay 与 Zygisk 原生时，热词**实际不会生效**。
App 里的实现会明确提示「已绑定助手，但缺少 privapp 权限 overlay 与 Zygisk 原生组件：热词实际不可用」，
不伪造成功状态。

---

## 二、s24_cmc_push_route

### 它做了什么

Samsung Push（`com.sec.spp.push`）要为「跨设备接打电话」连 broker `<公网IP>:5229`；
混刷/网络差异下这条路不通。模块的做法是：

1. 从 `com.sec.spp.push` 的 prefs 读 `primaryIp` / `secondaryIp`（要求 `last_global_address = an-gld.push.samsungosp.com`），过滤掉内网/保留地址；
2. 建两条 iptables 链：
   - `filter`：`REJECT` 所有 **非 Push uid** 访问 `127.0.0.1:55329-55330`（防止别的应用蹭 relay）
   - `nat`：`-p tcp -d <brokerIP> --dport 5229 -m owner --uid-owner <push uid> -j DNAT --to-destination 127.0.0.1:55329/55330`
3. 用 busybox `nc -lk` 在 `55329/55330` 起 relay，`connect` 脚本把连接转给 `nc <brokerIP> 5229`；
4. 每 5 秒重读 broker 地址，变化就重建规则；开机由 `service.sh` 常驻。

### 搬进 APK：可行，已实现

`features/cmc/CmcRelayService.kt` 是等价实现，差异点：

- 用 **Java Socket** 做 relay，不再依赖 busybox；
- iptables 命令与原模块保持一致（链名改为 `QH_CMC_NAT` / `QH_CMC_FILT`）；
- 关闭开关 / 进程销毁时**自动清链**，不会留下残留规则；
- 开机后由功能开关自动恢复（`BootReceiver`）。

**限制**：必须有可用 root（iptables 需要 root），且规则只对 `com.sec.spp.push` 的 uid 生效；
临时 root 重启后需要重新拿到 root 才会恢复。

---

## 三、落地情况对照

| 原模块能力 | 本 App 对应 | 依赖 | 状态 |
|---|---|---|---|
| CMC 路由 relay + 规则 | `cmc_route` 开关 | root + iptables | 已实现，待真机验证 |
| 助手绑定 | `hotword` 开关 | root | 已实现 |
| privapp 权限 overlay | — | 开机 overlay | 无法在 APK 内实现 |
| 灭屏唤醒原生 hook | — | Zygisk `.so` | 无法在 APK 内实现 |
| 一键安装/升级内核模块 | `ksu_module`（模块管家） | root + ksud | 已实现（写 /data/adb，不动系统分区） |

## 四、安全边界

- 全部能力**不改 /system、/product、/vendor**；模块管家只经 `ksud` 写 `/data/adb/modules`
- iptables 规则可被「关闭开关」完整回收（`CmcOps.clearRules()`）
- `hotword` 开关只写 secure settings，属于可逆项（`opt-in` 置 0 即可）
- 账号密码用 AndroidKeyStore AES-GCM 加密存本机，不落日志、不外发
