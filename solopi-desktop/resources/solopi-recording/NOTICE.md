# SoloPiHarness Android companion

`SoloPiHarness.apk` is the signed Android artifact published in the SoloPi `1.0.5` GitHub release. It is built from `solopi-harness-apk` and identifies itself as `com.alipay.pi` version `2.0.0`.

Copyright 2015-present Ant Financial Services Group and SoloPi contributors.
Licensed under the Apache License, Version 2.0. See `LICENSE.txt`.

`manifest.json` records the artifact URL, SHA-256, Android version and verified signing certificate digest. Desktop checks the bundled APK bytes before installation and uses the protected Android CLI for recording and replay.
