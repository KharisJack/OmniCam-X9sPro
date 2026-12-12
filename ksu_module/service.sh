#!/system/bin/sh
# 1) 保险：检查 init 命名空间里所有目标是否都已挂上，缺则补挂
# 2) 后台部署 POP 端资源到相机 App 数据目录
MODDIR=${0%/*}
CAM=/odm/etc/camera
LOG="$MODDIR/boot.log"

missing=0
for t in \
    "$CAM/basictone" \
    "$CAM/meishe_lut" \
    "$CAM/apk_resources" \
    "$CAM/config/oplus_camera_config" \
    "$CAM/config/oplus_camera_algo_switch_config" \
    "$CAM/config/oplus_camera_preview_decision_config.json" \
    "$CAM/config/camera_unit_config" \
    "$CAM/config/camera_unit_feature_config.protobuf" \
    "/product/framework/com.oplus.camera.unit.sdk.jar" \
    "/product/framework/com.oplus.camera.unit.sdk.adapter.jar" \
    "/product/lib64/libCombineLut.so" \
    "/odm/lib64/libBasicTonePhoto.so" \
    "/odm/lib64/libmsnativefilter.so"
do
    grep -q " $t " /proc/1/mountinfo || missing=1
done

if [ $missing -eq 0 ]; then
    echo "=== service: 目标已全部挂载 ===" >> "$LOG" 2>/dev/null
else
    echo "=== service: 检测到缺失，补挂 ===" >> "$LOG" 2>/dev/null
    if command -v nsenter >/dev/null 2>&1; then
        X9CR_NS=1 nsenter -t 1 -m -- "$MODDIR/post-fs-data.sh" >> "$LOG" 2>&1
    else
        "$MODDIR/post-fs-data.sh" >> "$LOG" 2>&1
    fi
fi

# POP 资源部署：等系统启动完成 + 用户解锁后执行
(
    i=0
    while [ "$(getprop sys.boot_completed)" != "1" ] && [ $i -lt 150 ]; do
        sleep 2
        i=$((i + 1))
    done
    sleep 5
    sh "$MODDIR/pop_port.sh"
    [ -x /data/adb/x10dyn/aicomp_std.sh ] && sh /data/adb/x10dyn/aicomp_std.sh apply >> "$LOG" 2>&1
) &

exit 0
