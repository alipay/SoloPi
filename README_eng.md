<h1 align="center">SoloPi</h1>

<p align="center"><strong>Open-source test automation for real Android devices</strong><br>Control a phone in natural language, save steps from a recording or an agent run, then replay them and verify the results.</p>

<p align="center">
  <img src="./readme-assets/solopi-suite-imagegen-en.png" width="860" alt="SoloPi product illustration: Desktop previews the SoloPi App on Android, and Harness runs cases, checks results, and captures evidence">
</p>

<p align="center">
  <a href="https://github.com/alipay/SoloPi/releases/download/2.0.1/SoloPiHarness-2.0.1.apk"><img src="./readme-assets/icon-mobile.svg" width="18" height="18" alt=""> <strong>Android APK</strong></a>
  &nbsp;·&nbsp;
  <a href="https://github.com/alipay/SoloPi/releases/download/2.0.0/solopi-desktop-2.0.0-arm64.dmg"><img src="./readme-assets/icon-desktop.svg" width="18" height="18" alt=""> macOS Desktop</a>
  &nbsp;·&nbsp;
  <a href="#start-with-the-cli"><img src="./readme-assets/icon-terminal.svg" width="18" height="18" alt=""> Harness / CLI</a>
</p>

<p align="center"><a href="#quick-start">Quick Start</a> · <a href="./README.md">中文</a></p>

<p align="center">
  <a href="https://github.com/alipay/SoloPi"><img src="https://img.shields.io/github/stars/alipay/SoloPi.svg" alt="GitHub stars" /></a>
  <a href="https://github.com/alipay/SoloPi/releases/latest"><img src="https://img.shields.io/github/v/release/alipay/SoloPi" alt="Latest release" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/alipay/SoloPi.svg" alt="License" /></a>
</p>

## Core Features

- **AI chat and secondary-display control:** Start a task in natural language, follow its progress in chat, and open the floating preview to see the secondary display. Stop or take over when needed.
- **Record and replay test cases:** Record your actions or save steps from a chat. Edit steps and run parameters, import or export cases, and replay them individually or in batches.
- **Assertions and test reports:** Check for expected elements, text, or screenshot contents. Review failed steps and available screenshots and logs. For example, a failed-login test should check for the expected error message, not just whether the login button was tapped.
- **Screen recording and performance analysis:** Review or export recordings, inspect memory and CPU trends, and export performance data.

### On-Device Preview

| AI Chat | Test Recording | Performance Sampling |
| :---: | :---: | :---: |
| ![SoloPi chat home](./readme-assets/solopi-harness/on-device-home.png) | ![SoloPi recording and test case management](./readme-assets/solopi-harness/on-device-cases.png) | ![SoloPi performance sampling settings](./readme-assets/solopi-harness/on-device-performance.png) |

## Quick Start

1. [Install SoloPiHarness 2.0.1](https://github.com/alipay/SoloPi/releases/download/2.0.1/SoloPiHarness-2.0.1.apk).
2. **Record and replay:** Enable the accessibility service when prompted, choose a target app, and record a flow. Save it and run it from the test case list. Recording alone does not require a model.
3. **Try AI control:** Add a model under Settings → Model Configuration, then try “Open Android Settings and tell me what options are on the first screen. Do not change anything.”

### Start with the CLI

Run these commands from the repository root. The first lists built-in workflows without connecting to a phone. After enabling USB debugging and authorizing the computer, use the second to check the device, companion app, permissions, and protocol. Replace `device-serial` with the value from `adb devices -l`.

```bash
./solopi-skill/scripts/solopi-ai --pretty workflow-list
./solopi-skill/scripts/solopi-ai --serial 'device-serial' --pretty doctor
```

[Full Skill / Harness guide](solopi-skill/SKILL.md) · [Built-in workflows and prerequisites](solopi-skill/references/workflows.md) · [Troubleshooting](solopi-skill/references/troubleshooting.md)

**An executed action is not a passed test.** To test that a wrong password is rejected, tapping Log In is not enough. The expected error must be observed and the other required checks satisfied for `passed`. A confirmed mismatch is `failed`; insufficient evidence is `not_tested`. See [how results are determined](solopi-skill/references/verification-engine.md).

### System and Permissions

- The APK supports Android 8.0 or later on `arm64-v8a` and `x86_64`. Secondary-display control requires Android 14 or later, on-device ADB, and the accessibility service. The floating preview also requires permission to display over other apps. Compatibility depends on the device and target app.
- AI chat and model-based screenshot assertions require a configured model. Importing encrypted legacy cases requires the original key.

### Optional Assistant Features

SoloPiHarness supports chat memory and contact-specific rules for archiving and replying to direct messages. Availability depends on the target app, notification permissions, and reply channel. When external-model replies are enabled, relevant messages and retrieved context are sent to the configured model.

## Desktop, CLI, and Classic App

| What you want to do | Start here |
| --- | --- |
| Inspect device screens, select elements, and record or replay from a computer | [SoloPi Desktop](solopi-desktop/README.md) · [macOS download (Apple silicon)](https://github.com/alipay/SoloPi/releases/download/2.0.0/solopi-desktop-2.0.0-arm64.dmg) |
| Run and verify tests from a coding agent or script | [Skill / Harness](solopi-skill/SKILL.md) · [CLI reference](solopi-skill/references/cli-reference.md) · [Verification plans](solopi-skill/references/verification-engine.md) |
| Use the original Android automation tools | [Classic Android app](solopi-app/README_eng.md) |

iOS and HarmonyOS NEXT support is experimental and belongs to separate toolchains, not this Android APK.

## Build from Source

The source is in [`solopi-harness-apk/`](solopi-harness-apk/). Install JDK 17, Android SDK 36, NDK `28.2.13676358`, and CMake `3.22.1`, then run from the repository root:

```bash
./solopi-harness-apk/gradlew -p solopi-harness-apk :app:assembleDebug
adb install -r solopi-harness-apk/app/build/outputs/apk/debug/SoloPiHarness.apk
```

Android will not replace an installed app signed with a different key. Complete device and accessibility authorization on the phone.

## Community and Contributing

Use [Issues](https://github.com/alipay/SoloPi/issues), pull requests, or the [SoloPi board on TesterHome](https://testerhome.com/topics/node152) to discuss improvements. Read the [contribution guide](CONTRIBUTING.md) before submitting a change, or visit the [project website](https://www.solopi.cn/).

| DingTalk Community | WeChat Community (2.0) |
| :---: | :---: |
| <img src="./readme-assets/dingtalk-group-qr.png" width="180" alt="QR code for the SoloPi DingTalk community"> | <img src="./readme-assets/wechat-group-2-qr.png" width="180" alt="QR code for the SoloPi WeChat community (2.0)"> |
| [Open DingTalk invite](https://qr.dingtalk.com/action/joingroup?code=v1,k1,wLm+vr/H39q0ojHksLz/PrwBiqNnQq8/tvaQLOhF38lwJWsNStXpbA==&_dt_no_comment=1&origin=1) | [Open full-size WeChat code](./readme-assets/wechat-group-2-qr.png) |

On a phone, save the WeChat code and open it using WeChat’s scanner and photo library. The code is valid **before December 14, 2026**. After that, use the Issues link above to contact the project team.

SoloPi Harness won [third prize in the Open-Source Infrastructure Software and Solutions track](https://www.oschina.net/oa2026/winners) at the 2026 Open Source Industry Solutions Innovation Competition, part of the fourth OpenAtom Competition.

## License and Usage

Use authorized test devices and accounts. Review screenshots, recordings, and logs for personal data before sharing them or sending them to an external model.

SoloPi is released under the [Apache License 2.0](LICENSE). See [NOTICE](NOTICE.md) for third-party attribution and read the [disclaimer](Disclaimer.md) before use.
