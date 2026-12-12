#!/system/bin/sh
# 把 POP 端私有资源部署进相机 App 的数据目录（相机崩溃/清数据后自动补齐）
# 目标：/data/user/0/com.oplus.camera/files/pop_port/{setting_Retro,pld_watermark,apk_resources}
MODDIR=${0%/*}
PAYLOAD="$MODDIR/payload"
APP=/data/user/0/com.oplus.camera
PP="$APP/files/pop_port"
LOG="$MODDIR/boot.log"

log() { echo "[pop_port] $*" >> "$LOG" 2>/dev/null; }

[ -d "$PAYLOAD" ] || { log "FATAL: payload 缺失"; exit 1; }

# 等 CE 存储就绪（App 目录可访问）
i=0
while [ ! -d "$APP/files" ] && [ $i -lt 60 ]; do
    sleep 2
    i=$((i + 1))
done
[ -d "$APP/files" ] || { log "FATAL: $APP/files 不可访问（可能尚未解锁）"; exit 1; }

# payload 指纹：内容变了才重新部署
H=$(find "$PAYLOAD/setting_Retro" "$PAYLOAD/pld_watermark" "$PAYLOAD/apk_resources" -type f 2>/dev/null \
    | sort | while read -r f; do md5sum "$f"; done | md5sum | cut -c1-16)
log "payload 指纹 $H"

if [ -f "$PP/.x9cr_ver" ] && [ "$(cat "$PP/.x9cr_ver" 2>/dev/null)" = "$H" ] \
   && [ -d "$PP/apk_resources/json" ] && [ -d "$PP/pld_watermark/pld" ] && [ -d "$PP/setting_Retro" ]; then
    log "已是最新，跳过"
    exit 0
fi

mkdir -p "$PP" || { log "FATAL: 无法创建 $PP"; exit 1; }

for d in setting_Retro pld_watermark apk_resources; do
    rm -rf "$PP/$d"
    if cp -a "$PAYLOAD/$d" "$PP/" 2>>"$LOG"; then
        log "OK  $d ($(find "$PP/$d" -type f | wc -l) 个文件)"
    else
        log "FAIL $d"
    fi
done

U=$(stat -c %u "$APP" 2>/dev/null)
[ -n "$U" ] || U=10196
chown -R "$U:$U" "$PP" 2>/dev/null
restorecon -R "$PP" 2>/dev/null || chcon -R u:object_r:app_data_file:s0 "$PP" 2>/dev/null
echo "$H" > "$PP/.x9cr_ver"
chown "$U:$U" "$PP/.x9cr_ver" 2>/dev/null
log "部署完成（owner=$U）"
