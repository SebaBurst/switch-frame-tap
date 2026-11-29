# Android TV Lite development

Experimental Android-only viewer changes. The console sysmodule and original
upstream repository are not modified.

- Lite HD uses a 1920 x 1080 SurfaceView buffer with a GPU spatial sharpening
  pass. This is not native 1080p capture or AMD FSR. The Android compositor
  scales the result to the display. Source aspect ratio is retained by the view.
- Settings > Display: Lite HD and sharpness (0–60). Turn Lite HD off to use the
  original decoder-to-surface path. Runtime EGL failures revert to that path.
- TCP recovery: keepalive, 30-second no-byte watchdog, last-known IP, keyframe
  request on reconnect, and bounded retry backoff.

## Device validation
1. Connect a Switch Lite on the same network; begin with 720p/60 where supported.
2. Compare original and Lite HD, sharpness 0, 25 and 45.
3. Check orientation, aspect ratio, color, sound and controller input.
4. Suspend/resume the viewer and toggle Lite HD repeatedly.
5. Interrupt Wi-Fi briefly, then restore it; test a longer interruption too.
6. Check screenshots, MP4 recording (original encoded stream), and stats.
7. Check 1080p and 4K TVs; record actual FPS and latency before claiming gains.

Host tests and APK build are not substitutes for physical TV validation.

## Color reference
Use saturation 100, contrast 100, gamma 100 and warmth 0 as the neutral baseline. Compare the same scene on the Lite and TV, with TV game mode and dynamic color/contrast disabled. Adjust midtones and warmth in small steps. These are subjective tuning controls, not measured Switch Lite panel calibration. Test with FSR on and off. Reset color tuning restores the baseline without changing the scaler.
