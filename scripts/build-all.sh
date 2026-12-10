#!/usr/bin/env sh
# Build Android APK (gradle 自动下载 opencode + rootfs + proot)
#
# 融合本地打包 + 通用构建, 本地沙盒/普通机器/CI 均可使用:
#   - 版本号可选:  sh build-all.sh [versionName] [versionCode]
#     (省略时用 app/build.gradle.kts 的默认值; 安装到已装 App 需更高版本号, 否则 VERSION_DOWNGRADE)
#   - aarch64/arm64 主机自动注入 aapt2 override (AGP 官方只有 x86_64 版 aapt2):
#     默认找 /usr/local/bin/aapt2, 可用环境变量 AAPT2_PATH 覆盖
#   - gradlew 有 exec 位则直接执行; 无 exec 位 (如 Android sdcard FUSE 挂载) 用 sh 解释执行
#   - 设 BUILD_OUTPUT=<路径> 时构建完成后把 APK 复制到该路径 (如 /workspace/app-debug.apk)
set -e

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)

# ---- 持久化构建环境 (避免容器重启后重下载 800M+ Gradle 缓存和 450M SDK) ----
# /workspace 会被手机媒体扫描器当相册 (映射 /sdcard/opencode)，缓存不能放那里；
# 统一放容器内 /root，首次若检测到 /workspace 残留缓存自动迁回。
PERSISTENT_ROOT="${PERSISTENT_ROOT:-/root}"
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$PERSISTENT_ROOT/.gradle}"
export ANDROID_HOME="${ANDROID_HOME:-$PERSISTENT_ROOT/android-sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
# 确保持久化目录存在
mkdir -p "$GRADLE_USER_HOME" "$ANDROID_HOME" 2>/dev/null || true
# 首次迁移：/workspace 残留缓存 (相册污染源) 自动迁到容器内
if [ -d "/workspace/.gradle/caches" ] && [ ! -d "$GRADLE_USER_HOME/caches" ]; then
    echo "    迁移 Gradle 缓存到容器内: $GRADLE_USER_HOME"
    cp -r "/workspace/.gradle"/* "$GRADLE_USER_HOME"/ 2>/dev/null || true
fi
if [ -d "/workspace/android-sdk/platforms" ] && [ ! -d "$ANDROID_HOME/platforms" ]; then
    echo "    迁移 Android SDK 到容器内: $ANDROID_HOME"
    cp -r /workspace/android-sdk/* "$ANDROID_HOME"/ 2>/dev/null || true
fi
# aarch64 aapt2 备份在项目目录内 (非缓存，随项目保留)；/usr/local/bin 是 tmpfs 重启丢失
PERSISTENT_AAPT2="$SCRIPT_DIR/../.local/env/aapt2-arm64/aapt2.real"
PERSISTENT_AAPT2_SHIM="$SCRIPT_DIR/../.local/env/aapt2-arm64/aapt2shim.so"
if [ ! -x "/usr/local/bin/aapt2" ] && [ -f "$PERSISTENT_AAPT2" ]; then
    mkdir -p /usr/local/bin /usr/local/lib 2>/dev/null
    cp "$PERSISTENT_AAPT2" /usr/local/bin/aapt2.real 2>/dev/null
    cp "$PERSISTENT_AAPT2_SHIM" /usr/local/lib/aapt2shim.so 2>/dev/null
    cat > /usr/local/bin/aapt2 <<'EOS_AAPT2'
#!/bin/sh
exec env LD_PRELOAD=/usr/local/lib/aapt2shim.so /usr/local/bin/aapt2.real "$@"
EOS_AAPT2
    # /workspace (sdcard) 挂载不带 exec 位, 复制后必须补上
    chmod +x /usr/local/bin/aapt2 /usr/local/bin/aapt2.real 2>/dev/null
    echo "    恢复 aapt2 aarch64: /usr/local/bin/aapt2"
fi
# JDK 持久化恢复：容器重启后 /usr 丢失，需重装（走本地 apkcache 秒装）
if ! command -v java >/dev/null 2>&1; then
    echo "    恢复 JDK (openjdk17)..."
    apk add --cache-dir "$PERSISTENT_ROOT/apkcache" openjdk17 >/dev/null 2>&1 || apk add --cache-dir "$PERSISTENT_ROOT/apkcache" openjdk17 2>&1 | tail -n 3
fi
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk}"

VERSION_NAME="${1:-}"
VERSION_CODE="${2:-}"
# 可选第3参数: 并存包后缀 (如 beta), 生成的 APK 包名带 .beta 后缀,
# 可与正式包同时安装在手机上; 端口自动改用 18889 避免冲突
APP_ID_SUFFIX="${3:-}"

APP_DIR="$SCRIPT_DIR/../android-app"
OUT_APK="$APP_DIR/app/build/outputs/apk/debug/app-debug.apk"

# 未显式传参时用 git 信息自动推导 (与 CI 同一算法: 同一 commit 得到同一版本号):
#   versionName = 最近 vX.Y.Z tag; 恰好在 tag 上 → X.Y.Z, 否则 → X.Y.Z-r<自该 tag 起提交数>
#   versionCode = 2210000 + 仓库总提交数 (单调递增;
#   2026-12 由 2200000 升到 2210000: 手打正式测试包 2200210/2200211 已装机,
#   按 2200000 自动推导的 CI 包会被判降级 (VERSION_DOWNGRADE), 抬基座硬盖过去;
#   2026-10 由 2100000 升到 2200000: 已装机"外来" 9.9.0 包 versionCode=2100099
#   (来源不明, 比本仓 2100093 高 6), 覆盖安装报 VERSION_DOWNGRADE, 升基座硬盖过去;
#   此前 2026-09 有过 2000000→2100000 (外来 0.9.9-r4 污染 20000xx 区间),
#   更早 1xxxxxx→2xxxxxx, 均为同类迁移)
# 注意: 只认严格 SemVer 的 vX.Y.Z 作版本基座 (4 段如 v0.9.4.1 等畸形 tag 不参与,
# 会回退到最近的合法 vX.Y.Z)。必须在 APP_DIR 里执行 git, 否则拿错仓库。
if [ -z "$VERSION_NAME" ]; then
    # HEAD 恰好就在某个 v 开头 tag 上: versionName = tag 名 (与 CI tag 构建一致,
    # 保证本地/CI 同一 commit 得到同一版本号)
    exact_tag=$(git -C "$APP_DIR" tag --points-at HEAD 2>/dev/null | grep -E '^v' | head -n1)
    if [ -n "$exact_tag" ]; then
        VERSION_NAME="${exact_tag#v}"
    else
        # 只认严格 SemVer 的 vX.Y.Z; 从所有合法 tag 中选 HEAD 可达且距离最近的一个
        # (4 段如 v0.9.4.1 等畸形 tag 不参与, 会自动落到最近的合法 vX.Y.Z)
        latest_tag=""
        best=999999
        for t in $(git -C "$APP_DIR" tag --list 'v[0-9]*' | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$'); do
            if git -C "$APP_DIR" merge-base --is-ancestor "$t" HEAD 2>/dev/null; then
                c=$(git -C "$APP_DIR" rev-list "$t"..HEAD --count)
                if [ "$c" -lt "$best" ]; then best="$c"; latest_tag="$t"; fi
            fi
        done
        if [ -n "$latest_tag" ]; then
            base="${latest_tag#v}"
            if [ "$(git -C "$APP_DIR" rev-parse HEAD)" = "$(git -C "$APP_DIR" rev-parse "$latest_tag")" ]; then
                VERSION_NAME="$base"
            else
                commit_cnt=$(git -C "$APP_DIR" rev-list "$latest_tag"..HEAD --count)
                VERSION_NAME="${base}-r${commit_cnt}"
            fi
        else
            VERSION_NAME="0.7.0"
        fi
    fi
fi

if [ -z "$VERSION_CODE" ]; then
    total_cnt=$(git -C "$APP_DIR" rev-list --count HEAD)
    VERSION_CODE=$((2210000 + total_cnt))
fi

echo "=== Build Android APK ==="
echo "    versionName=$VERSION_NAME versionCode=$VERSION_CODE"

cd "$APP_DIR"

# 可选版本参数
# 本地迭代复用 Gradle daemon: 冷启动配置阶段约 29s, 热 daemon 降到 ~5s;
# CI 单次构建用 --no-daemon, 避免虚拟机里残留后台进程
GRADLE_ARGS="assembleDebug"
if [ -n "${GITHUB_ACTIONS:-}" ]; then
    GRADLE_ARGS="$GRADLE_ARGS --no-daemon"
fi
if [ -n "$VERSION_NAME" ]; then
    GRADLE_ARGS="$GRADLE_ARGS -PversionName=$VERSION_NAME -PversionCode=$VERSION_CODE"
fi
if [ -n "$APP_ID_SUFFIX" ]; then
    echo "    并存包: com.opencode.android.$APP_ID_SUFFIX (端口 18889)"
    GRADLE_ARGS="$GRADLE_ARGS -PappIdSuffix=$APP_ID_SUFFIX -Pport=18889"
fi

# aarch64/arm64: 注入 aapt2 override (dash 的 export 不支持带点变量名, 用 env 注入)
AAPT2_OVERRIDE_ENV=""
case "$( uname -m )" in
    aarch64|arm64)
        aapt2_path="${AAPT2_PATH:-/usr/local/bin/aapt2}"
        if [ -x "$aapt2_path" ]; then
            AAPT2_OVERRIDE_ENV="ORG_GRADLE_PROJECT_android.aapt2FromMavenOverride=$aapt2_path"
            echo "    注入 aapt2 override: $aapt2_path"
        fi
        ;;
esac

run_gradle() {
    if [ -n "$AAPT2_OVERRIDE_ENV" ]; then
        env "$AAPT2_OVERRIDE_ENV" "$@"
    else
        "$@"
    fi
}

# musl JDK 修复: musl libc 的 remove() 不像 glibc 那样对目录回落 rmdir,
# OpenJDK 的 java.io.File.delete() 因此删不掉任何目录 → AGP(apkzlib) 清理
# /tmp/tempdir_* 失败 → :app:mergeDebugJavaResource 抛 "Failed to delete ..."。
# 探测到该缺陷时, 用 NIO 实现替换 gradle 缓存里 apkzlib 的 TemporaryFile 类。
# 正常 JDK (glibc/macOS/Windows) 探测通过, 直接跳过, 行为不变。
fix_apkzlib_for_musl_jdk() {
    command -v javac >/dev/null 2>&1 || return 0

    probe_dir=$(mktemp -d "${TMPDIR:-/tmp}/musl-probe.XXXXXX") || return 0
    trap 'rm -rf "$probe_dir"' EXIT INT TERM
    cat > "$probe_dir/Probe.java" <<'EOF'
import java.io.File;
public class Probe {
    public static void main(String[] a) throws Exception {
        File d = new File(a[0], "x");
        d.mkdirs();
        System.exit(d.delete() ? 0 : 1);
    }
}
EOF
    if ! javac -d "$probe_dir" "$probe_dir/Probe.java" 2>/dev/null \
            || java -cp "$probe_dir" Probe "$probe_dir" 2>/dev/null; then
        rm -rf "$probe_dir"; trap - EXIT INT TERM
        return 0   # JDK 可正常删目录, 无需修补
    fi
    rm -rf "$probe_dir"; trap - EXIT INT TERM
    echo "    检测到 musl JDK 缺陷 (File.delete 无法删除目录), 打 apkzlib 补丁..."

    gradle_home="${GRADLE_USER_HOME:-$HOME/.gradle}"
    jar_file=$(find "$gradle_home/caches/modules-2/files-2.1/com.android.tools.build/apkzlib" \
        -name 'apkzlib-*.jar' 2>/dev/null | head -n 1)
    [ -n "$jar_file" ] || { echo "⚠️  未找到缓存中的 apkzlib jar, 跳过补丁"; return 0; }

    # 幂等: 已打过补丁则跳过 (标记文件与 jar 同目录)
    if [ -f "$jar_file.musl-patched" ]; then
        echo "    apkzlib 补丁已存在: $jar_file"
        return 0
    fi

    classes="$probe_dir/classes"
    mkdir -p "$classes"
    if ! javac --release 11 -d "$classes" \
            "$SCRIPT_DIR/apkzlib-musl-patch/TemporaryFile.java"; then
        echo "⚠️  apkzlib 补丁编译失败, 构建可能因临时目录无法清理而失败"
        return 0
    fi
    jar --update --file "$jar_file" -C "$classes" \
        com/android/tools/build/apkzlib/bytestorage/TemporaryFile.class \
        && touch "$jar_file.musl-patched"

    # 清掉基于旧 jar 的字节码插桩缓存, 让 Gradle 用新 jar 重新生成
    find "$gradle_home/caches" -type f -name 'instrumented-apkzlib*.jar' 2>/dev/null |
        while IFS= read -r f; do rm -rf "$(dirname "$f")"; done
    echo "    apkzlib 已修补: $jar_file"

    # 清理之前失败构建遗留的空壳临时目录
    find "${TMPDIR:-/tmp}" -maxdepth 1 -name 'tempdir_*' -type d -exec rm -rf {} + 2>/dev/null || :
}

fix_apkzlib_for_musl_jdk

if [ -x ./gradlew ]; then
    echo "==> ./gradlew $GRADLE_ARGS"
    run_gradle ./gradlew $GRADLE_ARGS
elif [ -f ./gradlew ]; then
    echo "   gradlew 无执行权限 (sdcard/只读挂载), 改用 sh 解释执行"
    echo "==> sh ./gradlew $GRADLE_ARGS"
    run_gradle sh ./gradlew $GRADLE_ARGS
else
    echo "⚠️  gradlew not found, skipping APK build"
    exit 1
fi

if [ -f "$OUT_APK" ]; then
    echo "   APK: $OUT_APK"
    if [ -n "${BUILD_OUTPUT:-}" ]; then
        cp "$OUT_APK" "$BUILD_OUTPUT"
        echo "   copied to: $BUILD_OUTPUT"
    fi
    md5sum "$OUT_APK"
fi
echo ""
echo "✅  Build complete!"