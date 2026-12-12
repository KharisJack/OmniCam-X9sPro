#!/system/bin/sh
# 卸载模块时解除绑定（延时卸载，等下个界面刷新即恢复原厂）
CAM=/odm/etc/camera
for p in "$CAM/config/camera_unit_feature_config.protobuf" \
         "$CAM/config/camera_unit_config" \
         "$CAM/apk_resources" \
         "$CAM/meishe_lut" \
         "$CAM/basictone"; do
    umount -l "$p" 2>/dev/null && echo "umounted $p"
done
exit 0
