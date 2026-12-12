package com.x9s.x10port;

import java.io.File;
import java.io.FileWriter;

/**
 * 写日志到相机 App 自己有写权限的外部私有目录（该文件由运行在相机进程里的 hook 写出，
 * adb shell 也能直接读），走 /sdcard/Android/data/com.oplus.camera/files/x10port.log。
 */
public final class HookLog {

    private static final String[] PATHS = new String[] {
            "/sdcard/Android/data/com.oplus.camera/files/x10port.log",
            "/data/local/tmp/x10port.log",
    };

    private HookLog() {
    }

    public static synchronized void log(String msg) {
        for (String path : PATHS) {
            try {
                File f = new File(path);
                File parent = f.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                FileWriter w = new FileWriter(f, true);
                try {
                    w.write(String.valueOf(System.currentTimeMillis()) + " " + msg + "\n");
                } finally {
                    w.close();
                }
                return;
            } catch (Throwable ignored) {
            }
        }
    }
}
