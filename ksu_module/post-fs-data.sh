#!/system/bin/sh
# 相机 Retro/CCD/Reno17 POP 参数固化 —— 开机 post-fs-data 阶段 bind mount
MODDIR=${0%/*}
CAM=/odm/etc/camera
PAYLOAD="$MODDIR/payload"
LOG="$MODDIR/boot.log"

# 确保在 init 的 mount 命名空间里执行（否则挂载不会全局生效）
if [ "$X9CR_NS" != "1" ] && [ -r /proc/1/ns/mnt ] && command -v nsenter >/dev/null 2>&1; then
    if [ "$(readlink /proc/self/ns/mnt)" != "$(readlink /proc/1/ns/mnt)" ]; then
        X9CR_NS=1 exec nsenter -t 1 -m -- "$0" "$@"
    fi
fi

: > "$LOG"
exec >> "$LOG" 2>&1
echo "=== $(date) boot mount start (Reno17 POP) ==="

# 等待 /odm 与 /product 就绪
i=0
while { [ ! -d "$CAM/config" ] || [ ! -d /product/framework ]; } && [ $i -lt 100 ]; do
    sleep 0.05
    i=$((i + 1))
done
[ -d "$CAM" ] || { echo "FATAL: $CAM 不存在"; exit 1; }

bind_with_ctx() {
    src="$1"; dst="$2"; ctx="$3"
    if [ ! -e "$src" ]; then echo "MISS src: $src"; return 1; fi
    if [ ! -e "$dst" ]; then echo "MISS dst: $dst"; return 1; fi
    if [ -f "$src" ]; then
        chmod 644 "$src" 2>/dev/null
    fi
    chcon "$ctx" "$src" 2>/dev/null
    while grep -q " $dst " /proc/self/mounts; do
        umount -l "$dst" || break
    done
    if mount --bind "$src" "$dst"; then
        echo "OK   $dst"
    else
        echo "FAIL $dst"
        return 1
    fi
}

# 1) /odm/etc/camera 资源目录
for d in basictone meishe_lut apk_resources; do
    chcon -R u:object_r:vendor_configs_file:s0 "$PAYLOAD/$d" 2>/dev/null
    bind_with_ctx "$PAYLOAD/$d" "$CAM/$d" "u:object_r:vendor_configs_file:s0"
done

# 2) /odm/etc/camera/config 配置文件
for f in \
    oplus_camera_config \
    oplus_camera_algo_switch_config \
    oplus_camera_preview_decision_config.json \
    camera_unit_config \
    camera_unit_feature_config.protobuf
do
    bind_with_ctx "$PAYLOAD/config/$f" "$CAM/config/$f" "u:object_r:vendor_configs_file:s0"
done

# 3) Reno17 SDK jars + oat
SDK="$PAYLOAD/sdk"
for rel in \
    com.oplus.camera.unit.sdk.jar \
    com.oplus.camera.unit.sdk.adapter.jar \
    oat/arm64/com.oplus.camera.unit.sdk.odex \
    oat/arm64/com.oplus.camera.unit.sdk.vdex \
    oat/arm64/com.oplus.camera.unit.sdk.adapter.odex \
    oat/arm64/com.oplus.camera.unit.sdk.adapter.vdex
do
    bind_with_ctx "$SDK/$rel" "/product/framework/$rel" "u:object_r:system_file:s0"
done

# 4) Reno17 libCombineLut.so 与 libBasicTonePhoto.so 与 libmsnativefilter.so
bind_with_ctx "$SDK/libCombineLut.so" "/product/lib64/libCombineLut.so" "u:object_r:system_file:s0"
if [ -f /my_product/lib64/libCombineLut.so ]; then
    bind_with_ctx "$SDK/libCombineLut.so" "/my_product/lib64/libCombineLut.so" "u:object_r:system_file:s0"
fi
bind_with_ctx "$SDK/libBasicTonePhoto.so" "/odm/lib64/libBasicTonePhoto.so" "u:object_r:same_process_hal_file:s0"
bind_with_ctx "$SDK/libmsnativefilter.so" "/odm/lib64/libmsnativefilter.so" "u:object_r:same_process_hal_file:s0"

echo "=== 挂载结果 ==="
grep -E " ($CAM|/odm/lib64/libBasicTonePhoto|/odm/lib64/libmsnativefilter|/product/framework/com\.oplus\.camera\.unit|/product/lib64/libCombineLut|/my_product/lib64/libCombineLut)" /proc/mounts | wc -l | sed 's/^/effective mounts: /'
echo "=== done ==="
