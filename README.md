# Air Stream

An AirPlay 2 protocol streaming tool for Android devices, specifically designed for connecting to HomePod series devices.

![Demo](demo.png)

## Features

- **Local Network Discovery**: Automatically discovers `_airplay._tcp` and `_raop._tcp` DNS-SD broadcasts, including HomePod devices on the same Wi-Fi network
- **AirPlay 2 Support**: HomePod temporary pairing, encrypted RTSP control/event channels, ALAC RTP audio transmission
- **Audio Capture**:
  - **Native Mode**: Captures system audio via Android `MediaProjection` (44.1kHz or 48kHz, stereo, 16-bit)
  - **Root Mode**: Directly captures system mix via AirMusic Magisk module (supports ViPERFX and other audio effects)
- **Dark Theme UI**: Supports native/root capture mode selection, AirPlay audio delay adjustment (0-5000ms), receiver volume control (0-100%)
- **Battery Optimization**: Battery optimization status display and Android ignore app list shortcut
- **Playback Stability**: Precise 44.1kHz RTP clock, NTP/RTP anchors, local jitter protection, lossless ALAC encoding

## Casting Process

1. Ensure both your phone and HomePod are connected to the same Wi-Fi network
2. Select the capture mode in settings (Native or Root)
3. Tap on the discovered HomePod device
4. Start casting

**Native Mode**: Requires authorization for Android system audio capture, no additional modules needed. Automatically mutes local media stream during casting and restores it after stopping.

**Root Mode**: Requires installation of the AirMusic Magisk module (`https://github.com/Magisk-Modules-Repo/airmusic`).

## Project Structure

```
AirStream/
├── app/
│   ├── src/main/java/io/airstrem/
│   │   ├── MainActivity.kt          # Main interface
│   │   ├── airplay/                  # AirPlay protocol implementation
│   │   │   ├── AirplayCrypto.kt     # Encryption (ChaCha20-Poly1305, X25519, SRP)
│   │   │   ├── RaopSender.kt        # RAOP sender
│   │   │   ├── AlacCodec.kt         # ALAC codec
│   │   │   ├── AirplayDevice.kt     # AirPlay device information
│   │   │   └── PcmRingBuffer.kt     # PCM ring buffer
│   │   ├── discovery/                # Device discovery
│   │   │   ├── AirPlayDiscovery.kt  # DNS-SD discovery
│   │   │   └── AirPlayDevice.kt     # Discovered device information
│   │   ├── capture/                  # Audio capture
│   │   │   ├── AudioCapture.kt      # Native audio capture
│   │   │   └── RootAudioCapture.kt  # Root audio capture
│   │   ├── cast/                     # Casting service
│   │   │   ├── AirPlayCastService.kt # Casting service main logic
│   │   │   └── AudioOutputController.kt # Audio output control
│   │   └── root/                     # Root access
│   │       └── RootAccess.kt        # Root permission access
│   └── build.gradle.kts
├── build.gradle.kts
├── settings.gradle.kts
└── NOTICE/                           # License declaration
```

## Dependencies

- [BouncyCastle](https://www.bouncycastle.org/) - Cryptography library (bcprov-jdk18on:1.79)

## License

The sender implementation is adapted from [AirBridge](https://github.com/nickvsnl/AirBridge), licensed under Apache-2.0.

The imported `AlacCodec.kt` contains LGPL-2.1+ attribution declarations for the ALAC bitstream/LPC implementation.

Before distributing the application or source code, please review the `NOTICE/` directory.