# Faaya pro camera extensions

This fork is based on upstream Kamera 1.2 plus upstream's fix for the
`kotlinx-coroutines-test` runtime dependency leak. Pro camera APIs and motion
tracking live in `cameraK`, including Android, iOS and desktop implementations.
Faayaverse consumes the fork through a local composite build and supplies the
photo controls and live tilt UI. Native sensor processing remains in this library.

## Manual controls

After the camera is Ready, collect `controller.proCameraState`. Its capabilities
describe the currently bound lens. Re-query after a lens change. An unavailable
range means that control is unsupported; fixed-focus cameras reject manual focus.
The state reports successfully configured values, not measured sensor results.

```kotlin
val capabilities = controller.proCameraState.value.capabilities
if (capabilities.supportsManualExposure) {
    controller.setFlashMode(FlashMode.OFF)
    controller.applyProCameraSettings(
        ProCameraSettings(
            manualExposure = ManualExposure(iso = 100, exposureTimeNs = 10_000_000),
            focusPosition = 0.5f,
        ),
    )
}

// Restore autofocus / auto exposure and request +1 EV.
controller.applyProCameraSettings(ProCameraSettings(exposureCompensationEv = 1f))

// Fully automatic again.
controller.applyProCameraSettings(ProCameraSettings())
```

The values in the example must fit the selected lens's ranges. Check
`supportsManualFocus` before setting focusPosition. ISO and shutter are applied
together; partially automatic ISO/shutter modes are not provided. Focus position
is normalized: 0 infinity, 1 the nearest supported position, not a distance in metres.
EV is in stops and works only in auto exposure. Android quantizes EV to the
hardware step and returns the quantized settings. Manual exposure requires flash
OFF. Torch is a separate control and still requires device validation.

How each setting reaches the camera:

| Setting | Android (Camera2 interop) | iOS (AVFoundation) |
| --- | --- | --- |
| `manualExposure` | `CONTROL_AE_MODE` off, `SENSOR_SENSITIVITY`, `SENSOR_EXPOSURE_TIME` | `setExposureModeCustomWithDuration(duration, ISO)` |
| `exposureCompensationEv` | `CONTROL_AE_EXPOSURE_COMPENSATION` in hardware steps | `setExposureTargetBias` |
| `focusPosition` | `CONTROL_AF_MODE` off, `LENS_FOCUS_DISTANCE` = position × `LENS_INFO_MINIMUM_FOCUS_DISTANCE` | `setFocusModeLockedWithLensPosition(1 - position)` |

On Android both focus values are in diopters (1/metres), so the position is linear
in diopters and converts to a distance of 1 / (position × minimum focus distance)
metres; 0 is infinity. The distance is only as accurate as the lens's
`LENS_INFO_FOCUS_DISTANCE_CALIBRATION`: APPROXIMATE and CALIBRATED lenses report
real diopters, UNCALIBRATED lenses arbitrary units. Apple documents `lensPosition`
as not corresponding to a physical distance, so iOS positions have no distance.

### Current exposure

`currentExposure()` returns the ISO and shutter time the sensor is using now: what
auto exposure chose while it runs, the manual values otherwise. Faayaverse uses it
to start a manual ISO or shutter from auto's values, so leaving auto keeps the
picture's brightness.

- Android reads `SENSOR_SENSITIVITY` and `SENSOR_EXPOSURE_TIME` from each preview
  frame's capture result, through a session capture callback on the Preview use
  case. The value resets when a camera binds and is null until its first frame.
- iOS reads the capture device's `ISO` and `exposureDuration` when called. iOS
  reports an invalid duration before the first frame, which becomes null.
- Desktop returns null. Missing, zero or NaN readings are null on every platform.

Values are as the platform reports them. Android's `SENSOR_SENSITIVITY` excludes
`CONTROL_POST_RAW_SENSITIVITY_BOOST`, which auto exposure may raise in dim light
once the sensor is at its top ISO. Manual exposure does not apply that boost, so
the same ISO and shutter set by hand can look darker: about one stop indoors at
ISO 6400 on a OnePlus CPH2467. Some devices may also report an ISO outside
`isoRange`; clamp before applying.

`applyProCameraSettings` suspends until the native control completion arrives.
Android budgets five seconds plus the larger of the requested and pending shutter
durations multiplied by the camera pipeline depth plus one (depth clamped to 1–8).
This also allows a reset to auto to drain a previous long exposure. iOS budgets
five seconds plus the requested shutter duration. The API validates values and
throws for unavailable controls, invalid values or native failures. On a native failure `errorMessage` is set;
reapply valid settings before capturing. Control changes are serialized. Avoid
changing lenses, flash or settings during capture/control updates; lens switches
are also blocked while recording. Pro settings reset on a new lens. Android
restores settings when the same lens rebinds for rotation/analyzers/video.

Android uses Camera2 interop with CameraX 1.5.1. When pro controls are first used
with SPEED quality, capture switches from ZSL to minimize-latency mode so buffered
frames from before the setting change are not selected. iOS uses AVFoundation
custom exposure/focus and forces SPEED photo prioritization for manual exposure,
as required by Apple's photo pipeline to honor ISO and shutter values. Desktop
accepts automatic defaults and rejects unsupported manual controls.

## Motion and angle measurement

```kotlin
controller.startMotionTracking(intervalMs = 50) // main thread; opt-in
controller.motionState.collect { state ->
    val angle = state.attitude
    // angle?.rollDegrees, pitchDegrees, tiltFromHorizontalDegrees
    // angle?.referenceDeviationDegrees, rotationRateDegreesPerSecond
}

controller.calibrateMotion() // current gravity direction is reference; false if stale/unavailable
controller.clearMotionCalibration()
controller.stopMotionTracking()
```

Use a separate coroutine to collect the flow. The StateHolder also exposes
`proCameraState`, `motionState` and forwarding control methods.

- Android uses a fused game rotation vector (rotation vector fallback) and a
  gyroscope. iOS uses Core Motion device motion. No raw gyro integration/drift
  accumulation is performed in the library. Devices lacking the required sensors,
  including the iOS simulator and desktop, report UNAVAILABLE.
- Angles use the device's fixed portrait axes: x right, y top, z out of the screen.
  They do not rotate with the UI or change sign with front-camera mirroring.
- Roll is zero upright and null within about 3 degrees of flat, where gravity
  cannot reliably determine roll. This avoids noisy roll readings near horizontal.
  Pitch is -90 degrees screen-up/flat, zero upright, +90 screen-down/flat.
  Tilt from horizontal is zero flat and 90 upright.
- Calibration compares gravity directions. It measures pitch/roll deviation,
  not yaw, compass heading, or the angle to an arbitrary fabric plane. A known
  reference pose is needed for a non-horizontal subject. It does not deskew pixels.
- Rates are requested at 20–200 ms intervals (default 50 ms), not guaranteed by
  the OS. Sensor accuracy depends on hardware and movement; displayed decimal
  places are not an accuracy guarantee.
- Tracking automatically suspends in the background and resumes while requested.
  stopSession/cleanup stop it. Start/stop on the main thread. Calibration survives
  a temporary pause; clear it explicitly when changing the reference surface.
- Add `NSMotionUsageDescription` to the host iOS Info.plist; the sample includes it.

Successful file capture returns optional `motionAtCaptureRequest`, containing the
sensor sample and its age. Disabled, unavailable, stopped or older-than-250-ms
readings produce null. This is an in-memory result, not an EXIF tag. It is sampled
at the capture request, **not synchronized to the shutter exposure**; exact
exposure-timestamp synchronization requires a further native capture-metadata API.

## Sample and verification

The sample Settings panel contains capability-aware ISO/shutter/focus/EV inputs,
Apply/Auto buttons, motion Start/Stop and calibration. A live motion readout remains
on the preview after closing Settings. Camera Type choices use enumerated hardware.

Automated tests cover EV quantization, lens limits, manual/auto conflicts, missing
hardware, gravity normalization, known angle poses, calibration, stale/out-of-order
samples and stopped-sensor metadata. Native controls still require real-device QA:

1. Capture before/after changing ISO/shutter and compare EXIF values and brightness.
2. Test focus at infinity/near and restore auto; fixed-focus lens rejects manual.
3. Change EV and verify quantization/brightness; manual exposure rejects nonzero EV.
4. Switch front/back/auxiliary lenses and verify capabilities and auto reset.
5. Rotate, add/remove analyzers and start/stop video; check restored Android controls.
6. Verify portrait, landscape and flat motion signs; calibrate and pause/resume.
7. Capture with tracking disabled/enabled and check snapshot presence and age.

### Initial standalone validation (2026-09-28)

Checked in the primary `Faaya/Kamera` checkout on `faaya/feature/pro-camera`:

- `:cameraK:desktopTest`: 61 tests passed, including 8 new pro/motion tests.
- `:cameraK:compileDebugKotlinAndroid`: passed.
- `:cameraK:compileKotlinIosSimulatorArm64`: passed.
- `:Sample:compileDebugKotlinAndroid`: passed.
- `:Sample:compileKotlinIosSimulatorArm64`: passed.
- `spotlessCheck` and `git diff --check`: passed.

Used installed Gradle 8.14.3 and Android SDK 36; the repository's Gradle 8.11.1
wrapper download timed out. iOS compilation is for the simulator target; no
physical-device run, photo metadata comparison or sensor accuracy measurement
has been performed yet. Compile/test success does not replace the device checks
listed above.

### Faayaverse toolchain alignment

For app integration, the fork now uses Gradle 9.0.0, Kotlin 2.4.0, Compose 1.11.1
and coroutines 1.11.0. iOS targets are ARM64 device and ARM64 simulator; Compose
1.11.1 does not resolve Intel simulator artifacts. JVM lambda classes match the
host app's D8 policy. Android DOCUMENTS captures skip MediaStore scanning because
the app owns and moves these private files.

Prepared unpublished coordinates are `io.faaya.kamera:camerak:1.2.0-faaya.1` and
`io.faaya.kamera:analyzer_plugin:1.2.0-faaya.1`. Faayaverse substitutes both with
projects from this checkout and pins the fork revision in CI. No Maven release
has been published. The initial standalone checks above predate this alignment;
app build results and physical-device checks are recorded in Faayaverse's
`docs/pro-camera-integration.md`.

References: [Camera2CameraControl](https://developer.android.com/reference/androidx/camera/camera2/interop/Camera2CameraControl),
[AVFoundation custom exposure](https://developer.apple.com/documentation/avfoundation/avcapturedevice/setexposuremodecustom(duration:iso:completionhandler:)),
[Android motion sensors](https://developer.android.com/develop/sensors-and-location/sensors/sensors_motion),
[Core Motion](https://developer.apple.com/documentation/coremotion/cmmotionmanager).

### Android device feedback follow-up

- Control timeout budgets account for the Camera2 request pipeline and previous
  long exposures, including an auto reset after a request timeout.
- Android zoom respects the bound camera's reported minimum and maximum ratios,
  including ratios below 1 when the logical camera exposes them. Auxiliary lenses
  still depend on vendor access; this does not unlock system-only cameras.
- Near-flat motion tests cover roll suppression where the gravity projection is
  too small for a stable result. Four tests cover the Android timeout budget.
