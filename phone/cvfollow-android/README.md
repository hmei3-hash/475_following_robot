# CV Follow (Android)

Owner: Hongyi Mei

An Android app that turns the phone on the robot into its eyes: it finds the person in the
camera image, measures how far away they are from their body size, checks that they are the
**owner**, and drives the base to follow at a set distance.

One camera, no radar, no depth sensor. Tested on an Honor 50.

## Screens

| Screen | What it does |
| --- | --- |
| Camera Setup | Pick lens, resolution, focus, stabilisation |
| Tag Detection | Live AprilTag detection with distance and angle (ground truth for calibration) |
| **Pose Distance** | MoveNet skeleton → body-size distance; calibrate the body profile with an AprilTag; Kalman filter; CSV log; video recording with data drawn in |
| **Follow Mode** | Enrol the owner (ReID), confirm owner each frame, P-control follow, shadow mode, big STOP |
| Robot Control | Manual joystick over USB serial (same frames as `test_drive.py`) |

## How distance works

```
camera frame ─┬─ AprilTag (calibration only) → true depth of the tag
              └─ MoveNet SinglePose → 17 keypoints → undistort → normalised coordinates
                    → hip width ℓ_hip and thigh length ℓ_thigh (unitless)

calibration (once, wearing the tag at the belt):  real length L = ℓ × (tag depth + offset)
afterwards (no tag):                               Z = L / ℓ   for hips and for thigh
                                                   → Kalman filter [Z, Ż] with an asymmetric gate
```

- Working in normalised coordinates `(u−cx)/fx, (v−cy)/fy` makes fx ≠ fy and phone rotation irrelevant.
- Foreshortening (turning sideways, bent knee) only makes a body segment look **shorter**, so a
  bad reading is almost always too **far**. The Kalman gate is stricter for "suddenly farther"
  (2σ) than "suddenly nearer" (3σ), and the longer of the two thighs is used.
- Calibration only keeps frames where the tag faces the camera (|yaw| < 15°), sits between the
  hips, and (for the thigh) the leg is straight.

## How following works

```
person crop (from skeleton) → OSNet ReID → 512-d embedding
   → OwnerVerifier: top-3 cosine vs. enrolled gallery, hysteresis
        2 checks ≥ 0.70 → OWNER;  2 checks < 0.55 → NOT OWNER;  in between: keep
   → track-continuity check: person lost ≥ 3 frames, or box jumps/resizes → re-verify
FollowController (P control):
   w = −1.5 · bearing      (turn towards the person, deadband 3°, |w| ≤ wMax)
   v = 0.6 · (Z − target)  (forward only, deadband 0.15 m, 0 when closer than 1.2 m,
                            0 when bearing > 30° → turn on the spot first)
   acceleration limits; immediate stop when the owner isn't confirmed or the person is lost
DriveController: 20 Hz frames; sends zeros if no command for 0.3 s
```

ReID runs every 3rd frame while the track is unbroken, and every frame otherwise.
**Shadow mode** (motors off) computes and shows the commands without sending them: test there first.

## What is ours vs. a library

| Library (called as-is) | Our design and code |
| --- | --- |
| MoveNet SinglePose Lightning (TFLite) | Crop/rotate/resize/YUV→RGB in one pass; crop tracking between frames |
| OSNet ReID (Qualcomm AI Hub TFLite export) | Person crop from the skeleton; owner gallery, top-k cosine, hysteresis, track-break re-check |
| AprilTag 3 (C, via JNI) | Keypoint undistortion with the same lens model; body calibration gates and median |
| CameraX, MediaCodec/MediaMuxer | Body-size ranging, asymmetric-gate Kalman filter, follow controller, video overlay recorder |

## Results so far (Dec 2, 2026)

Distance test: walk away, then face the camera and step 2 floor tiles (30 cm) at a time,
from 21 tiles (6.30 m) down to 5 tiles (1.50 m).

| | |
| --- | --- |
| Overall scale error | measured ≈ 1.12 × true (systematic, constant from 1.5 to 6.3 m) |
| After removing the scale | filtered error within **±0.09 m** at every stop, RMS 6 cm |
| Jitter standing still | **2–8 cm** (2–4.5 m), 13–19 cm beyond 5 m |
| Keypoint confidence | hip score ~0.70 from 2 to 6.5 m; drops below 2 m (camera ~9 cm off the floor) |
| Processing rate | 12–15 Hz while recording video |

The remaining 12% scale error most likely comes from the focal length used for the tag pose
(to be fixed with a known-distance focal calibration). Follow Mode recognised the owner in its
first test; closed-loop driving is being tested next.

## Build

Needs JDK 17–23, the Android SDK and Gradle 8.10.2
(`C:\ee475\dev\setup-and-build.ps1` from the Tagalong setup installs these on Windows).

```powershell
powershell -ExecutionPolicy Bypass -File .\build-cvfollow.ps1
```

The script downloads MoveNet and OSNet into `app/src/main/assets/`, runs the unit tests
(`testDebugUnitTest`), builds the debug APK and copies it to `..\ota\cvfollow-hongyi.apk`.
Serve that folder (`py -m http.server 8000 --bind <laptop IP> --directory ..\ota`) and open
`http://<laptop IP>:8000/cvfollow-hongyi.apk` on the phone. The package is
`com.cvfollow.android.hongyi`, so it installs next to the original CV Follow app.

## Use

1. **Tag Detection**: set the tag family and size (black square edge, 15 cm for ours).
2. **Pose Distance → Start calibration**: wear the tag flat at the belt buckle, face the camera,
   walk slowly between 1.5 and 3 m until ≥ 15 hip and ≥ 10 thigh samples, then *Finish & save*.
3. **Follow Mode**: *Enroll owner* (stand 2–3 m away, turn slowly through a full circle),
   connect the robot (USB OTG), turn **Follow** on, check the commands in shadow mode,
   then turn **Drive motors** on with the wheels off the ground first.
4. **Record video + data** writes `Movies/CVFollow/pose-*.mp4` (skeleton and numbers drawn in)
   and a CSV of the same name in `Android/data/com.cvfollow.android.hongyi/files/pose-logs/`.

## Wiring

Robot controller board's USB port → USB-C OTG adapter → phone. 115200 8N1, the same `0xAA`
drive frames as `test_drive.py`. On Honor phones turn on the **OTG** switch in Settings
(it switches itself off after ~10 min idle).

## Tests

Unit tests in `app/src/test/` (run on the PC, no phone): body geometry and synthetic projection,
upright↔sensor mapping for all rotations, Kalman filter, body calibrator, owner verifier,
follow controller.

## Known limits

- SinglePose sees one person. If a stranger takes over the crop, the owner check fails and the
  robot **stops**; it resumes when the owner is the main person in view again.
- ReID thresholds (0.70 / 0.55) and its input scaling still need checking with a second person.
- No reversing; closer than ~1.5 m the hips leave the frame (camera is low).
