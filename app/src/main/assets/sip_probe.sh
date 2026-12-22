#!/system/bin/sh
# OneUI 轻盒 SIP 守护探针：只读查询 Linphone / Voice SIP Agent / Shizuku 状态，并给两个 SIP 应用加后台放行。
# 输出每行 QZ_KEY=VALUE，由 SipGuard.kt 解析。不改任何第三方配置。
LP=org.linphone
VSA=io.github.sparkcyf.voicesipagent
SHZ=moe.shizuku.privileged.api
# 保活开关标记：存在才对两个 SIP 应用做后台放行；关闭时只读取状态
KA=/data/local/tmp/qinghe_sip_keepalive.on

if [ "$(pidof shizuku_server 2>/dev/null)" != "" ]; then echo "QZ_SHZ_RUN=1"; else echo "QZ_SHZ_RUN=0"; fi
if pm path $SHZ >/dev/null 2>&1; then echo "QZ_SHZ_INST=1"; else echo "QZ_SHZ_INST=0"; fi

if pm path $LP >/dev/null 2>&1; then
  echo "QZ_LP_INST=1"
  if [ -f "$KA" ]; then
    cmd deviceidle whitelist +$LP >/dev/null 2>&1
    cmd appops set $LP RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1
    cmd appops set $LP RUN_IN_BACKGROUND allow >/dev/null 2>&1
    am set-standby-bucket $LP active >/dev/null 2>&1
  fi
  LPID=$(pidof $LP 2>/dev/null)
  echo "QZ_LP_PID=${LPID:-0}"
  if [ -n "$LPID" ]; then
    echo "QZ_LP_SVC=$(dumpsys activity services $LP 2>/dev/null | grep -c CoreKeepAliveThirdPartyAccountsService)"
    # 经 /proc/1/root 读取：app 进程的 mount namespace 里看不到其它应用的数据目录
    F=/proc/1/root/data/user/0/org.linphone/files/linphone2.log
    F1=/proc/1/root/data/user/0/org.linphone/files/linphone1.log
    if [ -f "$F1" ] && { [ ! -f "$F" ] || [ "$F1" -nt "$F" ]; }; then F=$F1; fi
    echo "QZ_LP_STATE=$(grep -a 'is moving from state' "$F" 2>/dev/null | tail -n 1)"
  fi
else
  echo "QZ_LP_INST=0"
fi

if pm path $VSA >/dev/null 2>&1; then
  echo "QZ_VSA_INST=1"
  if [ -f "$KA" ]; then
    cmd deviceidle whitelist +$VSA >/dev/null 2>&1
    cmd appops set $VSA RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1
    cmd appops set $VSA RUN_IN_BACKGROUND allow >/dev/null 2>&1
    am set-standby-bucket $VSA active >/dev/null 2>&1
  fi
  VPID=$(pidof $VSA 2>/dev/null)
  echo "QZ_VSA_PID=${VPID:-0}"
  if [ -n "$VPID" ]; then
    echo "QZ_VSA_SVC=$(dumpsys activity services $VSA 2>/dev/null | grep -c GatewayService)"
    ST=$(am broadcast -n $VSA/.app.AdbControlReceiver --es op status 2>/dev/null | grep -o 'data="[^"]*"' | tail -n 1)
    echo "QZ_VSA_STATUS=$ST"
  fi
else
  echo "QZ_VSA_INST=0"
fi
exit 0
