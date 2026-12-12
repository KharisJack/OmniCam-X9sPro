# Changelog

## v4.0 (2026-12-13) — Real `suqi8/coui 2.1.0` Compose + 25MP Verified + Muse Color Science + Vibe Mode
### Added
- **Real `suqi8/coui` Jetpack Compose Companion App** (`E:\cos17_extract\omnicam_coui_gradle\`):
  - Built with Gradle 8.11.1 + OpenJDK 17 + Kotlin 2.4.10 + `io.github.suqi8.coui.kmp:coui-ui:2.1.0` / `coui-preference:2.1.0` / `coui-icons:2.1.0`.
  - Follows ColorOS 17 + OmniCam-Muse secondary-page navigation (`影调/GR/POP 模式`、`滤镜与 Muse 色彩科学`、`HDR 显示与编辑均衡`、`大师、视频与交互`、`相册增强`、`模块状态与操作`), adaptive Light & Dark modes, `DayNight` no-title theme, ZERO placeholder switches.
  - Verified DEX contains zero bundled `libxposed` classes; `META-INF/xposed/module.prop` strictly intact.
- **25MP Normal-Mode Unlock (Empirically Verified)**:
  - Decrypted X9s Pro `oplus_camera_preview_decision_config.json` with device `libOplusSecurity.so` key (`o!p@l$u%S^C&A*M(` at `0x7fb`), relaxed all 3 real 25MP nodes (`W1X`/`UW`/`T2P8X`), re-encrypted via `enc_host.py`.
  - Live indoor night capture `IMG20261212233111.jpg` verified at **`5780 × 4352 = 25.15 MP` (11.69 MB)**.
  - Verified X9s Pro `ALGO_HR_HQ_200M` has no `isBigFaceScene` gate and `audio_policy_volumes.xml` already uses `DEFAULT_SYSTEM_VOLUME_CURVE`.
- **Muse Master Color Science (7 × 32³ Meishe LUTs)**:
  - Baked & deployed `muse_hncs`, `muse_leica_m9`, `muse_lumix_neo`, `muse_canon_r5`, `muse_agx_film`, `muse_kodak_portra`, `muse_cinestill_50d` (98,480 bytes each) into `/odm/etc/camera/meishe_lut/` and injected across all 6 filter groups with Chinese labels.
- **Vibe (`影调`) Mode (`VibeHooks.java`)**:
  - Identified real mode name `"vibe"` (`gm.u3`), patched `camera_unit_config` (`vibe_mode -> 8001` + 5 camera types), delegated `VibeMode` to `PhotoMode`, added `AlgoSwitchConfig` fallback `vibemode@0 -> common`.

### Fixed
- Removed obsolete `x10port_palette_off` marker & disabled `paletteOff` override in `MainEntry.java` to preserve ColorOS 17 OTA native Color Palette.
