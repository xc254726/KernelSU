#!/system/bin/sh
# Chen 找回守护 —— 完全不依赖 Chen 本体的 root 守护
#
# 为什么要有它：Chen 被卸载之后，手机里没有任何应用能收到拨号暗号 / 广播，
# 所以「怎么把 Chen 静默装回来」只能靠一个不依赖任何 app 的 root 进程。
# 这个脚本就是以 root 常驻的那个进程：
#
#   开机      /data/adb/service.d/chen-guard.sh  ->  guard.sh start（init 侧，root，
#             和 Chen 的进程树无关，Chen 被卸载、被划掉都不影响它）
#   触发      前台应用 == TARGET，按配置等音量键（或直接触发）
#   动作      pm install 把 chen.apk 静默装回 -> 恢复应用数据 -> am start 跳到 Chen
#
# 配置：/data/adb/chen_guard/conf
#   TARGET=com.xxx         触发用的应用（用户自己选）
#   TRIGGER=volup|voldown|any|auto
#   ENABLED=1
#   PKG=me.weishu.kernelsu 要装回来的包
#   MAIN=包名/.GateActivity 装回来之后拉起的组件
#
# 命令：
#   start   后台常驻（已在跑则忽略）
#   run     前台主循环（service.d 内部用）
#   once    立刻执行一次找回，打完日志退出（app 里的「测试找回」）
#   stop    停止守护
#   status  打印状态
#   uninstall 立即备份数据并卸载 Chen（app 通过 uninstall.req 触发，也可手动跑）

MODDIR=/data/adb/chen_guard
# 版本号：界面会读这个值，用来确认 /data/adb 里跑的是不是最新脚本
GUARD_VER=6
CONF="$MODDIR/conf"
APK="$MODDIR/chen.apk"
LOG="$MODDIR/guard.log"
UNLOG="$MODDIR/uninstall.log"
# 触发过程单独一份日志：按键/前台应用/拉起结果都写这里，界面直接读它，
# 不用让人去翻几百行的 guard.log
TLOG="$MODDIR/trigger.log"
# 按键通道日志：每条音量键原始事件 + 判定过程都写这里。
# 界面会显示最近几行 —— 「按了没反应」时这一行就是证据。
KEYLOG="$MODDIR/key.log"
BAK="$MODDIR/data"
RUNDIR="$MODDIR/run"
PIDFILE="$RUNDIR/pid"

export PATH=/system/bin:/system/xbin:/sbin:/vendor/bin:$PATH

mkdir -p "$MODDIR" "$RUNDIR" 2>/dev/null

# ---------------------------------------------------------------- 基础

log() {
    # 日志上限 200KB，超了截断一半，避免长期常驻把 /data 撑大
    if [ -f "$LOG" ]; then
        sz=$(wc -c < "$LOG" 2>/dev/null | tr -dc '0-9')
        [ -n "$sz" ] && [ "$sz" -gt 204800 ] && tail -c 102400 "$LOG" > "$LOG.tmp" 2>/dev/null && mv -f "$LOG.tmp" "$LOG" 2>/dev/null
    fi
    echo "[$(date '+%m-%d %H:%M:%S')] $*" >> "$LOG" 2>/dev/null
}

# 触发专用日志（上限 50KB）
tlog() {
    if [ -f "$TLOG" ]; then
        sz=$(wc -c < "$TLOG" 2>/dev/null | tr -dc '0-9')
        [ -n "$sz" ] && [ "$sz" -gt 51200 ] && tail -c 25600 "$TLOG" > "$TLOG.tmp" 2>/dev/null && mv -f "$TLOG.tmp" "$TLOG" 2>/dev/null
    fi
    echo "[$(date '+%H:%M:%S')] $*" >> "$TLOG" 2>/dev/null
}

cfg() {
    TARGET=$(sed -n 's/^TARGET=//p' "$CONF" 2>/dev/null | head -n 1 | tr -d '\r')
    TRIGGER=$(sed -n 's/^TRIGGER=//p' "$CONF" 2>/dev/null | head -n 1 | tr -d '\r')
    ENABLED=$(sed -n 's/^ENABLED=//p' "$CONF" 2>/dev/null | head -n 1 | tr -d '\r')
    PKG=$(sed -n 's/^PKG=//p' "$CONF" 2>/dev/null | head -n 1 | tr -d '\r')
    MAIN=$(sed -n 's/^MAIN=//p' "$CONF" 2>/dev/null | head -n 1 | tr -d '\r')
    [ -z "$PKG" ] && PKG=me.weishu.kernelsu
    [ -z "$MAIN" ] && MAIN="$PKG/.GateActivity"
    [ -z "$TRIGGER" ] && TRIGGER=volup
    [ -z "$ENABLED" ] && ENABLED=1

    HOLD=$(sed -n 's/^HOLD=//p' "$CONF" 2>/dev/null | head -n 1 | tr -dc '0-9')
    WAIT=$(sed -n 's/^WAIT=//p' "$CONF" 2>/dev/null | head -n 1 | tr -dc '0-9')
    [ -z "$HOLD" ] && HOLD=3
    [ -z "$WAIT" ] && WAIT=10
    # 夹在合理区间，防止 conf 被写成 0 或者 99999 把守护卡死
    [ "$HOLD" -lt 1 ] && HOLD=1
    [ "$HOLD" -gt 20 ] && HOLD=20
    [ "$WAIT" -lt 1 ] && WAIT=1
    [ "$WAIT" -gt 120 ] && WAIT=120
}

# cgroup 路径是否还在普通应用的 uid 子树里（uid 10000~99999）；
# uid_1000 是 system，不能前缀匹配成 app
in_app_cgroup() {
    echo "$1" | grep -qE '/uid_[1-9][0-9]{4}(/|$)'
}

# 把进程从 app 的 cgroup 挪到 root 侧：否则卸载 Chen / 清理后台时整棵子树被冻结或清掉，
# 表现就是「卸载完就不管用了」
escape_app_cgroup() {
    local pid="$1" cur d after try
    [ -n "$pid" ] || pid=$$
    [ -r "/proc/$pid/cgroup" ] || return 1
    cur=$(cat "/proc/$pid/cgroup" 2>/dev/null)
    if ! in_app_cgroup "$cur"; then
        echo -1000 > "/proc/$pid/oom_score_adj" 2>/dev/null
        return 0
    fi
    mkdir -p /sys/fs/cgroup/uid_0 /sys/fs/cgroup/system 2>/dev/null
    for try in 1 2 3; do
        for d in /sys/fs/cgroup/uid_0 /sys/fs/cgroup/system /sys/fs/cgroup/init /sys/fs/cgroup; do
            [ -e "$d/cgroup.procs" ] || continue
            echo "$pid" > "$d/cgroup.procs" 2>/dev/null || continue
            after=$(cat "/proc/$pid/cgroup" 2>/dev/null)
            if ! in_app_cgroup "$after"; then
                echo -1000 > "/proc/$pid/oom_score_adj" 2>/dev/null
                return 0
            fi
        done
        sleep 1
    done
    return 1
}

pid_alive() {
    local p
    p=$(cat "$PIDFILE" 2>/dev/null | tr -dc '0-9')
    [ -n "$p" ] || return 1
    [ -d "/proc/$p" ] || return 1
    grep -q 'guard.sh' "/proc/$p/cmdline" 2>/dev/null
}

# ---------------------------------------------------------------- 前台应用

is_valid_pkg() {
    echo "$1" | grep -qE '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$'
}

parse_pkg_line() {
    sed -nE \
        -e 's/.*[[:space:]]u[0-9]+[[:space:]]+([A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+)\/[^ ]*.*/\1/p' \
        -e 's/.*ACTIVITY[[:space:]]+([A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+)\/[^ ]*.*/\1/p' \
        | head -n 1
}

# 和 autoinput 一样的三级兜底。
# 第一级用 `dumpsys window windows`：输出比 `dumpsys window` 小一个数量级，
# 3 秒超时内基本都能扫完；真机上很多「检测不到前台应用」都是卡在超时这里。
fg_pkg() {
    local pkg=""
    pkg=$(timeout 3 dumpsys window windows 2>/dev/null | grep -m1 'mCurrentFocus' | parse_pkg_line)
    if ! is_valid_pkg "$pkg"; then
        pkg=$(timeout 4 dumpsys window 2>/dev/null | grep -m1 'mCurrentFocus' | parse_pkg_line)
    fi
    if ! is_valid_pkg "$pkg"; then
        pkg=$(timeout 5 dumpsys activity activities 2>/dev/null \
            | grep -m1 -E 'topResumedActivity|mResumedActivity' | parse_pkg_line)
    fi
    if ! is_valid_pkg "$pkg"; then
        pkg=$(timeout 5 dumpsys activity top 2>/dev/null | grep -m1 'ACTIVITY' | parse_pkg_line)
    fi
    is_valid_pkg "$pkg" || pkg=""
    printf '%s' "$pkg"
}

# ---------------------------------------------------------------- 音量键

# 当前媒体音量（getevent 完全读不到事件时的兜底判据）
music_vol() {
    settings get system volume_music_speaker 2>/dev/null | tr -dc '0-9'
}

# 读一条输入事件，最多等 $1 秒，没事件就返回空。
#
# 为什么必须用 `getevent -c 1`（收到 1 条就正常退出），而不是
# `getevent -lt > 文件` 再 grep 文件 —— 这就是上一版「按了却说没按」的根因：
# getevent 的 stdout 在非终端（文件 / 管道）下是全缓冲，一次按键总共才几行
# 几十个字节，离 1KB 的缓冲区差得远，于是全被攒在进程里；等 timeout 把进程
# 杀掉，缓冲区直接丢弃，文件里永远是空的。看起来就是「按键一个都读不到」。
# -c 1 让它在打印完那一条后正常退出，退出必然 flush，一行都跑不掉。
ev_once() {
    timeout "$1" getevent -c 1 -lt 2>/dev/null \
        | tr -d '\r' \
        | grep -aE 'EV_(KEY|ABS|SYN|REL|SW|MSC)' \
        | tail -n 1
}

# getevent -t 的输出自带内核时间戳，例如 "[   26287.867337] EV_KEY KEY_VOLUMEUP DOWN"。
# 长按时长必须用这个时间戳算：每次 ev_once 都要起一个进程，进程间的空窗
# 有几百毫秒，用 date 计算会把「按住 3 秒」量成「1 秒」——真机上已经这么误判过一次。
ev_ts() {
    printf '%s' "$1" | sed -n 's/^\[[[:space:]]*\([0-9][0-9]*\.[0-9][0-9]*\)\].*/\1/p'
}

# 取一个和事件时间戳同一时钟的「现在」：
#   时间戳像 epoch（整数部分 >= 10 位）→ 用 date
#   否则是开机计时（CLOCK_MONOTONIC）→ 用 /proc/uptime，精度 0.01s
now_same_clock() {
    local ip up
    ip=$(printf '%s' "${1%%.*}" | tr -dc '0-9')
    if [ "${#ip}" -ge 10 ]; then
        date +%s
        return 0
    fi
    up=$(cut -d' ' -f1 /proc/uptime 2>/dev/null | tr -dc '0-9.')
    [ -n "$up" ] && printf '%s' "$up" || date +%s
}

# a→b 是否已经够 h 秒。留 0.3 秒余量：手指松开和事件落盘之间有抖动。
enough() {
    awk -v a="$1" -v b="$2" -v h="$3" \
        'BEGIN{ if (a=="" || b=="") exit 1; exit !((b-a) >= (h-0.3)) }'
}

# 按键日志（上限 20KB）
klog() {
    if [ -f "$KEYLOG" ]; then
        sz=$(wc -c < "$KEYLOG" 2>/dev/null | tr -dc '0-9')
        [ -n "$sz" ] && [ "$sz" -gt 20480 ] && tail -c 10240 "$KEYLOG" > "$KEYLOG.tmp" 2>/dev/null && mv -f "$KEYLOG.tmp" "$KEYLOG" 2>/dev/null
    fi
    echo "[$(date '+%H:%M:%S')] $*" >> "$KEYLOG" 2>/dev/null
}

# 这条事件算不算目标键
key_match() {
    case "$1" in
        volup)   case "$2" in *KEY_VOLUMEUP*)   return 0 ;; esac ;;
        voldown) case "$2" in *KEY_VOLUMEDOWN*) return 0 ;; esac ;;
        *)       case "$2" in *KEY_VOLUMEUP*|*KEY_VOLUMEDOWN*) return 0 ;; esac ;;
    esac
    return 1
}

# 等一次长按。  $1 = volup|voldown|any   $2 = 需要按住的秒数
# 返回 0 = 长按达成
#
# 判定：先看到目标键 DOWN，之后一直没看到 UP，且距 DOWN 已过 hold 秒 → 达成。
# （按住不放时内核只会在开头给一条 DOWN，后面没有事件，所以「没有 UP」就是还按着。）
key_gate() {
    local mode="$1" hold="$2"
    local line val ts held now deadline down_ts="" hit=0 saw=0 wrong=0 isev=0
    local v0 v1 vstart=0 lastchk=0 i=0
    case "$hold" in ''|*[!0-9]*) hold=3 ;; esac
    [ "$hold" -lt 1 ] && hold=1

    v0=$(music_vol)
    now=$(date +%s)
    deadline=$((now + hold + 40))
    lastchk=$now

    while :; do
        now=$(date +%s)
        [ "$now" -ge "$deadline" ] && break

        line=$(ev_once 1)
        now=$(date +%s)
        i=$((i + 1))
        isev=0

        if [ -n "$line" ]; then
            case "$line" in
                *KEY_VOLUMEUP*|*KEY_VOLUMEDOWN*)
                    saw=1
                    isev=1
                    # 最后一列就是 DOWN / UP / 原始值（长按重复事件是 00000002）
                    val=$(printf '%s' "$line" | awk '{print $NF}')
                    ts=$(ev_ts "$line")
                    klog "$line"
                    if key_match "$mode" "$line"; then
                        case "$val" in
                            DOWN)
                                if [ -z "$down_ts" ]; then
                                    down_ts=${ts:-$now}
                                    tlog "检测到按键按下，需按住 ${hold}s"
                                    log "key_gate: 按下，需要按住 ${hold}s"
                                fi
                                ;;
                            UP)
                                if [ -n "$down_ts" ]; then
                                    held=$(awk -v a="$down_ts" -v b="${ts:-$now}" 'BEGIN{printf "%.1f", b-a}')
                                    if enough "$down_ts" "${ts:-$now}" "$hold"; then
                                        hit=1
                                    else
                                        tlog "松开了，按了 ${held}s，没到 ${hold}s"
                                        log "key_gate: 按了 ${held}s，没到 ${hold}s，重新计"
                                    fi
                                    down_ts=""
                                fi
                                ;;
                        esac
                    elif [ "$wrong" = "0" ]; then
                        # 按错键是最容易发生又最难自查的情况，必须写进日志
                        wrong=1
                        tlog "按到的是另一个音量键（配置要求 $mode），这次不算"
                    fi
                    ;;
            esac
        fi

        # 手指在屏幕上滑动时触摸事件会一条接一条地来，不压一下频率
        # 就会变成「每个事件起一个 getevent 进程」，白烧电
        if [ -n "$line" ] && [ "$isev" != "1" ]; then
            sleep 1
        fi

        # 按住不放时不会有新事件，这里用同一个时钟推进来判定。
        # 只在“差值合理”时才认：getevent 的时间戳时钟和 /proc/uptime / date
        # 的基准一旦不同（比如差了几个小时的休眠时间），差值会离谱地大，
        # 那时候绝不能算达成，否则一按下就误触发。这种情况交给上面的 UP 精确配对。
        if [ "$hit" != "1" ] && [ -n "$down_ts" ]; then
            held=$(awk -v a="$down_ts" -v b="$(now_same_clock "$down_ts")" 'BEGIN{printf "%.2f", b-a}')
            if awk -v d="$held" -v h="$hold" 'BEGIN{exit !(d>=h-0.3 && d<h+180)}'; then
                hit=1
                tlog "按住 ${held}s 达成 → 开始找回"
                log "key_gate: 长按 ${held}s 达成"
            fi
        fi

        # 退路：getevent 一条事件都读不到时，用媒体音量是否在连续变化来近似长按
        if [ "$hit" != "1" ] && [ "$saw" = "0" ] && [ $((i % 2)) -eq 0 ]; then
            v1=$(music_vol)
            if [ -n "$v1" ] && [ -n "$v0" ] && [ "$v1" != "$v0" ]; then
                [ "$vstart" = "0" ] && vstart=$now && klog "音量 $v0 -> $v1（getevent 无事件，改判音量变化）"
                v0=$v1
                if [ "$vstart" != "0" ] && [ $((now - vstart)) -ge "$hold" ]; then
                    hit=1
                    tlog "音量持续变化 ${hold}s（getevent 读不到事件），按长按处理"
                    log "key_gate: 音量持续变化，按长按处理"
                fi
            fi
        fi

        [ "$hit" = "1" ] && break

        # 人已经离开目标应用就不再等。间隔拉长到 10 秒：fg_pkg 里的 dumpsys
        # 可能耗掉 1~3 秒，这段空窗会把按键事件读晚，正是之前「按住 3 秒被算成 1 秒」的帮凶。
        if [ $((now - lastchk)) -ge 10 ]; then
            lastchk=$now
            [ "$(fg_pkg)" != "$TARGET" ] && break
        fi
    done

    if [ "$hit" != "1" ] && [ "$saw" = "0" ]; then
        tlog "这一轮一条按键事件都没读到（getevent -c 1 无输出）"
    fi
    [ "$hit" = "1" ]
}

# ---------------------------------------------------------------- 包状态

# 包对 user 0 是否「看得见」。
# 不能用 pm path 判断：hide / disable-user 之后 pm path 照样有输出，
# 但桌面、应用列表、搜索里都已经没有了——那才是用户要的「删掉」。
#
# 但列表命令本身也可能失败（返回空），这时不能当成「包没了」，
# 否则 try_pm 会把每一次失败都误判成成功。所以先看列表是否像个正常列表。
pkg_visible() {
    local list n
    list=$(timeout 8 pm list packages -e --user 0 2>/dev/null | tr -d '\r')
    n=$(printf '%s\n' "$list" | grep -c '^package:')
    if [ "${n:-0}" -gt 20 ]; then
        printf '%s\n' "$list" | grep -qx "package:$PKG"
        return $?
    fi
    # 列表异常，退回最原始的存在性判断
    pm path "$PKG" >/dev/null 2>&1
}

# root 身份到底能不能调通 PMS？拿一个绝对不存在的包试：
#   正常  → "Failure [not installed for 0]"
#   通道坏 → "Failure calling service package: Failed transaction (…)"
# 这一条无损，但能一句话定位「是包特殊还是整条路都断」。
pms_probe() {
    local out
    out=$(timeout 8 pm uninstall --user 0 com.chen.guard.probe 2>&1)
    printf '%s' "$out" | tr '\n' ' ' | cut -c1-140
}

# 跑一条包管理命令，成功且包从用户视角消失才算通过。
# 每条都套 timeout：某些 ROM 上 pm 会卡在 binder 里几十秒，把界面拖死。
# 原始输出（含 exception）全量落到 uninstall.log，失败时才有东西可查。
try_pm() {
    local rc out
    out=$(timeout 8 "$@" 2>&1)
    rc=$?
    { printf '%% %s\nrc=%s\n%s\n\n' "$*" "$rc" "$out"; } >> "$UNLOG" 2>/dev/null
    # 卸载是异步的，PMS 落盘/广播要一点时间，立刻查会读旧状态
    sleep 1
    if [ "$rc" = "0" ] && ! pkg_visible; then
        log "pm: 成功 ← $*"
        return 0
    fi
    log "pm: 失败 rc=$rc ← $* $(printf '%s' "$out" | tr '\n' ' ' | cut -c1-120)"
    return 1
}

# ---------------------------------------------------------------- 装回来

install_payload() {
    local old rc
    [ -f "$APK" ] || { log "install: 找不到 $APK"; return 1; }

    # ColorOS 的安装校验有时会拦住 root/pm 的静默安装，先临时关掉，装完还原
    old=$(settings get global verifier_verify_adb_installs 2>/dev/null | tr -d '\r')
    if [ "$old" != "0" ]; then
        settings put global verifier_verify_adb_installs 0 2>/dev/null
    fi

    if [ -f "$MODDIR/split1.apk" ]; then
        set -- "$APK"
        for d in "$MODDIR"/split*.apk; do
            [ -f "$d" ] && set -- "$@" "$d"
        done
        pm install-multiple -r -d -g --user 0 "$@" >>"$LOG" 2>&1
        rc=$?
    else
        # 三级：原生 → 伪装成 shell 域（installd 只认 system_server / shell 域）→ cmd
        pm install -r -d -g --user 0 "$APK" >>"$LOG" 2>&1
        rc=$?
        if [ "$rc" != "0" ] || ! pkg_visible; then
            log "install: 直接 pm 失败(rc=$rc)，改用 shell 域重试"
            runcon u:r:shell:s0 pm install -r -d -g --user 0 "$APK" >>"$LOG" 2>&1
            rc=$?
        fi
        if [ "$rc" != "0" ] && ! pkg_visible; then
            cmd package install -r -d -g --user 0 "$APK" >>"$LOG" 2>&1
            rc=$?
        fi
    fi

    if [ -n "$old" ] && [ "$old" != "0" ]; then
        settings put global verifier_verify_adb_installs "$old" 2>/dev/null
    fi

    sleep 1
    if pkg_visible; then
        log "install: ok (rc=$rc)"
        return 0
    fi
    log "install: 失败 (rc=$rc)，详见上面 pm 输出"
    return 1
}

# 恢复卸载前备份的应用数据（激活状态、设置都在这）
restore_data() {
    local uid
    [ -d "$BAK" ] || return 0
    [ -d "/data/data/$PKG" ] || mkdir -p "/data/data/$PKG" 2>/dev/null
    uid=$(stat -c %u "/data/data/$PKG" 2>/dev/null)
    case "$uid" in ''|*[!0-9]*) uid="" ;; esac
    if [ -z "$uid" ]; then
        uid=$(dumpsys package "$PKG" 2>/dev/null | grep -m1 'userId=' | tr -dc '0-9')
    fi
    if [ -z "$uid" ]; then
        log "restore_data: 拿不到 uid，跳过（Chen 会像首次安装一样干净）"
        return 0
    fi
    cp -a "$BAK/." "/data/data/$PKG/" 2>>"$LOG"
    chown -R "$uid:$uid" "/data/data/$PKG" 2>/dev/null
    chmod 700 "/data/data/$PKG" 2>/dev/null
    restorecon -R "/data/data/$PKG" >/dev/null 2>&1
    log "restore_data: 已恢复应用数据 (uid=$uid)"
}

# am start 失败时退出码常常也是 0，只能看输出里有没有 "Starting:"
try_start() {
    local out
    out=$(timeout 10 "$@" 2>&1)
    [ -n "$out" ] && printf '%s\n' "$out" >> "$LOG"
    case "$out" in
        *Starting*) return 0 ;;
    esac
    return 1
}

launch_chen() {
    local i
    # 先按「包名 + LAUNCHER 意图」拉起：这条不依赖具体 Activity 类名，
    # 即使 MAIN 里的组件名写错也照样能开——组件名一错，am start 会直接
    # 失败（报 Failed transaction），表现就是「触发了但停在原界面」。
    if try_start am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p "$PKG"; then
        tlog "已跳转 Chen（LAUNCHER 意图）"
        return 0
    fi
    i=0
    while [ "$i" -lt 2 ]; do
        # 依次换入口：am --user / am（默认当前用户）/ cmd activity，某些 ROM 只认其中一种
        if try_start am start --user 0 -n "$MAIN"; then
            tlog "已跳转 Chen（am start --user 0 -n）"
            return 0
        fi
        if try_start am start -n "$MAIN"; then
            tlog "已跳转 Chen（am start -n）"
            return 0
        fi
        if try_start cmd activity start-activity --user 0 -n "$MAIN"; then
            tlog "已跳转 Chen（cmd activity）"
            return 0
        fi
        sleep 1
        i=$((i + 1))
    done
    # 退路：monkey（走的是另一条 activity 通道，am 被拦时常常还能用）
    if monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >>"$LOG" 2>&1; then
        tlog "已跳转 Chen（monkey）"
        return 0
    fi
    tlog "跳转失败：LAUNCHER 意图 / am -n / cmd / monkey 都没成"
    log "launch_chen: 全部入口都没成（MAIN=$MAIN）"
    return 1
}

restore() {
    local why="$1" mode
    tlog "触发：$why"
    log "restore: 触发（$why）"
    mode=$(cat "$MODDIR/lastmode" 2>/dev/null | tr -d '\r\n')
    if ! pkg_visible; then
        # 可能只是被 hide / disable-user 藏起来了，先放出来，省一次重装
        timeout 5 pm unhide --user 0 "$PKG" >/dev/null 2>&1
        timeout 5 pm enable --user 0 "$PKG" >/dev/null 2>&1
        if pkg_visible; then
            tlog "Chen 还在（$mode），已解除隐藏，数据未动"
            log "restore: 包还在（$mode），已解除隐藏，数据未动"
        else
            tlog "Chen 不在，开始静默安装"
            install_payload || { tlog "静默安装失败"; return 1; }
            restore_data
            tlog "已静默装回 Chen"
        fi
    else
        tlog "Chen 仍在，直接拉起"
    fi
    # 以前开过「隐藏桌面图标」的话，入口组件是禁用的，先放开。
    # 必须套 timeout：这两条被 binder 卡住的话，整个跳转就卡在这里，
    # 表现就是「按了没反应」。
    timeout 5 pm enable "$PKG" >/dev/null 2>&1
    timeout 5 pm enable "$MAIN" >/dev/null 2>&1
    launch_chen
    return 0
}

# ---------------------------------------------------------------- 卸载（备份数据）

do_uninstall() {
    local mode="" why="" diag
    : > "$UNLOG" 2>/dev/null
    diag="uid=$(id -u) ctx=$(cat /proc/self/attr/current 2>/dev/null) probe=$(pms_probe)"
    log "uninstall: 诊断 → $diag"

    rm -rf "$BAK" 2>/dev/null
    mkdir -p "$BAK" 2>/dev/null
    if [ -d "/data/data/$PKG" ]; then
        cp -a "/data/data/$PKG/." "$BAK/" 2>>"$UNLOG"
        log "uninstall: 已备份数据 $(du -sk "$BAK" 2>/dev/null | awk '{print $1}')KB"
    fi

    # 关键一步：先停掉 Chen 自己。
    # 在 Chen 还活着的时候直接 pm uninstall，PMS 常回
    # 「Failed transaction (EX_BAD_PARCELABLE)」——包正持有 PackageInstaller
    # 会话 / 正被 binder 引用时，deletePackage 会在中途抛出来。
    am force-stop "$PKG" >/dev/null 2>&1
    am force-stop "$MAIN" >/dev/null 2>&1
    sleep 2

    if pkg_visible; then
        # 为什么还要 runcon 一层：
        # 卸载最后一步由 installd 执行，而 installd 只认 system_server 的请求，
        # 不看 uid 0。所以 `pm uninstall` 以 root 身份调用会被 installd 顶回来，
        # PMS 内部抛异常 → 客户端只看到 Failed transaction。
        # adb 能卸载，是因为它以 shell 域调用；这里用 runcon 把域切成 shell，
        # 走的正是同一条被允许的路径。
        if   try_pm pm uninstall --user 0 "$PKG";                     then mode="uninstall"
        elif try_pm runcon u:r:shell:s0 pm uninstall --user 0 "$PKG";  then mode="uninstall-shell"
        elif try_pm pm hide --user 0 "$PKG";                          then mode="hide"
        elif try_pm pm disable-user --user 0 "$PKG";                  then mode="disable"
        fi
    fi

    # 没有哪条命令报成功、包却已经不见了 = 界面那边等不及弹了系统卸载框，
    # 用户点确定把包删了。这同样算成功，别写成 fail 让人白担心。
    if [ -z "$mode" ] && ! pkg_visible; then
        mode="external"
    fi

    if [ -n "$mode" ] && ! pkg_visible; then
        echo "$mode" > "$MODDIR/lastmode" 2>/dev/null
        printf 'RESULT=ok\nMODE=%s\nDIAG=%s\nAT=%s\n' "$mode" "$diag" "$(date '+%m-%d %H:%M:%S')" > "$MODDIR/uninstall.result" 2>/dev/null
        log "uninstall: ok（方式 $mode），Chen 已从桌面和应用列表消失，守护继续运行"
    else
        rm -f "$MODDIR/lastmode" 2>/dev/null
        # 从 uninstall.log 里挑最后一条带异常关键词的行，比 grep guard.log 准得多
        why=$(grep -aE 'Failure|Exception|Error|denied|not installed|Unknown|Failure \[' "$UNLOG" 2>/dev/null \
            | tail -n 1 | tr -d '\r' | cut -c1-140)
        [ -z "$why" ] && why="pm 全部非 0 且 Chen 仍可见"
        printf 'RESULT=fail\nWHY=%s\nDIAG=%s\nAT=%s\n' "$why" "$diag" "$(date '+%m-%d %H:%M:%S')" > "$MODDIR/uninstall.result" 2>/dev/null
        log "uninstall: 失败（$why）；Chen 仍可见，守护未改动"
    fi
    rm -f "$MODDIR/uninstall.req" 2>/dev/null
}

# ---------------------------------------------------------------- 主循环

run_loop() {
    local in_target cur entered
    trap '' HUP INT TERM QUIT
    escape_app_cgroup "$$" || log "run: [警告] 仍在 app cgroup，卸载 Chen 后可能被一起清掉"
    echo "$$" > "$PIDFILE" 2>/dev/null
    log "guard up (pid=$$)"
    tlog "守护启动（pid=$$）"
    # 启动自检：两条关键通道（输入设备 / 前台识别）当场写进日志，
    # 后面出问题就不用再猜是脚本没跑、还是读不到按键
    tlog "自检：输入节点 $(ls /dev/input/event* 2>/dev/null | wc -l | tr -dc '0-9') 个，声明音量键的 $(timeout 6 getevent -lp 2>/dev/null | grep -c 'KEY_VOLUMEUP') 个"

    in_target=0
    entered=0
    while :; do
        cfg

        # app 点了「现在隐藏」：先备份数据再卸载自己
        if [ -f "$MODDIR/uninstall.req" ]; then
            sleep 2
            log "收到卸载请求"
            do_uninstall
            in_target=0
            entered=0
            sleep 1
            continue
        fi

        if [ "$ENABLED" != "1" ] || [ -z "$TARGET" ]; then
            in_target=0
            entered=0
            sleep 3
            continue
        fi

        cur=$(fg_pkg)
        if [ -z "$cur" ]; then
            # 前台识别全挂时，用户会以为「按了没反应」，这里必须留证据
            if [ "$entered" != "fgfail" ]; then
                tlog "检测不到当前前台应用（dumpsys window / activity 全部失败）"
                entered=fgfail
            fi
            in_target=0
            sleep 3
            continue
        fi
        if [ "$cur" != "$TARGET" ]; then
            if [ "$entered" = "1" ]; then
                tlog "已离开 $TARGET（当前：${cur:-检测不到}）"
                entered=0
            fi
            in_target=0
            sleep 2
            continue
        fi

        if [ "$entered" != "1" ]; then
            tlog "已进入 $TARGET，等待触发（$TRIGGER，${HOLD}s）"
            entered=1
        fi

        if [ "$in_target" = "1" ]; then
            sleep 2
            continue
        fi

        case "$TRIGGER" in
            auto)
                # 打开触发应用后先等 WAIT 秒：太快就把 Chen 拉起来会打断正在用的应用
                tlog "auto: 已进入 $cur，等待 ${WAIT}s"
                log "auto: 已进入 $cur，等待 ${WAIT}s"
                sleep "$WAIT"
                if [ "$(fg_pkg)" = "$TARGET" ]; then
                    restore "auto(${WAIT}s): $cur"
                else
                    tlog "auto: 等待期间离开了 $TARGET，取消本次"
                    log "auto: 等待期间离开了 $TARGET，取消本次"
                fi
                ;;
            *)
                if key_gate "$TRIGGER" "$HOLD"; then
                    restore "hold($TRIGGER,${HOLD}s): $cur"
                fi
                ;;
        esac

        # 装回来了才算「已处理」，等用户离开这个应用；装失败则退避 20 秒再试，
        # 否则会每秒重试一次，日志刷爆、system_server 也被拖住
        if pkg_visible; then
            in_target=1
        else
            in_target=0
            sleep 20
        fi
    done
}

# ---------------------------------------------------------------- 命令

cmd_start() {
    if pid_alive; then
        echo "already running (pid=$(cat "$PIDFILE" 2>/dev/null))"
        return 0
    fi
    # 脱离调用者的会话/进程组：app 被杀、被卸载都带不走它
    if command -v setsid >/dev/null 2>&1; then
        setsid sh "$0" run </dev/null >/dev/null 2>&1 &
    else
        nohup sh "$0" run </dev/null >/dev/null 2>&1 &
    fi
    # 多等两轮：有的 ROM 上进程起来得慢，一次 sleep 1 会误判成启动失败
    local i=0
    while [ "$i" -lt 4 ]; do
        sleep 1
        if pid_alive; then
            echo "started (pid=$(cat "$PIDFILE" 2>/dev/null))"
            return 0
        fi
        i=$((i + 1))
    done
    echo "start failed"
    # 起不来时把最后几行日志带回去，界面直接显示原因
    tail -n 5 "$LOG" 2>/dev/null
    return 1
}

cmd_stop() {
    local p
    p=$(cat "$PIDFILE" 2>/dev/null | tr -dc '0-9')
    if [ -n "$p" ]; then
        kill -9 "$p" 2>/dev/null
        log "stop: killed $p"
    fi
    # 顺手收掉可能残留的 getevent
    pkill -f 'getevent -lt' 2>/dev/null
    rm -f "$PIDFILE" 2>/dev/null
    echo stopped
}

cmd_status() {
    cfg
    echo "VER=$GUARD_VER"
    echo "PID=$(cat "$PIDFILE" 2>/dev/null | tr -dc '0-9')"
    pid_alive && echo "RUNNING=1" || echo "RUNNING=0"
    echo "TARGET=$TARGET"
    echo "TRIGGER=$TRIGGER"
    echo "ENABLED=$ENABLED"
    echo "INSTALLED=$(pm path "$PKG" >/dev/null 2>&1 && echo 1 || echo 0)"
    echo "APK=$([ -f "$APK" ] && echo 1 || echo 0)"
    echo "BACKUP=$([ -d "$BAK" ] && echo 1 || echo 0)"
    # 按键通道自检：有多少个输入节点、其中几个声明了音量键
    echo "KEYDEV=$(ls /dev/input/event* 2>/dev/null | wc -l | tr -dc '0-9')"
    echo "KEYCAP=$(timeout 6 getevent -lp 2>/dev/null | grep -c 'KEY_VOLUMEUP')"
    echo "--- log ---"
    tail -n 8 "$LOG" 2>/dev/null
    echo "--- trigger ---"
    tail -n 8 "$TLOG" 2>/dev/null
    echo "--- key ---"
    tail -n 6 "$KEYLOG" 2>/dev/null
}

case "$1" in
    start) cmd_start ;;
    restart) cmd_stop; sleep 1; cmd_start ;;
    stop) cmd_stop ;;
    run) run_loop ;;
    status) cmd_status ;;
    uninstall) cfg; do_uninstall ;;
    once)
        cfg
        if pkg_visible; then
            # 已经看得见，就不用重装，只验证能不能拉起来
            echo "VISIBLE=1"
            pm enable "$PKG" >/dev/null 2>&1
            pm enable "$MAIN" >/dev/null 2>&1
            launch_chen >/dev/null 2>&1
            echo "LAUNCHED=$?"
        else
            echo "VISIBLE=0"
            restore "manual-test"
            pkg_visible && echo "INSTALLED=1" || echo "INSTALLED=0"
        fi
        tail -n 6 "$LOG" 2>/dev/null
        ;;
    *)
        echo "usage: guard.sh start|run|stop|status|once|uninstall"
        ;;
esac
