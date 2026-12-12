package com.x9s.x10port;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

/**
 * Zero-Root IPC configuration provider for OmniCam X9s Pro.
 * Target apps (com.oplus.camera, com.coloros.gallery3d) read all toggles, sliders,
 * and filter order directly via ContentResolver.call("get_all") without requiring su.
 */
public class ConfigProvider extends ContentProvider {

    public static final String AUTHORITY = "com.x9s.x10port.config";
    public static final Uri URI = Uri.parse("content://" + AUTHORITY);
    public static final String PREFS = "x10port_ui_prefs";
    public static final String METHOD_GET_ALL = "get_all";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (!METHOD_GET_ALL.equals(method)) {
            return null;
        }
        Context ctx = getContext();
        if (ctx == null) {
            return null;
        }
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        Bundle out = new Bundle();
        out.putBoolean("pop_pld", sp.getBoolean("pop_pld", true));
        out.putBoolean("gr", sp.getBoolean("gr", true));
        out.putBoolean("realme_flt", sp.getBoolean("realme_flt", true));
        out.putBoolean("x10_flt", sp.getBoolean("x10_flt", true));
        out.putBoolean("aicomp", sp.getBoolean("aicomp", true));
        out.putBoolean("front_zoom", sp.getBoolean("front_zoom", true));
        out.putFloat("front_zoom_max", sp.getFloat("front_zoom_max", 4.0f));
        out.putBoolean("palette", sp.getBoolean("palette", true));
        out.putBoolean("cam_hdr_on", sp.getFloat("cam_hdr_on", 1.0f) > 0.5f);
        out.putFloat("cam_hdr_val", sp.getFloat("cam_hdr_val", 1.5f));
        out.putBoolean("gal_hdr_on", sp.getFloat("gal_hdr_on", 1.0f) > 0.5f);
        out.putFloat("gal_hdr_val", sp.getFloat("gal_hdr_val", 1.6f));
        out.putBoolean("editor_jump_fix", sp.getBoolean("editor_jump_fix", true));
        out.putString("filter_order", sp.getString("filter_order", ""));
        // v2.1 OmniCam-Opus Camera hooks
        out.putBoolean("opus_pro_peaking_af", sp.getBoolean("opus_pro_peaking_af", true));
        out.putBoolean("opus_seamless_guard", sp.getBoolean("opus_seamless_guard", true));
        out.putBoolean("opus_mode_state_split", sp.getBoolean("opus_mode_state_split", true));
        out.putBoolean("opus_video_wm_guard", sp.getBoolean("opus_video_wm_guard", true));
        out.putString("opus_quick_launch_mode", sp.getString("opus_quick_launch_mode", "stock"));
        out.putString("opus_model_spoof", sp.getString("opus_model_spoof", ""));
        out.putString("opus_shutter_sound", sp.getString("opus_shutter_sound", "stock"));
        // v2.1 OmniCam-Opus Gallery hooks
        out.putBoolean("opus_gal_wm_unlock", sp.getBoolean("opus_gal_wm_unlock", true));
        out.putBoolean("opus_gal_olive_limit", sp.getBoolean("opus_gal_olive_limit", true));
        out.putBoolean("opus_gal_sort_size", sp.getBoolean("opus_gal_sort_size", true));
        out.putBoolean("opus_gal_palette", sp.getBoolean("opus_gal_palette", true));
        // v3.0 Vibe mode + additional Opus/Muse hooks
        out.putBoolean("vibe_mode", sp.getBoolean("vibe_mode", true));
        out.putBoolean("opus_pro_params_split", sp.getBoolean("opus_pro_params_split", true));
        out.putBoolean("opus_video_filter_4k60", sp.getBoolean("opus_video_filter_4k60", true));
        out.putBoolean("opus_high_pixel_filters", sp.getBoolean("opus_high_pixel_filters", true));
        out.putBoolean("opus_xpan_live_photo", sp.getBoolean("opus_xpan_live_photo", true));
        out.putBoolean("opus_quick_ruler", sp.getBoolean("opus_quick_ruler", true));
        out.putBoolean("opus_legacy_filter_panel", sp.getBoolean("opus_legacy_filter_panel", true));
        return out;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
