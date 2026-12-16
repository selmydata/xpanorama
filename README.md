# Xpanorama

An Android camera app inspired by the panoramic **65:24 XPan format** and the shooting experience of OPPO's XPan mode.

Xpanorama is a standalone application. It does not modify or replace the stock OPPO Camera app, and it does not include OPPO's or Hasselblad's proprietary camera software or image-processing pipeline.

> This project is a fork of [XPAN-MODE.](https://github.com/minhdat5122010-dev/XPAN-MODE.) by [minhdat5122010-dev](https://github.com/minhdat5122010-dev). See [Attribution](#attribution).

## Features

### Camera and composition

- **65:24 panoramic framing** with a crop taken from the captured image.
- **Two camera interface styles:**
  - **Hasselblad-inspired:** dark grey interface, filter indicator, and 0.6×, 1×, 2×, and 3× zoom controls.
  - **Minimal:** black interface with 14 mm, 23 mm, 65 mm, and 135 mm focal-length presets.
- Tap to focus and meter exposure.
- Swipe vertically along the left side of the viewfinder to adjust exposure compensation.
- Pinch to zoom.
- Shutter feedback animation.

### Camera and image options

- Camera discovery using Android's Camera2 API, including logical cameras and their advertised physical cameras where the device exposes them.
- Camera information in Settings, including focal length, 35 mm equivalent focal length, aperture, sensor information, megapixel count, OIS, and RAW capability where reported by the device.
- JPEG capture at the selected camera's available capture resolution.
- High-quality capture settings where supported by the camera.
- Optional DNG (RAW) and full-frame image saving, depending on device capabilities.
- JPEG output with EXIF metadata.

### Filters and review

- Built-in looks: Original, Natural, Portrait, Landscape, XPan Chrome, Golden Hour, and Mono.
- Built-in looks use in-app RGB channel curves; they do not depend on external `.cube` files or a Camera2 LUT interface.
- A dedicated image review screen with camera information.
- Save the framed image from the review screen.

Camera features and available lenses vary by device. Android manufacturers can restrict access to physical cameras and manual capture capabilities, so results are not guaranteed to be identical across phones.

## Requirements

- Android 10 (API 29) or later.
- A device with a rear or front camera supported by Android Camera2.
- JDK 17 for building.
- Android SDK 34 for the current project configuration.

## Download

Download the latest APK from the repository's [Releases](https://github.com/selmydata/xpanorama/releases).

For development builds, open the repository's [Actions](https://github.com/selmydata/xpanorama/actions) page and download the `xpanorama-nightly-signed-apk` artifact from a successful push run on the `nightly` branch. Nightly artifacts are signed using the configured release-keystore secrets so they can update an existing installation signed with the same certificate.

### Build locally with Android Studio

1. Open the repository root in Android Studio.
2. Allow Gradle to sync and install any required Android SDK components.
3. Build or run the `app` configuration.

The project uses Kotlin, Android Gradle Plugin 8.5.2, Gradle 8.7, and Java 17.

## Storage

Captured images are saved to:

```
Pictures/Xpan-Mode/
```

The exact output options depend on the selected capture settings and device support.

## Limitations

- The 65:24 composition is produced by cropping the captured image; it is not a native panoramic sensor readout.
- Digital zoom and crop reduce the amount of source image retained.
- Camera2 capabilities differ between manufacturers and models. Some devices hide physical camera IDs or prevent third-party apps from opening them directly.
- On Android 13 (API 33) and later, the live preview uses a GPU shader that follows the same channel-curve transform as exported photos. Android 10–12 use a ColorMatrix preview fallback, which is an approximation.
- RAW capture is only available when the camera and device expose a compatible RAW output.
- This app does not reproduce OPPO's proprietary computational photography or Hasselblad's proprietary colour science.

## Attribution and trademarks

Xpanorama is a community fork of [XPAN-MODE.](https://github.com/minhdat5122010-dev/XPAN-MODE.), originally created by [minhdat5122010-dev](https://github.com/minhdat5122010-dev). The upstream project and its original implementation remain credited to their author.

OPPO, Hasselblad, and related names are trademarks of their respective owners. They are referenced only to describe the photographic format and the inspiration for this independent project. Xpanorama is not affiliated with, endorsed by, or an official product of OPPO or Hasselblad.

For upstream changes and original project history, see the [upstream repository](https://github.com/minhdat5122010-dev/XPAN-MODE.).

## Project status

Xpanorama v1.0.0 is the first published release. The `nightly` branch is used for ongoing fixes and validation before changes are merged into `main`. Check the repository's Actions runs for build results and test APK artifacts.
